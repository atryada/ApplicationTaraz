package ir.taraz.hamrah

import android.Manifest
import android.app.Notification
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.TimePickerDialog
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

private const val CHANNEL = "debt-reminders"
private const val PREFS = "debt-reminders"
internal fun clearDebtReminderNotification(context: Context) =
    context.getSystemService(NotificationManager::class.java).cancel(7101)

internal data class DebtReminderSettings(val enabled: Boolean, val times: Set<String>, val generation: Long)

internal fun debtReminderSettings(context: Context): DebtReminderSettings {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    return DebtReminderSettings(prefs.getBoolean("enabled", false),
        prefs.getStringSet("times", setOf("10:00", "16:00")).orEmpty().toSet(), prefs.getLong("generation", 0))
}

internal fun nextDebtReminder(now: ZonedDateTime, time: LocalTime): ZonedDateTime {
    val today = now.toLocalDate().atTime(time).atZone(now.zone)
    return if (today.isAfter(now)) today else now.toLocalDate().plusDays(1).atTime(time).atZone(now.zone)
}

internal fun scheduleDebtReminders(context: Context) {
    val settings = debtReminderSettings(context)
    if (!settings.enabled) return
    settings.times.forEach { slot -> scheduleDebtReminder(context, settings.generation, slot) }
}

private fun alarmIntent(context: Context, generation: Long, slot: String, due: Long): Intent =
    Intent(context, DebtReminderReceiver::class.java).setAction("ir.taraz.hamrah.DEBT_REMINDER")
        .setData(Uri.parse("taraz-debt://reminder/$generation/$slot"))
        .putExtra("generation", generation).putExtra("slot", slot).putExtra("due", due)

private fun cancelDebtReminders(context: Context, settings: DebtReminderSettings) {
    val manager = context.getSystemService(AlarmManager::class.java)
    settings.times.forEach { slot ->
        PendingIntent.getBroadcast(context, 0, alarmIntent(context, settings.generation, slot, 0),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)?.let {
            manager.cancel(it)
            it.cancel()
        }
    }
}

private fun scheduleDebtReminder(context: Context, generation: Long, slot: String, after: Long = 0) {
    val current = debtReminderSettings(context)
    if (!current.enabled || current.generation != generation || slot !in current.times) return
    val time = runCatching { LocalTime.parse(slot) }.getOrNull() ?: return
    val now = ZonedDateTime.now()
    val reference = if (after > now.toInstant().toEpochMilli()) java.time.Instant.ofEpochMilli(after).atZone(now.zone) else now
    val next = nextDebtReminder(reference, time)
    val epoch = next.toInstant().toEpochMilli()
    val intent = alarmIntent(context, generation, slot, epoch)
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
    if (PendingIntent.getBroadcast(context, 0, intent, flags or PendingIntent.FLAG_NO_CREATE) != null) return
    val alarm = PendingIntent.getBroadcast(context, 0, intent, flags or PendingIntent.FLAG_UPDATE_CURRENT)
    val manager = context.getSystemService(AlarmManager::class.java)
    try {
        if (Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()) {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, epoch, alarm)
        } else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, epoch, alarm)
    } catch (_: SecurityException) {
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, epoch, alarm)
    }
}

private fun notificationsAllowed(context: Context): Boolean =
    (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

class DebtReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "ir.taraz.hamrah.DEBT_REMINDER") {
            cancelDebtReminders(context, debtReminderSettings(context))
            scheduleDebtReminders(context)
            return
        }
        val generation = intent.getLongExtra("generation", -1)
        val slot = intent.getStringExtra("slot") ?: return
        val settings = debtReminderSettings(context)
        if (!settings.enabled || settings.generation != generation || slot !in settings.times) return
        val due = intent.getLongExtra("due", 0)
        scheduleDebtReminder(context, generation, slot, due)
        if (!notificationsAllowed(context)) return
        // Do not deliver a backlog of reminders after a device is switched off overnight.
        if (System.currentTimeMillis() - due > TimeUnit.HOURS.toMillis(6)) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try { showDebtReminder(context.applicationContext, generation) }
            catch (_: Exception) { /* A reminder must not interrupt normal app use. */ }
            finally { pending.finish() }
        }
    }
}

