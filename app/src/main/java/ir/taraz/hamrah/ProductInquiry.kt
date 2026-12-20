package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.math.BigDecimal

internal data class ProductInquiry(val product: JSONObject, val currency: String, val warehouses: List<Choice>, val stocks: List<JSONObject>,
    val history: List<JSONObject>?, val canMove: Boolean, val canCount: Boolean, val canViewPurchase: Boolean)

internal fun JSONObject.allowedPage(page: String, roles: Set<String>): Boolean {
    fun tabs(key: String) = optJSONArray(key)?.let { array -> List(array.length()) { array.optString(it) } }.orEmpty()
    if (!optBoolean("isActive", true) || page in tabs("deniedTabs")) return false
    if (string("role") == "admin") return true
    val allowed = tabs("allowedTabs")
    return if (optBoolean("customPermissionsEnabled") || allowed.isNotEmpty()) page in allowed else string("role") in roles
}

@Composable
internal fun ProductInquiryDialog(m: TarazModel, work: Workspace, selected: Reference, onClose: () -> Unit) {
    var details by remember { mutableStateOf<ProductInquiry?>(null) }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var attempt by remember { mutableIntStateOf(0) }
    var movement by remember { mutableStateOf<String?>(null) }
    var historyLimit by remember(selected.id) { mutableIntStateOf(30) }
    LaunchedEffect(selected.id, attempt) {
        loading = true
        error = ""
        try { details = m.repo.loadProductInquiry(work, selected.id) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { details = null; error = e.localizedMessage.orEmpty().ifBlank { "استعلام انجام نشد." } }
        finally { loading = false }
    }
    AlertDialog(onDismissRequest = { if (!m.busy) onClose() }, title = { Text(selected.name) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotBlank()) Notice(error, error = true)
            if (m.note.isNotBlank()) Notice(m.note)
            details?.let { info ->
                val product = info.product
                fun displayPrice(value: String) = if (value.isBlank()) "ثبت نشده" else "${value.money()} ${info.currency}"
                Text("قیمت فروش: ${displayPrice(product.string("salePrice").ifBlank { product.string("price") })}")
                if (info.canViewPurchase) Text("قیمت خرید: ${displayPrice(product.string("purchasePrice").ifBlank { product.string("buyPrice") })}")
                HorizontalDivider()
                SectionTitle("موجودی انبار")
                if (info.stocks.isEmpty()) Text("ردیف موجودی در دسترس نیست.")
                info.stocks.forEach { row ->
                    val warehouse = info.warehouses.firstOrNull { it.id == row.string("warehouseId") }?.label ?: row.string("warehouseId")
                    Text(warehouse, style = MaterialTheme.typography.titleSmall)
                    Text("فیزیکی: ${row.string("physicalStock").money()} · رزرو: ${row.string("reservedStock").money()} · قابل فروش: ${row.string("availableStock").money()}")
                }
                if (info.canMove) {
                    Action("ثبت ورود کالا", m.busy) { movement = "warehouse_receipt" }
                    Action("ثبت خروج کالا", m.busy, secondary = true) { movement = "warehouse_remittance" }
                }
                if (info.canCount) Action("ثبت شمارش در کاربرگ انبارگردانی", m.busy, secondary = true) {
                    onClose()
                    m.stocktakePrefill = selected.id
                    m.go("stocktaking")
                }
                info.history?.let { history ->
                    HorizontalDivider()
                    SectionTitle("گردش کالا")
                    if (history.isEmpty()) Text("گردشی ثبت نشده است.")
                    history.take(historyLimit).forEach { row ->
                        val incoming = row.string("type") == "in"
                        val date = accountingDate(row.string("date"))?.let(::jalali) ?: row.string("date").fa()
                        Text("${if (incoming) "ورود" else "خروج"} · ${row.string("quantity").money()} · $date",
                            color = if (incoming) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error)
                        Text("${row.string("description")} · مانده: ${row.string("stockAfter").money()}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (history.size > historyLimit) TextButton(onClick = { historyLimit += 30 }) { Text("گردش‌های بیشتر") }
                }
            }
        }
    }, confirmButton = { TextButton({ attempt++ }, enabled = !loading && !m.busy) { Text("استعلام دوباره") } },
        dismissButton = { TextButton(onClose, enabled = !m.busy) { Text("بستن") } })
    val direction = movement
    val info = details
    if (direction != null && info != null) WarehouseMovementDialog(m, work, selected, info, direction, { movement = null }) {
        movement = null
        attempt++
    }
}

@Composable
private fun WarehouseMovementDialog(m: TarazModel, work: Workspace, selected: Reference, info: ProductInquiry,
    direction: String, onClose: () -> Unit, onSaved: () -> Unit) {
    val id = remember { operationId() }
    var warehouse by remember { mutableStateOf(info.warehouses.singleOrNull()?.id.orEmpty()) }
    var amount by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var prepared by remember { mutableStateOf<JSONObject?>(null) }
    var pending by remember { mutableStateOf<OperationConfirmation?>(null) }
    val entering = direction == "warehouse_receipt"
    val title = if (entering) "رسید ورود" else "حواله خروج"
    val quantity = amount.decimal()?.takeIf { it.signum() > 0 }
    AlertDialog(onDismissRequest = { if (!m.busy) onClose() }, title = { Text(title) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(selected.name)
            Text("تاریخ: ${jalali()}")
            if (prepared == null) {
                Picker("انبار", warehouse, info.warehouses, { warehouse = it })
                Field("تعداد (${info.product.string("unit")})", amount, { amount = it }, KeyboardType.Decimal, ltr = true)
                Field("شرح", note, { note = it })
            } else Text("درخواست قبلی آمادهٔ بررسی است.")
            if (m.note.isNotBlank()) Notice(m.note)
        }
    }, confirmButton = {
        TextButton(enabled = !m.busy && (prepared != null || warehouse.isNotBlank() && quantity != null), onClick = {
            pending = OperationConfirmation("تأیید $title", "موجودی انبار با تأیید سند در تراز تغییر می‌کند.",
                "تأیید و ثبت", listOf("کالا" to selected.name, "تعداد" to amount.fa())) {
                m.run {
                    val doc = prepared ?: obj("id" to id, "type" to direction, "invoiceNumber" to "MOB-$id",
                        "date" to java.time.LocalDate.now().toString(), "warehouseId" to warehouse,
                        "description" to note, "status" to "draft", "isDraft" to true, "version" to 1,
                        "totalAmount" to 0, "items" to org.json.JSONArray(listOf(obj("id" to "$id-1",
                            "productId" to selected.id, "productName" to selected.name, "warehouseId" to warehouse,
                            "quantity" to quantity, "baseQuantity" to quantity, "selectedUnit" to info.product.string("unit"),
                            "unitPrice" to BigDecimal.ZERO, "totalPrice" to BigDecimal.ZERO)))).also { prepared = it }
                    m.repo.postWarehouseMovement(work, doc)
                    m.note = "$title در تراز تأیید شد."
                    onSaved()
                }
            }
        }) { Text("مرور و ثبت") }
    }, dismissButton = { TextButton(onClose, enabled = !m.busy) { Text("انصراف") } })
    OperationConfirmationDialog(pending, { pending = null }, enabled = !m.busy)
}
