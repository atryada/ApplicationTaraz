package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.first
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

internal fun quickSaleTotal(lines: List<JSONObject>): BigDecimal? {
    var total = BigDecimal.ZERO
    for (line in lines) {
        val quantity = line.string("quantity").decimal()?.takeIf { it.signum() > 0 } ?: return null
        val price = line.string("unitPrice").decimal() ?: return null
        val discount = line.string("discountPercent").decimal()?.takeIf { it <= BigDecimal(100) } ?: return null
        val tax = line.string("taxPercent").decimal()?.takeIf { it <= BigDecimal(100) } ?: return null
        total += quantity * price * (BigDecimal.ONE - discount.movePointLeft(2)) *
            (BigDecimal.ONE + tax.movePointLeft(2))
    }
    return total.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros()
}

private fun catalogSalePrice(data: JSONObject, unit: JSONObject): String? {
    val base = data.string("salePrice").toBigDecimalOrNull() ?: BigDecimal.ZERO
    val factor = unit.string("factor").toBigDecimalOrNull()?.takeIf { it.signum() > 0 } ?: return null
    return (if (factor.compareTo(BigDecimal.ONE) == 0) base else (base * factor).setScale(2, RoundingMode.HALF_UP))
        .stripTrailingZeros().toPlainString().takeIf { it.decimal() != null }
}

internal fun JSONObject.withSaleItems(lines: List<JSONObject>): JSONObject =
    JSONObject(toString()).put("items", JSONArray(lines))

internal fun JSONObject.changeSaleUnit(product: JSONObject, name: String): JSONObject {
    val oldName = string("selectedUnit")
    if (name == oldName) return this
    val units = product.units()
    val next = units.firstOrNull { it.string("name") == name } ?: return this
    val previous = units.firstOrNull { it.string("name") == oldName }
    val previousFactor = previous?.string("factor")?.toBigDecimalOrNull()
    val nextFactor = next.string("factor").toBigDecimalOrNull()
    val currentPrice = string("unitPrice").decimal()
    val defaultPrice = previous?.let { catalogSalePrice(product, it)?.decimal() }
    val price = when {
        currentPrice == null || previousFactor == null || nextFactor == null || previousFactor.signum() <= 0 ||
            (defaultPrice != null && currentPrice.compareTo(defaultPrice) == 0) -> catalogSalePrice(product, next)
        else -> (currentPrice * nextFactor).divide(previousFactor, MathContext.DECIMAL128)
            .setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString().takeIf { it.decimal() != null }
    }
    return JSONObject(toString()).put("selectedUnit", name).put("unitPrice", price.orEmpty())
}

internal fun addQuickSaleItem(form: JSONObject, reference: Reference, unitName: String? = null): JSONObject {
    val product = reference.data()
    val unit = product.units().firstOrNull { unitName == null || it.string("name") == unitName } ?: return form
    val name = unit.string("name").takeIf(String::isNotBlank) ?: return form
    val price = catalogSalePrice(product, unit) ?: return form
    val tax = product.string("taxPercent").ifBlank { "0" }
    val lines = form.optJSONArray("items").objects().toMutableList()
    val index = standardSaleLine(lines, reference.id, name, price, tax)
    if (index < 0) lines.add(obj("productId" to reference.id, "selectedUnit" to name, "quantity" to "1",
        "unitPrice" to price, "discountPercent" to "0", "taxPercent" to tax))
    else {
        val line = JSONObject(lines[index].toString())
        val next = (line.string("quantity").decimal()!! + BigDecimal.ONE).toPlainString()
        if (next.decimal() == null) return form
        lines[index] = line.put("quantity", next)
    }
    return form.withSaleItems(lines)
}

private fun standardSaleLine(lines: List<JSONObject>, productId: String, unit: String, price: String?, tax: String): Int {
    val priceValue = price?.decimal() ?: return -1
    val taxValue = tax.decimal() ?: return -1
    return lines.indexOfLast { item ->
        item.string("productId") == productId && item.string("selectedUnit") == unit &&
            item.string("unitPrice").decimal()?.compareTo(priceValue) == 0 &&
            item.string("discountPercent").decimal()?.signum() == 0 &&
            item.string("taxPercent").decimal()?.compareTo(taxValue) == 0 &&
            item.string("quantity").decimal()?.signum() == 1
    }
}

