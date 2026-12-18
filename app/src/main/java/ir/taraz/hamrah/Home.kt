package ir.taraz.hamrah

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.Create
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

@Composable
internal fun Home(m: TarazModel, work: Workspace, queue: List<Outbox>) {
    val colors = MaterialTheme.colorScheme
    val accent = Color(0xFF9DE4D9)
    val quiet = Color(0xFFD7E2F3)
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Box(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge)
        .background(Brush.linearGradient(listOf(Color(0xFF111F37), Color(0xFF233F63))))) {
        Canvas(Modifier.matchParentSize()) {
            val center = Offset(size.width * if (isRtl) .08f else .92f, size.height * .2f)
            for (scale in listOf(.44f, .60f, .76f)) {
                drawCircle(accent.copy(alpha = .14f), size.height * scale, center, style = Stroke(1.2.dp.toPx()))
            }
        }
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("کسب‌وکار فعال", color = accent, style = MaterialTheme.typography.labelLarge)
            Text(work.name, color = Color.White, style = MaterialTheme.typography.headlineMedium)
            if (work.currency.isNotEmpty()) {
                HorizontalDivider(color = Color.White.copy(alpha = .22f))
                Text("ارز پایه · ${work.currency}", color = quiet, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    Action("فروش سریع", m.busy || !work.permits("canCreateSaleInvoice")) {
        m.begin(work, "invoice", "sale", quickSale = true)
    }
    SectionTitle("عملیات")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val twoColumns = maxWidth >= 300.dp && LocalDensity.current.fontScale <= 1.3f
        val receive: @Composable (Modifier) -> Unit = {
            OperationTile("ثبت دریافت", Icons.Outlined.KeyboardArrowDown, colors.primaryContainer, colors.onPrimaryContainer,
                m.busy, work.permits("canCreateReceiveReceipt"), it) { m.begin(work, "receipt", "receive") }
        }
        val pay: @Composable (Modifier) -> Unit = {
            OperationTile("ثبت پرداخت", Icons.Outlined.KeyboardArrowUp, colors.tertiaryContainer, colors.onTertiaryContainer,
                m.busy, work.permits("canCreatePayReceipt"), it) { m.begin(work, "receipt", "pay") }
        }
        val draft: @Composable (Modifier) -> Unit = {
            OperationTile("فاکتورها", Icons.Outlined.Create, colors.secondaryContainer, colors.onSecondaryContainer,
                m.busy, true, it) { m.go("invoices") }
        }
        val person: @Composable (Modifier) -> Unit = {
            OperationTile("اشخاص", Icons.Outlined.Person, colors.primaryContainer, colors.onPrimaryContainer,
                m.busy, true, it) { m.go("people") }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (twoColumns) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    receive(Modifier.weight(1f))
                    pay(Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    draft(Modifier.weight(1f))
                    person(Modifier.weight(1f))
                }
            } else {
                receive(Modifier.fillMaxWidth())
                pay(Modifier.fillMaxWidth())
                draft(Modifier.fillMaxWidth())
                person(Modifier.fillMaxWidth())
            }
        }
    }

    if (work.permits("canManageProducts") || work.permits("canCreateSaleInvoice")) {
        Action("کالاها", m.busy, secondary = true) { m.go("products") }
    }
    Action("انبارگردانی", m.busy, secondary = true) { m.go("stocktaking") }

    Action("چک‌های پرداختنی و دریافتنی", m.busy, secondary = true) { m.go("checks") }
    Action("تعویض سرور / فضای کار", m.busy, secondary = true) {
        m.address = work.origin
        m.allowHttp = work.origin.startsWith("http://")
        m.go("connect")
    }
    val pending = queue.count { it.state in listOf("QUEUED", "SENDING", "REVIEW") }
    val review = queue.count { it.state == "REVIEW" }
    OutlinedCard(
        onClick = { m.go("queue") }, enabled = !m.busy, modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large, colors = CardDefaults.outlinedCardColors(containerColor = colors.surface),
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            IconTile(Icons.AutoMirrored.Outlined.List, colors.surfaceContainer, colors.primary)
            Column(Modifier.weight(1f)) {
                Text("اتصال و صف ارسال", style = MaterialTheme.typography.titleMedium)
                val summary = when {
                    review > 0 -> "${review.toString().fa()} مورد نیازمند بررسی"
                    pending > 0 -> "${pending.toString().fa()} مورد در انتظار ارسال"
                    else -> "صف خالی است"
                }
                Text(summary, style = MaterialTheme.typography.bodySmall,
                    color = if (review > 0) colors.error else colors.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Outlined.ArrowForward, null, tint = colors.primary, modifier = Modifier.size(20.dp))
        }
    }
    if (work.referenceNotice.isNotBlank() && m.note != work.referenceNotice) {
        Text(work.referenceNotice, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun OperationTile(
    title: String, icon: ImageVector, container: Color, foreground: Color, busy: Boolean,
    permitted: Boolean, modifier: Modifier, onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    OutlinedCard(
        onClick = onClick, enabled = !busy && permitted, modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.outlinedCardColors(containerColor = colors.surface, disabledContainerColor = colors.surfaceContainer),
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 105.dp).padding(horizontal = 13.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            IconTile(icon, if (permitted) container else colors.surfaceVariant,
                if (permitted) foreground else colors.onSurfaceVariant)
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (!permitted) Text("بدون مجوز", style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun IconTile(icon: ImageVector, container: Color, color: Color) {
    Box(Modifier.size(38.dp).clip(CircleShape).background(container), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(21.dp), tint = color)
    }
}

