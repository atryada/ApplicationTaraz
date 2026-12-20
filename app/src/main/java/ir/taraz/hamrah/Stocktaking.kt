package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.LocalDate

internal data class StocktakeDirectory(
    val sessions: List<JSONObject>, val warehouses: Map<String, String>, val editable: Boolean
)

internal fun JSONObject.canViewStocktakes(): Boolean {
    val tab = "stocktaking"
    fun tabs(key: String) = optJSONArray(key)?.let { array -> List(array.length()) { array.optString(it) } }.orEmpty()
    if (!optBoolean("isActive", true) || tab in tabs("deniedTabs")) return false
    val role = string("role")
    if (role == "admin") return true
    val allowed = tabs("allowedTabs")
    return if (optBoolean("customPermissionsEnabled") || allowed.isNotEmpty()) tab in allowed
    else role in setOf("manager", "warehouseman", "accountant")
}

private val roundLabels = listOf("نوبت اول", "نوبت دوم", "نوبت سوم")
internal fun JSONObject.stocktakeCount(round: Int): String {
    val value = string("countRound$round")
    return if (round == 1 && string("countRound2").isBlank() && string("countRound3").isBlank()) {
        value.ifBlank { string("countedStock") }
    } else value
}

internal fun JSONObject.withStocktakeCount(round: Int, count: BigDecimal?, approve: Boolean): JSONObject {
    val result = JSONObject(toString()).put("countRound1", stocktakeCount(1).toBigDecimalOrNull() ?: JSONObject.NULL)
        .put("countRound$round", count ?: JSONObject.NULL).put("countedBoxes", JSONObject.NULL).put("countedUnits", JSONObject.NULL)
    val rounds = (1..3).map { result.string("countRound$it").toBigDecimalOrNull() }
    val previous = optInt("finalApprovedRound")
    val selected = when {
        approve && count != null -> round
        previous == round -> null
        rounds.getOrNull(previous - 1) != null -> previous
        else -> null
    }
    val finalCount = (if (selected == null) rounds.lastOrNull { it != null } else rounds[selected - 1])
    return result.put("finalApprovedRound", selected ?: JSONObject.NULL).put("countedStock", finalCount ?: JSONObject.NULL)
}

private fun JSONObject.stocktakeItems() = optJSONArray("items").objects().filter { it.isLegacyActive() || it.string("id").isBlank() }
private fun JSONObject.stocktakeProductId() = string("productId").ifBlank { string("product_id") }
private fun newStocktakeLine(product: JSONObject, balances: Map<String, BigDecimal>) =
    obj("productId" to product.string("id"), "productName" to product.string("name"),
        "unit" to product.string("unit").ifBlank { "عدد" },
        "secondaryUnit" to product.string("secondaryUnit").takeIf(String::isNotBlank),
        "unitRatio" to product.string("unitRatio").toBigDecimalOrNull(),
        "unitRatioDirection" to product.string("unitRatioDirection").takeIf(String::isNotBlank),
        "expectedStock" to (balances[product.string("id")] ?: BigDecimal.ZERO))
private fun JSONObject.labelDate() = string("date").let { value ->
    runCatching { jalali(LocalDate.parse(value.take(10))) }.getOrDefault(value.fa())
}