@Composable
internal fun SaleProductPicker(
    m: TarazModel, work: Workspace, form: JSONObject, refs: List<Reference>, update: (JSONObject) -> Unit, primary: Boolean
) {
    var open by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var creating by rememberSaveable { mutableStateOf(false) }
    var pendingRemoval by remember { mutableStateOf<OperationConfirmation?>(null) }
    val focus = LocalFocusManager.current
    Action("افزودن کالا", m.busy, secondary = !primary) {
        focus.clearFocus()
        query = ""
        open = true
    }
    if (!open) return
    fun add(reference: Reference, unit: String? = null) {
        val current = m.editor?.fields ?: form
        val changed = addQuickSaleItem(current, reference, unit)
        if (changed !== current) update(changed)
    }
    if (creating) {
        QuickProductDialog(m, work, forInvoice = true, onClose = { creating = false }) { reference ->
            add(reference)
            query = reference.name
            creating = false
        }
        return
    }
    val catalog = remember(refs) {
        refs.filter { it.kind == "products" }.map(::SaleCatalogItem)
    }
    val matches = remember(catalog, query) {
        val terms = query.trim().split(Regex("\\s+")).map(String::searchKey).filter(String::isNotEmpty)
        val exact = query.searchKey()
        catalog.filter { product -> terms.all { term -> product.keys.any { term in it } } }
            .sortedBy { product -> when {
                exact.isEmpty() -> 0
                product.keys.drop(1).contains(exact) -> 0
                product.keys.first().startsWith(exact) -> 1
                else -> 2
            } }
    }
    val lines = remember(form) { form.optJSONArray("items").objects() }
    val selected = remember(lines) { lines.groupBy { it.string("productId") } }
    fun decrease(product: SaleCatalogItem, unit: SaleCatalogUnit) {
        val current = m.editor?.fields ?: form
        val rows = current.optJSONArray("items").objects().toMutableList()
        val standard = standardSaleLine(rows, product.reference.id, unit.name, unit.price, product.tax)
        val index = if (standard >= 0) standard else rows.indexOfLast {
            it.string("productId") == product.reference.id && it.string("selectedUnit") == unit.name &&
                it.string("quantity").decimal()?.signum() == 1
        }
        val line = rows.getOrNull(index) ?: return
        val count = line.string("quantity").decimal() ?: return
        if (count > BigDecimal.ONE) {
            rows[index] = JSONObject(line.toString()).put("quantity", (count - BigDecimal.ONE).toPlainString())
            update(current.withSaleItems(rows))
        } else {
            pendingRemoval = OperationConfirmation("تأیید حذف ردیف",
                "با کم‌کردن تعداد، این ردیف از پیش‌نویس فاکتور حذف می‌شود.", "حذف ردیف",
                listOf("کالا" to product.reference.name, "واحد" to unit.name)) {
                rows.removeAt(index)
                update(current.withSaleItems(rows))
            }
        }
    }
    Dialog(onDismissRequest = { open = false }, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false
    )) {
        val pickerFocus = LocalFocusManager.current
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { open = false }) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, "بازگشت به اقلام فاکتور")
                        }
                        Text("انتخاب کالا", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        if (work.permits("canManageProducts")) {
                            TextButton(onClick = { creating = true }, enabled = !m.busy) { Text("کالای جدید") }
                        }
                    }
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        singleLine = true, label = { Text("نام کالا، کد یا بارکد") },
                        leadingIcon = { Icon(Icons.Outlined.Search, null) },
                        trailingIcon = if (query.isBlank()) null else {
                            { IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Clear, "پاک کردن جستجو") } }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { pickerFocus.clearFocus() }),
                        shape = MaterialTheme.shapes.medium)
                    BarcodeScanButton { query = it }
                    key(query) {
                        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(16.dp, 4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (matches.isEmpty()) item {
                                Notice(if (catalog.isEmpty()) "فهرست کالا در دسترس نیست." else "کالایی پیدا نشد.",
                                    Modifier.padding(vertical = 8.dp))
                            }
                            items(matches, key = { it.reference.id }) { product ->
                                SaleCatalogRow(product, work.currency, selected[product.reference.id].orEmpty(),
                                    enabled = !m.busy, onAdd = { add(product.reference, it.name) },
                                    onDecrease = { decrease(product, it) })
                            }
                        }
                    }
                    HorizontalDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Action("بازگشت به فاکتور · ${lines.size.toString().fa()} ردیف", m.busy) { open = false }
                    }
                }
            }
        }
    }
    OperationConfirmationDialog(pendingRemoval, { pendingRemoval = null }, enabled = !m.busy)
}

private data class SaleCatalogUnit(val name: String, val price: String?, val main: Boolean)