private suspend fun showDebtReminder(context: Context, generation: Long) {
        val repo = (context as TarazApp).repo
        val scope = repo.active.value ?: return
        val work = repo.dao.workspace(scope) ?: return
        if (!work.permits("canViewDebtorsReport")) return
        if (hasNetwork(context)) {
            // A broadcast has a short execution window; never wait indefinitely for the server.
            val refresh = CoroutineScope(Dispatchers.IO).async {
                try { repo.refreshPersonBalances(work) }
                catch (e: CancellationException) { throw e }
                catch (e: ApiFailure) { e.code !in listOf(401, 403) }
                catch (_: Exception) { true }
            }
            val allowed = withTimeoutOrNull(5000) { refresh.await() }
            if (allowed == null) refresh.cancel()
            if (allowed == false) return
        }
        val balances = repo.dao.personBalances(scope).first()
        val people = repo.dao.references(scope).first().filter { it.kind == "persons" }.associateBy { it.id }
        val debtors = balances.filter {
            it.id.isNotBlank() && (it.name.isNotBlank() || it.id in people) &&
                it.data().string("amount").toBigDecimalOrNull()?.signum() == 1
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = prefs.getString("last-$scope", null)
        val selected = debtors.filter { it.id != previous }.ifEmpty { debtors }.randomOrNull() ?: return
        val current = debtReminderSettings(context)
        if (repo.active.value != scope || !current.enabled || current.generation != generation) return
        val name = selected.name.ifBlank { people.getValue(selected.id).name }
        val amount = selected.data().string("amount").money()
        val downloaded = balances.firstOrNull { it.id.isEmpty() }?.data()?.optLong("downloaded") ?: 0L
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "یادآوری بدهکاران", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = "مانده بدهکاری: $amount ${work.currency}"
        val detail = "$text\n${work.name}\nمانده تا ${timestamp(downloaded)}"
        manager.notify(7101, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.taraz_icon).setContentTitle(name).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(detail)).setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true).build())
        prefs.edit().putString("last-$scope", selected.id).apply()
}

@Composable
internal fun DebtRemindersScreen(work: Workspace) {
    val context = LocalContext.current
    val saved = remember { debtReminderSettings(context) }
    var enabled by remember { mutableStateOf(saved.enabled) }
    var times by remember { mutableStateOf(saved.times) }
    var message by remember { mutableStateOf("") }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        message = if (granted) "اجازهٔ نمایش اعلان فعال شد." else "برای دریافت اعلان، اجازهٔ نمایش اعلان را در تنظیمات گوشی فعال کنید."
    }
    Panel {
        SectionTitle("یادآوری بدهکاران")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("فعال‌سازی یادآوری", Modifier.weight(1f))
            Switch(checked = enabled, onCheckedChange = { enabled = it })
        }
        Text("در هر نوبت یکی از بدهکاران کسب‌وکار فعال به‌صورت تصادفی انتخاب می‌شود. در حالت آفلاین از آخرین ماندهٔ ذخیره‌شده استفاده می‌شود.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!work.permits("canViewDebtorsReport")) Notice("فضای کار فعال مجوز گزارش بدهکاران ندارد.")
    }
    Panel {
        SectionTitle("ساعت‌های روزانه")
        times.sorted().forEach { time ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(time.fa(), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { times = times - time }) { Text("حذف") }
            }
        }
        Action("افزودن ساعت", false, secondary = true) {
            val initial = LocalTime.now().plusMinutes(1)
            TimePickerDialog(context, { _, hour, minute ->
                times = times + String.format(java.util.Locale.ROOT, "%02d:%02d", hour, minute)
            }, initial.hour, initial.minute, true).show()
        }
        Text("اعلان‌ها ممکن است به‌دلیل تنظیمات باتری اندروید کمی دیرتر نمایش داده شوند.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (Build.VERSION.SDK_INT >= 31 && !context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()) {
            TextButton(onClick = {
                runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:${context.packageName}"))) }
            }) { Text("اجازهٔ زمان‌بندی دقیق") }
        }
    }
    Action("ذخیره تنظیمات", enabled && times.isEmpty()) {
        val previous = debtReminderSettings(context)
        val generation = System.currentTimeMillis()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", enabled).putStringSet("times", times).putLong("generation", generation).apply()
        cancelDebtReminders(context, previous)
        scheduleDebtReminders(context)
        if (!enabled) clearDebtReminderNotification(context)
        message = "تنظیمات ذخیره شد."
        if (enabled && Build.VERSION.SDK_INT >= 33 && !notificationsAllowed(context)) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    if (message.isNotBlank()) Notice(message)
}