@Composable
internal fun StocktakingScreen(m: TarazModel, work: Workspace, modifier: Modifier) {
    var directory by remember(work.scope) { mutableStateOf<StocktakeDirectory?>(null) }
    var selected by remember(work.scope) { mutableStateOf<JSONObject?>(null) }
    var loading by remember { mutableStateOf(true) }
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    var query by rememberSaveable(work.scope) { mutableStateOf("") }
    LaunchedEffect(work.scope, attempt) {
        loading = true
        error = ""
        try {
            directory = m.repo.loadStocktakes(work)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is ApiFailure && e.code in listOf(401, 403)) directory = null
            error = e.localizedMessage.orEmpty().ifBlank { "فهرست انبارگردانی دریافت نشد." }
        } finally {
            loading = false
        }
    }
    val data = directory
    val sessions = data?.sessions.orEmpty().filter {
        listOf(it.string("id"), it.string("description"), data?.warehouses?.get(it.string("warehouseId")).orEmpty())
            .any { value -> query.searchKey() in value.searchKey() }
    }
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("انبارگردانی‌های فعال", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { attempt++ }, enabled = !loading && !m.busy) { Text("به‌روزرسانی") }
        }
        if (data != null) Field("جستجوی شماره، انبار یا شرح", query, { query = it })
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) Notice(error, error = true)
        if (!loading && error.isBlank() && sessions.isEmpty()) Notice(
            if (query.isBlank()) "انبارگردانی فعالی وجود ندارد." else "کاربرگی با این مشخصات پیدا نشد.")
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sessions, key = { it.string("id") }) { session ->
                val warehouse = data?.warehouses?.get(session.string("warehouseId")).orEmpty().ifBlank { session.string("warehouseId") }
                val lines = session.stocktakeItems()
                OutlinedCard(onClick = { selected = session }, enabled = !loading && error.isBlank(), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("کاربرگ ${session.string("id").fa()} · $warehouse", style = MaterialTheme.typography.titleMedium)
                        Text("${session.labelDate()} · ${if (session.string("status") == "pending") "در انتظار" else "در حال شمارش"}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("${lines.count { it.string("countedStock").isNotBlank() }.toString().fa()} از ${lines.size.toString().fa()} قلم شمارش شده")
                        if (session.string("description").isNotBlank()) Text(session.string("description"))
                    }
                }
            }
        }
    }
    selected?.let { session ->
        key(session.string("id")) {
            StocktakeEditor(m, work, session, data?.warehouses?.get(session.string("warehouseId")).orEmpty(),
                editable = data?.editable == true, onClose = { selected = null }, onSaved = { saved ->
                    val previous = directory
                    if (previous != null) directory = previous.copy(sessions = previous.sessions.mapNotNull {
                        when {
                            it.string("id") != saved.string("id") -> it
                            saved.string("status") == "applied" -> null
                            else -> saved
                        }
                    })
                    if (saved.string("status") == "applied") {
                        selected = null
                        m.note = "انبارگردانی اعمال و در تراز ثبت شد."
                    }
                }, onReload = {
                    selected = null
                    attempt++
                })
        }
    }
}

