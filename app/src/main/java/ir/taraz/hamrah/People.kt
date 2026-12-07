package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
internal fun rememberPersonBalances(m: TarazModel, work: Workspace): PersonBalances {
    val permitted = work.permits("canViewDebtorsReport")
    val cached by remember(work.scope) { m.repo.dao.personBalances(work.scope) }.collectAsState(emptyList())
    var attempt by remember(work.scope) { mutableIntStateOf(0) }
    var refreshing by remember(work.scope) { mutableStateOf(false) }
    var message by remember(work.scope) { mutableStateOf("") }
    LaunchedEffect(work.scope, work.downloaded, permitted, attempt) {
        message = ""
        if (!permitted) return@LaunchedEffect
        refreshing = true
        try {
            if (!m.repo.refreshPersonBalances(work)) message = "مجوز مشاهدهٔ مانده در تراز فعال نیست."
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            message = "به‌روزرسانی مانده انجام نشد."
        } finally {
            refreshing = false
        }
    }
    val amounts = remember(cached, permitted) {
        if (permitted) cached.filter { it.id.isNotEmpty() }.associate { it.id to it.data().string("amount") }
        else emptyMap()
    }
    val updated = if (permitted) cached.firstOrNull { it.id.isEmpty() }?.data()?.optLong("downloaded") ?: 0L else 0L
    return PersonBalances(permitted, amounts, updated, refreshing, message) { attempt++ }
}

internal data class PersonBalances(val permitted: Boolean, val amounts: Map<String, String>, val updated: Long,
    val refreshing: Boolean, val message: String, val refresh: () -> Unit) {
    fun amount(person: Reference): String? = amounts[person.personServerId()]
}

@Composable
internal fun BalanceHeader(balances: PersonBalances) {
    with(balances) {
            val colors = MaterialTheme.colorScheme
            if (permitted) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(when {
                        refreshing -> "در حال دریافت مانده‌ها"
                        updated > 0L -> "مانده‌ها تا ${timestamp(updated)}"
                        else -> "مانده‌ای دریافت نشده است"
                    }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    TextButton(onClick = refresh, enabled = !refreshing) { Text("به‌روزرسانی مانده") }
                }
                if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall, color = colors.error)
            } else {
                Text("مشاهدهٔ مانده به مجوز گزارش بدهکاران و بستانکاران نیاز دارد.",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
    }
}

@Composable
internal fun PeopleDirectory(m: TarazModel, work: Workspace, people: List<Reference>, modifier: Modifier) {
    val canSearchDetails = work.permits("canManagePersons") || work.permits("canViewPersonProfile")
    var selectedPerson by rememberSaveable(work.scope) { mutableStateOf<String?>(null) }
    var smsPerson by rememberSaveable(work.scope) { mutableStateOf<String?>(null) }
    var order by rememberSaveable(work.scope) { mutableStateOf(PersonOrder.NAME) }
    val balances = rememberPersonBalances(m, work)
    val orders = if (balances.permitted) PersonOrder.entries else listOf(PersonOrder.NAME, PersonOrder.CODE)
    val selectedOrder = order.takeIf { it in orders } ?: PersonOrder.NAME
    PeopleList(people, "", modifier, if (work.permits("canManagePersons") && !m.busy) m::newPerson else null,
        onSelect = { selectedPerson = it },
        balanceLabel = { person ->
            if (balances.permitted && work.currency.isNotBlank()) PersonBalance(balances.amount(person), work.currency)
        },
        directoryHeader = {
            Picker("مرتب‌سازی اشخاص", selectedOrder.name, orders.map { Choice(it.name, it.label) },
                { order = PersonOrder.valueOf(it) }, searchable = false)
            BalanceHeader(balances)
        },
        searchDetails = if (canSearchDetails) { query, field -> m.repo.searchPersonIds(work, query, field) } else null,
        showLedgerLink = true, order = selectedOrder, amounts = balances.amounts,
        onSms = if (canSearchDetails) { person -> smsPerson = person.id } else null)
    people.firstOrNull { it.id == selectedPerson }?.let { person ->
        PersonLedgerDialog(m, work, person, onReceipt = { direction ->
            selectedPerson = null
            m.begin(work, "receipt", direction, personId = person.id)
        }, onClose = { selectedPerson = null })
    }
    if (canSearchDetails) people.firstOrNull { it.id == smsPerson }?.let { person ->
        PersonSmsDialog(m, work, person, balances) { smsPerson = null }
    }
}

