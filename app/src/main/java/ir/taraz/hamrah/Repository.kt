package ir.taraz.hamrah

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class TarazApp : Application() {
    internal val repo by lazy { Repository(this) }
    override fun onCreate() {
        super.onCreate()
        repo.active.value?.let(repo::schedule)
    }
}

internal const val DRAFTS = "/api/v2/mobile/invoice-drafts"
internal const val DUPLICATE = "PERSON_DUPLICATES_REQUIRE_CONFIRMATION"

internal class Repository(val context: Context, databaseName: String = "taraz.db", private val autoSchedule: Boolean = true) {
    val db = Room.databaseBuilder(context, TarazDb::class.java, databaseName).build()
    val dao = db.dao()
    val api = TarazApi(SessionVault(context))
    private val prefs = context.getSharedPreferences(if (databaseName == "taraz.db") "workspace" else databaseName,
        Context.MODE_PRIVATE)
    val active = MutableStateFlow(prefs.getString("active", null))
    var origin: String?
        get() = prefs.getString("origin", null)
        set(value) { check(prefs.edit().putString("origin", value).commit()) }

    // Sharing this lock with the worker gives a workspace change a clear boundary.
    private val workspaceLock = Mutex()
    private val catalogLock = Mutex()

    suspend fun refreshSaleCatalog(work: Workspace): Unit = catalogLock.withLock {
        if (!work.permits("canCreateSaleInvoice")) return@withLock
        val products = mutableListOf<Reference>()
        val cursors = mutableSetOf<String>()
        var cursor = ""
        var version = ""
        do {
            require(cursors.add(cursor) && cursors.size <= 10_000) { "صفحه‌بندی فهرست کالا معتبر نیست." }
            val url = (work.origin + "/api/v2/mobile/reference-data").toHttpUrl().newBuilder()
                .addQueryParameter("kind", "products").addQueryParameter("limit", "200")
                .apply { if (cursor.isNotBlank()) addQueryParameter("cursor", cursor) }.build()
            val page = api.authorized(work.origin, work.user, url.encodedPath + "?" + url.encodedQuery, work.store)
                .requireSuccess()
            verifyScope(page, work.user, work.store)
            val nextVersion = page.getString("snapshotVersion")
            require(nextVersion.isNotBlank() && (version.isEmpty() || version == nextVersion)) { "فهرست کالا تغییر کرده است." }
            version = nextVersion
            products += references(work.scope, "products", page.getJSONArray("items"))
            cursor = page.string("nextCursor")
        } while (cursor.isNotEmpty())
        db.withTransaction {
            if (dao.workspace(work.scope)?.downloaded == work.downloaded) {
                dao.clearProductReferences(work.scope)
                dao.references(products)
            }
            Unit
        }
    }

    suspend fun createSaleProduct(work: Workspace, data: JSONObject): Reference = catalogLock.withLock {
        require(work.permits("canCreateSaleInvoice") && work.permits("canManageProducts")) { "مجوز ثبت کالا در دسترس نیست." }
        val reply = api.authorized(work.origin, work.user, "/api/v2/mobile/products", work.store,
            method = "POST", data = data.toString())
        if (reply.code == 404 || reply.isHtml) throw ApiFailure(404, "مسیر ثبت کالای همراه روی سرور نصب نشده است.")
        val payload = reply.requireSuccess()
        verifyScope(payload, work.user, work.store)
        val product = payload.getJSONObject("product")
        require(product.getString("id") == data.getString("id") && product.getString("name").isNotBlank() &&
            product.units().isNotEmpty()) { "تأیید ثبت کالا از تراز معتبر نبود." }
        val reference = Reference(work.scope, "products", product.getString("id"), product.getString("name"), product.toString())
        dao.references(listOf(reference))
        reference
    }

    suspend fun activate(scope: String) = workspaceLock.withLock {
        check(prefs.edit().putString("active", scope).commit())
        active.value = scope
        schedule(scope)
    }

