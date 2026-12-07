package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal enum class CheckDirection(val path: String, val label: String, val partyLabel: String) {
    RECEIVED("received", "دریافتنی", "صادرکننده"),
    ISSUED("issued", "پرداختنی", "گیرنده");

    val legacyTable get() = "${path}_checks"
    val pagePermission get() = "${legacyTable}_page"
}

// Mirrors hasPagePermission in the ERP for the two check list pages.
internal fun canListLegacyChecks(profile: JSONObject, direction: CheckDirection): Boolean {
    val page = direction.pagePermission
    val denied = profile.optJSONArray("deniedTabs")
    if (!profile.optBoolean("isActive", true) || (0 until (denied?.length() ?: 0)).any { denied?.optString(it) == page }) {
        return false
    }
    val role = profile.string("role")
    if (role == "admin") return true
    val allowed = profile.optJSONArray("allowedTabs")
    if (profile.optBoolean("customPermissionsEnabled") || (allowed?.length() ?: 0) > 0) {
        return (0 until (allowed?.length() ?: 0)).any { allowed?.optString(it) == page }
    }
    return role in setOf("manager", "accountant")
}

internal data class CheckRow(
    val id: String, val number: String, val sayadId: String, val amount: String, val currency: String,
    val dueDate: String, val status: String, val party: String, val bank: String
) {
    val date = accountingDate(dueDate)
    val formattedDate = date?.let(::jalali) ?: dueDate.fa()
    val statusText get() = when (status) {
        "received" -> "دریافت‌شده"
        "issued" -> "صادرشده"
        "deposited" -> "واگذار به بانک"
        "cashed", "cleared" -> "وصول‌شده"
        "bounced" -> "برگشت‌خورده"
        "bounced_assigned" -> "برگشت پس از واگذاری"
        "returned" -> "عودت‌داده‌شده"
        "assigned" -> "واگذارشده"
        "cancelled", "canceled", "voided" -> "باطل‌شده"
        "settled_other_way" -> "تسویه از راه دیگر"
        else -> "وضعیت نامشخص"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChecksScreen(m: TarazModel, work: Workspace, modifier: Modifier) {
    var direction by rememberSaveable(work.scope) { mutableStateOf(CheckDirection.RECEIVED) }
    var query by rememberSaveable(work.scope, direction) { mutableStateOf("") }
    var attempt by remember(work.scope) { mutableIntStateOf(0) }
    var rows by remember(work.scope, direction) { mutableStateOf(emptyList<CheckRow>()) }
    var error by remember(work.scope, direction) { mutableStateOf("") }
    var loading by remember(work.scope, direction) { mutableStateOf(true) }
    LaunchedEffect(work.scope, direction, attempt) {
        error = ""
        loading = true
        try {
            rows = m.repo.loadChecks(work, direction)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ApiFailure) {
            if (exception.code == 401 || exception.code == 403 || exception.code == 404) rows = emptyList()
            error = exception.message ?: "فهرست چک دریافت نشد."
        } catch (_: Exception) {
            error = "ارتباط با تراز برقرار نشد یا فهرست معتبر نبود."
        } finally {
            loading = false
        }
    }

    val matches = remember(rows, query) {
        val tokens = query.split(Regex("\\s+")).map(String::searchKey).filter(String::isNotBlank)
        rows.filter { item ->
            val values = listOf(item.number, item.sayadId, item.party, item.bank, item.formattedDate, item.statusText)
                .map(String::searchKey)
            tokens.all { term -> values.any { term in it } }
        }
    }
    Column(modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            CheckDirection.entries.forEachIndexed { index, type ->
                SegmentedButton(direction == type, { direction = type },
                    SegmentedButtonDefaults.itemShape(index, CheckDirection.entries.size)) { Text(type.label) }
            }
        }
        Field("جستجوی شماره، صیاد، شخص یا بانک", query, { query = it })
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (loading) "در حال دریافت فهرست" else "${matches.size.toString().fa()} چک",
                Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            TextButton(onClick = { attempt++ }, enabled = !loading) { Text("به‌روزرسانی فهرست") }
        }
        if (error.isNotBlank()) Notice(error, error = true)
        else if (!loading && matches.isEmpty()) Notice(if (query.isBlank()) "چکی در این فهرست نیست." else "چکی با این مشخصات پیدا نشد.")
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(matches, key = { it.id }) { row -> CheckCard(row, direction) }
        }
    }
}

@Composable
private fun CheckCard(row: CheckRow, direction: CheckDirection) {
    val colors = MaterialTheme.colorScheme
    val (container, foreground) = when (row.status) {
        "bounced", "bounced_assigned" -> colors.errorContainer to colors.onErrorContainer
        "cashed", "cleared", "settled_other_way" -> colors.primaryContainer to colors.onPrimaryContainer
        "issued", "received", "deposited" -> colors.tertiaryContainer to colors.onTertiaryContainer
        else -> colors.surfaceContainerHigh to colors.onSurfaceVariant
    }
    Panel {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            SectionTitle(if (row.number.isBlank()) "چک ${direction.label}" else "چک شمارهٔ ${row.number.fa()}")
            StatusPill(row.statusText, container, foreground)
        }
        if (row.amount.isNotBlank()) Text("${row.amount.money()} ${row.currency}", style = MaterialTheme.typography.titleLarge)
        if (row.formattedDate.isNotBlank()) Text("سررسید  ${row.formattedDate}")
        if (row.party.isNotBlank()) Text("${direction.partyLabel}  ${row.party}")
        val identifiers = listOf(row.bank, row.sayadId.takeIf(String::isNotBlank)?.let { "صیاد ${it.fa()}" }.orEmpty())
            .filter(String::isNotBlank).joinToString(" · ")
        if (identifiers.isNotEmpty()) Text(identifiers,
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
}

