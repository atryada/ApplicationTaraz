package ir.taraz.hamrah

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.time.LocalDate

@Composable
internal fun Home(m: TarazModel, work: Workspace, refs: List<Reference>, docs: List<Document>, queue: List<Outbox>) {
    val colors = MaterialTheme.colorScheme
    val today = LocalDate.now()
    val balances = rememberPersonBalances(m, work)
    val amounts = balances.amounts.values.mapNotNull { it.toBigDecimalOrNull() }
    val debt = amounts.filter { it.signum() > 0 }.fold(BigDecimal.ZERO, BigDecimal::add)
    val credit = amounts.filter { it.signum() < 0 }.fold(BigDecimal.ZERO, BigDecimal::add).abs()
    val checkRefs = refs.filter { it.kind == "check_cache_issued" }
    val checkDate = checkRefs.firstOrNull { it.id.isEmpty() }?.data()?.optLong("downloaded") ?: 0L
    val activeChecks = checkRefs.filter { it.id.isNotEmpty() }.map { cachedCheckRow(it.data()) }
        .filter { CheckStatusTab.forStatus(it.status) == CheckStatusTab.ACTIVE }
    val due = sortChecksByDueDate(activeChecks.filter { it.dueWarning(today) != null }, true)
    val overdue = due.count { it.date?.isBefore(today) == true }
    val pending = queue.count { it.state in listOf("QUEUED", "SENDING") }
    val review = queue.count { it.state == "REVIEW" }

    Box(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge)
        .background(Brush.linearGradient(listOf(Color(0xFF111F37), Color(0xFF233F63))))) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("کسب‌وکار فعال", color = Color(0xFF9DE4D9), style = MaterialTheme.typography.labelLarge)
            Text(work.name, color = Color.White, style = MaterialTheme.typography.headlineMedium)
            Text(jalali(today) + "  ·  " + work.currency, color = Color(0xFFD7E2F3), style = MaterialTheme.typography.bodyMedium)
            HorizontalDivider(color = Color.White.copy(alpha = .22f))
            Text("آخرین بارگیری: ${timestamp(work.downloaded)}", color = Color(0xFFD7E2F3), style = MaterialTheme.typography.labelMedium)
        }
    }

    if (balances.permitted) {
        Panel {
            SectionTitle("وضعیت حساب اشخاص")
            if (balances.updated > 0L) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SummaryMetric("مطالبات", "${debt.toPlainString().money()} ${work.currency}", colors.primaryContainer, colors.onPrimaryContainer, Modifier.weight(1f))
                    SummaryMetric("بدهی‌ها", "${credit.toPlainString().money()} ${work.currency}", colors.secondaryContainer, colors.onSecondaryContainer, Modifier.weight(1f))
                }
            }
            BalanceHeader(balances)
        }
    }

    Panel {
        SectionTitle("سررسید چک‌های پرداختنی")
        if (checkDate <= 0L) Text("هنوز فهرست چک دریافت نشده یا دسترسی آن فعال نیست.", color = colors.onSurfaceVariant)
        else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SummaryMetric("سررسید گذشته", overdue.toString().fa(), colors.errorContainer, colors.onErrorContainer, Modifier.weight(1f))
                SummaryMetric("امروز تا ۷ روز آینده", (due.size - overdue).toString().fa(), colors.tertiaryContainer, colors.onTertiaryContainer, Modifier.weight(1f))
            }
            due.take(3).forEach { check ->
                HorizontalDivider(color = colors.outlineVariant)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(check.party.ifBlank { "چک ${check.number.fa()}" }, style = MaterialTheme.typography.titleSmall)
                        Text(check.dueWarning(today).orEmpty(), style = MaterialTheme.typography.labelMedium, color = colors.error)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("${check.amount.money()} ${check.currency}", style = MaterialTheme.typography.labelLarge)
                        Text(check.formattedDate, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            Text("آخرین دریافت: ${timestamp(checkDate)}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
    }

    Panel {
        SectionTitle("وضعیت عملیات این دستگاه")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SummaryMetric("در انتظار ارسال", pending.toString().fa(), colors.primaryContainer, colors.onPrimaryContainer, Modifier.weight(1f))
            SummaryMetric("نیازمند بررسی", review.toString().fa(), colors.tertiaryContainer, colors.onTertiaryContainer, Modifier.weight(1f))
        }
        Text("${queue.count { it.state == "ACK" }.toString().fa()} تأییدشده · ${docs.count { it.kind == "invoice" && it.remoteId == null }.toString().fa()} فاکتور محلی",
            style = MaterialTheme.typography.bodyMedium)
        Text(if (work.lastSync > 0) "آخرین تأیید ارسال: ${timestamp(work.lastSync)}" else "هنوز ارسالی تأیید نشده است.",
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
        if (queue.isNotEmpty()) {
            HorizontalDivider()
            Text("آخرین عملیات", style = MaterialTheme.typography.titleSmall)
            queue.take(3).forEach { task ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(documentLabel(task), style = MaterialTheme.typography.bodyMedium)
                        Text(timestamp(task.created), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                    Text(stateLabel(task.state), style = MaterialTheme.typography.labelMedium,
                        color = if (task.state == "REVIEW") colors.error else colors.primary)
                }
            }
        }
    }
    if (work.referenceNotice.isNotBlank() && m.note != work.referenceNotice) {
        Notice(work.referenceNotice)
    }
}

@Composable
private fun SummaryMetric(label: String, value: String, container: Color, foreground: Color, modifier: Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.medium, color = container, contentColor = foreground) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text(value, style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
internal fun OperationsMenu(m: TarazModel, work: Workspace) {
    SectionTitle("فروش و امور مالی")
    Panel {
        MenuEntry("فروش سریع", Icons.Outlined.ShoppingCart, !m.busy && work.permits("canCreateSaleInvoice")) {
            m.begin(work, "invoice", "sale", quickSale = true)
        }
        HorizontalDivider()
        MenuEntry("ثبت دریافت", Icons.Outlined.KeyboardArrowDown, !m.busy && work.permits("canCreateReceiveReceipt")) { m.begin(work, "receipt", "receive") }
        HorizontalDivider()
        MenuEntry("ثبت پرداخت", Icons.Outlined.KeyboardArrowUp, !m.busy && work.permits("canCreatePayReceipt")) { m.begin(work, "receipt", "pay") }
        HorizontalDivider()
        MenuEntry("فاکتورها", Icons.Outlined.Create, !m.busy) { m.go("invoices") }
        HorizontalDivider()
        MenuEntry("چک‌های پرداختنی و دریافتنی", Icons.Outlined.DateRange, !m.busy) { m.go("checks") }
    }
    SectionTitle("اطلاعات پایه و انبار")
    Panel {
        MenuEntry("اشخاص و گردش حساب", Icons.Outlined.Person, !m.busy) { m.go("people") }
        if (work.permits("canManageProducts") || work.permits("canCreateSaleInvoice") || work.permits("canQuickPriceInquiry")) {
            HorizontalDivider()
            MenuEntry("کالاها", Icons.Outlined.ShoppingCart, !m.busy) { m.go("products") }
            if (work.permits("canManageProducts")) {
                HorizontalDivider()
                MenuEntry("ثبت سریع قیمت فروش", Icons.Outlined.Edit, !m.busy) { m.go("prices") }
            }
        }
        HorizontalDivider()
        MenuEntry("انبارگردانی", Icons.Outlined.Check, !m.busy) { m.go("stocktaking") }
    }
    SectionTitle("اتصال و تنظیمات")
    Panel {
        MenuEntry("اتصال و صف ارسال", Icons.AutoMirrored.Outlined.List, !m.busy) { m.go("queue") }
        HorizontalDivider()
        MenuEntry("تعویض سرور / فضای کار", Icons.Outlined.Settings, !m.busy) {
            m.address = work.origin
            m.allowHttp = work.origin.startsWith("http://")
            m.go("connect")
        }
        HorizontalDivider()
        MenuEntry("به‌روزرسانی برنامه", Icons.Outlined.Refresh, !m.busy) { m.go("updates") }
        HorizontalDivider()
        MenuEntry("یادآوری بدهکاران", Icons.Outlined.DateRange, !m.busy) { m.go("debt-reminders") }
    }
}

@Composable
private fun MenuEntry(label: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onClick, enabled = enabled, color = colors.surface, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            IconTile(icon, colors.primaryContainer, colors.onPrimaryContainer)
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                color = if (enabled) colors.onSurface else colors.onSurfaceVariant)
            Icon(Icons.AutoMirrored.Outlined.ArrowForward, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun IconTile(icon: ImageVector, container: Color, color: Color) {
    Box(Modifier.size(38.dp).clip(CircleShape).background(container), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(21.dp), tint = color)
    }
}