    suspend fun searchPersonIds(work: Workspace, query: String, field: String): Set<String> {
        require(work.permits("canManagePersons") || work.permits("canViewPersonProfile"))
        val ids = mutableSetOf<String>()
        var page = 1
        do {
            val data = personSearchPage(work, query, field, page)
            data.getJSONArray("items").objects().forEach { person ->
                person.string("id").takeIf(String::isNotBlank)?.let(ids::add)
            }
            page++
        } while (data.getBoolean("hasMore"))
        return ids
    }

    suspend fun loadPersonMobileNumbers(work: Workspace, person: Reference): List<String> {
        require(work.permits("canManagePersons") || work.permits("canViewPersonProfile")) {
            "مشاهدهٔ شمارهٔ همراه به مجوز پروندهٔ شخص نیاز دارد."
        }
        val id = person.personServerId()
        if (id.startsWith("local:")) return mobileNumbers(person.data())
        val queries = listOf(person.personCode(), person.name).filter(String::isNotBlank).distinct()
        for (query in queries) {
            var page = 1
            do {
                val data = personSearchPage(work, query, "all", page)
                val match = data.getJSONArray("items").objects().firstOrNull { it.string("id") == id }
                if (match != null) return mobileNumbers(match)
                page++
            } while (data.getBoolean("hasMore"))
        }
        return emptyList()
    }

    private suspend fun personSearchPage(work: Workspace, query: String, field: String, page: Int): JSONObject {
        val url = (work.origin + "/api/data/persons").toHttpUrl().newBuilder()
            .addQueryParameter("search", query).addQueryParameter("searchField", field)
            .addQueryParameter("page", page.toString()).addQueryParameter("pageSize", "100").build()
        val reply = api.authorized(work.origin, work.user, url.encodedPath + "?" + url.encodedQuery, work.store)
        val data = reply.requireSuccess()
        require(reply.store == work.store && data.optInt("page") == page) { "پاسخ جستجو معتبر نیست." }
        return data
    }

    suspend fun loadPersonLedger(work: Workspace, id: String): PersonLedger {
        val path = (work.origin + "/api/persons").toHttpUrl().newBuilder()
            .addPathSegment(id).addPathSegment("workspace").build().encodedPath
        val reply = api.authorized(work.origin, work.user, path, work.store)
        val data = reply.requireSuccess()
        require(reply.store == work.store) { "گزارش معین متعلق به کسب‌وکار فعال نیست." }
        return parsePersonLedger(data, id, work.currency)
    }

    suspend fun loadChecks(work: Workspace, direction: CheckDirection): List<CheckRow> {
        val result = api.authorized(work.origin, work.user, "/api/v2/mobile/checks/${direction.path}", work.store)
        val rows = if (result.code == 404 || (result.success && result.isHtml)) {
            loadLegacyChecks(work, direction)
        } else {
            val payload = result.requireSuccess()
            verifyScope(payload, work.user, work.store)
            require(payload.string("direction") == direction.path) { "نوع فهرست چک معتبر نیست." }
            payload.getJSONArray("rows").objects().map { row ->
                val transitions = row.optJSONArray("transitions")
                CheckRow(row.getString("id"), row.string("number"), row.string("sayadId"), row.string("amount"),
                    row.string("currency").ifBlank { work.currency }, row.string("dueDate"), row.string("status"),
                    row.string("party"), row.string("bank"), row.optInt("version").takeIf { it > 0 && transitions != null },
                    row.string("approval"), row.string("partyId"),
                    List(transitions?.length() ?: 0) { transitions?.getString(it).orEmpty() })
            }
        }
        return rows.sortedWith(compareBy<CheckRow> { it.date ?: java.time.LocalDate.MAX }.thenBy { it.number })
    }

