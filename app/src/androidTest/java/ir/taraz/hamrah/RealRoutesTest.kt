package ir.taraz.hamrah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RealRoutesTest {
    @Test
    fun stocktakeKeepsLegacyCountsAndHonorsApprovedRound() {
        val old = obj("countedStock" to 12, "countedUnits" to 12)
        assertEquals("12", old.stocktakeCount(1))
        val recounted = old.withStocktakeCount(2, 13.toBigDecimal(), approve = false)
        assertEquals("12", recounted.stocktakeCount(1))
        assertEquals("13", recounted.string("countedStock"))
        val approved = recounted.withStocktakeCount(1, 0.toBigDecimal(), approve = true)
        assertEquals("0", approved.string("countedStock"))
        assertEquals("1", approved.string("finalApprovedRound"))
        val cleared = approved.withStocktakeCount(1, null, approve = false)
        assertEquals("13", cleared.string("countedStock"))
        assertTrue(cleared.isNull("finalApprovedRound"))
    }

    @Test
    fun saleKeepsQuantitiesSeparateAndPricesEachUnit() {
        val product = obj("salePrice" to 2500, "units" to JSONArray(listOf(
            obj("name" to "عدد", "factor" to 1), obj("name" to "کارتن", "factor" to 24)
        )))
        val ref = Reference("work", "products", "k1", "کالای آزمایشی", product.toString())
        val main = addQuickSaleItem(obj(), ref)
        val mixed = addQuickSaleItem(addQuickSaleItem(main, ref, "کارتن"), ref, "کارتن")
        val lines = mixed.optJSONArray("items").objects()
        assertEquals(listOf("عدد", "کارتن"), lines.map { it.string("selectedUnit") })
        assertEquals(listOf("1", "2"), lines.map { it.string("quantity") })
        assertEquals(listOf("2500", "60000"), lines.map { it.string("unitPrice") })
        assertEquals("122500", quickSaleTotal(lines)?.toPlainString())
        assertEquals("2500", lines[1].changeSaleUnit(product, "عدد").string("unitPrice"))
        val custom = JSONObject(lines[1].toString()).put("unitPrice", "48000")
        assertEquals("2000", custom.changeSaleUnit(product, "عدد").string("unitPrice"))
        val fractional = obj("salePrice" to 2500, "units" to JSONArray(listOf(
            obj("name" to "شاخه", "factor" to 1), obj("name" to "متر", "factor" to "0.16666666666666667")
        )))
        val meters = addQuickSaleItem(obj(), ref.copy(json = fractional.toString()), "متر")
        assertEquals("416.67", meters.optJSONArray("items").objects().single().string("unitPrice"))
    }

    @Test
    fun sortPeopleByNumericCodesAndBalanceDirection() {
        fun person(id: String, code: String) = Reference("work", "persons", id, id,
            obj("code" to code).toString())
        val people = listOf(person("A", "۱۰"), person("B", "۲"), person("C", "۵"), person("D", ""))
        val amounts = mapOf("A" to "-30000", "B" to "2000", "C" to "15000")
        assertEquals(listOf("B", "C", "A", "D"), orderPeople(people, PersonOrder.CODE, amounts).map { it.id })
        assertEquals(listOf("C", "B", "A", "D"), orderPeople(people, PersonOrder.DEBT, amounts).map { it.id })
        assertEquals("A", orderPeople(people, PersonOrder.CREDIT, amounts).first().id)
        val message = requireNotNull(balanceSmsText("مینا", "تراز", "-30000", "تومان", 1))
        assertTrue(message.contains("۳۰٬۰۰۰ تومان بستانکار"))
        assertNull(balanceSmsText("مینا", "تراز", "0", "تومان", 0))
    }

    @Test
    fun checkOrderingKeepsMissingDueDatesLastInBothDirections() {
        fun check(id: String, date: String) = CheckRow(id, id, "", "1000", "تومان", date, "received", "", "")
        val rows = listOf(check("late", "2026-12-20"), check("unknown", ""), check("early", "2026-12-10"))
        assertEquals(listOf("early", "late", "unknown"), sortChecksByDueDate(rows, true).map { it.id })
        assertEquals(listOf("late", "early", "unknown"), sortChecksByDueDate(rows, false).map { it.id })
        assertTrue("accepted" in legacyCheckTransitions(CheckDirection.ISSUED, "issued", true, ""))
        assertFalse("accepted" in legacyCheckTransitions(CheckDirection.ISSUED, "issued", false, ""))
        assertEquals(CheckStatusTab.ACTIVE, CheckStatusTab.forStatus("deposited"))
        listOf("cashed", "cleared").forEach { assertEquals(CheckStatusTab.PASSED, CheckStatusTab.forStatus(it)) }
        listOf("cancelled", "canceled", "voided").forEach { assertEquals(CheckStatusTab.CANCELLED, CheckStatusTab.forStatus(it)) }
        assertEquals(CheckStatusTab.RETURNED, CheckStatusTab.forStatus("bounced"))
        assertEquals(CheckStatusTab.OTHER, CheckStatusTab.forStatus("settled_other_way"))
    }

    @Test
    fun githubUpdateChoosesTheNewestStableApkInTheReleaseDirectory() {
        fun file(name: String, path: String = "release/$name", type: String = "file") =
            obj("name" to name, "path" to path, "type" to type, "size" to 7000000,
                "download_url" to "https://example.test/untrusted.apk")
        val directory = JSONArray(listOf(
            file("TarazHamrah-1.9.0.apk"), file("TarazHamrah-1.10.0.apk"),
            file("TarazHamrah-2.0.0-beta.apk"), file("TarazHamrah-3.0.0.apk", "other/TarazHamrah-3.0.0.apk"),
            file("TarazHamrah-4.0.0.apk", type = "dir"), file("TarazHamrah-source.zip")
        ))
        val url = "https://github.com/atryada/ApplicationTaraz/raw/refs/heads/main/release/TarazHamrah-1.10.0.apk"
        assertEquals(GitHubUpdate("1.10.0", url), readGitHubUpdate(directory, "1.6.0"))
        assertNull(readGitHubUpdate(directory, "1.10.0"))
        assertTrue(runCatching { readGitHubUpdate(JSONArray(), "1.6.0") }.isFailure)
    }

    @Test
    fun ledgerGroupsCurrenciesAndDoesNotCountLinkedInvoiceTwice() {
        fun line(debit: Int, credit: Int, currency: String) =
            obj("detailedAccountId" to "party", "debit" to debit, "credit" to credit, "currency" to currency)
        fun document(id: String, day: Int, source: String, items: List<org.json.JSONObject>,
            status: String = "posted", sourceId: String = "", reversedDocId: String = "") =
            obj("key" to "entry/$id", "kind" to "entry", "date" to "2026-01-0$day", "number" to id,
                "raw" to obj("id" to id, "sourceType" to source, "sourceId" to sourceId,
                    "reversedDocId" to reversedDocId, "status" to status, "items" to JSONArray(items)))
        val report = parsePersonLedger(obj("summary" to obj("debit" to 100, "credit" to 0, "balance" to 100),
            "history" to JSONArray(listOf(
                document("s", 1, "invoice_sale", listOf(line(100, 0, "تومان")), sourceId = "inv"),
                obj("key" to "sale/inv", "kind" to "sale", "id" to "inv", "number" to "123",
                    "raw" to obj("totalAmount" to 100)),
                document("r", 2, "receipt", listOf(line(0, 20, "USD")), status = "voided"),
                document("x", 3, "reversal", listOf(line(20, 0, "USD")), reversedDocId = "r")
            ))), "party", "تومان")
        assertEquals(listOf(LedgerEvent.REVERSAL, LedgerEvent.RECEIVE, LedgerEvent.SALE), report.entries.map { it.event })
        assertEquals(listOf("0", "-20", "100"), report.entries.map { it.running.toPlainString() })
        assertEquals(listOf("دلار", "دلار", "تومان"), report.entries.map { it.currency })
    }

    @Test
    fun isolatedErpSourceWithLostResponse() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val origin = InstrumentationRegistry.getArguments().getString("tarazFixtureOrigin").orEmpty()
        assumeTrue(origin.isNotBlank())
        val context = instrumentation.targetContext
        val name = "erp-" + operationId()
        var repo = Repository(context, name, autoSchedule = false)
        val session = repo.api.acceptSession(origin, repo.api.login(origin, "fixture", "fixture", ""))
        val stores = repo.api.authorized(origin, session.user, "/api/databases").requireSuccess()
        assertTrue(stores.getJSONArray("databases").objects().any { it.string("id") == "default" })
        val work = repo.prepare(origin, session.user, "default", "کسب‌وکار آزمایشی") {}
        repo.activate(work.scope)
        assertTrue(work.permits("canPostSale"))
        if (work.snapshotVersion == LEGACY_SALE) {
            val seller = repo.api.acceptSession(origin, repo.api.login(origin, "fixture-seller", "fixture", ""))
            val saleOnly = repo.prepare(origin, seller.user, work.store, work.name) {}
            assertTrue(saleOnly.permits("canCreateSaleInvoice"))
            assertFalse(saleOnly.permits("canCreateReceiveReceipt"))
            assertEquals("تومان", saleOnly.currency)
            assertTrue(repo.dao.references(saleOnly.scope).first().any { it.kind == "products" && it.id == "k1" })
        }
        val receivedRows = repo.loadChecks(work, CheckDirection.RECEIVED)
        val received = receivedRows.single { CheckStatusTab.forStatus(it.status) == CheckStatusTab.ACTIVE }
        assertEquals("received-passed", receivedRows.single { CheckStatusTab.forStatus(it.status) == CheckStatusTab.PASSED }.id)
        assertEquals("received-cancelled", receivedRows.single { CheckStatusTab.forStatus(it.status) == CheckStatusTab.CANCELLED }.id)
        val issued = repo.loadChecks(work, CheckDirection.ISSUED).single()
        val cached = requireNotNull(repo.cachedChecks(work, CheckDirection.ISSUED))
        assertEquals(issued.id, cached.second.single().id)
        assertEquals(issued.dueDate, cached.second.single().dueDate)
        assertNull(cached.second.single().version)
        val anotherOrigin = work.copy(origin = origin + "/other", scope = scopeKey(origin + "/other", work.user, work.store))
        assertNull(repo.cachedChecks(anotherOrigin, CheckDirection.ISSUED))
        assertEquals("0123456789012345", received.sayadId)
        assertEquals("125000", received.amount)
        assertEquals("تومان", received.currency)
        assertEquals("بانک آزمایشی", issued.bank)
        assertEquals("bounced", issued.status)
        val viewer = repo.api.acceptSession(origin, repo.api.login(origin, "fixture-viewer", "fixture", ""))
        val viewerWork = work.copy(user = viewer.user, scope = scopeKey(origin, viewer.user, work.store))
        assertEquals("received-1", repo.loadChecks(viewerWork, CheckDirection.RECEIVED)
            .single { CheckStatusTab.forStatus(it.status) == CheckStatusTab.ACTIVE }.id)
        val denied = runCatching { repo.loadChecks(viewerWork, CheckDirection.ISSUED) }.exceptionOrNull()
        assertEquals(403, (denied as? ApiFailure)?.code)
        val personId = operationId()
        val person = obj("type" to "real", "firstName" to "مینا", "lastName" to "آزمایشی", "role" to "customer",
            "mobile" to "09121234567", "phone" to "02144556677", "email" to "mina@example.test")
        repo.refreshSaleCatalog(work)
        assertTrue(repo.dao.references(work.scope).first().any { it.kind == "products" && it.id == "k1" })
        val productInput = obj("id" to ("p-mobile-" + operationId()), "name" to "کالای فروش سریع",
            "code" to "FAST-001", "unit" to "عدد", "salePrice" to 2500)
        val product = repo.createSaleProduct(work, productInput)
        assertEquals(product, repo.createSaleProduct(work, productInput))
        assertTrue(repo.productCategories(work).any { it.id == "cat1" })
        val detailedInput = obj("id" to ("p-mobile-" + operationId()), "name" to "خدمت آزمایشی",
            "code" to "DETAIL-01", "salePrice" to 6000, "type" to "service", "categoryId" to "cat1",
            "unit" to "ساعت", "secondaryUnit" to "دقیقه", "unitRatio" to 60, "unitRatioDirection" to "main_to_secondary")
        val detailed = repo.createSaleProduct(work, detailedInput)
        assertEquals(detailed, repo.createSaleProduct(work, detailedInput))
        assertEquals("service", detailed.data().string("type"))
        assertEquals("cat1", detailed.data().string("categoryId"))
        assertEquals("دقیقه", detailed.data().units()[1].string("name"))
        assertEquals("100", addQuickSaleItem(obj(), detailed, "دقیقه").optJSONArray("items").objects().single().string("unitPrice"))
        val quick = addQuickSaleItem(addQuickSaleItem(obj(), product), product)
        val line = quick.getJSONArray("items").getJSONObject(0)
        assertEquals(product.id, line.string("productId"))
        assertEquals("2", line.string("quantity"))
        assertEquals("5000", quickSaleTotal(quick.getJSONArray("items").objects())?.toPlainString())
        val refs = repo.dao.references(work.scope).first()
        val personWire = validateAndSerialize(work, personId, "person", person, refs)
        val personRef = "local:$personId"
        val localRefs = refs + Reference(work.scope, "persons", personRef, personWire.string("name"), "{}")
        val receipt = obj("type" to "receive", "personId" to personRef, "paymentChannel" to "cashbox",
            "resourceId" to "cash", "amount" to "۲۵٬۰۰۰", "date" to "۱۴۰۵/۰۹/۱۵")
        val draft = obj("type" to "sale", "personId" to personRef, "warehouseId" to "w1", "date" to "۱۴۰۵/۰۹/۱۵",
            "items" to quick.getJSONArray("items"))
        val receiptLocal = operationId()
        val draftLocal = operationId()
        repo.enqueue(work, personId, "person", person.put("name", personWire.string("name")), personWire)
        val receiptOperation = repo.enqueue(work, receiptLocal, "receipt", receipt,
            validateAndSerialize(work, receiptLocal, "receipt", receipt, localRefs))
        repo.enqueue(work, draftLocal, "invoice", draft, validateAndSerialize(work, draftLocal, "invoice", draft, localRefs))
        assertEquals(0, repo.api.raw(origin, "/fixture-state").requireSuccess().getInt("persons"))
        repo.db.close()

        repo = Repository(context, name, autoSchedule = false)
        assertEquals(work.scope, repo.active.value)
        assertEquals(3, repo.dao.documents(work.scope).first().size)
        repo.sendNext(work.scope)
        val remotePerson = requireNotNull(repo.dao.document(work.scope, personId)?.remoteId)
        val contact = repo.dao.references(work.scope).first().firstOrNull { it.id == remotePerson }
            ?: Reference(work.scope, "persons", remotePerson, "مینا آزمایشی", "{}")
        assertEquals(listOf("09121234567"), repo.loadPersonMobileNumbers(work, contact))
        assertEquals(setOf(remotePerson), repo.searchPersonIds(work, "+989121234567", "mobile"))
        assertEquals(setOf(remotePerson), repo.searchPersonIds(work, "۰۲۱۴۴۵۵۶۶۷۷", "phone"))
        assertEquals(setOf(remotePerson), repo.searchPersonIds(work, "mina@example.test", "all"))
        assertTrue(repo.searchPersonIds(work, "09121234567", "phone").isEmpty())
        assertTrue(repo.refreshPersonBalances(work))
        assertEquals("0", repo.dao.personBalances(work.scope).first().single { it.id == remotePerson }.data().string("amount"))
        repo.sendNext(work.scope)
        val waiting = requireNotNull(repo.dao.operation(work.scope, receiptOperation))
        assertEquals(waiting.reason, "QUEUED", waiting.state)
        val beforeDraft = repo.api.raw(origin, "/fixture-state").requireSuccess()
        repo.sendNext(work.scope)
        val afterDraft = repo.api.raw(origin, "/fixture-state").requireSuccess()
        assertEquals(beforeDraft.optInt("accountingDocuments"), afterDraft.optInt("accountingDocuments"))
        assertEquals(beforeDraft.getInt("nonzeroStockRows"), afterDraft.getInt("nonzeroStockRows"))
        assertEquals(beforeDraft.getString("financialDigest"), afterDraft.getString("financialDigest"))
        repo.retry(work.scope, receiptOperation)
        repo.sendNext(work.scope)
        val operations = repo.dao.outbox(work.scope).first()
        assertTrue(operations.joinToString { it.kind + ":" + it.reason }, operations.all { it.state == "ACK" })
        val stored = repo.api.raw(origin, "/fixture-state").requireSuccess()
        assertEquals(1, stored.getInt("persons"))
        assertEquals(1, stored.getInt("receipts"))
        assertEquals(1, stored.getInt("invoices"))
        assertEquals(1, stored.getInt("receiptRepliesLost"))
        assertEquals("draft", stored.string("invoiceStatus"))
        val wires = stored.getJSONArray("receiptWires")
        assertEquals(2, wires.length())
        assertEquals(wires.getString(0), wires.getString(1))
        assertTrue(repo.refreshPersonBalances(work))
        assertEquals("-25000", repo.dao.personBalances(work.scope).first().single { it.id == remotePerson }.data().string("amount"))
        val ledger = repo.loadPersonLedger(work, remotePerson)
        assertEquals("25000", ledger.credit.stripTrailingZeros().toPlainString())
        assertEquals("-25000", ledger.balance.stripTrailingZeros().toPlainString())
        assertEquals("25000", ledger.entries.single().credit.stripTrailingZeros().toPlainString())
        assertEquals(LedgerEvent.RECEIVE, ledger.entries.single().event)
        assertEquals("-25000", ledger.entries.single().running.stripTrailingZeros().toPlainString())
        repo.db.close()
        repo = Repository(context, name, autoSchedule = false)
        assertEquals("-25000", repo.dao.personBalances(work.scope).first().single { it.id == remotePerson }.data().string("amount"))
        val registered = repo.api.authorized(origin, session.user, "/api/checks/received/register", work.store,
            method = "POST", data = obj("operationId" to operationId(), "status" to "received", "checkNumber" to "30049",
                "payerId" to remotePerson, "bankName" to "بانک نمونه", "amount" to 175000,
                "receiveDate" to "2026-12-06", "dueDate" to "2026-12-27", "createReceipt" to false).toString()).requireSuccess()
        val check = repo.loadChecks(work, CheckDirection.RECEIVED).single { it.id == registered.getString("id") }
        assertTrue("deposited" in check.transitions)
        repo.changeCheckStatus(work, CheckDirection.RECEIVED, check, "deposited", "۱۴۰۵/۰۹/۱۶", bank = "bank")
        val changed = repo.loadChecks(work, CheckDirection.RECEIVED).single { it.id == check.id }
        assertEquals("deposited", changed.status)
        assertEquals(2, changed.version)
        val stale = runCatching { repo.changeCheckStatus(work, CheckDirection.RECEIVED, check, "returned", "۱۴۰۵/۰۹/۱۶") }
        assertEquals(409, (stale.exceptionOrNull() as? ApiFailure)?.code)
        val goods = repo.dao.references(work.scope).first().single { it.kind == "products" && it.id == "k1" }
        val finalForm = addQuickSaleItem(obj("type" to "sale", "personId" to personRef,
            "warehouseId" to "w1", "date" to "۱۴۰۵/۰۹/۱۵"), goods)
        val finalId = repo.enqueue(work, draftLocal, "invoice", finalForm,
            validateAndSerialize(work, draftLocal, "invoice", finalForm, localRefs), postSale = true)
        repo.sendNext(work.scope)
        val final = requireNotNull(repo.dao.operation(work.scope, finalId))
        assertEquals(final.reason, "ACK", final.state)
        val finalDoc = requireNotNull(repo.dao.document(work.scope, draftLocal))
        assertEquals("final", JSONObject(finalDoc.form).string("serverStatus"))
        assertEquals(2, finalDoc.version)
        val replay = repo.api.authorized(origin, work.user, final.path, work.store, final.method, final.wire, final.id)
        assertEquals(finalId, replay.ack)
        val postedState = repo.api.raw(origin, "/fixture-state").requireSuccess()
        val posted = postedState.getJSONArray("postedSales").objects().single()
        assertEquals(finalDoc.remoteId, posted.string("id"))
        assertEquals(2500, posted.getInt("totalAmount"))
        assertTrue(posted.getBoolean("assignedJournal"))
        assertEquals(99, postedState.getInt("sampleAvailableStock"))

        val seller = repo.api.acceptSession(origin, repo.api.login(origin, "fixture-seller", "fixture", ""))
        val sellerWork = repo.prepare(origin, seller.user, work.store, work.name) {}
        assertTrue(sellerWork.permits("canCreateSaleInvoice"))
        assertFalse(sellerWork.permits("canPostSale"))
        repo.activate(sellerWork.scope)
        val saleId = operationId()
        val sellerForm = JSONObject(finalForm.toString()).put("personId", remotePerson)
        val sellerRefs = repo.dao.references(sellerWork.scope).first()
        val sellerData = validateAndSerialize(sellerWork, saleId, "invoice", sellerForm, sellerRefs)
        assertTrue(runCatching { repo.enqueue(sellerWork, saleId, "invoice", sellerForm, sellerData, postSale = true) }.isFailure)
        val draftId = repo.enqueue(sellerWork, saleId, "invoice", sellerForm, sellerData)
        repo.sendNext(sellerWork.scope)
        val savedDraft = requireNotNull(repo.dao.operation(sellerWork.scope, draftId))
        assertEquals(savedDraft.reason, "ACK", savedDraft.state)
        assertEquals("draft", JSONObject(savedDraft.detail).string("status"))

        val productAccount = repo.api.acceptSession(origin, repo.api.login(origin, "fixture-products", "fixture", ""))
        val productWork = repo.prepare(origin, productAccount.user, work.store, work.name) {}
        assertTrue(productWork.permits("canManageProducts"))
        assertFalse(productWork.permits("canCreateSaleInvoice"))
        repo.refreshSaleCatalog(productWork)
        assertTrue(repo.dao.references(productWork.scope).first().any { it.kind == "products" && it.id == "k1" })
        val created = repo.createSaleProduct(productWork, obj("id" to ("p-mobile-" + operationId()), "name" to "کالای مستقل",
            "code" to "CAT-ROOT", "unit" to "عدد", "salePrice" to 2500))
        assertEquals("CAT-ROOT", created.data().string("code"))
        assertEquals(403, (runCatching { repo.loadStocktakes(productWork) }.exceptionOrNull() as? ApiFailure)?.code)
        val directory = repo.loadStocktakes(work)
        assertTrue(directory.editable)
        assertEquals(setOf("10000", "10002"), directory.sessions.map { it.string("id") }.toSet())
        val worksheet = directory.sessions.single { it.string("id") == "10000" }
        val currentItem = worksheet.getJSONArray("items").objects().single()
        val physical = repo.stocktakeBalances(work, "w1")
        assertEquals(100, physical.getValue("k1").toInt())
        assertTrue(repo.stocktakeProducts(work).any { it.string("id") == created.id })
        val second = obj("productId" to created.id, "expectedStock" to 0, "unit" to "عدد")
            .withStocktakeCount(1, 0.toBigDecimal(), approve = false)
        val edit = JSONObject(worksheet.toString()).put("items", JSONArray(listOf(
            currentItem.withStocktakeCount(2, 101.toBigDecimal(), approve = true), second
        )))
        val saved = repo.writeStocktake(work, edit)
        assertEquals(2, saved.optInt("version"))
        assertEquals(2, saved.getJSONArray("items").length())
        assertEquals(409, (runCatching { repo.writeStocktake(work, edit) }.exceptionOrNull() as? ApiFailure)?.code)
        val applied = repo.writeStocktake(work, saved, apply = true)
        assertEquals("applied", applied.string("status"))
        assertEquals(101, repo.stocktakeBalances(work, "w1").getValue("k1").toInt())
        assertFalse(repo.loadStocktakes(work).sessions.any { it.string("id") == "10000" })
        val priceProduct = repo.dao.references(work.scope).first().single { it.kind == "products" && it.id == "k1" }
        val priceChange = repo.prepareSalePriceChange(work, priceProduct, 3200.toBigDecimal())
        repo.submitSalePriceChange(work, priceChange)
        repo.submitSalePriceChange(work, priceChange)
        val historyReply = repo.api.authorized(origin, work.user, "/api/data/product_price_history?page=1&pageSize=200", work.store).requireSuccess()
        val entry = historyReply.getJSONArray("items").objects().single { it.string("id") == priceChange.id }
        assertEquals("sale", entry.string("type"))
        assertEquals(3200, entry.getInt("price"))
        assertTrue(entry.string("date").isNotBlank())
        assertEquals("3200", repo.dao.references(work.scope).first().single { it.kind == "products" && it.id == "k1" }.data().string("salePrice"))
        val inquiry = repo.loadProductInquiry(work, "k1")
        assertTrue(inquiry.canMove && inquiry.canCount && inquiry.canViewPurchase)
        assertTrue(inquiry.history != null)
        val originalStock = repo.stocktakeBalances(work, "w1").getValue("k1").toInt()
        val movementId = operationId()
        val movement = obj("id" to movementId, "type" to "warehouse_receipt", "invoiceNumber" to "MOB-$movementId",
            "date" to "2026-12-20", "warehouseId" to "w1", "status" to "draft", "isDraft" to true, "version" to 1,
            "totalAmount" to 0, "items" to JSONArray(listOf(obj("id" to "$movementId-1", "productId" to "k1",
                "warehouseId" to "w1", "quantity" to 2, "baseQuantity" to 2, "selectedUnit" to "عدد", "unitPrice" to 0, "totalPrice" to 0))))
        repo.postWarehouseMovement(work, movement)
        repo.postWarehouseMovement(work, movement)
        assertEquals(originalStock + 2, repo.stocktakeBalances(work, "w1").getValue("k1").toInt())
        repo.db.close()
        context.deleteDatabase(name)
        Unit
    }
}

