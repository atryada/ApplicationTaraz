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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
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

internal fun addQuickSaleItem(form: JSONObject, reference: Reference): JSONObject {
    val product = reference.data()
    val unit = product.units().firstOrNull()?.string("name").orEmpty()
    val price = (product.string("salePrice").decimal() ?: BigDecimal.ZERO).toPlainString()
    val tax = product.string("taxPercent").ifBlank { "0" }
    val lines = form.optJSONArray("items").objects().toMutableList()
    val index = lines.indexOfFirst { item ->
        item.string("productId") == reference.id && item.string("selectedUnit") == unit &&
            item.string("unitPrice").decimal()?.compareTo(price.toBigDecimal()) == 0 &&
            item.string("discountPercent").decimal()?.signum() == 0 &&
            item.string("taxPercent").decimal()?.compareTo(tax.toBigDecimalOrNull() ?: BigDecimal.ZERO) == 0 &&
            item.string("quantity").decimal()?.signum() == 1
    }
    if (index < 0) lines.add(obj("productId" to reference.id, "selectedUnit" to unit, "quantity" to "1",
        "unitPrice" to price, "discountPercent" to "0", "taxPercent" to tax))
    else {
        val line = JSONObject(lines[index].toString())
        val next = (line.string("quantity").decimal()!! + BigDecimal.ONE).toPlainString()
        if (next.decimal() == null) return form
        lines[index] = line.put("quantity", next)
    }
    return JSONObject(form.toString()).put("items", JSONArray(lines))
}

@Composable
internal fun SaleProductPicker(
    m: TarazModel, work: Workspace, form: JSONObject, refs: List<Reference>, update: (JSONObject) -> Unit, primary: Boolean
) {
    var open by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var creating by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    Action("افزودن کالا", m.busy, secondary = !primary) {
        focus.clearFocus()
        query = ""
        open = true
    }
    if (!open) return
    fun add(reference: Reference) = update(addQuickSaleItem(m.editor?.fields ?: form, reference))
    if (creating) {
        QuickProductDialog(m, work, onClose = { creating = false }) { reference ->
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
    val selected = remember(lines) {
        lines.groupBy { it.string("productId") }.mapValues { (_, rows) ->
            rows.groupBy { it.string("selectedUnit") }.map { (unit, sameUnit) ->
                val count = sameUnit.fold(BigDecimal.ZERO) { total, line ->
                    total + (line.string("quantity").decimal() ?: BigDecimal.ZERO)
                }
                "${count.stripTrailingZeros().toPlainString().fa()} $unit"
            }.joinToString("، ")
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
                    key(query) {
                        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(horizontal = 16.dp)) {
                            if (matches.isEmpty()) item {
                                Notice(if (catalog.isEmpty()) "فهرست کالا در دسترس نیست." else "کالایی پیدا نشد.",
                                    Modifier.padding(vertical = 8.dp))
                            }
                            items(matches, key = { it.reference.id }) { product ->
                                SaleCatalogRow(product, work.currency, selected[product.reference.id], enabled = !m.busy) {
                                    add(product.reference)
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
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
}

private class SaleCatalogItem(val reference: Reference) {
    private val data = reference.data()
    val code = data.string("code")
    val barcode = data.string("barcode")
    val unit = data.units().firstOrNull()?.string("name").orEmpty()
    val price = data.string("salePrice").ifBlank { "0" }
    val keys = listOf(reference.name, code, barcode).map(String::searchKey)
}

@Composable
private fun SaleCatalogRow(product: SaleCatalogItem, currency: String, selected: String?, enabled: Boolean, onAdd: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onAdd, enabled = enabled, color = colors.background) {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(product.reference.name, style = MaterialTheme.typography.titleMedium)
                val identifiers = listOfNotNull(product.code.takeIf(String::isNotBlank)?.let { "کد: ${it.fa()}" },
                    product.barcode.takeIf(String::isNotBlank)?.let { "بارکد: ${it.fa()}" })
                if (identifiers.isNotEmpty()) Text(identifiers.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
                Text("${product.price.money()} $currency${product.unit.takeIf(String::isNotBlank)?.let { " / $it" }.orEmpty()}",
                    style = MaterialTheme.typography.bodyMedium)
                if (selected != null) Text("در فاکتور: $selected", color = colors.primary, style = MaterialTheme.typography.labelMedium)
            }
            Surface(shape = MaterialTheme.shapes.medium, color = colors.secondaryContainer) {
                Text("+ افزودن", Modifier.padding(horizontal = 12.dp, vertical = 10.dp), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun QuickProductDialog(m: TarazModel, work: Workspace, onClose: () -> Unit, onCreated: (Reference) -> Unit) {
    val id = rememberSaveable { "p-mobile-" + operationId() }
    var name by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var barcode by rememberSaveable { mutableStateOf("") }
    var unit by rememberSaveable { mutableStateOf("عدد") }
    var price by rememberSaveable { mutableStateOf("") }
    var pending by remember { mutableStateOf<OperationConfirmation?>(null) }
    AlertDialog(onDismissRequest = { if (!m.busy) onClose() }, title = { Text("ثبت کالای جدید") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("نام کالا", name, { name = it })
                Field("کد کالا", code, { code = it })
                Field("بارکد (اختیاری)", barcode, { barcode = it }, ltr = true)
                Field("واحد", unit, { unit = it })
                Field("قیمت فروش (${work.currency})", price, { price = it }, KeyboardType.Decimal, ltr = true)
                if (m.note.isNotBlank()) Notice(m.note, error = true)
            }
        },
        confirmButton = {
            val value = price.decimal()
            TextButton(enabled = !m.busy && name.isNotBlank() && code.isNotBlank() && unit.isNotBlank() && value != null,
                onClick = {
                    val body = obj("id" to id, "name" to name.trim(), "code" to code.trim().ascii(),
                        "barcode" to barcode.trim().ascii(), "unit" to unit.trim(), "salePrice" to value)
                    pending = OperationConfirmation("تأیید ثبت کالا",
                        "کالا با موجودی اولیهٔ صفر در تراز ثبت و سپس به پیش‌نویس افزوده می‌شود. اتصال به سرور لازم است.",
                        "تأیید ثبت کالا در تراز", listOf("نام" to name, "کد" to code, "واحد" to unit,
                            "قیمت فروش" to "${price.money()} ${work.currency}")) {
                        m.run { onCreated(m.repo.createSaleProduct(work, body)) }
                    }
                }) { Text("مرور و ثبت کالا") }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !m.busy) { Text("انصراف") } })
    OperationConfirmationDialog(pending, { pending = null }, enabled = !m.busy)
}

