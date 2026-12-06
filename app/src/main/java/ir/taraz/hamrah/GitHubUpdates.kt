package ir.taraz.hamrah

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

internal const val GITHUB_RELEASE_DIRECTORY = "https://github.com/atryada/ApplicationTaraz/tree/main/release"
private const val GITHUB_APK_CONTENTS = "https://api.github.com/repos/atryada/ApplicationTaraz/contents/release?ref=main"
private const val GITHUB_APK_DOWNLOAD = "https://github.com/atryada/ApplicationTaraz/raw/refs/heads/main/release"

internal data class GitHubUpdate(val version: String, val url: String)
private data class AppVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val pattern = Regex("v?([0-9]{1,6})\\.([0-9]{1,6})\\.([0-9]{1,6})")
        fun parse(value: String): AppVersion? {
            val match = pattern.matchEntire(value.trim()) ?: return null
            return AppVersion(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
        }
    }
}

internal fun readGitHubUpdate(files: JSONArray, installedVersion: String): GitHubUpdate? {
    val installed = requireNotNull(AppVersion.parse(installedVersion)) { "شمارهٔ نسخهٔ نصب‌شده قابل مقایسه نیست." }
    val candidates = files.objects().mapNotNull { item ->
        val name = item.string("name")
        if (item.string("type") != "file" || item.string("path") != "release/$name" || item.optLong("size") <= 0 ||
            !name.startsWith("TarazHamrah-") || !name.endsWith(".apk")) return@mapNotNull null
        val version = AppVersion.parse(name.removePrefix("TarazHamrah-").removeSuffix(".apk"))
        version?.takeIf { name == "TarazHamrah-$it.apk" }
    }
    val available = requireNotNull(candidates.maxOrNull()) { "در پوشهٔ release فایل APK تراز همراه پیدا نشد." }
    if (available <= installed) return null
    return GitHubUpdate(available.toString(), "$GITHUB_APK_DOWNLOAD/TarazHamrah-$available.apk")
}

private val githubClient = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).followRedirects(false).build()

private suspend fun checkGitHubUpdate(installedVersion: String): GitHubUpdate? = withContext(Dispatchers.IO) {
    val request = Request.Builder().url(GITHUB_APK_CONTENTS)
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "TarazHamrah/$installedVersion").build()
    githubClient.newCall(request).execute().use { reply ->
        require(reply.isSuccessful) {
            when (reply.code) {
                404 -> "پوشهٔ release از طریق دسترسی عمومی GitHub باز نشد."
                403, 429 -> "سرویس GitHub فعلاً درخواست بررسی نسخه را نپذیرفت."
                else -> "دریافت اطلاعات نسخه از GitHub انجام نشد."
            }
        }
        readGitHubUpdate(JSONArray(requireNotNull(reply.body).string()), installedVersion)
    }
}

@Composable
internal fun GitHubUpdateScreen(versionName: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var update by remember { mutableStateOf<GitHubUpdate?>(null) }
    var checking by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    fun open(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            status = "مرورگری برای باز کردن لینک در دسترس نیست."
        }
    }

    Panel {
        SectionTitle("نسخهٔ نصب‌شده  ${versionName.fa()}")
        Text("منبع APK در GitHub  atryada/ApplicationTaraz · main/release", style = MaterialTheme.typography.bodyMedium)
    }
    Action(if (checking) "در حال بررسی GitHub…" else "بررسی نسخهٔ جدید", checking) {
        checking = true
        update = null
        status = ""
        scope.launch {
            try {
                update = checkGitHubUpdate(versionName)
                if (update == null) status = "نسخهٔ نصب‌شده به‌روز است."
            } catch (error: CancellationException) {
                throw error
            } catch (error: IllegalArgumentException) {
                status = error.message ?: "اطلاعات نسخه معتبر نیست."
            } catch (_: Exception) {
                status = "ارتباط با GitHub برقرار نشد."
            } finally {
                checking = false
            }
        }
    }
    if (status.isNotBlank()) Notice(status)
    update?.let { available ->
        Panel {
            SectionTitle("نسخهٔ جدید  ${available.version.fa()}")
            Action("دریافت APK در مرورگر", false) { open(available.url) }
            Text("پس از دریافت، فایل را باز کنید تا نصب‌کنندهٔ اندروید نسخه را به‌روزرسانی کند.",
                style = MaterialTheme.typography.bodyMedium)
        }
    }
    Action("مشاهدهٔ پوشهٔ release در GitHub", false, secondary = true) { open(GITHUB_RELEASE_DIRECTORY) }
}

