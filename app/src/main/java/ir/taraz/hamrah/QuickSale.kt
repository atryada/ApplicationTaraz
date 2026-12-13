package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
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
    val price = (product.string("salePrice").toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO).toPlainString()
    val tax = product.string("taxPercent").ifBlank { "0" }
    val lines = form.optJSONArray("items").objects().toMutableList()
    val index = lines.indexOfFirst { item ->
        item.string("productId") == reference.id && item.string("selectedUnit") == unit &&
            item.string("unitPrice").decimal()?.compareTo(price.toBigDecimal()) == 0 &&
            item.string("discountPercent").decimal()?.signum() == 0 &&
            item.string("taxPercent").decimal()?.compareTo(tax.toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO) == 0 &&
            item.string("quantity").decimal() != null
    }
    if (index < 0) lines.add(obj("productId" to reference.id, "selectedUnit" to unit, "quantity" to "1",
        "unitPrice" to price, "discountPercent" to "0", "taxPercent" to tax))
    else {
        val line = JSONObject(lines[index].toString())
        lines[index] = line.put("quantity", (line.string("quantity").decimal()!! + java.math.BigDecimal.ONE).toPlainString())
    }
    return JSONObject(form.toString()).put("items", JSONArray(lines))
}

@Composable
internal fun QuickSaleCatalog(m: TarazModel, work: Workspace, form: JSONObject, refs: List<Reference>, update: (JSONObject) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var creating by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(true) }
    val catalog = remember(refs) {
        refs.filter { it.kind == "products" }.map { reference ->
            val data = reference.data()
            reference to listOf(reference.name, data.string("code"), data.string("barcode")).map(String::searchKey)
        }
    }
    val matches = remember(catalog, query) {
        val terms = query.trim().split(Regex("\\s+")).map(String::searchKey).filter(String::isNotEmpty)
        val exact = query.searchKey()
        catalog.filter { (_, keys) -> terms.all { term -> keys.any { term in it } } }
            .sortedBy { (_, keys) -> when {
                exact.isEmpty() -> 0
                keys.drop(1).contains(exact) -> 0
                keys[0].startsWith(exact) -> 1
                else -> 2
            } }
    }
    val limit = if (query.isBlank()) 4 else 12
    val selectedCounts = remember(form) { form.optJSONArray("items").objects().groupBy { it.string("productId") } }
    Panel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("افزودن سریع کالا", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (work.permits("canManageProducts")) {
                TextButton(onClick = { creating = true }, enabled = !m.busy) { Text("کالای جدید") }
            }
        }
        if (!expanded) {
            Action("جستجو و افزودن کالا", m.busy, secondary = true) { expanded = true }
        } else {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("نام کالا، کد یا بارکد") }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = if (query.isBlank()) null else {
                    { IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Clear, "پاک کردن جستجو") } }
                }, shape = MaterialTheme.shapes.medium)
            if (matches.isEmpty()) Text(if (catalog.isEmpty()) "فهرست کالا در دسترس نیست." else "کالایی پیدا نشد.")
            matches.take(limit).forEach { (product, _) ->
                val details = product.data()
                val price = details.string("salePrice").ifBlank { "0" }
                TextButton(onClick = { update(addQuickSaleItem(m.editor?.fields ?: form, product)) },
                    modifier = Modifier.fillMaxWidth(), enabled = !m.busy) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(product.name)
                            val code = details.string("code")
                            if (code.isNotBlank()) Text(code.fa(), style = MaterialTheme.typography.bodySmall)
                            selectedCounts[product.id]?.let { items ->
                                val count = items.fold(java.math.BigDecimal.ZERO) { result, item ->
                                    result + (item.string("quantity").decimal() ?: java.math.BigDecimal.ZERO)
                                }
                                Text("${count.toPlainString().fa()} در پیش‌نویس", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Text("${price.money()} ${work.currency}", style = MaterialTheme.typography.bodySmall)
                        Text("+", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
            if (matches.size > limit) Text("برای نتیجهٔ دقیق‌تر، نام یا کد را جستجو کنید.",
                style = MaterialTheme.typography.bodySmall)
            if (selectedCounts.isNotEmpty()) TextButton(onClick = { expanded = false }) { Text("بستن فهرست کالا") }
        }
    }
    if (creating) QuickProductDialog(m, work, onClose = { creating = false }) { reference ->
        update(addQuickSaleItem(m.editor?.fields ?: form, reference))
        query = ""
        creating = false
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