@Composable
internal fun PersonBalance(amount: String?, currency: String) {
    val sign = amount?.toBigDecimalOrNull()?.signum()
    val colors = MaterialTheme.colorScheme
    val label = when (sign) {
        1 -> "${amount.orEmpty().money()} $currency بدهکار"
        -1 -> "${amount.orEmpty().removePrefix("-").money()} $currency بستانکار"
        0 -> "۰ $currency · تسویه"
        else -> "مانده در دسترس نیست"
    }
    Text(label, style = MaterialTheme.typography.labelLarge, color = when (sign) {
        1 -> colors.error
        -1 -> colors.primary
        else -> colors.onSurfaceVariant
    })
}

@Composable
internal fun PersonPicker(selection: String, people: List<Reference>, onSelect: (String) -> Unit, onCreate: (() -> Unit)?,
    balances: PersonBalances? = null, currency: String = "") {
    var open by rememberSaveable { mutableStateOf(false) }
    val current = people.firstOrNull { it.id == selection }
    OutlinedCard(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        val colors = MaterialTheme.colorScheme
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.Outlined.Person, colors.primaryContainer, colors.onPrimaryContainer)
            Column(Modifier.weight(1f)) {
                if (current != null) Text("طرف‌حساب", style = MaterialTheme.typography.labelMedium)
                Text(current?.name ?: "انتخاب طرف‌حساب", style = MaterialTheme.typography.titleMedium)
                current?.data()?.string("detail")?.takeIf(String::isNotBlank)?.let {
                    Text(it.fa(), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (current != null && balances != null) {
                    if (balances.permitted) {
                        PersonBalance(balances.amount(current), currency)
                        if (balances.updated > 0) Text("مانده تا ${timestamp(balances.updated)}", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("مشاهدهٔ مانده به مجوز گزارش بدهکاران و بستانکاران نیاز دارد.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Icon(Icons.Outlined.KeyboardArrowDown, null)
        }
    }
    if (open) Dialog(onDismissRequest = { open = false },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { open = false }) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "بازگشت به فرم")
                    }
                    Text("انتخاب طرف‌حساب", style = MaterialTheme.typography.headlineSmall)
                }
                HorizontalDivider()
                PeopleList(people, selection, Modifier.widthIn(max = 640.dp).fillMaxWidth().weight(1f),
                    onCreate?.let { create -> { open = false; create() } },
                    { id -> onSelect(id); open = false },
                    balanceLabel = { if (balances?.permitted == true) PersonBalance(balances.amount(it), currency) },
                    directoryHeader = { if (balances != null) BalanceHeader(balances) })
            }
        }
    }
}

