package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import java.time.LocalDate

private val monthNames = listOf("فروردین", "اردیبهشت", "خرداد", "تیر", "مرداد", "شهریور",
    "مهر", "آبان", "آذر", "دی", "بهمن", "اسفند")
private const val firstSupportedMonth = 1200 * 12
private const val lastSupportedMonth = 1600 * 12 + 11

private fun monthIndex(date: LocalDate): Int {
    val parts = jalali(date).ascii().split("/")
    return parts[0].toInt() * 12 + parts[1].toInt() - 1
}

private fun firstDay(index: Int): LocalDate = "${index / 12}/${index % 12 + 1}/1".gregorian()

@Composable
internal fun PersianDateField(value: String, work: Workspace, requiredOpenPeriod: Boolean, onChange: (String) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val periods = remember(work.periods) { work.financialPeriods() }
    val current = remember(value) { runCatching { value.gregorian() }.getOrNull() }
    OutlinedCard(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val colors = MaterialTheme.colorScheme
            IconTile(Icons.Outlined.DateRange, colors.primaryContainer, colors.onPrimaryContainer)
            Column(Modifier.weight(1f)) {
                Text("تاریخ شمسی", style = MaterialTheme.typography.labelLarge)
                Text(value.ifBlank { "انتخاب تاریخ" }.fa(), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
    if (open) {
        var manual by rememberSaveable { mutableStateOf(false) }
        var typed by rememberSaveable { mutableStateOf(value) }
        var error by rememberSaveable { mutableStateOf("") }
        val today = LocalDate.now()
        val restricted = requiredOpenPeriod || periods.isNotEmpty()
        fun allowed(date: LocalDate) = !restricted || periods.any { date.toString() in it }
        val fallback = periods.mapNotNull { runCatching { LocalDate.parse(it.endInclusive) }.getOrNull() }.maxOrNull()
        var month by rememberSaveable {
            mutableIntStateOf(monthIndex(current?.takeIf(::allowed) ?: today.takeIf(::allowed) ?: fallback ?: today)
                .coerceIn(firstSupportedMonth, lastSupportedMonth))
        }
        val start = remember(month) { firstDay(month) }
        val offset = (start.dayOfWeek.value + 1) % 7
        val days = remember(month) { jalaliMonthLength(month / 12, month % 12 + 1) }
        val monthLabel = "${monthNames[month % 12]} ${(month / 12).toString().fa()}"
        val colors = MaterialTheme.colorScheme
        if (manual) {
            AlertDialog(onDismissRequest = { open = false }, title = { Text("ورود تاریخ شمسی") }, text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("سال/ماه/روز", typed, { typed = it; error = "" }, ltr = true)
                    if (error.isNotBlank()) Text(error, color = colors.error)
                }
            }, confirmButton = {
                TextButton(onClick = {
                    val date = runCatching { typed.gregorian() }.getOrNull()
                    when {
                        date == null -> error = "تاریخ شمسی معتبر وارد کنید."
                        !allowed(date) -> error = "تاریخ باید در دورهٔ مالی باز باشد."
                        else -> { onChange(jalali(date)); open = false }
                    }
                }) { Text("تأیید تاریخ") }
            }, dismissButton = { TextButton(onClick = { manual = false }) { Text("تقویم") } })
            return
        }
        AlertDialog(onDismissRequest = { open = false }, title = { Text("انتخاب تاریخ شمسی") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { month-- }, enabled = month > firstSupportedMonth) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "ماه قبل")
                    }
                    Text(monthLabel, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    IconButton(onClick = { month++ }, enabled = month < lastSupportedMonth) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowForward, "ماه بعد")
                    }
                }
                Row(Modifier.fillMaxWidth()) {
                    listOf("ش", "ی", "د", "س", "چ", "پ", "ج").forEach {
                        Box(Modifier.weight(1f).heightIn(min = 32.dp), contentAlignment = Alignment.Center) {
                            Text(it, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        }
                    }
                }
                repeat((offset + days + 6) / 7) { week ->
                    Row(Modifier.fillMaxWidth()) {
                        repeat(7) { column ->
                            val day = week * 7 + column - offset + 1
                            if (day !in 1..days) Spacer(Modifier.weight(1f))
                            else {
                                val date = start.plusDays((day - 1).toLong())
                                val selected = date == current
                                val enabled = allowed(date)
                                Surface(Modifier.weight(1f), shape = CircleShape,
                                    color = if (selected) colors.primary else androidx.compose.ui.graphics.Color.Transparent) {
                                    Box(Modifier.heightIn(min = 44.dp)
                                        .semantics { contentDescription = "${day.toString().fa()} $monthLabel" }
                                        .selectable(selected, enabled = enabled, role = Role.Button) {
                                            onChange(jalali(date))
                                            open = false
                                        }, contentAlignment = Alignment.Center) {
                                        Text(day.toString().fa(), style = MaterialTheme.typography.labelLarge, color = when {
                                            selected -> colors.onPrimary
                                            enabled -> colors.onSurface
                                            else -> colors.onSurfaceVariant.copy(alpha = .55f)
                                        })
                                    }
                                }
                            }
                        }
                    }
                }
                if (restricted) Text(if (periods.isEmpty()) "دورهٔ مالی باز در دسترس نیست."
                    else "روزهای خارج از دورهٔ مالی باز غیرفعال‌اند.",
                    Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { manual = true }) { Text("ورود دستی تاریخ") }
            }
        }, confirmButton = {
            TextButton(onClick = { onChange(jalali(today)); open = false }, enabled = allowed(today)) { Text("امروز") }
        }, dismissButton = { TextButton(onClick = { open = false }) { Text("بستن") } })
    }
}

