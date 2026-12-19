package ir.taraz.hamrah

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.time.Duration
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

private fun scheduleDebtReminder(context: Context, generation: Long, slot: String, after: Long = 0) {
    val current = debtReminderSettings(context)
    if (!current.enabled || current.generation != generation || slot !in current.times) return
    val time = runCatching { LocalTime.parse(slot) }.getOrNull() ?: return
    val now = ZonedDateTime.now()
    val reference = if (after > now.toInstant().toEpochMilli()) java.time.Instant.ofEpochMilli(after).atZone(now.zone) else now
    val next = nextDebtReminder(reference, time)
    val epoch = next.toInstant().toEpochMilli()
    val request = OneTimeWorkRequestBuilder<DebtReminderWorker>()
        .setInputData(workDataOf("generation" to generation, "slot" to slot, "due" to epoch))
        .setInitialDelay(Duration.between(now, next).toMillis(), TimeUnit.MILLISECONDS)
        .addTag("debt-reminders-$generation").build()
    WorkManager.getInstance(context).enqueueUniqueWork("debt-$generation-$slot-$epoch", ExistingWorkPolicy.KEEP, request)
}

private fun notificationsAllowed(context: Context): Boolean =
    (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

class DebtReminderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val generation = inputData.getLong("generation", -1)
        val slot = inputData.getString("slot") ?: return Result.success()
        val settings = debtReminderSettings(context)
        if (!settings.enabled || settings.generation != generation || slot !in settings.times) return Result.success()
        val due = inputData.getLong("due", 0)
        scheduleDebtReminder(context, generation, slot, due)
        if (!notificationsAllowed(context)) return Result.success()
        // Do not deliver a backlog of reminders after a device is switched off overnight.
        if (System.currentTimeMillis() - due > TimeUnit.HOURS.toMillis(6)) return Result.success()
        val repo = (context as TarazApp).repo
        val scope = repo.active.value ?: return Result.success()
        val work = repo.dao.workspace(scope) ?: return Result.success()
        if (!work.permits("canViewDebtorsReport")) return Result.success()
        try {
            if (hasNetwork(context) && !repo.refreshPersonBalances(work)) return Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiFailure) {
            if (e.code == 401 || e.code == 403) return Result.success()
        } catch (_: Exception) {
            // Offline: use the last downloaded report.
        }
        val balances = repo.dao.personBalances(scope).first()
        val people = repo.dao.references(scope).first().filter { it.kind == "persons" }.associateBy { it.id }
        val debtors = balances.filter {
            it.id.isNotBlank() && (it.name.isNotBlank() || it.id in people) &&
                it.data().string("amount").toBigDecimalOrNull()?.signum() == 1
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = prefs.getString("last-$scope", null)
        val selected = debtors.filter { it.id != previous }.ifEmpty { debtors }.randomOrNull() ?: return Result.success()
        val current = debtReminderSettings(context)
        if (repo.active.value != scope || !current.enabled || current.generation != generation) return Result.success()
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
        return Result.success()
    }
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
            TimePickerDialog(context, { _, hour, minute ->
                times = times + String.format(java.util.Locale.ROOT, "%02d:%02d", hour, minute)
            }, 10, 0, true).show()
        }
        Text("اعلان‌ها ممکن است به‌دلیل تنظیمات باتری اندروید کمی دیرتر نمایش داده شوند.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Action("ذخیره تنظیمات", enabled && times.isEmpty()) {
        val previous = debtReminderSettings(context)
        val generation = System.currentTimeMillis()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", enabled).putStringSet("times", times).putLong("generation", generation).apply()
        WorkManager.getInstance(context).cancelAllWorkByTag("debt-reminders-${previous.generation}")
        scheduleDebtReminders(context)
        if (!enabled) clearDebtReminderNotification(context)
        message = "تنظیمات ذخیره شد."
        if (enabled && Build.VERSION.SDK_INT >= 33 && !notificationsAllowed(context)) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    if (message.isNotBlank()) Notice(message)
}
