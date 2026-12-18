package ir.taraz.hamrah

import android.content.Context
import android.net.ConnectivityManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONTokener
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun serverOrigin(raw: String, allowHttp: Boolean): String {
    val url = raw.trim().toHttpUrlOrNull()
    require(url != null && url.username.isEmpty() && url.password.isEmpty() && url.query == null &&
        url.fragment == null && url.encodedPath == "/") { "نشانی کامل سرور را بدون مسیر وارد کنید." }
    if (url.scheme == "http") {
        val parts = url.host.split('.').mapNotNull { it.toIntOrNull() }
        val privateAddress = parts.size == 4 && parts.all { it in 0..255 } &&
            (parts[0] == 10 || parts[0] == 192 && parts[1] == 168 || parts[0] == 172 && parts[1] in 16..31)
        require(allowHttp && privateAddress) { "برای HTTP نشانی IP خصوصی و تأیید شبکهٔ مورد اعتماد لازم است." }
    }
    return url.toString().removeSuffix("/")
}

data class ServerFound(val name: String, val origin: String)
internal suspend fun discoverServers(): List<ServerFound> = withContext(Dispatchers.IO) {
    val query = "TARAZ/1 " + operationId()
    val targets = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast as? Inet4Address }
        .toSet() + InetAddress.getByName("255.255.255.255")
    val results = linkedMapOf<String, ServerFound>()
    DatagramSocket().use { socket ->
        socket.broadcast = true
        targets.forEach { address ->
            val bytes = query.toByteArray(Charsets.US_ASCII)
            runCatching { socket.send(DatagramPacket(bytes, bytes.size, address, 43851)) }
        }
        val stop = android.os.SystemClock.elapsedRealtime() + 1800
        while (android.os.SystemClock.elapsedRealtime() < stop) {
            socket.soTimeout = (stop - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1).toInt()
            val packet = DatagramPacket(ByteArray(4096), 4096)
            try { socket.receive(packet) } catch (_: SocketTimeoutException) { break }
            runCatching {
                val data = JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
                require(data.string("query") == query)
                val advertised = data.string("origin").toHttpUrlOrNull()
                val raw = if (advertised?.isHttps == true) advertised.toString() else {
                    val scheme = data.getString("scheme")
                    require(scheme == "https" || scheme == "http")
                    "$scheme://${packet.address.hostAddress}:${data.getInt("port")}"
                }
                val origin = serverOrigin(raw, true)
                results[origin] = ServerFound(data.string("name").ifBlank { origin }, origin)
            }
        }
    }
    results.values.toList()
}

internal data class Session(val user: String, val access: String, val refresh: String)
internal class SessionVault(context: Context) {
    private val prefs = context.getSharedPreferences("secure_sessions", Context.MODE_PRIVATE)
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val alias = "taraz-session-aes"
    @Synchronized private fun key(): SecretKey = (store.getKey(alias, null) as? SecretKey)
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }

    fun save(origin: String, session: Session) {
        val id = scopeKey(origin, session.user)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(id.toByteArray())
        val content = obj("access" to session.access, "refresh" to session.refresh).toString().toByteArray()
        check(prefs.edit().putString(id, Base64.encodeToString(cipher.iv + cipher.doFinal(content), Base64.NO_WRAP)).commit())
    }

    fun read(origin: String, user: String): Session? = runCatching {
        val id = scopeKey(origin, user)
        val stored = prefs.getString(id, null) ?: return null
        val bytes = Base64.decode(stored, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(id.toByteArray())
        val data = JSONObject(String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8))
        Session(user, data.getString("access"), data.getString("refresh"))
    }.getOrNull()
}

internal data class ApiReply(val code: Int, val json: JSONObject, val ack: String?, val refresh: String?, val store: String? = null,
    val isHtml: Boolean = false) {
    val success get() = code in 200..299
    fun requireSuccess(): JSONObject {
        if (!success) throw ApiFailure(code, message())
        return json
    }
    fun message() = json.string("error").ifBlank { json.string("message") }
        .ifBlank { "پاسخ سرویس معتبر نیست (${code.toString().fa()})." }.take(1000)
}
internal class ApiFailure(val code: Int, message: String) : Exception(message)