    private suspend fun loadLegacyChecks(work: Workspace, direction: CheckDirection): List<CheckRow> {
        val profile = api.authorized(work.origin, work.user, "/api/auth/me").requireSuccess().getJSONObject("user")
        require(profile.string("id") == work.user) { "هویت حساب تراز با فضای کار فعال تطبیق ندارد." }
        if (!canListLegacyChecks(profile, direction)) throw ApiFailure(403, "مجوز مشاهدهٔ این فهرست چک را ندارید.")

        val checks = readLegacyCheckCollection(work, direction.legacyTable).filter { row ->
            row.string("id").isNotBlank() && !row.optBoolean("isDeleted") &&
                row.string("deletedAt").isBlank() && row.string("deleted_at").isBlank() && row.string("status") != "blank" &&
                (direction == CheckDirection.RECEIVED || row.string("amount").toBigDecimalOrNull()?.signum() == 1)
        }
        if (checks.isEmpty()) return emptyList()

        val refs = dao.references(work.scope).first()
        val names = refs.filter { it.kind == "persons" }.associate { it.id to it.name }
        val banks = refs.filter { it.kind == "accounts" }.associate { it.id to it.name }
        val books = if (direction == CheckDirection.ISSUED && checks.any {
                it.string("checkbookId").ifBlank { it.string("checkbook_id") }.isNotBlank()
            }) {
            try {
                readLegacyCheckCollection(work, "checkbooks").associateBy { it.string("id") }
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                emptyMap()
            }
        } else emptyMap()
        return checks.map { row ->
            fun value(camelCase: String, snakeCase: String) = row.string(camelCase).ifBlank { row.string(snakeCase) }
            val received = direction == CheckDirection.RECEIVED
            val personId = if (received) value("payerId", "payer_id") else value("payeeId", "payee_id")
            val personName = if (received) row.string("payerName") else row.string("payeeName")
            val book = books[value("checkbookId", "checkbook_id")]
            val accountId = value("bankAccountId", "bank_account_id").ifBlank { book?.string("accountId").orEmpty() }
            val bank = value("bankName", "bank_name").ifBlank { book?.string("bankName").orEmpty() }
                .ifBlank { banks[accountId].orEmpty() }
            val status = row.string("status")
            val approval = value("approvalStatus", "approval_status")
            val digital = row.optBoolean("isDigital") || book?.optBoolean("isDigital") == true ||
                listOf(row.string("checkType"), row.string("type"), book?.string("type")).contains("digital")
            CheckRow(row.getString("id"), value("checkNumber", "check_number"), value("sayadId", "sayad_id"),
                row.string("amount"), row.string("currency").ifBlank { work.currency }, value("dueDate", "due_date"),
                status, names[personId].orEmpty().ifBlank { personName }, bank, row.optInt("version", 1),
                approval, personId, legacyCheckTransitions(direction, status, digital, approval))
        }
    }

    suspend fun checkForEditing(work: Workspace, direction: CheckDirection, row: CheckRow): CheckRow =
        if (row.version != null) row else loadLegacyChecks(work, direction).firstOrNull { it.id == row.id }
            ?: throw ApiFailure(404, "چک در فهرست تراز پیدا نشد.")

    suspend fun checkMovementOptions(work: Workspace, people: Boolean): List<Choice> {
        val kind = if (people) "persons" else "accounts"
        val cached = dao.references(work.scope).first().filter { it.kind == kind }
        if (cached.isNotEmpty()) return cached.map { Choice(it.id, it.name) }
        return readLegacyCheckCollection(work, kind)
            .filter { it.string("id").isNotBlank() && it.optBoolean("isActive", true) &&
                !it.optBoolean("isDeleted") && it.string("deletedAt").isBlank() && it.string("deleted_at").isBlank() }
            .map { row ->
                val label = row.string("name").ifBlank { row.string("title") }
                    .ifBlank { row.string(if (people) "companyName" else "bankName") }
                Choice(row.getString("id"), label.ifBlank { row.getString("id") })
            }
    }

