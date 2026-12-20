package ir.taraz.hamrah

import android.app.Application
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.IOException

internal data class Editor(val id: String, val kind: String, val fields: JSONObject, val supersedes: String? = null,
    val backScreen: String = "home")
internal data class ConnectionStatus(val network: Boolean?, val server: Boolean?, val database: Boolean?)
internal data class Choice(val id: String, val label: String, val detail: String = "")

class TarazModel(app: Application) : AndroidViewModel(app) {
    internal val repo = (app as TarazApp).repo
    private val writes = Mutex()
    internal var screen by mutableStateOf(if (repo.active.value == null) "connect" else "home")
    internal var editor by mutableStateOf<Editor?>(null)
    internal var stocktakePrefill: String? = null
    private var returnTo: Editor? = null
    internal var busy by mutableStateOf(false)
    internal var note by mutableStateOf("")
    internal var status by mutableStateOf(ConnectionStatus(null, null, null))
    internal var address by mutableStateOf(repo.origin.orEmpty())
    internal var allowHttp by mutableStateOf(false)
    internal var found by mutableStateOf(emptyList<ServerFound>())
    internal var loginOrigin by mutableStateOf("")
    internal var account by mutableStateOf("")
    internal var challenge by mutableStateOf("")
    internal var captcha by mutableStateOf<JSONObject?>(null)
    internal var captchaReady by mutableStateOf(false)
    internal var stores by mutableStateOf(emptyList<Choice>())
    private var requireUser: String? = null
    private var requireStore: Choice? = null

    internal fun go(target: String) {
        if (target != "stocktaking") stocktakePrefill = null
        note = ""
        if (target == "login") {
            captchaReady = false
            captcha = null
        }
        screen = target
    }

