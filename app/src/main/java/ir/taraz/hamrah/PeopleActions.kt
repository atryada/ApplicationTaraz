package ir.taraz.hamrah

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.text.Collator
import java.util.Locale

internal enum class PersonOrder(val label: String) {
    NAME("نام"), CODE("کد شخص"), DEBT("بیشترین بدهکاری"), CREDIT("بیشترین بستانکاری")
}

internal fun Reference.personServerId() = data().string("remoteId").ifBlank { id }

internal fun Reference.personCode(): String {
    val details = data()
    val legacy = details.string("detail").substringAfterLast("·").trim().ascii()
    return details.string("code").ascii().trim()
        .ifBlank { legacy.takeIf { it.matches(Regex("[A-Za-z0-9._/-]+")) && it.any(Char::isDigit) }.orEmpty() }
}

internal fun orderPeople(people: List<Reference>, order: PersonOrder, amounts: Map<String, String>): List<Reference> {
    val collator = Collator.getInstance(Locale("fa"))
    val byName = compareBy<Reference, String>(collator) { it.name }.thenBy { it.id }
    val ordering = when (order) {
        PersonOrder.NAME -> byName
        PersonOrder.CODE -> {
            val codes = people.associateWith(Reference::personCode)
            val numeric = codes.mapValues { (_, value) -> value.toBigIntegerOrNull() }
            compareBy<Reference> { codes[it].isNullOrBlank() }
                .thenBy { numeric[it] == null }.thenBy { numeric[it] }
                .thenBy { codes[it].orEmpty().lowercase() }.then(byName)
        }
        PersonOrder.DEBT, PersonOrder.CREDIT -> {
            val values = people.associateWith {
                val amount = amounts[it.personServerId()]?.toBigDecimalOrNull()
                amount?.takeIf { value -> if (order == PersonOrder.DEBT) value.signum() > 0 else value.signum() < 0 }?.abs()
            }
            compareBy<Reference> { values[it] == null }.thenByDescending { values[it] }.then(byName)
        }
    }
    return people.sortedWith(ordering)
}

internal fun mobileNumbers(person: JSONObject): List<String> {
    fun normalize(input: String): String? {
        val compact = input.ascii().replace(Regex("[\\s()–-]"), "")
        val number = if (compact.startsWith("00")) "+" + compact.drop(2) else compact
        return number.takeIf { it.matches(Regex("09[0-9]{9}|\\+[1-9][0-9]{9,14}")) }
    }
    val contacts = person.optJSONArray("contacts").objects()
        .filter { it.string("type") == "mobile" }.map { it.string("number") }
    return (listOf(person.string("mobile")) + contacts).mapNotNull(::normalize).distinct()
}

internal fun balanceSmsText(personName: String, company: String, amount: String, currency: String, updated: Long): String? {
    val value = amount.toBigDecimalOrNull() ?: return null
    if (currency.isBlank() || updated <= 0L) return null
    val detail = when (value.signum()) {
        1 -> "${value.toPlainString().money()} $currency بدهکار"
        -1 -> "${value.abs().toPlainString().money()} $currency بستانکار"
        else -> "صفر $currency"
    }
    return "${personName}، سلام.\nماندهٔ حساب شما در $company تا ${timestamp(updated)}: $detail"
}

@Composable
internal fun PersonSmsDialog(m: TarazModel, work: Workspace, person: Reference, balances: PersonBalances, onClose: () -> Unit) {
    val context = LocalContext.current
    val balanceDraft = remember(work.scope, person.id) {
        if (balances.permitted) balances.amount(person)?.let {
            balanceSmsText(person.name, work.name, it, work.currency, balances.updated)
        } else null
    }
    var mode by remember(person.id) { mutableStateOf(if (balanceDraft.isNullOrBlank()) "notice" else "balance") }
    var balanceMessage by remember(person.id) { mutableStateOf(balanceDraft.orEmpty()) }
    var noticeMessage by remember(person.id) { mutableStateOf("") }
    var numbers by remember(person.id) { mutableStateOf(emptyList<String>()) }
    var recipient by remember(person.id) { mutableStateOf("") }
    var loading by remember(person.id) { mutableStateOf(true) }
    var message by remember(person.id) { mutableStateOf("") }
    LaunchedEffect(work.scope, person.id) {
        try {
            numbers = m.repo.loadPersonMobileNumbers(work, person)
            recipient = numbers.firstOrNull().orEmpty()
            if (numbers.isEmpty()) message = "شمارهٔ همراه معتبری در پرونده پیدا نشد."
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            message = "شمارهٔ همراه این شخص از تراز دریافت نشد."
        } finally {
            loading = false
        }
    }
    val body = if (mode == "balance") balanceMessage else noticeMessage
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("پیامک به ${person.name}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (numbers.isNotEmpty()) Picker("شمارهٔ گیرنده", recipient, numbers.map { Choice(it, it.fa()) },
                    { recipient = it }, searchable = false)
                Picker("نوع پیامک", mode,
                    listOf(Choice("notice", "اطلاع‌رسانی")) +
                        if (balanceDraft.isNullOrBlank()) emptyList() else listOf(Choice("balance", "ماندهٔ حساب")),
                    { mode = it }, searchable = false)
                OutlinedTextField(body, { if (mode == "balance") balanceMessage = it else noticeMessage = it },
                    Modifier.fillMaxWidth(), label = { Text("متن پیامک") }, minLines = 3, maxLines = 5)
                ConfirmationWarning("شماره و متن را بررسی کنید. پس از تأیید، پیش‌نویس باز می‌شود و ارسال نهایی در برنامهٔ پیامک گوشی انجام می‌شود.")
                if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                try {
                    context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", recipient, null))
                        .putExtra("sms_body", body.trim()))
                    onClose()
                } catch (_: ActivityNotFoundException) {
                    message = "برنامهٔ پیامک روی این دستگاه در دسترس نیست."
                }
            }, enabled = recipient.isNotBlank() && body.isNotBlank()) { Text("تأیید و باز کردن پیامک") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("بستن") } }
    )
}