@Composable
internal fun PeopleList(
    people: List<Reference>, selection: String, modifier: Modifier, onCreate: (() -> Unit)?,
    onSelect: ((String) -> Unit)? = null,
    balanceLabel: @Composable (Reference) -> Unit = {},
    directoryHeader: @Composable () -> Unit = {},
    searchDetails: (suspend (String, String) -> Set<String>)? = null,
    showLedgerLink: Boolean = false,
    order: PersonOrder = PersonOrder.NAME,
    amounts: Map<String, String> = emptyMap(),
    onSms: ((Reference) -> Unit)? = null
) {
    var query by rememberSaveable { mutableStateOf("") }
    var field by rememberSaveable { mutableStateOf("all") }
    var createExplanation by rememberSaveable { mutableStateOf(false) }
    var remoteMatches by remember(query, field) { mutableStateOf(emptySet<String>()) }
    var searchStatus by remember(query, field) { mutableStateOf("") }
    LaunchedEffect(query, field, searchDetails != null) {
        val search = searchDetails ?: return@LaunchedEffect
        val term = query.trim()
        if (term.length < 2) return@LaunchedEffect
        delay(300)
        searchStatus = "در حال جستجو در تراز"
        try {
            remoteMatches = search(term, field)
            searchStatus = ""
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            searchStatus = "جستجو در اطلاعات ذخیره‌شدهٔ گوشی"
        }
    }
    val sorted = remember(people, selection, order, amounts) {
        val ids = people.mapTo(mutableSetOf()) { it.id }
        val selectedRemote = people.firstOrNull { it.id == selection }?.data()?.string("remoteId")
        val visible = people.filter { person ->
            val remote = person.data().string("remoteId")
            person.id == selection || (person.id != selectedRemote && (remote.isBlank() || remote !in ids))
        }
        orderPeople(visible, order, amounts)
    }
    val matches = remember(sorted, query, field, remoteMatches) {
        val tokens = query.split(Regex("\\s+")).map(String::searchKey).filter(String::isNotBlank)
        sorted.filter { person ->
            val details = person.data()
            val serverId = details.string("remoteId").ifBlank { person.id }
            val phoneDigits = query.ascii().filter { it in '0'..'9' }
            serverId in remoteMatches || tokens.isEmpty() || if (field == "all") {
                tokens.all { term -> person.matches(term) ||
                    listOf("mobile", "phone", "email", "nationalId", "address").any { details.string(it).searchKey().contains(term) } }
            } else {
                phoneDigits.isNotEmpty() && details.string(field).ascii().filter { it in '0'..'9' }.contains(phoneDigits)
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    Column(modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(if (searchDetails != null) "نام، کد، شماره تماس یا سایر مشخصات" else "جستجو بر اساس نام یا کد") },
            shape = MaterialTheme.shapes.medium,
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = if (query.isBlank()) null else {
                { IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Clear, "پاک کردن جستجو") } }
            }
        )
        if (searchDetails != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("all" to "همه", "mobile" to "موبایل", "phone" to "تلفن ثابت").forEach { (key, label) ->
                    FilterChip(selected = field == key, onClick = { field = key }, label = { Text(label) })
                }
            }
            if (searchStatus.isNotEmpty()) Text(searchStatus, style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${matches.size.toString().fa()} نفر", Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            FilledTonalButton(onClick = { if (onCreate != null) onCreate() else createExplanation = true }) {
                Text("ثبت شخص جدید")
            }
        }
        directoryHeader()
        if (matches.isEmpty()) Notice(if (query.isBlank()) "هنوز شخصی در فهرست نیست." else "شخصی با این مشخصات پیدا نشد.")
        // Start new searches at their first result.
        key(query, order) {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                items(matches, key = { it.id }) { person ->
                    val selected = person.id == selection
                    val content: @Composable () -> Unit = {
                        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            IconTile(Icons.Outlined.Person, colors.surfaceContainerHigh, colors.primary)
                            Column(Modifier.weight(1f)) {
                                Text(person.name, style = MaterialTheme.typography.titleMedium)
                                val details = person.data()
                                listOf(details.string("code"), details.string("detail")).filter(String::isNotBlank)
                                    .distinct().joinToString(" · ").takeIf(String::isNotBlank)?.let {
                                        Text(it.fa(), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                                    }
                                balanceLabel(person)
                            }
                            if (selected) Icon(Icons.Outlined.Check, "انتخاب‌شده", tint = colors.primary)
                            if (onSms != null) {
                                IconButton(onClick = { onSms(person) }) {
                                    Icon(Icons.Outlined.Email, "پیامک به ${person.name}", tint = colors.primary)
                                }
                            }
                            if (showLedgerLink) Icon(Icons.AutoMirrored.Outlined.ArrowForward, "گزارش معین")
                        }
                    }
                    val cardColors = CardDefaults.outlinedCardColors(
                        containerColor = if (selected) colors.primaryContainer else colors.surface
                    )
                    if (onSelect == null) OutlinedCard(colors = cardColors) { content() }
                    else OutlinedCard(onClick = { onSelect(person.id) }, colors = cardColors) { content() }
                }
            }
        }
    }
    if (createExplanation) {
        AlertDialog(onDismissRequest = { createExplanation = false }, title = { Text("ثبت شخص جدید") },
            text = { Text("برای ثبت شخص، مجوز «اشخاص» در تراز لازم است. پس از فعال شدن مجوز، از زبانهٔ اتصال اطلاعات کسب‌وکار را دوباره بارگیری کنید.") },
            confirmButton = { TextButton(onClick = { createExplanation = false }) { Text("بستن") } })
    }
}