private class SaleCatalogItem(val reference: Reference) {
    private val data = reference.data()
    val code = data.string("code")
    val barcode = data.string("barcode")
    val tax = data.string("taxPercent").ifBlank { "0" }
    val units = data.units().mapIndexedNotNull { index, unit ->
        unit.string("name").takeIf(String::isNotBlank)?.let { SaleCatalogUnit(it, catalogSalePrice(data, unit), index == 0) }
    }.distinctBy { it.name }
    val keys = listOf(reference.name, code, barcode).map(String::searchKey)
}

@Composable
private fun SaleCatalogRow(product: SaleCatalogItem, currency: String, lines: List<JSONObject>, enabled: Boolean,
    onAdd: (SaleCatalogUnit) -> Unit, onDecrease: (SaleCatalogUnit) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val selected = lines.isNotEmpty()
    OutlinedCard(Modifier.fillMaxWidth(), colors = CardDefaults.outlinedCardColors(
        containerColor = if (selected) colors.secondaryContainer else colors.surface
    )) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(product.reference.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (selected) Text("✓ در فاکتور", color = colors.onSecondaryContainer, style = MaterialTheme.typography.labelMedium)
            }
            val identifiers = listOfNotNull(product.code.takeIf(String::isNotBlank)?.let { "کد: ${it.fa()}" },
                product.barcode.takeIf(String::isNotBlank)?.let { "بارکد: ${it.fa()}" })
            if (identifiers.isNotEmpty()) Text(identifiers.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
            if (product.units.isEmpty()) Text("واحد فروش در دسترس نیست.", style = MaterialTheme.typography.bodySmall)
            for (unit in product.units) {
                val count = lines.filter { it.string("selectedUnit") == unit.name }
                    .fold(BigDecimal.ZERO) { total, line -> total + (line.string("quantity").decimal() ?: BigDecimal.ZERO) }
                HorizontalDivider(color = colors.outlineVariant)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("${if (unit.main) "واحد اصلی" else "واحد فرعی"}: ${unit.name}",
                            style = MaterialTheme.typography.labelLarge)
                        Text(unit.price?.let { "${it.money()} $currency" } ?: "قیمت نامعتبر",
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    if (count.signum() == 0) {
                        FilledTonalButton(onClick = { onAdd(unit) }, enabled = enabled && unit.price != null,
                            modifier = Modifier.semantics { contentDescription = "افزودن ${unit.name}" }) { Text("افزودن") }
                    } else {
                        SaleQuantityControls(count.stripTrailingZeros().toPlainString().fa(), unit.name,
                            enabled && unit.price != null, enabled, { onAdd(unit) }, { onDecrease(unit) })
                    }
                }
            }
        }
    }
}

