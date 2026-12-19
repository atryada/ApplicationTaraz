package ir.taraz.hamrah

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.util.concurrent.TimeUnit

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
    val available = requireNotNull(candidates.maxOrNull()) { "فایل نسخهٔ معتبر در دسترس نیست." }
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
                404 -> "اطلاعات نسخهٔ جدید در دسترس نیست."
                403, 429 -> "سرویس به‌روزرسانی موقتاً در دسترس نیست."
                else -> "دریافت اطلاعات نسخه انجام نشد."
            }
        }
        readGitHubUpdate(JSONArray(requireNotNull(reply.body).string()), installedVersion)
    }
}

class UpdateFileProvider : FileProvider()

@Suppress("DEPRECATION")
private fun verifyUpdateApk(context: Context, file: File, expectedVersion: String) {
    val manager = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val installed = manager.getPackageInfo(context.packageName, flags)
    val archive = requireNotNull(manager.getPackageArchiveInfo(file.absolutePath, flags))
    require(archive.packageName == installed.packageName && archive.versionName == expectedVersion)
    if (Build.VERSION.SDK_INT >= 28) {
        require(archive.longVersionCode > installed.longVersionCode)
        val oldSignatures = requireNotNull(installed.signingInfo).apkContentsSigners.toSet()
        val newSignatures = requireNotNull(archive.signingInfo).apkContentsSigners.toSet()
        require(oldSignatures.isNotEmpty() && oldSignatures == newSignatures)
    } else {
        require(archive.versionCode > installed.versionCode)
        val oldSignatures = installed.signatures.orEmpty().toSet()
        require(oldSignatures.isNotEmpty() && oldSignatures == archive.signatures.orEmpty().toSet())
    }
}

private val downloadClient = githubClient.newBuilder().callTimeout(5, TimeUnit.MINUTES)
    .followRedirects(true).followSslRedirects(false).build()

internal suspend fun downloadUpdate(context: Context, available: GitHubUpdate): File = withContext(Dispatchers.IO) {
    val directory = File(context.cacheDir, "updates").apply { mkdirs() }
    val target = File(directory, "TarazHamrah-${available.version}.apk")
    val temporary = File.createTempFile("update-", ".apk", directory)
    try {
        val request = Request.Builder().url(available.url).header("User-Agent", "TarazHamrah").build()
        downloadClient.newCall(request).execute().use { reply ->
            require(reply.isSuccessful)
            requireNotNull(reply.body).byteStream().use { input ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
        }
        verifyUpdateApk(context, temporary, available.version)
        if (target.exists()) check(target.delete())
        check(temporary.renameTo(target))
        target
    } finally {
        temporary.delete()
    }
}

@Composable
internal fun GitHubUpdateScreen(versionName: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var update by remember { mutableStateOf<GitHubUpdate?>(null) }
    var checking by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var downloaded by remember { mutableStateOf<File?>(null) }
    var status by remember { mutableStateOf("") }

    fun install(file: File) {
        try {
            if (!context.packageManager.canRequestPackageInstalls()) {
                status = "اجازهٔ نصب از تراز همراه را فعال کنید و سپس دوباره «نصب نسخهٔ جدید» را بزنید."
                context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
                return
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) {
            status = "نصب‌کنندهٔ اندروید در دسترس نیست."
        } catch (_: Exception) {
            status = "آغاز نصب انجام نشد. دوباره تلاش کنید."
        }
    }

    Panel {
        SectionTitle("نسخهٔ نصب‌شده  ${versionName.fa()}")
        Text("نسخهٔ جدید را بدون خروج از برنامه دریافت کنید.", style = MaterialTheme.typography.bodyMedium)
    }
    Action(if (checking) "در حال بررسی نسخه…" else "بررسی نسخهٔ جدید", checking || downloading) {
        checking = true
        update = null
        downloaded = null
        status = ""
        scope.launch {
            try {
                update = checkGitHubUpdate(versionName)
                if (update == null) status = "نسخهٔ نصب‌شده به‌روز است."
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                status = "بررسی نسخه انجام نشد. اتصال شبکه را بررسی کنید."
            } finally {
                checking = false
            }
        }
    }
    if (status.isNotBlank()) Notice(status)
    update?.let { available ->
        Panel {
            SectionTitle("نسخهٔ جدید  ${available.version.fa()}")
            if (downloading) LinearProgressIndicator()
            val file = downloaded
            if (file != null) {
                Action("نصب نسخهٔ جدید", false) { install(file) }
            } else Action(if (downloading) "در حال دریافت…" else "دریافت و نصب نسخهٔ جدید", downloading || checking) {
                downloading = true
                status = ""
                scope.launch {
                    try {
                        val apk = downloadUpdate(context, available)
                        downloaded = apk
                        status = "نسخهٔ جدید آمادهٔ نصب است."
                        install(apk)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        status = "دریافت یا اعتبارسنجی نسخه انجام نشد. دوباره تلاش کنید."
                    } finally {
                        downloading = false
                    }
                }
            }
        }
    }
}

