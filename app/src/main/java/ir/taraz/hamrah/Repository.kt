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
        scheduleDebtReminders(this)
    }
}

internal const val DRAFTS = "/api/v2/mobile/invoice-drafts"
internal const val LEGACY_DRAFTS = "/api/data/sales_invoices/append"
internal const val LEGACY_PRODUCTS = "/api/data/products/append"
internal const val LEGACY_SALE = "legacy-sale"
internal const val OLD_MOBILE_NOTICE = "مراجع تکمیلی روی این سرور نصب نشده‌اند."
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
        if (!work.permits("canCreateSaleInvoice") && !work.permits("canManageProducts") && !work.permits("canQuickPriceInquiry")) return@withLock
        val products = mutableListOf<Reference>()
        if (work.snapshotVersion == LEGACY_SALE || !work.permits("canCreateSaleInvoice")) {
            products += legacyProducts(work.origin, work.user, work.store, work.scope)
        } else {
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
        }
        db.withTransaction {
            if (dao.workspace(work.scope)?.downloaded == work.downloaded) {
                dao.clearProductReferences(work.scope)
                dao.references(products)
            }
            Unit
        }
    }

    suspend fun productCategories(work: Workspace): List<Choice> {
        require(work.permits("canManageProducts"))
        return legacyCollection(work.origin, work.user, work.store, "product_categories")
            .filter { it.isLegacyActive() }
            .map { Choice(it.string("id"), it.string("name"), it.string("code")) }
            .sortedBy { it.label }
    }

    suspend fun createSaleProduct(work: Workspace, data: JSONObject): Reference = catalogLock.withLock {
        require(work.permits("canManageProducts")) { "مجوز ثبت کالا در دسترس نیست." }
        val detailed = data.has("type") || data.has("categoryId") || data.has("secondaryUnit")
        val legacy = detailed || work.snapshotVersion == LEGACY_SALE || !work.permits("canCreateSaleInvoice")
        val path = if (legacy) LEGACY_PRODUCTS else "/api/v2/mobile/products"
        val body = if (legacy) JSONObject(data.toString()).put("type", data.string("type").ifBlank { "product" }).put("stock", 0)
            .put("initialStock", 0).put("isActive", true).put("price", data.get("salePrice"))
            .put("sellPrice", data.get("salePrice")) else data
        val operation = if (legacy) data.getString("id").removePrefix("p-mobile-") else null
        if (legacy) {
            val access = api.authorized(work.origin, work.user, "/api/v1/mobile/auth/my-permissions", work.store)
                .requireSuccess().getJSONObject("permissions")
            require(access.optBoolean("canManageProducts")) {
                "مجوز ثبت کالا در دسترس نیست."
            }
        }
        if (detailed) {
            require(body.string("type") in listOf("product", "service"))
            val secondary = body.string("secondaryUnit").trim()
            require(secondary.isBlank() || (secondary.searchKey() != body.string("unit").searchKey() &&
                body.string("unitRatio").decimal()?.signum() == 1 &&
                body.string("unitRatioDirection") in listOf("secondary_to_main", "main_to_secondary"))) {
                "واحد فرعی و ضریب تبدیل معتبر نیست."
            }
            val category = body.string("categoryId")
            if (category.isNotBlank()) {
                val match = productCategories(work).firstOrNull { it.id == category }
                    ?: error("گروه انتخاب‌شده در تراز وجود ندارد.")
                body.put("category", match.label)
            }
            val products = legacyCollection(work.origin, work.user, work.store, "products")
            require(products.none { it.isLegacyActive() && it.string("id") != data.string("id") &&
                (it.string("code").searchKey() == body.string("code").searchKey() ||
                    body.string("barcode").isNotBlank() && it.string("barcode").searchKey() == body.string("barcode").searchKey()) }) {
                "کد یا بارکد کالا تکراری است."
            }
        }
        val reply = api.authorized(work.origin, work.user, path, work.store,
            method = "POST", data = body.toString(), operation = operation)
        if (reply.code == 404 || reply.isHtml) throw ApiFailure(404, "مسیر ثبت کالای همراه روی سرور نصب نشده است.")
        val payload = reply.requireSuccess()
        val product = if (legacy) {
            require(reply.store == work.store && reply.ack == operation) { "ثبت کالا از تراز تأیید نشد." }
            val registered = payload.getJSONObject("data")
            if (detailed) {
                require(listOf("type", "categoryId", "unit", "secondaryUnit").all {
                    registered.string(it) == body.string(it)
                } && (body.string("secondaryUnit").isBlank() ||
                    registered.string("unitRatio").toBigDecimalOrNull()?.compareTo(body.string("unitRatio").toBigDecimal()) == 0 &&
                    registered.string("unitRatioDirection") == body.string("unitRatioDirection"))) {
                    "جزئیات نوع، گروه یا واحد کالا در تراز تأیید نشد."
                }
            }
            legacyProduct(registered)
        } else {
            verifyScope(payload, work.user, work.store)
            payload.getJSONObject("product")
        }
        require(product.getString("id") == data.getString("id") && product.getString("name").isNotBlank() &&
            product.units().isNotEmpty()) { "تأیید ثبت کالا از تراز معتبر نبود." }
        val reference = Reference(work.scope, "products", product.getString("id"), product.getString("name"), product.toString())
        dao.references(listOf(reference))
        reference
    }

    suspend fun prepareSalePriceChange(work: Workspace, product: Reference, price: java.math.BigDecimal): SalePriceChange {
        require(work.permits("canManageProducts") && product.scope == work.scope && price.signum() > 0) {
            "مجوز ثبت قیمت یا مبلغ معتبر نیست."
        }
        val access = api.authorized(work.origin, work.user, "/api/v1/mobile/auth/my-permissions", work.store)
            .requireSuccess().getJSONObject("permissions")
        require(access.optBoolean("canManageProducts")) { "مجوز مدیریت کالا در دسترس نیست." }
        val row = legacyCollection(work.origin, work.user, work.store, "products")
            .firstOrNull { it.string("id") == product.id && it.isLegacyActive() }
            ?: error("کالای فعال در تراز پیدا نشد.")
        val oldPrice = legacyProduct(row).string("salePrice").toBigDecimalOrNull()
        val shownPrice = product.data().string("salePrice").toBigDecimalOrNull()
        require(oldPrice != null && shownPrice != null && oldPrice.compareTo(shownPrice) == 0) {
            "قیمت کالا در تراز تغییر کرده است. فهرست را به‌روز کنید."
        }
        require(oldPrice.compareTo(price) != 0) { "قیمت جدید با قیمت فعلی یکسان است." }
        val operation = operationId()
        val date = java.time.Instant.now().toString()
        val patch = obj("price" to price, "salePrice" to price, "priceChangeDate" to date)
        val update = obj("type" to "update", "key" to "products", "id" to product.id, "data" to patch)
        if (!row.isNull("version")) update.put("version", row.get("version"))
        val history = obj("id" to operation, "productId" to product.id, "date" to date, "type" to "sale", "price" to price)
        val append = obj("type" to "append", "key" to "product_price_history", "data" to history)
        return SalePriceChange(work.scope, operation, product.id, price, obj("operations" to JSONArray(listOf(update, append))).toString())
    }

    suspend fun submitSalePriceChange(work: Workspace, change: SalePriceChange): Unit = catalogLock.withLock {
        require(work.permits("canManageProducts") && change.scope == work.scope)
        val reply = api.authorized(work.origin, work.user, "/api/data/batch", work.store,
            method = "POST", data = change.body, operation = change.id)
        val result = reply.requireSuccess()
        val results = result.optJSONArray("results").objects()
        require(reply.store == work.store && reply.ack == change.id && result.optBoolean("success") &&
            results.any { it.string("id") == change.productId && it.string("status") == "updated" } &&
            results.any { it.string("id") == change.id && it.string("status") == "appended" }) {
            "ثبت قیمت و تاریخچه از تراز تأیید نشد. همان عملیات را دوباره بررسی کنید."
        }
        val current = dao.references(work.scope).first().firstOrNull { it.kind == "products" && it.id == change.productId }
        if (current != null) dao.references(listOf(current.copy(json = current.data()
            .put("salePrice", change.price).toString())))
    }

    suspend fun activate(scope: String) = workspaceLock.withLock {
        if (autoSchedule && active.value != scope) clearDebtReminderNotification(context)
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
        val ordered = rows.sortedWith(compareBy<CheckRow> { it.date ?: java.time.LocalDate.MAX }.thenBy { it.number })
        val kind = "check_cache_${direction.path}"
        db.withTransaction {
            dao.clearReferenceKind(work.scope, kind)
            dao.references(listOf(Reference(work.scope, kind, "", "", obj("downloaded" to System.currentTimeMillis()).toString())) +
                ordered.map { row -> Reference(work.scope, kind, row.id, row.number, row.cacheJson().toString()) })
        }
        return ordered
    }

    suspend fun cachedChecks(work: Workspace, direction: CheckDirection): Pair<Long, List<CheckRow>>? {
        val rows = dao.cachedReferences(work.scope, "check_cache_${direction.path}")
        val marker = rows.firstOrNull { it.id.isEmpty() } ?: return null
        return marker.data().optLong("downloaded") to rows.filter { it.id.isNotEmpty() }.map { cachedCheckRow(it.data()) }
    }

    suspend fun clearCachedChecks(work: Workspace, direction: CheckDirection) =
        dao.clearReferenceKind(work.scope, "check_cache_${direction.path}")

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

    private suspend fun readLegacyCheckCollection(work: Workspace, table: String): List<JSONObject> =
        legacyCollection(work.origin, work.user, work.store, table)

    private suspend fun legacyCollection(origin: String, user: String, store: String, table: String): List<JSONObject> {
        val rows = mutableListOf<JSONObject>()
        var page = 1
        do {
            val reply = api.authorized(origin, user, "/api/data/$table?page=$page&pageSize=200", store)
            val payload = reply.requireSuccess()
            require(reply.store == store && payload.optInt("page") == page) { "پاسخ فهرست تراز معتبر نیست." }
            val items = payload.getJSONArray("items").objects()
            val more = payload.getBoolean("hasMore")
            require(!more || items.isNotEmpty()) { "صفحه‌بندی فهرست تراز معتبر نیست." }
            rows.addAll(items)
            page++
        } while (more)
        return rows.distinctBy { it.string("id") }
    }

    private suspend fun legacyProducts(origin: String, user: String, store: String, scope: String): List<Reference> =
        legacyCollection(origin, user, store, "products")
            .filter { it.isLegacyActive() && it.string("unit").isNotBlank() }
            .map(::legacyProduct)
            .map { Reference(scope, "products", it.getString("id"), it.getString("name"), it.toString()) }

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
            Reference(work.scope, "person_balance", id, person.string("name"), obj("amount" to amount.toPlainString()).toString())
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

    private suspend fun currentAccount(origin: String, user: String, store: String): JSONObject? {
        val response = api.authorized(origin, user, "/api/auth/me", store)
        if (response.code == 404 || response.isHtml) return null
        val account = response.requireSuccess().optJSONObject("user")
        require(account != null && account.string("id") == user) { "هویت حساب ثبت‌کننده تأیید نشد." }
        return account
    }

    private suspend fun isAdmin(origin: String, user: String, store: String): Boolean {
        val account = currentAccount(origin, user, store) ?: return false
        return account.string("role") == "admin" && account.optBoolean("isActive", true)
    }

    suspend fun loadStocktakes(work: Workspace): StocktakeDirectory {
        val account = currentAccount(work.origin, work.user, work.store)
        if (account == null || !account.canViewStocktakes()) throw ApiFailure(403, "مجوز مشاهدهٔ انبارگردانی را ندارید.")
        val sessions = legacyCollection(work.origin, work.user, work.store, "stocktakings")
            .filter { it.isLegacyActive() && it.string("status") in setOf("in_progress", "pending") }
            .sortedByDescending { it.optLong("updatedAt") }
        require(sessions.all { it.optJSONArray("items") != null }) { "اقلام کاربرگ از سرور کامل دریافت نشد." }
        val warehouses = legacyCollection(work.origin, work.user, work.store, "warehouses")
            .associate { it.string("id") to it.string("name") }
        return StocktakeDirectory(sessions, warehouses, account.string("role") !in setOf("viewer", "guest", "customer"))
    }

    suspend fun stocktakeProducts(work: Workspace): List<JSONObject> =
        legacyCollection(work.origin, work.user, work.store, "products")
            .filter { it.isLegacyActive() && it.string("type") != "service" }

    suspend fun loadProductInquiry(work: Workspace, id: String): ProductInquiry {
        val account = currentAccount(work.origin, work.user, work.store) ?: throw ApiFailure(403, "مجوز استعلام کالا وجود ندارد.")
        val inventoryRoles = setOf("manager", "warehouseman", "accountant")
        val canPrice = account.allowedPage("quick_price_inquiry", setOf("manager", "cashier", "accountant", "viewer")) ||
            account.allowedPage("products", setOf("manager", "accountant", "cashier", "warehouseman")) ||
            account.allowedPage("create_sale", setOf("manager", "cashier", "accountant"))
        require(canPrice) { "مجوز استعلام کالا در دسترس نیست." }
        val product = legacyCollection(work.origin, work.user, work.store, "products")
            .firstOrNull { it.string("id") == id && it.isLegacyActive() } ?: error("کالا یافت نشد.")
        val canStock = account.allowedPage("warehouses", inventoryRoles) ||
            account.allowedPage("inventory_report", inventoryRoles) || canPrice
        val warehouses = if (canStock) legacyCollection(work.origin, work.user, work.store, "warehouses")
            .filter { it.isLegacyActive() }.map { Choice(it.string("id"), it.string("name")) } else emptyList()
        val stocks = if (canStock) legacyCollection(work.origin, work.user, work.store, "warehouse_stocks")
            .filter { it.string("productId") == id } else emptyList()
        val history = if (account.allowedPage("kardex", inventoryRoles)) {
            val url = (work.origin + "/api/kardex").toHttpUrl().newBuilder().addPathSegment(id).build()
            val reply = api.authorized(work.origin, work.user, url.encodedPath, work.store)
            val data = reply.requireSuccess()
            require(reply.store == work.store && data.optBoolean("success"))
            data.getJSONArray("data").objects().filter { it.string("productId") == id }.reversed()
        } else null
        val canMove = account.allowedPage("create_warehouse_doc", setOf("manager", "warehouseman")) &&
            account.string("role") !in setOf("viewer", "guest", "customer") && product.string("type") != "service"
        val cost = account.optJSONObject("specialPermissions")
        val canPurchase = account.string("role") == "admin" ||
            (cost?.optBoolean("canViewCostAndProfit", account.string("role") in setOf("manager", "accountant"))
                ?: (account.string("role") in setOf("manager", "accountant")))
        val currency = work.currency.ifBlank {
            val reply = api.authorized(work.origin, work.user, "/api/data/company_profile", work.store)
            require(reply.store == work.store)
            reply.requireSuccess().string("currency")
        }
        return ProductInquiry(product, currency, warehouses, stocks, history, canMove,
            account.canViewStocktakes() && product.string("type") != "service", canPurchase)
    }

    suspend fun postWarehouseMovement(work: Workspace, doc: JSONObject) {
        val account = currentAccount(work.origin, work.user, work.store) ?: throw ApiFailure(403, "مجوز سند انبار وجود ندارد.")
        require(account.allowedPage("create_warehouse_doc", setOf("manager", "warehouseman")) &&
            account.string("role") !in setOf("viewer", "guest", "customer"))
        val id = doc.getString("id")
        val table = when (doc.string("type")) {
            "warehouse_receipt" -> "warehouse_receipts"
            "warehouse_remittance" -> "warehouse_remittances"
            else -> error("نوع سند انبار نامعتبر است.")
        }
        val result = api.authorized(work.origin, work.user, "/api/data/$table/append", work.store,
            method = "POST", data = doc.toString(), operation = id)
        val saved = result.requireSuccess().getJSONObject("data")
        require(result.store == work.store && result.ack == id && saved.string("id") == id)
        val url = (work.origin + "/api/warehouse-documents").toHttpUrl().newBuilder().addPathSegment(id).addPathSegment("approve").build()
        val approval = api.authorized(work.origin, work.user, url.encodedPath, work.store,
            method = "POST", data = obj("version" to saved.optInt("version", 1)).toString())
        val approved = approval.requireSuccess()
        require(approval.store == work.store && approved.string("id") == id && approved.string("status") == "approved")
    }

    suspend fun stocktakeBalances(work: Workspace, warehouse: String): Map<String, java.math.BigDecimal> {
        // Stock rows are keyed by both product and warehouse on the ERP.
        return legacyCollection(work.origin, work.user, work.store, "warehouse_stocks")
            .filter { it.string("warehouseId") == warehouse }
            .associate { row ->
                val physical = row.string("physicalStock").toBigDecimalOrNull()
                    ?: ((row.string("availableStock").toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO) +
                        (row.string("reservedStock").toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO))
                row.string("productId") to physical
            }
    }

    suspend fun writeStocktake(work: Workspace, session: JSONObject, apply: Boolean = false): JSONObject {
        val version = session.optInt("version", 1)
        val id = session.getString("id")
        val url = (work.origin + "/api/stocktakings").toHttpUrl().newBuilder().addPathSegment(id)
            .apply { if (apply) addPathSegment("apply") }.build()
        val payload = if (apply) obj("version" to version, "createAccountingDoc" to true)
            else JSONObject(session.toString()).put("version", version)
        val reply = api.authorized(work.origin, work.user, url.encodedPath, work.store,
            method = if (apply) "POST" else "PUT", data = payload.toString())
        val body = reply.requireSuccess()
        val saved = if (apply) body.getJSONObject("session") else body
        require(reply.store == work.store && saved.string("id") == id && saved.optInt("version") == version + 1 &&
            saved.optJSONArray("items") != null && if (apply) saved.string("status") == "applied"
            else saved.string("status") in setOf("in_progress", "pending")) { "نتیجهٔ ثبت انبارگردانی تأیید نشد." }
        return saved
    }

    suspend fun refreshSalePostingAccess(work: Workspace) {
        if (!work.permits("canCreateSaleInvoice")) return
        val allowed = isAdmin(work.origin, work.user, work.store)
        db.withTransaction {
            val current = dao.workspace(work.scope) ?: return@withTransaction
            val permissions = JSONObject(current.permissions)
            if (permissions.optBoolean("canPostSale") != allowed) {
                dao.workspace(current.copy(permissions = permissions.put("canPostSale", allowed).toString()))
            }
        }
    }

    suspend fun prepare(origin: String, user: String, store: String, name: String, progress: (String) -> Unit): Workspace {
        val scope = scopeKey(origin, user, store)
        val old = dao.workspace(scope)
        val status = api.authorized(origin, user, "/api/v1/mobile/status", store).requireSuccess()
        require(status.string("database") == "available") { "پایگاه داده در دسترس نیست." }
        val permissions = api.authorized(origin, user, "/api/v1/mobile/auth/my-permissions", store)
            .requireSuccess().getJSONObject("permissions")
        permissions.put("canPostSale", permissions.optBoolean("canCreateSaleInvoice") && isAdmin(origin, user, store))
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
        val separateProducts = !permissions.optBoolean("canCreateSaleInvoice") &&
            (permissions.optBoolean("canManageProducts") || permissions.optBoolean("canQuickPriceInquiry"))
        if (separateProducts) {
            rows += legacyProducts(origin, user, store, scope)
            if (bootstrap == null && !invoices && !people) {
                val reply = api.authorized(origin, user, "/api/data/company_profile", store)
                require(reply.store == store)
                val currency = reply.requireSuccess().string("currency")
                rows += Reference(scope, "profile", "profile", name, obj("currency" to currency).toString())
            }
        }
        val kinds = buildList {
            if (bootstrap == null && (invoices || people)) add("persons")
            if (invoices || people) add("profile")
            if (invoices && !separateProducts) add("products")
            if (invoices) add("warehouses")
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
                    if (pages == 1 && (response.code in listOf(404, 501) || response.success && response.isHtml)) {
                        if (permissions.optBoolean("canCreateSaleInvoice")) {
                            snapshot = LEGACY_SALE
                            permissions.put("canCreatePurchaseInvoice", false)
                            progress("در حال دریافت فهرست فروش از تراز")
                            supplementary += legacyProducts(origin, user, store, scope)
                            for (table in listOf("warehouses", "persons")) {
                                if (table == "persons" && bootstrap != null) continue
                                val records = try {
                                    legacyCollection(origin, user, store, table)
                                } catch (error: ApiFailure) {
                                    if (table != "persons" || error.code != 403) throw error
                                    notice = "فهرست کالا آماده است. برای انتخاب طرف‌حساب، دسترسی مشاهدهٔ اشخاص را در تراز بررسی کنید."
                                    emptyList()
                                }
                                supplementary += records.filter { it.isLegacyActive() }
                                    .map { row ->
                                        val label = row.string("name").ifBlank { row.string("companyName") }.ifBlank { row.getString("id") }
                                        Reference(scope, table, row.getString("id"), label,
                                            obj("code" to row.string("personCode")).toString())
                                    }
                            }
                            if (bootstrap == null) {
                                val profile = api.authorized(origin, user, "/api/data/company_profile", store)
                                require(profile.store == store) { "تنظیمات به کسب‌وکار فعال تعلق ندارد." }
                                val currency = profile.requireSuccess().getString("currency")
                                val years = legacyCollection(origin, user, store, "financial_years")
                                    .filter { it.string("status") == "open" && !it.optBoolean("isClosed") }
                                    .map { year -> obj("startDate" to year.getString("startDate").take(10),
                                        "endDate" to year.getString("endDate").take(10)) }
                                supplementary += Reference(scope, "profile", "profile", name,
                                    obj("currency" to currency, "financialYears" to JSONArray(years)).toString())
                            }
                            break@load
                        }
                        if (bootstrap != null && old?.snapshotVersion.isNullOrEmpty()) {
                            notice = "$OLD_MOBILE_NOTICE ثبت دریافت و پرداخت در دسترس است."
                            break@load
                        }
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
        if (invoices && notice.isNotEmpty() && snapshot != LEGACY_SALE) {
            permissions.put("canCreateSaleInvoice", false)
            permissions.put("canCreatePurchaseInvoice", false)
            permissions.put("canPostSale", false)
        }
        val workspace = Workspace(scope, origin, user, store, bootstrap?.string("storeName")?.ifBlank { name } ?: name,
            currency, permissions.toString(), bootstrap?.getJSONArray("financialYears")?.toString()
                ?: profile?.optJSONArray("financialYears")?.toString() ?: "[]",
            snapshot, System.currentTimeMillis(), referenceNotice = notice)
        db.withTransaction {
            val cached = dao.references(scope).first().filter { it.kind.startsWith("check_cache_") }
            dao.clearReferences(scope)
            dao.references(rows)
            dao.references(cached)
            dao.workspace(workspace.copy(lastSync = dao.workspace(scope)?.lastSync ?: 0))
            dao.review(scope, "PERMISSION").forEach { task ->
                val permission = if (task.path == POST_SALE) "canPostSale" else permission(task.kind, JSONObject(task.template).string("type"))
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
        supersedes: String? = null, postSale: Boolean = false): String {
        val scope = workspace.scope
        val operation = operationId()
        db.withTransaction {
            check(active.value == scope) { "کسب‌وکار فعال تغییر کرده است." }
            val current = requireNotNull(dao.workspace(scope))
            require(current.permits(permission(kind, data.string("type")))) { "مجوز فرم در دسترس نیست." }
            val old = dao.document(scope, id)
            require(old == null || JSONObject(old.form).string("serverStatus") != "final") { "فاکتور قطعی قابل ویرایش نیست." }
            val previous = dao.latest(scope, id)
            require(previous == null || kind == "invoice" && previous.state == "ACK") {
                "ارسال قبلی این سند باید تعیین تکلیف شود."
            }
            val dependency = data.string("personId").takeIf { it.startsWith("local:") }?.removePrefix("local:")
            if (dependency != null) require(dao.document(scope, dependency)?.kind == "person") { "شخص محلی یافت نشد." }
            if (postSale) require(kind == "invoice" && data.string("type") == "sale" && current.permits("canPostSale")) {
                "ثبت قطعی فقط برای مدیر مجاز است."
            }
            val legacySale = !postSale && kind == "invoice" && workspace.snapshotVersion == LEGACY_SALE
            if (legacySale) require(old?.remoteId == null && data.string("type") == "sale") {
                "این سرور از ویرایش پیش‌نویس ارسال‌شده پشتیبانی نمی‌کند."
            }
            val path = when (kind) {
                "person" -> "/api/persons/record"
                "receipt" -> "/api/receipts"
                else -> if (postSale) POST_SALE else if (legacySale) LEGACY_DRAFTS else if (old?.remoteId == null) DRAFTS else {
                    val idPath = (workspace.origin + DRAFTS).toHttpUrl().newBuilder().addPathSegment(old.remoteId).build().encodedPath
                    idPath
                }
            }
            val method = if (!postSale && kind == "invoice" && old?.remoteId != null) "PATCH" else "POST"
            if (method == "PATCH") data.put("version", requireNotNull(old?.version))
            if (kind != "person") data.put("operationId", operation)
            val payload = when {
                postSale -> finalSaleBody(data, operation, workspace, old)
                legacySale -> legacySaleDraft(data, operation, workspace, dao.references(scope).first().filter { it.kind == "products" })
                else -> data
            }
            val now = System.currentTimeMillis()
            if (supersedes != null) {
                val rejected = requireNotNull(dao.operation(scope, supersedes))
                require(kind == "receipt" && rejected.kind == kind && rejected.problem == "VALIDATION" && rejected.state == "REVIEW")
                dao.outbox(rejected.copy(state = "RESOLVED", reason = "رسید اصلاح‌شده در صف قرار گرفت"))
            }
            dao.document(Document(scope, id, kind, form.toString(), now, old?.remoteId, old?.number, old?.version))
            dao.outbox(Outbox(scope, operation, id, kind, payload.toString(), method, path, now,
                dependsOn = dependency, wire = if (dependency == null) payload.toString() else null, supersedes = supersedes))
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
            val wire = ready.wire ?: JSONObject(ready.template).apply {
                val person = requireNotNull(dao.document(scope, requireNotNull(ready.dependsOn))?.remoteId)
                if (ready.path == POST_SALE) getJSONObject("invoice").put("customerId", person)
                else {
                    put("personId", person)
                    if (ready.path == LEGACY_DRAFTS) put("customerId", person)
                }
            }.toString()
            ready.copy(wire = wire, state = "SENDING", attempts = ready.attempts + 1,
                lease = now + 90_000).also { dao.outbox(it) }
        } ?: return@withLock dao.nextSend(scope)?.let { (it - now).coerceAtLeast(1L) } ?: -1L

        val response = try {
            if (task.path == POST_SALE) {
                val admin = isAdmin(workspace.origin, workspace.user, workspace.store)
                val access = if (admin) api.authorized(workspace.origin, workspace.user,
                    "/api/v1/mobile/auth/my-permissions", workspace.store).requireSuccess().getJSONObject("permissions") else null
                if (access?.optBoolean("canCreateSaleInvoice") != true) {
                    review(task, "PERMISSION", "ثبت قطعی فقط برای مدیر دارای مجوز فروش مجاز است.")
                    return@withLock 0L
                }
            }
            api.authorized(workspace.origin, workspace.user, task.path, workspace.store, task.method, task.wire, task.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            temporary(task, "پاسخ دریافت نشد. همان درخواست دوباره فرستاده می‌شود.")
            return@withLock 0L
        } catch (e: ApiFailure) {
            if (task.path == POST_SALE && e.code in listOf(401, 403)) {
                review(task, if (e.code == 401) "AUTH" else "PERMISSION", e.message ?: "هویت مدیر تأیید نشد.")
            } else temporary(task, e.message ?: "سرویس تمدید نشست پاسخ نداد.")
            return@withLock 0L
        } catch (_: IllegalArgumentException) {
            review(task, "UNKNOWN", "هویت حساب ثبت‌کننده تأیید نشد.")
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
            response.code == 404 && task.kind == "invoice" -> review(task, "BACKEND", "مسیر ثبت فاکتور در سرور در دسترس نیست.")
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
        val posted = task.path == POST_SALE
        val data = if (task.kind == "person" || posted) response.json else response.json.optJSONObject("data") ?: JSONObject()
        val id = data.string("id")
        val number = data.string(when (task.kind) {
            "person" -> "personCode"
            "receipt" -> "receiptNumber"
            else -> "invoiceNumber"
        })
        val version = data.optInt("version", if (task.path == LEGACY_DRAFTS) 1 else -1)
        if (response.code !in listOf(200, 201) || response.ack != task.id || id.isBlank() || number.isBlank() ||
            task.kind == "invoice" && (data.string("status") != (if (posted) "final" else "draft") || version < 1) ||
            posted && (response.store != workspace.store || data.string("postingId") != task.id || data.optBoolean("isDraft", true))
        ) {
            review(task, "UNKNOWN", "پاسخ، نتیجهٔ ثبت را تأیید نکرد. همین عملیات را دوباره بررسی کنید.")
            return
        }
        if (posted && !syncPostedSaleStock(workspace, task)) return
        db.withTransaction {
            val document = requireNotNull(dao.document(task.scope, task.localId))
            val form = if (posted) JSONObject(document.form).put("serverStatus", "final").toString() else document.form
            dao.document(document.copy(remoteId = id, number = number, version = version.takeIf { it > 0 }, form = form))
            dao.outbox(task.copy(state = "ACK", lease = 0, reason = "", problem = "",
                detail = data.toString()))
            dao.synced(workspace.scope, System.currentTimeMillis())
        }
    }

    private suspend fun syncPostedSaleStock(workspace: Workspace, task: Outbox): Boolean {
        val note = "فروش در سرور قطعی شد؛ به‌روزرسانی موجودی هنوز تأیید نشده است."
        val response = try {
            api.authorized(workspace.origin, workspace.user, "/api/db/recalculate-stocks", workspace.store, method = "POST")
        } catch (_: IOException) {
            temporary(task, note)
            return false
        } catch (_: ApiFailure) {
            temporary(task, note)
            return false
        }
        if (response.success && response.store == workspace.store && response.json.optBoolean("success") &&
            response.json.optJSONArray("data") != null) return true
        when (response.code) {
            401 -> review(task, "AUTH", note)
            403 -> review(task, "PERMISSION", note)
            404 -> review(task, "BACKEND", note)
            else -> temporary(task, note)
        }
        return false
    }

    suspend fun retry(scope: String, id: String) = db.withTransaction {
        val task = requireNotNull(dao.operation(scope, id))
        val retryable = task.problem in listOf("UNKNOWN", "BACKEND") ||
            task.path == POST_SALE && task.problem == "VALIDATION"
        if (task.state == "QUEUED" || task.state == "REVIEW" && retryable) {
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

