package ir.taraz.hamrah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RealRoutesTest {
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
        val personId = operationId()
        val person = obj("type" to "real", "firstName" to "مینا", "lastName" to "آزمایشی", "role" to "customer")
        val refs = repo.dao.references(work.scope).first()
        val personWire = validateAndSerialize(work, personId, "person", person, refs)
        val personRef = "local:$personId"
        val localRefs = refs + Reference(work.scope, "persons", personRef, personWire.string("name"), "{}")
        val receipt = obj("type" to "receive", "personId" to personRef, "paymentChannel" to "cashbox",
            "resourceId" to "cash", "amount" to "۲۵٬۰۰۰", "date" to "۱۴۰۵/۰۹/۱۵")
        val draft = obj("type" to "sale", "personId" to personRef, "warehouseId" to "w1", "date" to "۱۴۰۵/۰۹/۱۵",
            "items" to JSONArray(listOf(obj("productId" to "k1", "selectedUnit" to "عدد", "quantity" to "۲",
                "unitPrice" to "۲۵۰۰", "discountPercent" to "۰", "taxPercent" to "۰"))))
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
        assertTrue(repo.refreshPersonBalances(work))
        assertEquals("0", repo.dao.personBalances(work.scope).first().single { it.id == remotePerson }.data().string("amount"))
        repo.sendNext(work.scope)
        val waiting = requireNotNull(repo.dao.operation(work.scope, receiptOperation))
        assertEquals(waiting.reason, "QUEUED", waiting.state)
        val beforeDraft = repo.api.raw(origin, "/fixture-state").requireSuccess()
        repo.sendNext(work.scope)
        val afterDraft = repo.api.raw(origin, "/fixture-state").requireSuccess()
        assertEquals(beforeDraft.optInt("accountingDocuments"), afterDraft.optInt("accountingDocuments"))
        assertEquals(beforeDraft.optInt("stockRows"), afterDraft.optInt("stockRows"))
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
        repo.db.close()
        repo = Repository(context, name, autoSchedule = false)
        assertEquals("-25000", repo.dao.personBalances(work.scope).first().single { it.id == remotePerson }.data().string("amount"))
        repo.db.close()
        context.deleteDatabase(name)
        Unit
    }
}