internal class TarazApi(private val vault: SessionVault) {
    private val refreshLock = Mutex()
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectionPool(ConnectionPool(5, 3, TimeUnit.SECONDS))
        .callTimeout(18, TimeUnit.SECONDS).build()

    suspend fun raw(origin: String, path: String, method: String = "GET", data: String? = null,
        session: Session? = null, store: String? = null, operation: String? = null,
        refreshCookie: String? = null): ApiReply = withContext(Dispatchers.IO) {
        val url = (origin + path).toHttpUrlOrNull() ?: error("نشانی سرویس معتبر نیست.")
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .header("x-taraz-client", "android")
        if (!url.isHttps) request.header("Connection", "close")
        if (session != null) request.header("Authorization", "Bearer ${session.access}")
        if (store != null) request.header("x-store-id", store)
        if (operation != null && session != null) {
            request.header("x-offline-operation", operation)
            request.header("x-offline-user", session.user)
        }
        if (!refreshCookie.isNullOrBlank()) request.header("Cookie", "refreshToken=$refreshCookie")
        request.method(method, if (method == "GET") null else (data ?: "{}").toRequestBody("application/json".toMediaType()))
        client.newCall(request.build()).execute().use { response ->
            val cookies = Cookie.parseAll(url, response.headers)
            val parsed = runCatching { JSONTokener(response.body?.string().orEmpty()).nextValue() }.getOrNull()
            ApiReply(response.code, parsed as? JSONObject ?: JSONObject(), response.header("X-Offline-Ack"),
                cookies.firstOrNull { it.name == "refreshToken" && (!it.secure || url.isHttps) }?.value,
                response.header("x-store-id"), response.body?.contentType()?.let {
                    it.type == "text" && it.subtype == "html"
                } == true)
        }
    }

    suspend fun login(origin: String, name: String, secret: String, challenge: String, captcha: JSONObject? = null): ApiReply =
        if (challenge.isEmpty()) raw(origin, "/api/auth/login", "POST",
            obj("username" to name.trim(), "password" to secret).apply {
                if (captcha != null) put("captcha", captcha)
            }.toString())
        else raw(origin, "/api/auth/verify-otp", "POST", obj("tempToken" to challenge,
            "otp" to secret.ascii()).toString())

    fun acceptSession(origin: String, reply: ApiReply, expected: String? = null): Session {
        val json = reply.requireSuccess()
        val user = json.optJSONObject("user")?.string("id").orEmpty()
        val access = json.string("accessToken")
        require(user.isNotBlank() && access.isNotBlank() && (expected == null || user == expected)) {
            "هویت نشست با حساب انتخابی تطبیق ندارد."
        }
        return Session(user, access, reply.refresh.orEmpty()).also { vault.save(origin, it) }
    }

    suspend fun authorized(origin: String, user: String, path: String, store: String? = null,
        method: String = "GET", data: String? = null, operation: String? = null): ApiReply {
        val session = vault.read(origin, user) ?: return ApiReply(401, JSONObject(), null, null)
        val reply = raw(origin, path, method, data, session, store, operation)
        if (reply.code != 401) return reply
        val renewed = refreshLock.withLock {
            val current = vault.read(origin, user)
            if (current != null && current.access != session.access) return@withLock current
            if (session.refresh.isBlank()) return@withLock null
            val result = raw(origin, "/api/auth/refresh", "POST", obj("userId" to user).toString(),
                refreshCookie = session.refresh)
            if (!result.success) {
                if (result.code in listOf(401, 403)) return@withLock null
                throw ApiFailure(result.code, result.message())
            }
            acceptSession(origin, result, user)
        } ?: return reply
        return raw(origin, path, method, data, renewed, store, operation)
    }
}

internal fun hasNetwork(context: Context) =
    context.getSystemService(ConnectivityManager::class.java).activeNetwork != null