    suspend fun changeCheckStatus(work: Workspace, direction: CheckDirection, row: CheckRow,
        status: String, date: String, description: String = "", bank: String = "", party: String = "", settlement: String = "") {
        val version = requireNotNull(row.version)
        require(status in row.transitions) { "این تغییر وضعیت مجاز نیست." }
        require(!checkNeedsBank(direction, row.status, status) || bank.isNotBlank()) { "حساب بانکی را انتخاب کنید." }
        require(status != "assigned" || (party.isNotBlank() && party != row.partyId)) { "شخص تحویل‌گیرنده را انتخاب کنید." }
        require(status != "settled_other_way" || settlement.isNotBlank()) { "شمارهٔ رسید تسویه را وارد کنید." }
        val path = (work.origin + "/api/checks/${direction.path}").toHttpUrl().newBuilder()
            .addPathSegment(row.id).addPathSegment("status").build().encodedPath
        val body = obj("status" to status, "version" to version, "date" to date.gregorian().toString(),
            "description" to description.trim(), "bankAccountId" to bank.ifBlank { null },
            "assignedToId" to party.ifBlank { null }, "settlementReceiptNumber" to settlement.trim().ascii().ifBlank { null })
        val reply = try {
            api.authorized(work.origin, work.user, path, work.store, method = "POST", data = body.toString())
        } catch (_: IOException) {
            null
        }
        if (reply != null) {
            val updated = reply.requireSuccess()
            if (reply.store == work.store && updated.string("id") == row.id && updated.string("status") == status &&
                updated.optInt("version") == version + 1) return
        }
        // A missing response does not imply failure. Verify the stored version without sending a second write.
        val confirmed = loadChecks(work, direction).any {
            it.id == row.id && it.status == status && it.version == version + 1
        }
        if (!confirmed) throw IOException("نتیجهٔ ثبت تأیید نشد. فهرست را دوباره بارگیری کنید.")
    }

    private suspend fun readLegacyCheckCollection(work: Workspace, table: String): List<JSONObject> {
        val rows = mutableListOf<JSONObject>()
        var page = 1
        do {
            val reply = api.authorized(work.origin, work.user, "/api/data/$table?page=$page&pageSize=200", work.store)
            val payload = reply.requireSuccess()
            require(reply.store == work.store && payload.optInt("page") == page) { "پاسخ فهرست تراز معتبر نیست." }
            val items = payload.getJSONArray("items").objects()
            val more = payload.getBoolean("hasMore")
            require(!more || items.isNotEmpty()) { "صفحه‌بندی فهرست تراز معتبر نیست." }
            rows.addAll(items)
            page++
        } while (more)
        return rows.distinctBy { it.string("id") }
    }

    suspend fun refreshPersonBalances(work: Workspace): Boolean {
        if (!work.permits("canViewDebtorsReport")) return false
        val reply = api.authorized(work.origin, work.user, "/api/reports/balances", work.store)
        if (reply.code == 403) {
            dao.clearPersonBalances(work.scope)
            return false
        }
        val report = reply.requireSuccess()
        require(reply.store == work.store) { "گزارش مانده متعلق به کسب‌وکار فعال نیست." }
        val data = report.getJSONArray("data").objects()
        require(report.optBoolean("success") && report.optInt("total", -1) == data.size && !report.optBoolean("hasMore")) {
            "گزارش مانده ناقص است."
        }
        val rows = data.map { person ->
            val id = person.string("id")
            val amount = person.string("balance").toBigDecimalOrNull()
            require(id.isNotBlank() && amount != null) { "دادهٔ مانده معتبر نیست." }
            Reference(work.scope, "person_balance", id, "", obj("amount" to amount.toPlainString()).toString())
        }
        require(rows.distinctBy { it.id }.size == rows.size) { "گزارش مانده شامل شناسهٔ تکراری است." }
        db.withTransaction {
            if (dao.workspace(work.scope)?.permits("canViewDebtorsReport") == true) {
                dao.clearPersonBalances(work.scope)
                val metadata = Reference(work.scope, "person_balance", "", "",
                    obj("downloaded" to System.currentTimeMillis()).toString())
                dao.references(rows + metadata)
            }
        }
        return true
    }