    internal fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        note = ""
        viewModelScope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: IOException) { note = "ارتباط برقرار نشد. شبکه و نشانی سرور را بررسی کنید." }
            catch (e: Exception) { note = e.localizedMessage.orEmpty().take(400).ifBlank { "عملیات کامل نشد." } }
            finally { busy = false }
        }
    }

    internal fun discover() = run {
        note = "در حال جستجوی سرور در شبکهٔ محلی"
        found = discoverServers()
        note = if (found.isEmpty()) "سروری پیدا نشد. می‌توانید نشانی را دستی وارد کنید." else ""
    }

    internal fun test(work: Workspace?, changeOrigin: Boolean) = run {
        val origin = if (changeOrigin) serverOrigin(address, allowHttp) else requireNotNull(work).origin
        status = ConnectionStatus(hasNetwork(getApplication()), null, null)
        try {
            val health = repo.api.raw(origin, "/api/health")
            val responds = health.success && health.json.string("status") == "ok"
            status = status.copy(server = responds)
            require(responds) { "سرویس تراز در این نشانی پاسخ معتبر نداد." }
        } catch (e: IOException) {
            status = status.copy(server = false)
            throw e
        }
        if (work?.origin == origin) {
            val result = repo.api.authorized(origin, work.user, "/api/v1/mobile/status", work.store)
            status = status.copy(database = databaseState(result))
        }
        if (changeOrigin) {
            // For a new host, the authenticated database check continues after login.
            if (work?.origin != origin || status.database == true) {
                loginOrigin = origin
                challenge = ""
                account = ""
                stores = emptyList()
                requireUser = null
                requireStore = null
                go("login")
            } else if (status.database == null) {
                beginReauth(requireNotNull(work))
            } else {
                note = "پایگاه داده در دسترس نیست."
            }
        }
    }

    internal fun beginReauth(work: Workspace) {
        loginOrigin = work.origin
        account = ""
        challenge = ""
        requireUser = work.user
        requireStore = Choice(work.store, work.name)
        go("login")
    }

    private suspend fun fetchCaptcha() {
        captchaReady = false
        captcha = null
        val reply = repo.api.raw(loginOrigin, "/api/auth/captcha")
        // Older ERP versions protect unrecognized /api/auth paths with a 401.
        // The login endpoint itself still enforces a challenge when configured.
        if (reply.code !in listOf(401, 404) && !reply.isHtml) {
            val data = reply.requireSuccess()
            if (data.optBoolean("enabled", true)) {
                require(data.string("id").isNotBlank() && data.string("image").startsWith("data:image/")) { "تصویر کپچا معتبر نیست." }
                captcha = data
            }
        }
        captchaReady = true
    }

    internal fun refreshCaptcha() = run { fetchCaptcha() }

    internal fun openSavedWorkspace(work: Workspace) = run {
        writes.withLock { repo.activate(work.scope) }
        repo.origin = work.origin
        address = work.origin
        allowHttp = work.origin.startsWith("http://")
        status = ConnectionStatus(hasNetwork(getApplication()), null, null)
        editor = null
        returnTo = null
        go("home")
    }

    internal fun login(name: String, secret: String, answer: String = "") = run {
        val initial = challenge.isEmpty()
        val proof = captcha?.let { obj("id" to it.string("id"), "answer" to answer.ascii()) }
        if (initial) require(captchaReady) { "ابتدا کپچا را دریافت کنید." }
        val reply = try { repo.api.login(loginOrigin, name, secret, challenge, proof) }
        finally { if (initial) { captcha = null; captchaReady = false } }
        if (!reply.success && initial) {
            val message = reply.message()
            fetchCaptcha()
            error(message)
        }
        val data = reply.requireSuccess()
        if (data.optBoolean("requireOTP")) {
            challenge = data.getString("tempToken")
            note = "کد شش‌رقمی فرستاده‌شده به ایمیل را وارد کنید."
        } else {
            account = repo.api.acceptSession(loginOrigin, reply, requireUser).user
            challenge = ""
            val target = requireStore
            if (target != null) prepare(target)
            else loadStores()
        }
    }

    private suspend fun loadStores() {
        val data = repo.api.authorized(loginOrigin, account, "/api/databases").requireSuccess()
        stores = data.getJSONArray("databases").objects().map {
            Choice(it.getString("id"), it.string("name").ifBlank { it.string("companyName") })
        }
        require(stores.isNotEmpty()) { "کسب‌وکار قابل انتخابی در دسترس نیست." }
        go("stores")
    }

    internal fun switchStore(work: Workspace) = run {
        loginOrigin = work.origin
        account = work.user
        requireUser = null
        requireStore = null
        try { loadStores() }
        catch (e: ApiFailure) {
            if (e.code == 401) beginReauth(work) else throw e
        }
    }

    internal fun selectStore(store: Choice) = run { prepare(store) }

    internal fun refresh(work: Workspace) = run {
        loginOrigin = work.origin
        account = work.user
        try { prepare(Choice(work.store, work.name)) }
        catch (e: ApiFailure) {
            if (e.code == 401) beginReauth(work) else throw e
        }
    }

    private suspend fun prepare(store: Choice) {
        status = ConnectionStatus(hasNetwork(getApplication()), true, null)
        val result = repo.api.authorized(loginOrigin, account, "/api/v1/mobile/status", store.id)
        status = status.copy(database = databaseState(result))
        result.requireSuccess()
        require(status.database == true) { "پایگاه داده در دسترس نیست." }
        val workspace = repo.prepare(loginOrigin, account, store.id, store.label) { note = it }
        repo.origin = workspace.origin
        repo.activate(workspace.scope)
        editor = null
        returnTo = null
        go("home")
        note = workspace.referenceNotice
    }

    private fun databaseState(reply: ApiReply): Boolean? = when (reply.json.string("database")) {
        "available" -> if (reply.success) true else null
        "unavailable" -> false
        else -> if (reply.json.string("code") == "POSTGRES_UNAVAILABLE") false else null
    }

    internal fun begin(work: Workspace, kind: String, type: String, existing: Document? = null,
        personId: String? = null, quickSale: Boolean = false) = run {
        val id = existing?.id ?: operationId()
        val fields = existing?.let { JSONObject(it.form) } ?: obj("type" to type, "date" to jalali(),
            "paymentChannel" to "cashbox")
        if (personId != null) fields.put("personId", personId)
        if (quickSale) fields.put("quickSale", true)
        if (kind == "invoice" && existing == null) {
            repo.dao.document(Document(work.scope, id, kind, fields.toString(), System.currentTimeMillis()))
        }
        editor = Editor(id, kind, fields, backScreen = if (screen in setOf("people", "menu", "invoices")) screen else "home")
        go("editor")
    }

    internal fun update(work: Workspace, fields: JSONObject) {
        val current = editor ?: return
        editor = current.copy(fields = fields)
        if (current.kind == "invoice") {
            val serialized = fields.toString()
            viewModelScope.launch {
                writes.withLock { repo.dao.saveForm(work.scope, current.id, serialized, System.currentTimeMillis()) }
            }
        }
    }

    internal fun newPerson() {
        returnTo = editor.takeIf { screen == "editor" }
        editor = Editor(operationId(), "person", obj("type" to "real"),
            backScreen = if (screen == "people") "people" else "home")
        go("editor")
    }

    internal fun correctReceipt(doc: Document, task: Outbox) {
        editor = Editor(operationId(), "receipt", JSONObject(doc.form), task.id)
        go("editor")
    }

    internal fun closeEditor() {
        val backScreen = editor?.backScreen ?: "home"
        editor = returnTo
        returnTo = null
        go(if (editor != null) "editor" else backScreen)
    }

    internal fun save(work: Workspace, current: Editor, data: JSONObject, postSale: Boolean = false) = run {
        val form = JSONObject(current.fields.toString())
        if (current.kind == "person") form.put("name", data.getString("name"))
        writes.withLock { repo.enqueue(work, current.id, current.kind, form, data, current.supersedes, postSale) }
        val parent = returnTo
        closeEditor()
        if (parent != null) update(work, JSONObject(parent.fields.toString()).put("personId", "local:${current.id}"))
        note = "روی گوشی ذخیره شد."
    }

    internal fun useDuplicate(work: Workspace, task: Outbox, personId: String?) = run {
        repo.resolveDuplicate(work, task.id, personId)
    }

    internal fun retry(work: Workspace, task: Outbox) = run {
        repo.retry(work.scope, task.id)
    }
}

