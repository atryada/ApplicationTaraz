package ir.taraz.hamrah

import org.json.JSONObject
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal enum class LedgerEvent(val label: String) {
    RECEIVE("رسید دریافت"), PAY("رسید پرداخت"), SALE("فاکتور فروش"), PURCHASE("فاکتور خرید"),
    SALE_RETURN("برگشت از فروش"), PURCHASE_RETURN("برگشت از خرید"), TRANSFER("حواله اشخاص"),
    OPENING("افتتاحیه"), RECEIVED_CHECK("چک دریافتی"), ISSUED_CHECK("چک پرداختی"),
    REVERSAL("سند معکوس"), ACCOUNTING("سند حسابداری")
}

internal data class LedgerEntry(
    val key: String, val date: LocalDate?, val number: String, val description: String, val event: LedgerEvent,
    val debit: BigDecimal, val credit: BigDecimal, val currency: String,
    val status: String = "", val affectsBalance: Boolean = true, val running: BigDecimal = BigDecimal.ZERO,
    val created: Long = 0L
)

internal data class PersonLedger(val debit: BigDecimal, val credit: BigDecimal, val balance: BigDecimal,
    val entries: List<LedgerEntry>)

private fun ledgerEvent(source: String): LedgerEvent = when {
    source == "receipt" || source == "receive" -> LedgerEvent.RECEIVE
    source == "payment" || source == "pay" -> LedgerEvent.PAY
    source == "invoice" || source == "invoice_sale" || source == "sale" -> LedgerEvent.SALE
    source in setOf("invoice_purchase", "purchase") -> LedgerEvent.PURCHASE
    source in setOf("invoice_sale_return", "sale_return", "return_sale") -> LedgerEvent.SALE_RETURN
    source in setOf("invoice_purchase_return", "purchase_return", "return_purchase") -> LedgerEvent.PURCHASE_RETURN
    source in setOf("person_transfer", "transfer") -> LedgerEvent.TRANSFER
    source == "opening_balance" -> LedgerEvent.OPENING
    source.startsWith("check_issued") -> LedgerEvent.ISSUED_CHECK
    source.startsWith("check_received") -> LedgerEvent.RECEIVED_CHECK
    source == "reversal" -> LedgerEvent.REVERSAL
    else -> LedgerEvent.ACCOUNTING
}

private fun JSONObject.amount(field: String) = string(field).toBigDecimalOrNull() ?: BigDecimal.ZERO
private fun JSONObject.isVoided() = optBoolean("isVoided") || string("status") in setOf("voided", "cancelled", "canceled")
private fun JSONObject.isUnposted() = optBoolean("isDraft") ||
    string("status") in setOf("draft", "pending", "pending_approval", "rejected")
private fun JSONObject.isPosted() = !optBoolean("isDeleted") && string("deleted_at").isBlank() &&
    string("deletedAt").isBlank() && !isUnposted() && !isVoided()
private fun JSONObject.isReversal() = string("sourceType") == "reversal" ||
    optBoolean("isReversal") || string("reversedDocId").isNotBlank()

private fun currencyName(currency: String, base: String): String = when (val value = currency.trim().ifBlank { base }) {
    "IRR" -> "ریال"
    "IRT" -> "تومان"
    "USD", "دلار آمریکا" -> "دلار"
    "EUR" -> "یورو"
    "GBP", "پوند انگلیس", "پوند بریتانیا" -> "پوند"
    "AED" -> "درهم"
    else -> value
}

internal fun accountingDate(value: String): LocalDate? = runCatching {
    val date = value.ascii().take(10)
    val year = date.take(4).toIntOrNull()
    when {
        year != null && year in 1200..1600 && date.length == 10 -> date.replace('-', '/').gregorian()
        value.length >= 13 && value.all(Char::isDigit) ->
            Instant.ofEpochMilli(value.toLong()).atZone(ZoneId.systemDefault()).toLocalDate()
        else -> LocalDate.parse(date)
    }
}.getOrNull()

private fun JSONObject.created() = string("createdAt").let { value ->
    value.toLongOrNull() ?: runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(0L)
}