    suspend fun prepare(origin: String, user: String, store: String, name: String, progress: (String) -> Unit): Workspace {
        val scope = scopeKey(origin, user, store)
        val old = dao.workspace(scope)
        val status = api.authorized(origin, user, "/api/v1/mobile/status", store).requireSuccess()
        require(status.string("database") == "available") { "پایگاه داده در دسترس نیست." }
        val permissions = api.authorized(origin, user, "/api/v1/mobile/auth/my-permissions", store)
            .requireSuccess().getJSONObject("permissions")
        val rows = mutableListOf<Reference>()
        val wantsReceipts = permissions.optBoolean("canCreateReceiveReceipt") || permissions.optBoolean("canCreatePayReceipt")
        val bootstrap = if (wantsReceipts) {
            progress("در حال دریافت مراجع رسید")
            val reply = api.authorized(origin, user, "/api/v1/mobile/receipts/bootstrap", store)
            if (reply.code == 403) null else reply.requireSuccess().also { verifyScope(it, user, store) }
        } else null
        val directions = bootstrap?.optJSONObject("permissions")
        permissions.put("canCreateReceiveReceipt", directions?.optBoolean("receive") == true)
        permissions.put("canCreatePayReceipt", directions?.optBoolean("pay") == true)
        bootstrap?.let {
            for ((remote, local) in listOf("persons" to "persons", "accounts" to "accounts", "cashboxes" to "cashboxes")) {
                rows += references(scope, local, it.getJSONArray(remote))
            }
        }
        val invoices = permissions.optBoolean("canCreateSaleInvoice") || permissions.optBoolean("canCreatePurchaseInvoice")
        val people = permissions.optBoolean("canManagePersons")
        val kinds = buildList {
            if (bootstrap == null && (invoices || people)) add("persons")
            if (invoices || people) add("profile")
            if (invoices) addAll(listOf("products", "warehouses"))
            if (people) addAll(listOf("person_roles", "person_groups"))
        }
        var snapshot = ""
        var notice = ""
        if (kinds.isNotEmpty()) {
            val supplementary = mutableListOf<Reference>()
            var pages = 0
            load@ for (kind in kinds) {
                val usedCursors = mutableSetOf<String>()
                var cursor = ""
                do {
                    pages++
                    require(pages <= 10_000 && usedCursors.add(cursor)) { "صفحه‌بندی مراجع نامعتبر است." }
                    progress("در حال بارگیری مراجع تکمیلی، صفحهٔ ${pages.toString().fa()}")
                    val query = (origin + "/api/v2/mobile/reference-data").toHttpUrl().newBuilder()
                        .addQueryParameter("kind", kind).addQueryParameter("limit", "200")
                    if (cursor.isNotBlank()) query.addQueryParameter("cursor", cursor)
                    val url = query.build()
                    val response = api.authorized(origin, user, url.encodedPath + "?" + url.encodedQuery, store)
                    if (pages == 1 && response.code in listOf(404, 501) && bootstrap != null && old?.snapshotVersion.isNullOrEmpty()) {
                        notice = "مراجع تکمیلی روی این سرور نصب نشده‌اند. ثبت دریافت و پرداخت در دسترس است."
                        break@load
                    }
                    val page = response.requireSuccess()
                    verifyScope(page, user, store)
                    val version = page.getString("snapshotVersion")
                    require(version.isNotEmpty() && (snapshot.isEmpty() || snapshot == version)) {
                        "نسخهٔ مراجع هنگام بارگیری تغییر کرد. دوباره بارگیری کنید."
                    }
                    snapshot = version
                    supplementary += references(scope, kind, page.getJSONArray("items"))
                    cursor = page.string("nextCursor")
                } while (cursor.isNotEmpty())
            }
            rows += supplementary
        }
        val profile = rows.singleOrNull { it.kind == "profile" }?.data()
        val currency = bootstrap?.string("currency")?.ifBlank { null } ?: profile?.string("currency").orEmpty()
        if (invoices && notice.isEmpty()) require(currency.isNotBlank()) { "ارز پایه در مراجع سرور موجود نیست." }
        if (invoices && notice.isNotEmpty()) {
            permissions.put("canCreateSaleInvoice", false)
            permissions.put("canCreatePurchaseInvoice", false)
        }
        val workspace = Workspace(scope, origin, user, store, bootstrap?.string("storeName")?.ifBlank { name } ?: name,
            currency, permissions.toString(), bootstrap?.getJSONArray("financialYears")?.toString()
                ?: profile?.optJSONArray("financialYears")?.toString() ?: "[]",
            snapshot, System.currentTimeMillis(), referenceNotice = notice)
        db.withTransaction {
            dao.clearReferences(scope)
            dao.references(rows)
            dao.workspace(workspace.copy(lastSync = dao.workspace(scope)?.lastSync ?: 0))
            dao.review(scope, "PERMISSION").forEach { task ->
                val permission = permission(task.kind, JSONObject(task.template).string("type"))
                if (workspace.permits(permission)) dao.outbox(task.copy(state = "QUEUED", nextAttempt = 0, problem = "", reason = ""))
            }
            dao.review(scope, "AUTH").forEach { task ->
                dao.outbox(task.copy(state = "QUEUED", nextAttempt = 0, problem = "", reason = ""))
            }
        }
        return workspace
    }