@Composable
internal fun SaleQuantityControls(quantity: String, unit: String, canIncrease: Boolean, canDecrease: Boolean,
    onIncrease: () -> Unit, onDecrease: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onDecrease, enabled = canDecrease,
            modifier = Modifier.semantics { contentDescription = "کاهش تعداد $unit".trimEnd() }) {
            Text("−", style = MaterialTheme.typography.titleLarge)
        }
        Text(quantity, style = MaterialTheme.typography.titleMedium)
        IconButton(onClick = onIncrease, enabled = canIncrease,
            modifier = Modifier.semantics { contentDescription = "افزایش تعداد $unit".trimEnd() }) {
            Text("+", style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
internal fun ProductDirectory(m: TarazModel, work: Workspace, refs: List<Reference>, modifier: Modifier) {
    var query by rememberSaveable(work.scope) { mutableStateOf("") }
    var creating by rememberSaveable(work.scope) { mutableStateOf(false) }
    var inquiry by remember(work.scope) { mutableStateOf<Reference?>(null) }
    val catalog = remember(refs) { refs.filter { it.kind == "products" }.map(::SaleCatalogItem).sortedBy { it.reference.name } }
    val filtered = remember(query, catalog) {
        val terms = query.trim().split(Regex("\\s+")).map(String::searchKey).filter(String::isNotEmpty)
        catalog.filter { product -> terms.all { term -> product.keys.any { term in it } } }
    }
    Column(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(top = 12.dp), singleLine = true,
            label = { Text("نام، کد یا بارکد کالا") }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = if (query.isBlank()) null else {
                { IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Clear, "پاک کردن جستجو") } }
            }, shape = MaterialTheme.shapes.medium)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${filtered.size.toString().fa()} کالا", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            BarcodeScanButton { code ->
                query = code
                m.note = ""
                inquiry = catalog.firstOrNull { it.barcode.searchKey() == code.searchKey() }?.reference
                if (inquiry == null) m.run {
                    m.repo.refreshSaleCatalog(work)
                    inquiry = m.repo.dao.references(work.scope).first().firstOrNull {
                        it.kind == "products" && it.data().string("barcode").searchKey() == code.searchKey()
                    }
                    if (inquiry == null) m.note = "کالایی با این بارکد یافت نشد."
                }
            }
            TextButton(onClick = { m.run { m.repo.refreshSaleCatalog(work); m.note = "فهرست کالاها به‌روز شد." } },
                enabled = !m.busy) { Text("به‌روزرسانی فهرست") }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (filtered.isEmpty()) item {
                Notice(if (query.isBlank()) "هنوز کالایی در فهرست نیست." else "کالایی با این مشخصات پیدا نشد.")
            }
            items(filtered, key = { it.reference.id }) { product ->
                Panel {
                    SectionTitle(product.reference.name)
                    val metadata = product.reference.data()
                    val classification = listOf(
                        when (metadata.string("type")) { "service" -> "خدمات"; "product" -> "کالای فیزیکی"; else -> "" },
                        metadata.string("category")
                    ).filter(String::isNotBlank).joinToString(" · ")
                    if (classification.isNotBlank()) Text(classification, style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val identifiers = listOfNotNull(product.code.takeIf(String::isNotBlank)?.let { "کد: ${it.fa()}" },
                        product.barcode.takeIf(String::isNotBlank)?.let { "بارکد: ${it.fa()}" })
                    if (identifiers.isNotEmpty()) Text(identifiers.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
                    for (unit in product.units) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("${if (unit.main) "واحد اصلی" else "واحد فرعی"}: ${unit.name}", Modifier.weight(1f))
                            if (unit.price != null) Text("${unit.price.money()} ${work.currency}".trimEnd(),
                                style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    Action("استعلام قیمت، موجودی و گردش", m.busy, secondary = true) { m.note = ""; inquiry = product.reference }
                }
            }
        }
        if (work.permits("canManageProducts")) {
            Action("ثبت کالای جدید", m.busy) { creating = true }
            Spacer(Modifier.height(2.dp))
        }
    }
    inquiry?.let { ProductInquiryDialog(m, work, it) { inquiry = null } }
    if (creating) QuickProductDialog(m, work, forInvoice = false, onClose = { creating = false }) {
        query = it.name
        creating = false
        m.note = "کالا در تراز ثبت شد."
    }
}

