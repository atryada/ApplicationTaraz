package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun CheckMovementDialog(m: TarazModel, work: Workspace, direction: CheckDirection, selected: CheckRow,
    onClose: () -> Unit, onSaved: () -> Unit, onReload: () -> Unit) {
    var row by remember(selected) { mutableStateOf(selected.takeIf { it.version != null }) }
    var loadError by remember(selected) { mutableStateOf("") }
    var attempt by remember(selected) { mutableIntStateOf(0) }
    var saving by remember(selected) { mutableStateOf(false) }
    LaunchedEffect(work.scope, direction, selected.id, attempt) {
        if (row != null) return@LaunchedEffect
        loadError = ""
        try {
            row = m.repo.checkForEditing(work, direction, selected)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            loadError = error.message ?: "پروندهٔ چک دریافت نشد."
        }
    }
    Dialog(onDismissRequest = { if (!saving) onClose() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
            dismissOnBackPress = !saving, dismissOnClickOutside = !saving)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose, enabled = !saving) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "بازگشت به فهرست چک‌ها")
                    }
                    val title = "پروندهٔ چک ${direction.label}"
                    SectionTitle(if (selected.number.isBlank()) title else "$title · ${selected.number.fa()}")
                }
                HorizontalDivider()
                val current = row
                if (current != null) {
                    CheckMovementForm(m, work, direction, current, onSaved, onReload, { saving = it },
                        Modifier.widthIn(max = 640.dp).fillMaxWidth().weight(1f))
                } else Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(16.dp)) {
                    CheckCard(selected, direction)
                    if (loadError.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                    else {
                        Notice(loadError, error = true)
                        TextButton(onClick = { attempt++ }) { Text("تلاش دوباره") }
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckMovementForm(m: TarazModel, work: Workspace, direction: CheckDirection, row: CheckRow,
    onSaved: () -> Unit, onReload: () -> Unit, onSaving: (Boolean) -> Unit, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf("") }
    var date by remember { mutableStateOf(jalali()) }
    var description by remember { mutableStateOf("") }
    var bank by remember(target) { mutableStateOf("") }
    var party by remember(target) { mutableStateOf("") }
    var settlement by remember(target) { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var stale by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<OperationConfirmation?>(null) }
    val needsBank = checkNeedsBank(direction, row.status, target)
    val needsParty = target == "assigned"
    val needsSettlement = target == "settled_other_way"
    var options by remember(target) { mutableStateOf(emptyList<Choice>()) }
    var optionsError by remember(target) { mutableStateOf("") }
    LaunchedEffect(work.scope, target) {
        if (!needsBank && !needsParty) return@LaunchedEffect
        try {
            options = m.repo.checkMovementOptions(work, needsParty).filter { !needsParty || it.id != row.partyId }
            if (options.isEmpty()) optionsError = "مورد قابل انتخابی در تراز وجود ندارد."
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            optionsError = "اطلاعات لازم برای این گردش از تراز دریافت نشد."
        }
    }
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (stale) Action("بارگیری دوبارهٔ چک", saving, onClick = onReload)
        else if (row.transitions.isNotEmpty()) {
            val incomplete = target.isBlank() || (needsBank && bank.isBlank()) ||
                (needsParty && party.isBlank()) || (needsSettlement && settlement.isBlank())
            Action(if (saving) "در حال ثبت گردش" else "ثبت تغییر وضعیت", saving || incomplete) {
                val destination = target
                val executionDate = date
                val explanation = description
                val bankId = bank.takeIf { needsBank }.orEmpty()
                val partyId = party.takeIf { needsParty }.orEmpty()
                val settlementNumber = settlement.takeIf { needsSettlement }.orEmpty()
                pending = OperationConfirmation("تأیید گردش چک",
                    "با تأیید شما، تراز گردش چک را ثبت می‌کند. این اقدام می‌تواند اسناد حسابداری مرتبط را تغییر دهد.",
                    "تأیید ثبت گردش", listOf("وضعیت فعلی" to row.statusText, "وضعیت جدید" to checkStatusLabel(destination),
                        "شمارهٔ چک" to row.number.fa(), "نوع چک" to direction.label,
                        "طرف‌حساب" to row.party, "مبلغ" to "${row.amount.money()} ${row.currency}",
                        "تاریخ اقدام" to executionDate, "حساب بانکی" to options.firstOrNull { it.id == bankId }?.label.orEmpty(),
                        "تحویل‌گیرنده" to options.firstOrNull { it.id == partyId }?.label.orEmpty(),
                        "شمارهٔ رسید تسویه" to settlementNumber.fa(), "شرح" to explanation)) {
                    saving = true
                    onSaving(true)
                    message = ""
                    scope.launch {
                        try {
                            m.repo.changeCheckStatus(work, direction, row, destination, executionDate, explanation,
                                bankId, partyId, settlementNumber)
                            onSaved()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: ApiFailure) {
                            stale = error.code == 409
                            message = error.message ?: "ثبت تغییر وضعیت انجام نشد."
                        } catch (error: Exception) {
                            message = if (error is IllegalArgumentException) error.message ?: "اطلاعات گردش معتبر نیست."
                            else "تأیید ثبت نرسید. پیش از تغییر دوباره، وضعیت چک را بررسی کنید."
                            if (error !is IllegalArgumentException) stale = true
                        } finally {
                            saving = false
                            onSaving(false)
                        }
                    }
                }
            }
        }
        if (message.isNotBlank()) Notice(message, error = true)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (row.transitions.isEmpty()) {
                Notice(if (row.approval in listOf("pending_approval", "rejected")) "ابتدا تأیید چک را در تراز تکمیل کنید."
                    else "برای وضعیت فعلی، گردش جدیدی در تراز تعریف نشده است.")
            } else {
                Picker("وضعیت جدید", target, row.transitions.map { Choice(it, checkStatusLabel(it)) },
                    { if (!saving) { target = it; message = "" } }, searchable = false)
                if (target.isNotBlank()) {
                    PersianDateField(date, work, false) { date = it }
                    if (optionsError.isNotBlank()) Notice(optionsError, error = true)
                    if (needsBank) Picker("حساب بانکی مقصد", bank, options, { bank = it })
                    if (needsParty) Picker("شخص تحویل‌گیرنده", party, options, { party = it })
                    if (needsSettlement) Field("شمارهٔ رسید تسویه", settlement, { settlement = it })
                    Field("شرح گردش", description, { description = it })
                }
            }
            CheckCard(row, direction)
        }
    }
    OperationConfirmationDialog(pending, { pending = null }, enabled = !saving)
}