    private fun verifyScope(data: JSONObject, user: String, store: String) {
        require(data.string("userId") == user && data.string("storeId") == store) {
            "داده‌های بارگیری به حساب و کسب‌وکار انتخاب‌شده تعلق ندارند."
        }
    }

    private fun references(scope: String, kind: String, list: JSONArray) = list.objects()
        .filter { it.optBoolean("isActive", true) && !it.optBoolean("isDeleted") }
        .map { Reference(scope, kind, it.getString("id"), it.getString("name"), it.toString()) }
        .also { refs -> require(refs.all { it.id.isNotBlank() } && refs.distinctBy { it.id }.size == refs.size) }

    fun schedule(scope: String) {
        if (!autoSchedule) return
        val work = WorkManager.getInstance(context)
        val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val input = workDataOf("scope" to scope)
        // The ERP can be reachable on a LAN without internet validation.
        val request = OneTimeWorkRequestBuilder<SendWorker>().setInputData(input).build()
        work.enqueueUniqueWork("taraz-immediate-$scope", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        val rescue = PeriodicWorkRequestBuilder<SendWorker>(15, TimeUnit.MINUTES)
            .setInputData(input).setConstraints(network).build()
        work.enqueueUniquePeriodicWork("taraz-rescue-$scope", ExistingPeriodicWorkPolicy.KEEP, rescue)
    }

    suspend fun enqueue(workspace: Workspace, id: String, kind: String, form: JSONObject, data: JSONObject,
        supersedes: String? = null): String {
        val scope = workspace.scope
        val operation = operationId()
        db.withTransaction {
            check(active.value == scope) { "کسب‌وکار فعال تغییر کرده است." }
            require(dao.workspace(scope)?.permits(permission(kind, data.string("type"))) == true) { "مجوز فرم در دسترس نیست." }
            val old = dao.document(scope, id)
            val previous = dao.latest(scope, id)
            require(previous == null || kind == "invoice" && previous.state == "ACK") {
                "ارسال قبلی این سند باید تعیین تکلیف شود."
            }
            val dependency = data.string("personId").takeIf { it.startsWith("local:") }?.removePrefix("local:")
            if (dependency != null) require(dao.document(scope, dependency)?.kind == "person") { "شخص محلی یافت نشد." }
            val path = when (kind) {
                "person" -> "/api/persons/record"
                "receipt" -> "/api/receipts"
                else -> if (old?.remoteId == null) DRAFTS else {
                    val idPath = (workspace.origin + DRAFTS).toHttpUrl().newBuilder().addPathSegment(old.remoteId).build().encodedPath
                    idPath
                }
            }
            val method = if (kind == "invoice" && old?.remoteId != null) "PATCH" else "POST"
            if (method == "PATCH") data.put("version", requireNotNull(old?.version))
            if (kind != "person") data.put("operationId", operation)
            val now = System.currentTimeMillis()
            if (supersedes != null) {
                val rejected = requireNotNull(dao.operation(scope, supersedes))
                require(kind == "receipt" && rejected.kind == kind && rejected.problem == "VALIDATION" && rejected.state == "REVIEW")
                dao.outbox(rejected.copy(state = "RESOLVED", reason = "رسید اصلاح‌شده در صف قرار گرفت"))
            }
            dao.document(Document(scope, id, kind, form.toString(), now, old?.remoteId, old?.number, old?.version))
            dao.outbox(Outbox(scope, operation, id, kind, data.toString(), method, path, now,
                dependsOn = dependency, wire = if (dependency == null) data.toString() else null, supersedes = supersedes))
        }
        schedule(scope)
        return operation
    }

    suspend fun resolveDuplicate(workspace: Workspace, id: String, selectedId: String?) {
        val scope = workspace.scope
        db.withTransaction {
            val task = requireNotNull(dao.operation(scope, id))
            require(task.problem == DUPLICATE && task.state == "REVIEW")
            val review = JSONObject(task.detail)
            val document = requireNotNull(dao.document(scope, task.localId))
            if (selectedId != null) {
                val selected = review.getJSONArray("matches").objects().map { it.getJSONObject("person") }
                    .first { it.getString("id") == selectedId }
                val form = JSONObject(document.form).put("name", selected.string("name"))
                dao.document(document.copy(remoteId = selectedId, number = selected.string("personCode"), form = form.toString()))
                dao.outbox(task.copy(state = "ACK", reason = "به پروندهٔ موجود پیوند خورد", problem = "", detail = ""))
            } else {
                val token = review.getString("token")
                require(token.isNotBlank())
                // A definite duplicate rejection permits a new envelope with explicit confirmation.
                val wire = JSONObject(task.template).put("duplicateConfirmation", token).toString()
                dao.outbox(task.copy(state = "RESOLVED", reason = "تأیید آگاهانهٔ ایجاد", problem = "", detail = ""))
                dao.outbox(task.copy(id = operationId(), wire = wire, template = wire, state = "QUEUED",
                    attempts = 0, nextAttempt = 0, lease = 0, reason = "", problem = "", detail = "",
                    created = System.currentTimeMillis()))
            }
        }
        schedule(scope)
    }

    // Returns a delay when only backoff or a previous worker's lease prevents sending.
    suspend fun sendNext(scope: String): Long = workspaceLock.withLock {
        if (active.value != scope) return@withLock -1L
        val workspace = dao.workspace(scope) ?: return@withLock -1L
        val now = System.currentTimeMillis()
        val task = db.withTransaction {
            val ready = dao.ready(scope, now) ?: return@withTransaction null
            val wire = ready.wire ?: JSONObject(ready.template).put("personId",
                requireNotNull(dao.document(scope, requireNotNull(ready.dependsOn))?.remoteId)).toString()
            ready.copy(wire = wire, state = "SENDING", attempts = ready.attempts + 1,
                lease = now + 90_000).also { dao.outbox(it) }
        } ?: return@withLock dao.nextSend(scope)?.let { (it - now).coerceAtLeast(1L) } ?: -1L

        val response = try {
            api.authorized(workspace.origin, workspace.user, task.path, workspace.store, task.method, task.wire, task.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            temporary(task, "پاسخ دریافت نشد. همان درخواست دوباره فرستاده می‌شود.")
            return@withLock 0L
        } catch (e: ApiFailure) {
            temporary(task, e.message ?: "سرویس تمدید نشست پاسخ نداد.")
            return@withLock 0L
        }
        when {
            response.success -> confirm(workspace, task, response)
            response.code in listOf(408, 425, 429) || response.code >= 500 -> temporary(task, response.message())
            response.code == 401 -> review(task, "AUTH", "برای ارسال، دوباره با همین حساب وارد شوید.")
            response.code == 403 -> review(task, "PERMISSION", response.message())
            response.code == 409 && response.json.string("code") == DUPLICATE && task.kind == "person" ->
                review(task, DUPLICATE, response.message(), response.json.optJSONObject("review")?.toString().orEmpty())
            response.code == 409 -> review(task, "CONFLICT", response.message(), response.json.toString())
            response.code == 404 && task.kind == "invoice" -> review(task, "BACKEND", "مسیر پیش‌نویس در سرور در دسترس نیست.")
            response.code in listOf(400, 422) -> review(task, "VALIDATION", response.message())
            else -> review(task, "UNKNOWN", response.message())
        }
        0L
    }

    private suspend fun temporary(task: Outbox, reason: String) {
        val delay = (15_000L shl (task.attempts - 1).coerceIn(0, 7)).coerceAtMost(1_800_000L)
        dao.outbox(task.copy(state = "QUEUED", lease = 0, nextAttempt = System.currentTimeMillis() + delay, reason = reason))
    }

    private suspend fun review(task: Outbox, problem: String, reason: String, detail: String = "") {
        dao.outbox(task.copy(state = "REVIEW", lease = 0, problem = problem, reason = reason, detail = detail))
    }

    private suspend fun confirm(workspace: Workspace, task: Outbox, response: ApiReply) {
        val data = if (task.kind == "person") response.json else response.json.optJSONObject("data") ?: JSONObject()
        val id = data.string("id")
        val number = data.string(when (task.kind) {
            "person" -> "personCode"
            "receipt" -> "receiptNumber"
            else -> "invoiceNumber"
        })
        val version = data.optInt("version", -1)
        if (response.code !in listOf(200, 201) || response.ack != task.id || id.isBlank() || number.isBlank() ||
            task.kind == "invoice" && (data.string("status") != "draft" || version < 1)
        ) {
            review(task, "UNKNOWN", "پاسخ، نتیجهٔ ثبت را تأیید نکرد. همین عملیات را دوباره بررسی کنید.")
            return
        }
        db.withTransaction {
            val document = requireNotNull(dao.document(task.scope, task.localId))
            dao.document(document.copy(remoteId = id, number = number, version = version.takeIf { it > 0 }))
            dao.outbox(task.copy(state = "ACK", lease = 0, reason = "", problem = "",
                detail = data.toString()))
            dao.synced(workspace.scope, System.currentTimeMillis())
        }
    }

    suspend fun retry(scope: String, id: String) = db.withTransaction {
        val task = requireNotNull(dao.operation(scope, id))
        if (task.state == "QUEUED" || task.state == "REVIEW" && task.problem in listOf("UNKNOWN", "BACKEND")) {
            dao.outbox(task.copy(state = "QUEUED", nextAttempt = 0, reason = "", problem = ""))
        }
    }.also { schedule(scope) }

}

internal fun permission(kind: String, type: String) = when (kind) {
    "person" -> "canManagePersons"
    "receipt" -> if (type == "receive") "canCreateReceiveReceipt" else "canCreatePayReceipt"
    else -> if (type == "sale") "canCreateSaleInvoice" else "canCreatePurchaseInvoice"
}

class SendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val scope = inputData.getString("scope") ?: return Result.failure()
        val repo = (applicationContext as TarazApp).repo
        repeat(30) {
            val delay = repo.sendNext(scope)
            if (delay < 0) return Result.success()
            if (delay > 0) {
                val request = OneTimeWorkRequestBuilder<SendWorker>().setInputData(inputData)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
                WorkManager.getInstance(applicationContext).enqueue(request)
                return Result.success()
            }
        }
        return Result.retry()
    }
}

