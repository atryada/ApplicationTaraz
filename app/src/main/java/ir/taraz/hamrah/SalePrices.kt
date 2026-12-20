package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.math.BigDecimal

internal data class SalePriceChange(val scope: String, val id: String, val productId: String, val price: BigDecimal, val body: String)

@Composable
internal fun SalePricesScreen(m: TarazModel, work: Workspace, refs: List<Reference>, modifier: Modifier) {
    var query by rememberSaveable(work.scope) { mutableStateOf("") }
    var selected by remember(work.scope) { mutableStateOf<Reference?>(null) }
    var price by rememberSaveable(work.scope, selected?.id) { mutableStateOf("") }
    var prepared by remember(work.scope, selected?.id) { mutableStateOf<SalePriceChange?>(null) }
    var pending by remember { mutableStateOf<OperationConfirmation?>(null) }
    val products = remember(refs, query) {
        refs.filter { it.kind == "products" && it.matches(query) }.sortedBy { it.name }
    }

    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Panel {
            Text("تاریخ ثبت: ${jalali()}", style = MaterialTheme.typography.titleMedium)
            Text("قیمت واحد اصلی کالا را ثبت کنید. قیمت فعلی و تاریخچه در تراز به‌روز می‌شوند.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Field("جستجوی نام، کد یا بارکد کالا", query, { query = it }, leadingIcon = { Icon(Icons.Outlined.Search, null) })
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${products.size.toString().fa()} کالا", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            BarcodeScanButton { query = it }
            TextButton(onClick = { m.run { m.repo.refreshSaleCatalog(work) } }, enabled = !m.busy) { Text("به‌روزرسانی فهرست") }
        }
        if (!work.permits("canManageProducts")) Notice("مجوز مدیریت کالا در دسترس نیست.")
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (products.isEmpty()) item { Notice("کالا یافت نشد.") }
            items(products, key = { it.id }) { product ->
                val data = product.data()
                OutlinedCard(onClick = { m.note = ""; selected = product }, enabled = !m.busy && work.permits("canManageProducts"),
                    modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(product.name, style = MaterialTheme.typography.titleMedium)
                            Text(data.string("code").fa(), style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("${data.string("salePrice").money()} ${work.currency}", style = MaterialTheme.typography.titleSmall)
                            Text("ثبت قیمت", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
    }

    selected?.let { product ->
        val parsed = price.decimal()?.takeIf { it.signum() > 0 }
        AlertDialog(onDismissRequest = { if (!m.busy) selected = null }, title = { Text(product.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("قیمت فعلی: ${product.data().string("salePrice").money()} ${work.currency}")
                    Text("واحد اصلی: ${product.data().units().firstOrNull()?.string("name").orEmpty()}")
                    Text("تاریخ: ${jalali()}")
                    if (prepared == null) ReceiptAmountField(price, work.currency, "قیمت فروش جدید") { price = it }
                    else Text("قیمت در انتظار تأیید: ${prepared!!.price.toPlainString().money()} ${work.currency}")
                    if (m.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (m.note.isNotBlank()) Notice(m.note, error = true)
                }
            }, confirmButton = {
                TextButton(enabled = !m.busy && (parsed != null || prepared != null), onClick = {
                    val amount = prepared?.price ?: requireNotNull(parsed)
                    pending = OperationConfirmation("تأیید قیمت فروش",
                        "قیمت فروش کالا و تاریخچهٔ آن در تراز ثبت می‌شود.",
                        "تأیید ثبت قیمت", listOf("کالا" to product.name, "قیمت جدید" to "${amount.toPlainString().money()} ${work.currency}")) {
                        m.run {
                            val change = prepared ?: m.repo.prepareSalePriceChange(work, product, amount).also { prepared = it }
                            m.repo.submitSalePriceChange(work, change)
                            selected = null
                            m.note = "قیمت و تاریخچهٔ کالا در تراز ثبت شد."
                        }
                    }
                }) { Text(if (prepared == null) "مرور و ثبت" else "بررسی دوبارهٔ ثبت") }
            }, dismissButton = {
                TextButton({ selected = null }, enabled = !m.busy) { Text("بستن") }
            })
    }
    OperationConfirmationDialog(pending, { pending = null }, enabled = !m.busy)
}