// Uses the journal and authorized invoice history returned by the ERP person workspace.
internal fun parsePersonLedger(payload: JSONObject, personId: String, baseCurrency: String): PersonLedger {
    val summary = payload.getJSONObject("summary")
    val history = payload.getJSONArray("history").objects()
    val documents = history.filter { it.string("kind") == "entry" }
    val rawDocuments = documents.mapNotNull { it.optJSONObject("raw") }.associateBy { it.string("id") }
    val reversals = rawDocuments.values.filter { it.isReversal() && it.isPosted() }
        .associateBy { it.string("reversedDocId").ifBlank { it.string("sourceId") } }
    val invoiceEvents = setOf(LedgerEvent.SALE, LedgerEvent.PURCHASE, LedgerEvent.SALE_RETURN, LedgerEvent.PURCHASE_RETURN)
    val invoices = history.filter { ledgerEvent(it.string("kind")) in invoiceEvents }.associateBy { it.string("id") }
    val invoicesByNumber = invoices.values.groupBy { it.string("number") }
    val representedInvoices = mutableSetOf<String>()

    val entries = documents.flatMap { item ->
        val document = item.optJSONObject("raw") ?: return@flatMap emptyList()
        val source = document.string("sourceType")
        if (document.isUnposted() || source in setOf("fiscal_year_close_permanent", "fiscal_year_opening")) {
            return@flatMap emptyList()
        }
        val rawItems = document.optJSONArray("items").objects()
        fun JSONObject.party() = string("detailedAccountId").ifBlank { string("detailed_account_id") }
        val lines = rawItems.filter { it.party() == personId }
        val description = document.string("description")
        if (source in setOf("receipt", "payment") && rawItems.any { it.party().isBlank() } &&
            (description.contains("حواله و انتقال") || description.contains("از محل دریافت از طرف‌حساب"))) {
            return@flatMap emptyList()
        }
        val sourceId = document.string("sourceId").trim()
        val sourceEvent = ledgerEvent(source)
        val invoice = if (sourceId.isNotBlank() && !document.isReversal() &&
            (sourceEvent in invoiceEvents || sourceEvent == LedgerEvent.ACCOUNTING)) {
            fun compatible(candidate: JSONObject): Boolean = source == "invoice" || sourceEvent !in invoiceEvents ||
                ledgerEvent(candidate.string("kind")) == sourceEvent
            invoices[sourceId]?.takeIf(::compatible) ?: invoicesByNumber[sourceId]?.filter(::compatible)?.singleOrNull()
        } else null
        val event = when {
            document.isReversal() -> LedgerEvent.REVERSAL
            invoice != null -> ledgerEvent(invoice.string("kind"))
            else -> sourceEvent
        }
        if (invoice != null && lines.isNotEmpty()) representedInvoices.add(invoice.string("id"))
        val reversed = reversals[document.string("id")] ?: rawDocuments[document.string("reversalDocId")]?.takeIf { it.isPosted() }
        val status = when {
            document.isVoided() -> "ابطال‌شده"
            reversed != null || document.optBoolean("isReversed") || document.string("status") == "reversed" -> "سند برگشت دارد"
            else -> ""
        }
        val affectsBalance = document.isPosted() || (document.isVoided() && reversed != null)
        lines.groupBy { currencyName(it.string("currency").ifBlank { document.string("currency") }, baseCurrency) }
            .map { (currency, group) ->
                val detail = group.map { it.string("description") }.filter(String::isNotBlank).distinct().joinToString(" · ")
                    .ifBlank { description }
                LedgerEntry("${item.getString("key")}:$currency", accountingDate(item.string("date")), item.string("number"),
                    detail, event, group.fold(BigDecimal.ZERO) { sum, line -> sum + line.amount("debit") },
                    group.fold(BigDecimal.ZERO) { sum, line -> sum + line.amount("credit") }, currency, status, affectsBalance,
                    created = document.created())
            }
    }.toMutableList()

    // With journal access, include authorized legacy invoices that have no matching journal document.
    if (documents.isNotEmpty()) invoices.filterKeys { it !in representedInvoices }.values.forEach { item ->
        val raw = item.optJSONObject("raw") ?: return@forEach
        if (raw.isUnposted()) return@forEach
        val event = ledgerEvent(item.string("kind"))
        val amount = listOf("totalPrice", "totalAmount", "finalAmount").firstNotNullOfOrNull { field ->
            raw.string(field).toBigDecimalOrNull()?.takeUnless { it.signum() == 0 }
        } ?: item.amount("amount")
        val isDebit = event == LedgerEvent.SALE || event == LedgerEvent.PURCHASE_RETURN
        entries.add(LedgerEntry(item.getString("key"), accountingDate(item.string("date")), item.string("number"),
            raw.string("description").ifBlank { raw.string("note") }, event,
            if (isDebit) amount else BigDecimal.ZERO, if (isDebit) BigDecimal.ZERO else amount,
            currencyName(item.string("currency"), baseCurrency),
            if (raw.isVoided()) "ابطال‌شده" else "فاکتور بدون سند مرتبط", !raw.isVoided(), created = raw.created()))
    }

    val running = mutableMapOf<String, BigDecimal>()
    val ordered = entries.sortedWith(compareBy<LedgerEntry> { it.date ?: LocalDate.MIN }
        .thenBy { it.created }.thenBy { it.number }.thenBy { it.key }).map { row ->
        val balance = running[row.currency] ?: BigDecimal.ZERO
        val next = if (row.affectsBalance) balance + row.debit - row.credit else balance
        running[row.currency] = next
        row.copy(running = next)
    }.asReversed()
    return PersonLedger(summary.getString("debit").toBigDecimal(), summary.getString("credit").toBigDecimal(),
        summary.getString("balance").toBigDecimal(), ordered)
}

