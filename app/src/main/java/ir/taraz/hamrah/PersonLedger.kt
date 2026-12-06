package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import java.math.BigDecimal

@Composable
internal fun PersonLedgerDialog(m: TarazModel, work: Workspace, person: Reference,
    onReceipt: (String) -> Unit, onClose: () -> Unit) {
    var report by remember(person.id, work.scope) { mutableStateOf<PersonLedger?>(null) }
    var message by remember(person.id, work.scope) { mutableStateOf("") }
    var attempt by remember(person.id, work.scope) { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var filter by rememberSaveable(person.id) { mutableStateOf("") }
    val id = person.data().string("remoteId").ifBlank { person.id }
    val permitted = work.permits("canViewPersonLedger") && work.permits("canViewPersonProfile")
    LaunchedEffect(work.scope, id, permitted, attempt) {
        report = null
        message = when {
            id.startsWith("local:") -> "پس از همگام‌سازی پرونده، گزارش معین در دسترس خواهد بود."
            !permitted -> "برای دیدن گزارش معین، مجوز پروندهٔ شخص و گردش حساب در تراز لازم است."
            else -> ""
        }
        if (message.isNotEmpty()) return@LaunchedEffect
        loading = true
        try {
            report = m.repo.loadPersonLedger(work, id)
        } catch (error: CancellationException) {
            throw error
        } catch (error: ApiFailure) {
            message = error.message ?: "گزارش معین دریافت نشد."
        } catch (_: Exception) {
            message = "ارتباط با تراز برقرار نشد یا گزارش معتبر نبود."
        } finally {
            loading = false
        }
    }
    Dialog(onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "بازگشت به فهرست اشخاص") }
                    Text("گزارش معین شخص", style = MaterialTheme.typography.headlineSmall)
                }
                HorizontalDivider()
                LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item { SectionTitle(person.name) }
                    item {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (work.permits("canCreateReceiveReceipt")) {
                                FilledTonalButton(onClick = { onReceipt("receive") }, modifier = Modifier.weight(1f)) {
                                    Text("ثبت دریافت")
                                }
                            }
                            if (work.permits("canCreatePayReceipt")) {
                                OutlinedButton(onClick = { onReceipt("pay") }, modifier = Modifier.weight(1f)) {
                                    Text("ثبت پرداخت")
                                }
                            }
                        }
                    }
                    if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    if (message.isNotBlank()) item {
                        Notice(message)
                        if (permitted && !id.startsWith("local:")) {
                            TextButton(onClick = { attempt++ }) { Text("تلاش دوباره") }
                        }
                    }
                    report?.let { ledger ->
                        item {
                            Panel {
                                Text("ماندهٔ حساب تراز", style = MaterialTheme.typography.labelLarge)
                                PersonBalance(ledger.balance.toPlainString(), work.currency)
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LedgerAmount("جمع بدهکار", ledger.debit, work.currency, true, Modifier.weight(1f))
                                    LedgerAmount("جمع بستانکار", ledger.credit, work.currency, false, Modifier.weight(1f))
                                }
                            }
                        }
                        if (ledger.entries.isEmpty()) item {
                            Text("ردیف قابل نمایش وجود ندارد.", style = MaterialTheme.typography.bodyMedium)
                        }
                        if (ledger.entries.isNotEmpty()) item {
                            val events = ledger.entries.map { it.event }.distinct().sortedBy { it.ordinal }
                            Picker("نوع رویداد مالی", filter,
                                listOf(Choice("", "همهٔ رویدادها")) + events.map { Choice(it.name, it.label) },
                                { filter = it })
                        }
                        items(ledger.entries.filter { filter.isEmpty() || it.event.name == filter }, key = { it.key }) { entry ->
                            LedgerEntryCard(entry)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LedgerEntryCard(entry: LedgerEntry) {
    val colors = MaterialTheme.colorScheme
    val (container, foreground) = when (entry.event) {
        LedgerEvent.RECEIVE, LedgerEvent.RECEIVED_CHECK -> colors.primaryContainer to colors.onPrimaryContainer
        LedgerEvent.PAY, LedgerEvent.ISSUED_CHECK, LedgerEvent.REVERSAL -> colors.tertiaryContainer to colors.onTertiaryContainer
        LedgerEvent.SALE, LedgerEvent.PURCHASE, LedgerEvent.SALE_RETURN, LedgerEvent.PURCHASE_RETURN ->
            colors.secondaryContainer to colors.onSecondaryContainer
        else -> colors.surfaceContainerHigh to colors.onSurfaceVariant
    }
    Panel {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            StatusPill(entry.event.label, container, foreground)
            entry.date?.let { Text(jalali(it), style = MaterialTheme.typography.bodySmall) }
        }
        if (entry.status.isNotBlank()) Text(entry.status, style = MaterialTheme.typography.bodySmall,
            color = if (entry.affectsBalance) colors.onSurfaceVariant else colors.error)
        if (entry.number.isNotBlank()) Text("شماره ${entry.number.fa()}", style = MaterialTheme.typography.bodySmall)
        if (entry.description.isNotBlank()) Text(entry.description)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (entry.debit.signum() != 0) LedgerAmount("بدهکار", entry.debit, entry.currency, true, Modifier.weight(1f))
            if (entry.credit.signum() != 0) LedgerAmount("بستانکار", entry.credit, entry.currency, false, Modifier.weight(1f))
        }
        HorizontalDivider(color = colors.outlineVariant)
        Text("ماندهٔ گردش تا این رویداد", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        PersonBalance(entry.running.toPlainString(), entry.currency)
    }
}

@Composable
private fun LedgerAmount(label: String, amount: BigDecimal, currency: String, debit: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier, shape = MaterialTheme.shapes.medium,
        color = if (debit) colors.errorContainer else colors.primaryContainer,
        contentColor = if (debit) colors.onErrorContainer else colors.onPrimaryContainer) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text("${amount.toPlainString().money()} $currency", style = MaterialTheme.typography.titleSmall)
        }
    }
}

