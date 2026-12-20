package ir.taraz.hamrah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class WorkflowTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test-" + operationId()

    @Test
    fun barcodeDecoderRecognizesProductCode() {
        val code = "5901234123457"
        val matrix = com.google.zxing.MultiFormatWriter().encode(code, com.google.zxing.BarcodeFormat.EAN_13, 420, 160)
        val pixels = ByteArray(matrix.width * matrix.height) { index ->
            if (matrix.get(index % matrix.width, index / matrix.width)) 0 else 255.toByte()
        }
        assertEquals(code, decodeBarcodeFrame(pixels, matrix.width, matrix.height))
    }

    @Test
    fun debtReminderSchedulesTodayOrTomorrow() {
        val now = java.time.ZonedDateTime.parse("2026-12-20T10:00:00+03:30[Asia/Tehran]")
        assertEquals(now.plusHours(6), nextDebtReminder(now, java.time.LocalTime.of(16, 0)))
        assertEquals(now.plusDays(1), nextDebtReminder(now, java.time.LocalTime.of(10, 0)))
    }

    @Test
    fun updateDownloadsInternallyAndRejectsInvalidApk() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("not an APK"))
            server.start()
            val directory = java.io.File(context.cacheDir, "updates")
            val before = directory.list().orEmpty().toSet()
            val result = runCatching { downloadUpdate(context, GitHubUpdate("99.0.0", server.url("/file").toString())) }
            assertTrue(result.isFailure)
            assertEquals("/file", server.takeRequest().path)
            assertEquals(before, directory.list().orEmpty().toSet())
            val testFile = java.io.File.createTempFile("provider-test-", ".apk", directory)
            try {
                testFile.writeText("test")
                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.updates", testFile)
                assertEquals("content", uri.scheme)
                assertEquals("test", context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
            } finally { testFile.delete() }
        }
        Unit
    }

    @Test
    fun captchaPayloadAndSeparateServerQueues() = runBlocking {
        Fixture().use { first ->
            Fixture().use { second ->
                val repo = Repository(context, name, autoSchedule = false)
                val a = first.prepare(repo, "shop")
                val form = receipt("p1")
                val id = operationId()
                repo.enqueue(a, id, "receipt", form, validateAndSerialize(a, id, "receipt", form, repo.dao.references(a.scope).first()))
                first.online = false
                val b = second.prepare(repo, "shop")
                assertNotEquals(a.scope, b.scope)
                assertEquals(2, repo.dao.workspaces().first().size)
                assertEquals(-1L, repo.sendNext(a.scope))
                assertTrue(repo.dao.outbox(b.scope).first().isEmpty())
                val secondForm = receipt("p1")
                val secondId = operationId()
                repo.enqueue(b, secondId, "receipt", secondForm,
                    validateAndSerialize(b, secondId, "receipt", secondForm, repo.dao.references(b.scope).first()))
                assertEquals(1, repo.dao.outbox(b.scope).first().size)
                repo.activate(a.scope)
                assertNotNull(repo.dao.document(a.scope, id))
                assertEquals(1, repo.dao.outbox(a.scope).first().size)
                assertNull(repo.dao.document(a.scope, secondId))
                repo.db.close()
            }
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("{}"))
            server.start()
            val repo = Repository(context, name + "-captcha", autoSchedule = false)
            repo.api.login(server.url("/").toString().trimEnd('/'), "user", "secret", "",
                obj("id" to "test-challenge", "answer" to "12345"))
            val payload = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("test-challenge", payload.getJSONObject("captcha").string("id"))
            assertEquals("12345", payload.getJSONObject("captcha").string("answer"))
            repo.db.close()
        }
        Unit
    }

    @Test
    fun offlineDependencyReopenAndLostReceiptReply() = runBlocking {
        Fixture().use { f ->
            var repo = Repository(context, name, autoSchedule = false)
            assertNull(repo.active.value)
            val work = f.prepare(repo, "shop")
            assertEquals("shop", work.store)
            assertEquals(LocalDate.of(2026, 12, 6), "۱۴۰۵/۰۹/۱۵".gregorian())
            assertEquals("۱۴۰۵/۰۹/۱۵", jalali(LocalDate.of(2026, 12, 6)))
            val refs = repo.dao.references(work.scope).first()
            val personId = operationId()
            val receiptId = operationId()
            val draftId = operationId()
            f.online = false
            val form = obj("type" to "real", "firstName" to "مینا", "lastName" to "آزمایشی", "role" to "customer",
                "mobile" to "۰۹۱۲۱۲۳۴۵۶۷")
            val person = validateAndSerialize(work, personId, "person", form, refs)
            repo.enqueue(work, personId, "person", form.put("name", person.string("name")), person)
            val local = "local:$personId"
            val moreRefs = refs + Reference(work.scope, "persons", local, "مینا آزمایشی", "{}")
            val receiptForm = receipt(local)
            val receiptOp = repo.enqueue(work, receiptId, "receipt", receiptForm,
                validateAndSerialize(work, receiptId, "receipt", receiptForm, moreRefs))
            val invoiceForm = invoice(local)
            repo.enqueue(work, draftId, "invoice", invoiceForm,
                validateAndSerialize(work, draftId, "invoice", invoiceForm, moreRefs))
            assertEquals(3, repo.dao.outbox(work.scope).first().size)
            repo.db.close()

            repo = Repository(context, name, autoSchedule = false)
            assertEquals(work.scope, repo.active.value)
            assertEquals(3, repo.dao.documents(work.scope).first().size)
            assertEquals(3, repo.dao.outbox(work.scope).first().size)
            assertEquals(0, f.saved.size)
            assertEquals(0, f.mutationRequests)
            f.online = true
            f.dropReceiptReply = true
            repo.sendNext(work.scope)
            assertTrue(repo.dao.document(work.scope, personId)?.remoteId?.isNotEmpty() == true)
            repo.sendNext(work.scope)
            val lost = requireNotNull(repo.dao.operation(work.scope, receiptOp))
            assertEquals("QUEUED", lost.state)
            assertTrue(lost.id.matches(Regex("[0-9a-f]{32}")))
            assertEquals(person.string("id"), JSONObject(lost.wire!!).string("personId"))
            repo.sendNext(work.scope)
            assertNotNull(repo.dao.document(work.scope, draftId)?.version)

            val other = f.prepare(repo, "other")
            assertEquals(-1L, repo.sendNext(work.scope))
            assertTrue(repo.dao.outbox(other.scope).first().isEmpty())
            assertEquals(3, repo.dao.outbox(work.scope).first().size)
            repo.activate(work.scope)
            repo.retry(work.scope, receiptOp)
            repo.sendNext(work.scope)
            assertEquals(3, f.saved.size)
            assertEquals(f.receiptWires.first(), f.receiptWires.last())
            assertTrue(repo.dao.outbox(work.scope).first().all { it.state == "ACK" })
            assertEquals("R-1", repo.dao.document(work.scope, receiptId)?.number)
            assertEquals("draft", f.saved.values.first { it.has("invoiceNumber") }.string("status"))
            assertEquals(1, f.financialWrites)

            val bankId = operationId()
            val bank = receipt("p1").put("type", "pay").put("paymentChannel", "transfer")
                .put("resourceId", "bank").put("trackingNumber", "۰۰۸۷")
            val bankOp = repo.enqueue(work, bankId, "receipt", bank, validateAndSerialize(work, bankId, "receipt", bank, refs))
            repo.sendNext(work.scope)
            assertEquals("ACK", repo.dao.operation(work.scope, bankOp)?.state)
            assertEquals("0087", JSONObject(f.receiptWires.last()).string("trackingNumber"))

            val changed = invoice(local)
            val editOp = repo.enqueue(work, draftId, "invoice", changed,
                validateAndSerialize(work, draftId, "invoice", changed, moreRefs))
            f.conflictDraft = true
            repo.sendNext(work.scope)
            assertEquals("CONFLICT", repo.dao.operation(work.scope, editOp)?.problem)
            assertEquals(1, repo.dao.document(work.scope, draftId)?.version)
            assertEquals(2, f.financialWrites)
            repo.db.close()
        }
        context.deleteDatabase(name)
        Unit
    }

    @Test
    fun duplicateScopedReviewAndPartialDownload() = runBlocking {
        Fixture().use { f ->
            val repo = Repository(context, name, autoSchedule = false)
            val work = f.prepare(repo, "shop")
            val refs = repo.dao.references(work.scope).first()
            f.failReference = "warehouses"
            val failed = runCatching { repo.prepare(f.origin, "u1", "shop", "آزمایشی") {} }
            assertTrue(failed.isFailure)
            assertEquals(work.downloaded, repo.dao.workspace(work.scope)?.downloaded)
            assertEquals(refs, repo.dao.references(work.scope).first())
            f.failReference = ""
            f.dbDown = true
            val broken = repo.api.authorized(f.origin, "u1", "/api/v1/mobile/status", "shop")
            assertEquals("available", repo.api.raw(f.origin, "/api/health").json.string("status").replace("ok", "available"))
            assertEquals(503, broken.code)
            assertEquals("unavailable", broken.json.string("database"))
            f.dbDown = false

            f.duplicates = true
            val personId = operationId()
            val base = obj("type" to "legal", "companyName" to "شرکت آزمایشی", "role" to "customer")
            val person = validateAndSerialize(work, personId, "person", base, refs)
            val personOp = repo.enqueue(work, personId, "person", base.put("name", person.string("name")), person)
            repo.sendNext(work.scope)
            assertEquals(DUPLICATE, repo.dao.operation(work.scope, personOp)?.problem)
            val dependent = receipt("local:$personId")
            val depOp = repo.enqueue(work, operationId(), "receipt", dependent, obj("type" to "receive",
                "personId" to "local:$personId", "amount" to 25000))
            val independent = receipt("p1")
            val freeId = operationId()
            repo.enqueue(work, freeId, "receipt", independent, validateAndSerialize(work, freeId, "receipt", independent, refs))
            repo.sendNext(work.scope)
            assertEquals("QUEUED", repo.dao.operation(work.scope, depOp)?.state)
            assertNull(repo.dao.operation(work.scope, depOp)?.wire)
            assertNotNull(repo.dao.document(work.scope, freeId)?.remoteId)
            repo.resolveDuplicate(work, personOp, "p1")
            repo.sendNext(work.scope)
            assertEquals("p1", JSONObject(repo.dao.operation(work.scope, depOp)?.wire!!).string("personId"))

            val second = operationId()
            val newPerson = validateAndSerialize(work, second, "person", base, refs)
            val duplicateOp = repo.enqueue(work, second, "person", base, newPerson)
            repo.sendNext(work.scope)
            repo.resolveDuplicate(work, duplicateOp, null)
            repo.sendNext(work.scope)
            assertNotNull(repo.dao.document(work.scope, second)?.remoteId)
            assertEquals("RESOLVED", repo.dao.operation(work.scope, duplicateOp)?.state)

            f.noReceipts = true
            val onlyOthers = f.prepare(repo, "other")
            assertFalse(onlyOthers.permits("canCreateReceiveReceipt"))
            assertTrue(onlyOthers.permits("canManagePersons"))
            assertTrue(runCatching { repo.enqueue(onlyOthers, operationId(), "receipt", independent,
                obj("type" to "receive", "personId" to "p1")) }.isFailure)
            repo.db.close()
        }
        context.deleteDatabase(name)
        Unit
    }

    private fun receipt(person: String) = obj("type" to "receive", "personId" to person, "date" to "۱۴۰۵/۰۹/۱۵",
        "paymentChannel" to "cashbox", "resourceId" to "cash", "amount" to "۲۵٬۰۰۰")

    private fun invoice(person: String) = obj("type" to "sale", "personId" to person, "date" to "۱۴۰۵/۰۹/۱۵",
        "warehouseId" to "w1", "items" to JSONArray(listOf(obj("productId" to "k1", "selectedUnit" to "عدد",
            "quantity" to "۲", "unitPrice" to "۱۰۰۰۰", "discountPercent" to "۱۰", "taxPercent" to "۰"))))

    private class Fixture : AutoCloseable {
        private val server = MockWebServer()
        val origin get() = server.url("/").toString().removeSuffix("/")
        val saved = linkedMapOf<String, JSONObject>()
        val receiptWires = mutableListOf<String>()
        @Volatile var online = true
        @Volatile var dropReceiptReply = false
        @Volatile var conflictDraft = false
        @Volatile var duplicates = false
        @Volatile var dbDown = false
        @Volatile var noReceipts = false
        @Volatile var failReference = ""
        @Volatile var financialWrites = 0
        @Volatile var mutationRequests = 0

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = respond(request)
            }
            server.start()
        }

        suspend fun prepare(repo: Repository, store: String): Workspace {
            val reply = repo.api.login(origin, "fixture", "fixture", "")
            val session = repo.api.acceptSession(origin, reply)
            val workspace = repo.prepare(origin, session.user, store, "کسب‌وکار آزمایشی") {}
            repo.activate(workspace.scope)
            return workspace
        }

        @Synchronized private fun respond(request: RecordedRequest): MockResponse {
            if (!online) return json(503)
            val path = request.requestUrl!!.encodedPath
            val store = request.getHeader("x-store-id")
            val body = request.body.readUtf8()
            val operation = request.getHeader("x-offline-operation").orEmpty()
            fun option(id: String, name: String) = obj("id" to id, "name" to name)
            val years = JSONArray(listOf(obj("startDate" to "2026-01-01", "endDate" to "2026-12-31")))
            val people = JSONArray(listOf(option("p1", "شخص موجود")))
            return when (path) {
                "/api/health" -> json(200, obj("status" to "ok"))
                "/api/auth/login" -> json(200, obj("accessToken" to "fixture", "user" to obj("id" to "u1")))
                    .addHeader("Set-Cookie", "refreshToken=fixture; Path=/; HttpOnly")
                "/api/v1/mobile/status" -> json(if (dbDown) 503 else 200,
                    obj("database" to if (dbDown) "unavailable" else "available"))
                "/api/v1/mobile/auth/my-permissions" -> json(200, obj("permissions" to obj(
                    "canCreateReceiveReceipt" to !noReceipts, "canCreatePayReceipt" to !noReceipts,
                    "canCreateSaleInvoice" to true, "canManagePersons" to true)))
                "/api/v1/mobile/receipts/bootstrap" -> json(200, obj("userId" to "u1", "storeId" to store,
                    "currency" to "تومان", "permissions" to obj("receive" to true, "pay" to true),
                    "persons" to people, "cashboxes" to JSONArray(listOf(option("cash", "صندوق"))),
                    "accounts" to JSONArray(listOf(option("bank", "بانک"))), "financialYears" to years))
                "/api/v2/mobile/reference-data" -> {
                    val kind = request.requestUrl!!.queryParameter("kind")
                    val rows = when (kind) {
                        "persons" -> people
                        "profile" -> JSONArray(listOf(option("profile", "مشخصات").put("currency", "تومان").put("financialYears", years)))
                        "products" -> JSONArray(listOf(option("k1", "کالا").put("unit", "عدد").put("salePrice", 10000)))
                        "warehouses" -> JSONArray(listOf(option("w1", "انبار")))
                        "person_roles" -> JSONArray(listOf(option("customer", "مشتری")))
                        else -> JSONArray()
                    }
                    if (kind == failReference) json(503) else json(200, obj("userId" to "u1", "storeId" to store,
                        "snapshotVersion" to "same", "items" to rows))
                }
                "/api/persons/record" -> {
                    mutationRequests++
                    val input = JSONObject(body)
                    if (duplicates && input.string("duplicateConfirmation") != "review-token") {
                        json(409, obj("code" to DUPLICATE, "review" to obj("token" to "review-token",
                            "matches" to JSONArray(listOf(obj("person" to option("p1", "شخص موجود"),
                                "reasons" to JSONArray(listOf(obj("title" to "نام یکسان")))))))))
                    } else {
                        val row = saved.getOrPut(operation) { obj("id" to input.string("id"), "personCode" to "P-1") }
                        json(200, row, operation)
                    }
                }
                "/api/receipts" -> {
                    mutationRequests++
                    receiptWires.add(body)
                    val previous = saved[operation]
                    val row = saved.getOrPut(operation) {
                        financialWrites++
                        obj("id" to "r-$financialWrites", "receiptNumber" to "R-$financialWrites")
                    }
                    if (dropReceiptReply) {
                        dropReceiptReply = false
                        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    } else json(if (previous == null) 201 else 200, obj("data" to row), operation)
                }
                DRAFTS -> {
                    mutationRequests++
                    val row = saved.getOrPut(operation) {
                        obj("id" to "i1", "invoiceNumber" to "D-1", "version" to 1, "status" to "draft")
                    }
                    json(201, obj("data" to row), operation)
                }
                "$DRAFTS/i1" -> if (conflictDraft) json(409, obj("code" to "DRAFT_CONFLICT",
                    "current" to obj("version" to 2, "status" to "final"))) else json(503)
                else -> json(404)
            }
        }

        private fun json(code: Int, data: JSONObject = JSONObject(), ack: String = "") = MockResponse()
            .setResponseCode(code).setHeader("Content-Type", "application/json").setBody(data.toString())
            .apply { if (ack.isNotBlank()) addHeader("X-Offline-Ack", ack) }

        override fun close() { server.close() }
    }
}