@Composable
private fun StocktakeEditor(m: TarazModel, work: Workspace, initial: JSONObject, warehouse: String, editable: Boolean,
    onClose: () -> Unit, onSaved: (JSONObject) -> Unit, onReload: () -> Unit) {
    var base by remember { mutableStateOf(initial) }
    var lines by remember { mutableStateOf(initial.stocktakeItems()) }
    var round by rememberSaveable { mutableIntStateOf(initial.optInt("countingTurn", 1).coerceIn(1, 3)) }
    var pending by remember { mutableStateOf<OperationConfirmation?>(null) }
    var editing by remember { mutableStateOf<JSONObject?>(null) }
    var products by remember { mutableStateOf<List<JSONObject>?>(null) }
    var balances by remember { mutableStateOf(emptyMap<String, BigDecimal>()) }
    var query by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var conflict by remember { mutableStateOf(false) }
    val changed = lines != base.stocktakeItems()
    val counted = lines.count { it.string("countedStock").isNotBlank() }
    val title = "کاربرگ ${base.string("id").fa()}"
    fun runEdit(action: suspend () -> Unit) = m.run {
        error = ""
        status = ""
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            conflict = e is ApiFailure && e.code == 409
            error = e.localizedMessage.orEmpty().ifBlank { "عملیات انبارگردانی کامل نشد." }
        }
    }
    fun loadProducts() = runEdit {
        val catalog = m.repo.stocktakeProducts(work)
        balances = m.repo.stocktakeBalances(work, base.string("warehouseId"))
        products = catalog
        val prefill = m.stocktakePrefill
        if (prefill != null) {
            val existing = lines.firstOrNull { it.stocktakeProductId() == prefill }
            val product = catalog.firstOrNull { it.string("id") == prefill }
            if (existing != null || product != null) {
                val line = existing ?: newStocktakeLine(requireNotNull(product), balances)
                    .also { lines = listOf(it) + lines }
                editing = line
                m.stocktakePrefill = null
            }
        }
    }
    LaunchedEffect(initial.string("id"), editable) {
        if (editable) loadProducts()
    }
    fun close(reload: Boolean = false) {
        if (m.busy) return
        val action = if (reload) onReload else onClose
        if (changed) pending = OperationConfirmation("خروج از کاربرگ",
            "تغییرات ذخیره‌نشدهٔ شمارش از دست می‌رود.", "خروج بدون ذخیره", onConfirm = action)
        else action()
    }
    fun save(apply: Boolean) {
        pending = OperationConfirmation(
            if (apply) "تأیید اعمال انبارگردانی" else "تأیید ذخیرهٔ شمارش",
            if (apply) "نتیجهٔ شمارش مبنای تعدیل موجودی و صدور اسناد تراز می‌شود. اقلام شمارش‌نشده اعمال نمی‌شوند."
            else "تغییرات این کاربرگ در تراز ذخیره می‌شود؛ موجودی انبار تغییر نمی‌کند.",
            if (apply) "اعمال و ثبت قطعی" else "تأیید ذخیره",
            listOf("کاربرگ" to title, "انبار" to warehouse, "اقلام شمارش‌شده" to counted.toString().fa())) {
            runEdit {
                val form = JSONObject(base.toString()).put("items", JSONArray(lines.map {
                    JSONObject(it.toString()).put("productId", it.stocktakeProductId())
                })).put("countingTurn", round)
                val saved = m.repo.writeStocktake(work, form, apply)
                base = saved
                lines = saved.stocktakeItems()
                status = "شمارش روی سرور ذخیره شد."
                onSaved(saved)
            }
        }
    }
    Dialog(onDismissRequest = { close() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 640.dp).fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = { close() }, enabled = !m.busy) { Text("بازگشت به فهرست") }
                    }
                    Text("${warehouse.ifBlank { base.string("warehouseId") }} · ${base.labelDate()} · ${counted.toString().fa()} قلم شمارش‌شده",
                        style = MaterialTheme.typography.bodyMedium)
                    if (m.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotBlank()) Notice(error, error = true)
                    if (status.isNotBlank()) Notice(status)
                    if (conflict) TextButton(onClick = { close(reload = true) }, enabled = !m.busy) { Text("بارگیری دوبارهٔ کاربرگ") }
                    if (editable) {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            roundLabels.forEachIndexed { index, label ->
                                SegmentedButton(round == index + 1, { round = index + 1 },
                                    SegmentedButtonDefaults.itemShape(index, roundLabels.size), enabled = !m.busy) { Text(label) }
                            }
                        }
                    }
                    Field("جستجو در اقلام کاربرگ", query, { query = it })
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val filtered = lines.filter { query.searchKey() in it.string("productName").searchKey() }
                        if (filtered.isEmpty()) item {
                            Notice(if (query.isBlank()) "کاربرگ هنوز کالایی ندارد." else "کالایی پیدا نشد.")
                        }
                        items(filtered, key = { it.stocktakeProductId() }) { line ->
                            val name = line.string("productName")
                            val unit = line.string("unit")
                            val count = line.stocktakeCount(round)
                            Panel {
                                SectionTitle(name.ifBlank { line.stocktakeProductId() })
                                Text("موجودی دفتری: ${line.string("expectedStock").money()} $unit".trimEnd())
                                Text("${roundLabels[round - 1]}: ${count.takeIf(String::isNotBlank)?.let { "${it.money()} $unit".trimEnd() } ?: "شمارش نشده"}")
                                Text("شمارش نهایی: ${line.string("countedStock").takeIf(String::isNotBlank)?.let { "${it.money()} $unit".trimEnd() } ?: "—"}",
                                    style = MaterialTheme.typography.labelLarge)
                                if (editable) Row {
                                    TextButton({ editing = line }, enabled = !m.busy) { Text("ویرایش شمارش") }
                                    TextButton(onClick = {
                                        pending = OperationConfirmation("حذف قلم", "این کالا پس از ذخیره از کاربرگ حذف می‌شود.",
                                            "حذف از کاربرگ", listOf("کالا" to name)) { lines = lines.filterNot { it === line } }
                                    }, enabled = !m.busy, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                                        Text("حذف")
                                    }
                                }
                            }
                        }
                    }
                    if (editable) {
                        if (products == null) TextButton(onClick = { loadProducts() }, enabled = !m.busy) { Text("بارگیری فهرست کالاها") }
                        else if (!m.busy) {
                            val used = lines.map { it.stocktakeProductId() }.toSet()
                            val available = products.orEmpty().filterNot { it.string("id") in used }
                            Picker("افزودن کالا", "", available.map {
                                Choice(it.string("id"), it.string("name"), listOf(it.string("code"), it.string("barcode"))
                                    .filter(String::isNotBlank).joinToString(" · "))
                            }, { productId ->
                                val product = available.first { it.string("id") == productId }
                                lines = listOf(newStocktakeLine(product, balances)) + lines
                                query = ""
                            })
                        }
                        Action("ذخیرهٔ شمارش", m.busy || !changed || conflict) { save(false) }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { save(true) }, enabled = !m.busy && !changed && !conflict && counted > 0) {
                                Text("اعمال انبارگردانی")
                            }
                            TextButton(onClick = {
                                pending = OperationConfirmation("تازه‌سازی موجودی دفتری",
                                    "شمارش قبلی فقط برای کالاهایی پاک می‌شود که موجودی دفتری آن‌ها تغییر کرده است.",
                                    "تأیید تازه‌سازی") {
                                    runEdit {
                                        balances = m.repo.stocktakeBalances(work, base.string("warehouseId"))
                                        lines = lines.map { line ->
                                            val value = balances[line.stocktakeProductId()] ?: BigDecimal.ZERO
                                            val expected = line.string("expectedStock").toBigDecimalOrNull()
                                            if (expected != null && value.compareTo(expected) == 0) line
                                            else JSONObject(line.toString()).put("expectedStock", value).apply {
                                                for (field in listOf("countedStock", "countRound1", "countRound2", "countRound3",
                                                    "finalApprovedRound", "countedBoxes", "countedUnits")) put(field, JSONObject.NULL)
                                            }
                                        }
                                        conflict = false
                                        status = "موجودی دفتری تازه شد."
                                    }
                                }
                            }, enabled = !m.busy && lines.isNotEmpty()) { Text("تازه‌سازی موجودی دفتری") }
                        }
                    }
                }
            }
        }
    }
    editing?.let { line ->
        var amount by remember(line, round) { mutableStateOf(line.stocktakeCount(round)) }
        var approved by remember(line, round) { mutableStateOf(line.optInt("finalApprovedRound") == round) }
        val parsed = amount.decimal()
        AlertDialog(onDismissRequest = { editing = null }, title = { Text(line.string("productName")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("${roundLabels[round - 1]} · ${line.string("unit")}", amount, { amount = it }, KeyboardType.Decimal, ltr = true)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(approved, { approved = it }, enabled = parsed != null)
                        Text("این نوبت مبنای شمارش نهایی باشد")
                    }
                }
            }, confirmButton = {
                TextButton(enabled = amount.isBlank() || parsed != null, onClick = {
                    lines = lines.map { if (it === line) it.withStocktakeCount(round, parsed, approved) else it }
                    editing = null
                }) { Text("درج در کاربرگ") }
            }, dismissButton = { TextButton({ editing = null }) { Text("انصراف") } })
    }
    OperationConfirmationDialog(pending, { pending = null }, enabled = !m.busy)
}