@Composable
private fun QuickProductDialog(m: TarazModel, work: Workspace, forInvoice: Boolean, onClose: () -> Unit, onCreated: (Reference) -> Unit) {
    val id = rememberSaveable { "p-mobile-" + operationId() }
    var name by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var barcode by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf("product") }
    var categoryId by rememberSaveable { mutableStateOf("") }
    var mainChoice by rememberSaveable { mutableStateOf("عدد") }
    var mainCustom by rememberSaveable { mutableStateOf("") }
    var secondaryChoice by rememberSaveable { mutableStateOf("") }
    var secondaryCustom by rememberSaveable { mutableStateOf("") }
    var ratio by rememberSaveable { mutableStateOf("") }
    var direction by rememberSaveable { mutableStateOf("secondary_to_main") }
    var price by rememberSaveable { mutableStateOf("") }
    var categories by remember(work.scope) { mutableStateOf(emptyList<Choice>()) }
    var categoryError by remember { mutableStateOf("") }
    var categoryAttempt by remember { mutableIntStateOf(0) }
    var categoriesLoading by remember { mutableStateOf(true) }
    val refs by remember(work.scope) { m.repo.dao.references(work.scope) }.collectAsState(emptyList())
    val units = remember(refs) {
        (listOf("عدد", "کارتن", "بسته", "کیلوگرم", "گرم", "متر", "سانتی‌متر", "لیتر", "شاخه", "رول", "جفت", "ساعت", "نفر") +
            refs.filter { it.kind == "products" }.flatMap { it.data().units().map { unit -> unit.string("name") } })
            .filter(String::isNotBlank).distinctBy(String::searchKey).map { Choice(it, it) } + Choice("__custom", "واحد دیگر")
    }
    val unit = if (mainChoice == "__custom") mainCustom.trim() else mainChoice
    val secondary = if (secondaryChoice == "__custom") secondaryCustom.trim() else secondaryChoice
    val factor = if (secondary.isBlank()) java.math.BigDecimal.ONE else ratio.decimal()
    LaunchedEffect(work.scope, categoryAttempt) {
        categoriesLoading = true
        categoryError = ""
        try {
            categories = m.repo.productCategories(work)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            categoryError = "دریافت گروه‌های کالا انجام نشد."
        } finally { categoriesLoading = false }
    }
    var pending by remember { mutableStateOf<OperationConfirmation?>(null) }
    AlertDialog(onDismissRequest = { if (!m.busy) onClose() }, title = { Text("ثبت کالای جدید") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("نام کالا", name, { name = it })
                Field("کد کالا", code, { code = it })
                Field("بارکد (اختیاری)", barcode, { barcode = it }, ltr = true)
                SectionTitle("نوع و دسته‌بندی")
                Picker("نوع کالا یا خدمت", type, listOf(Choice("product", "کالای فیزیکی"), Choice("service", "خدمات")), { type = it }, searchable = false)
                if (categoriesLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                Picker("گروه کالا", categoryId, listOf(Choice("", "بدون گروه (عمومی)")) + categories, { categoryId = it })
                if (categoryError.isNotBlank()) {
                    Notice(categoryError, error = true)
                    TextButton(onClick = { categoryAttempt++ }) { Text("بارگیری دوبارهٔ گروه‌ها") }
                }
                SectionTitle("واحدهای شمارش")
                Picker("واحد اصلی", mainChoice, units, { mainChoice = it })
                if (mainChoice == "__custom") Field("نام واحد اصلی", mainCustom, { mainCustom = it })
                Picker("واحد فرعی", secondaryChoice, listOf(Choice("", "بدون واحد فرعی")) + units, { secondaryChoice = it })
                if (secondaryChoice == "__custom") Field("نام واحد فرعی", secondaryCustom, { secondaryCustom = it })
                if (secondaryChoice.isNotBlank()) {
                    Field("ضریب تبدیل", ratio, { ratio = it }, KeyboardType.Decimal, ltr = true)
                    Picker("جهت تبدیل", direction, listOf(
                        Choice("secondary_to_main", "هر ۱ $secondary = ضریب × $unit"),
                        Choice("main_to_secondary", "هر ۱ $unit = ضریب × $secondary")
                    ), { direction = it }, searchable = false)
                }
                Field(if (work.currency.isBlank()) "قیمت فروش" else "قیمت فروش (${work.currency})",
                    price, { price = it }, KeyboardType.Decimal, ltr = true)
                if (m.note.isNotBlank()) Notice(m.note, error = true)
            }
        },
        confirmButton = {
            val value = price.decimal()
            TextButton(enabled = !m.busy && name.isNotBlank() && code.isNotBlank() && unit.isNotBlank() && value != null &&
                (secondaryChoice.isBlank() || (secondary.isNotBlank() && secondary.searchKey() != unit.searchKey() && factor?.signum() == 1)) &&
                (categoryId.isBlank() || categories.any { it.id == categoryId }),
                onClick = {
                    val body = obj("id" to id, "name" to name.trim(), "code" to code.trim().ascii(),
                        "barcode" to barcode.trim().ascii(), "unit" to unit, "salePrice" to value,
                        "type" to type, "categoryId" to categoryId, "secondaryUnit" to secondary,
                        "unitRatio" to factor, "unitRatioDirection" to direction)
                    pending = OperationConfirmation("تأیید ثبت کالا",
                        if (forInvoice) "کالا با موجودی اولیهٔ صفر در تراز ثبت و سپس به فاکتور افزوده می‌شود. اتصال به سرور لازم است."
                        else "کالا با موجودی اولیهٔ صفر در تراز ثبت می‌شود. اتصال به سرور لازم است.",
                        "تأیید ثبت کالا در تراز", listOf("نام" to name, "کد" to code, "واحد" to unit,
                            "نوع" to if (type == "service") "خدمات" else "کالا",
                            "گروه" to (categories.firstOrNull { it.id == categoryId }?.label ?: "عمومی"),
                            "واحد فرعی" to secondary,
                            "ضریب تبدیل" to if (secondary.isBlank()) "" else ratio.fa(),
                            "قیمت فروش" to "${price.money()} ${work.currency}")) {
                        m.run { onCreated(m.repo.createSaleProduct(work, body)) }
                    }
                }) { Text("مرور و ثبت کالا") }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !m.busy) { Text("انصراف") } })
    OperationConfirmationDialog(pending, { pending = null }, enabled = !m.busy)
}