internal fun String.money(): String {
    val amount = ascii().replace("٬", "").replace(",", "").toBigDecimalOrNull() ?: return fa()
    val parts = amount.stripTrailingZeros().toPlainString().split(".", limit = 2)
    val whole = parts[0].removePrefix("-").reversed().chunked(3).joinToString("٬").reversed()
        .let { if (amount.signum() < 0) "-$it" else it }
    return (whole + (parts.getOrNull(1)?.let { "٫$it" } ?: "")).fa()
}

internal fun rialEquivalent(amount: String, currency: String): String? {
    if (currency.searchKey() !in setOf("تومان", "تومن", "irt", "toman")) return null
    val value = amount.decimal() ?: amount.ascii().toBigDecimalOrNull() ?: return null
    return "${value.movePointRight(1).toPlainString().money()} ریال"
}

private object MoneyVisualTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val original = text.text.ascii()
        if (!original.matches(Regex("[0-9]*(\\.[0-9]*)?"))) {
            return TransformedText(text, OffsetMapping.Identity)
        }
        val wholeLength = original.indexOf('.').let { if (it < 0) original.length else it }
        val positions = IntArray(original.length + 1)
        val formatted = buildString {
            original.forEachIndexed { index, char ->
                if (index in 1 until wholeLength && (wholeLength - index) % 3 == 0) append('٬')
                positions[index] = length
                append(if (char == '.') '٫' else char)
            }
            positions[original.length] = length
        }.fa()
        return TransformedText(AnnotatedString(formatted), object : OffsetMapping {
            override fun originalToTransformed(offset: Int) = positions[offset]
            override fun transformedToOriginal(offset: Int): Int {
                val index = positions.binarySearch(offset)
                return if (index >= 0) index else -index - 1
            }
        })
    }
}

@Composable
internal fun ReceiptAmountField(value: String, currency: String, label: String = "مبلغ", onChange: (String) -> Unit) {
    val equivalent = rialEquivalent(value, currency)
    OutlinedTextField(value = value.ascii().replace("٬", "").replace(",", ""),
        onValueChange = { onChange(it.ascii().replace("٬", "").replace(",", "")) },
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        label = { Text("$label ($currency)") }, shape = MaterialTheme.shapes.medium,
        textStyle = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        visualTransformation = MoneyVisualTransformation,
        supportingText = equivalent?.let { label -> { Text("معادل $label") } })
}
