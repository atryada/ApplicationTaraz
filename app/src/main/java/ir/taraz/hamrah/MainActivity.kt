package ir.taraz.hamrah

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import kotlinx.coroutines.flow.first
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val model by viewModels<TarazModel>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TarazTheme {
                    TarazScreen(model)
                }
            }
        }
    }
}

@Composable
private fun TarazScreen(m: TarazModel) {
    val scope by m.repo.active.collectAsState()
    key(scope) {
        val active = scope
        if (active == null) Content(m, null, emptyList(), emptyList(), emptyList())
        else {
            val workspace by remember(active) { m.repo.dao.watchWorkspace(active) }.collectAsState(null)
            val refs by remember(active) { m.repo.dao.references(active) }.collectAsState(emptyList())
            val docs by remember(active) { m.repo.dao.documents(active) }.collectAsState(emptyList())
            val queue by remember(active) { m.repo.dao.outbox(active) }.collectAsState(emptyList())
            LaunchedEffect(workspace?.scope) {
                val work = workspace ?: return@LaunchedEffect
                try {
                    if (work.referenceNotice.startsWith(OLD_MOBILE_NOTICE)) {
                        m.repo.prepare(work.origin, work.user, work.store, work.name) {}
                    } else m.repo.refreshSaleCatalog(work)
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Retain the last complete local catalog when the server is unavailable.
                }
            }
            LaunchedEffect(workspace?.scope) {
                val work = workspace ?: return@LaunchedEffect
                try {
                    m.repo.refreshSalePostingAccess(work)
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // The queued operation verifies the current role before sending.
                }
            }
            LaunchedEffect(workspace?.scope, workspace?.downloaded) {
                val work = workspace ?: return@LaunchedEffect
                try {
                    m.repo.loadChecks(work, CheckDirection.ISSUED)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: ApiFailure) {
                    if (e.code == 403) m.repo.clearCachedChecks(work, CheckDirection.ISSUED)
                } catch (_: Exception) {
                    // Keep the last complete check list when the host is offline.
                }
            }
            if (workspace != null) Content(m, workspace, refs, docs, queue)
            else Surface(Modifier.fillMaxSize()) {}
        }
    }
}

@Composable
private fun Content(m: TarazModel, work: Workspace?, refs: List<Reference>, docs: List<Document>, queue: List<Outbox>) {
    var pendingStore by remember(m.screen, work?.scope) { mutableStateOf<OperationConfirmation?>(null) }
    val editor = m.editor
    var saleItems by rememberSaveable(work?.scope, editor?.id) { mutableStateOf(false) }
    val context = LocalContext.current
    val versionName = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    fun back() {
        if (m.busy) return
        if (m.screen == "editor" && saleItems) saleItems = false
        else if (m.screen == "editor") m.closeEditor()
        else m.go(when {
            work == null -> "connect"
            m.screen in setOf("queue", "invoices", "people", "products", "checks", "stocktaking", "updates", "prices", "debt-reminders") -> "menu"
            else -> "home"
        })
    }
    BackHandler(m.screen != "home" && !(work == null && m.screen == "connect")) { back() }
    val titles = mapOf("connect" to "اتصال به تراز", "login" to "ورود به حساب تراز", "stores" to "انتخاب کسب‌وکار",
        "queue" to "اتصال و صف ارسال", "invoices" to "فاکتورها", "people" to "فهرست اشخاص", "products" to "کالاها",
        "updates" to "به‌روزرسانی", "checks" to "چک‌های دریافتنی و پرداختنی", "stocktaking" to "انبارگردانی",
        "menu" to "منوی عملیات", "prices" to "ثبت سریع قیمت فروش", "debt-reminders" to "یادآوری بدهکاران")
    val title = if (m.screen == "editor") m.editor?.let { editorLabel(it) }.orEmpty()
        else titles[m.screen] ?: "تراز همراه"
    val colors = MaterialTheme.colorScheme
    Scaffold(containerColor = colors.background, bottomBar = {
        if (work != null && m.screen in setOf("home", "menu")) {
            NavigationBar(containerColor = colors.surface) {
                NavigationBarItem(selected = m.screen == "home", onClick = { m.go("home") }, enabled = !m.busy,
                    icon = { Icon(Icons.Outlined.Home, null) }, label = { Text("داشبورد") })
                NavigationBarItem(selected = m.screen == "menu", onClick = { m.go("menu") }, enabled = !m.busy,
                    icon = { Icon(Icons.Outlined.Menu, null) }, label = { Text("منو") })
            }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            .imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                    .heightIn(min = 54.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val showBack = m.screen !in setOf("home", "menu") && !(work == null && m.screen == "connect")
                if (showBack) {
                    IconButton(onClick = ::back, enabled = !m.busy) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "بازگشت")
                    }
                } else {
                    Image(painterResource(R.drawable.taraz_icon), null, Modifier.size(39.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.headlineSmall)
                    if (!showBack && versionName.isNotBlank()) {
                        Text("نسخهٔ ${versionName.fa()}", style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant)
                    }
                }
                if (work == null && m.screen == "connect") {
                    TextButton(onClick = { m.go("updates") }, enabled = !m.busy) { Text("به‌روزرسانی") }
                }
            }
            if (m.busy) LinearProgressIndicator(Modifier.fillMaxWidth()) else HorizontalDivider(color = colors.outlineVariant)
            if (m.note.isNotBlank()) {
                Notice(m.note, Modifier.widthIn(max = 640.dp).padding(horizontal = 16.dp, vertical = 8.dp))
            }
            val body = Modifier.widthIn(max = 640.dp).fillMaxWidth().weight(1f)
            if (m.screen == "editor" && work != null && editor != null) {
                key(editor.id, saleItems) {
                    EditorView(m, work, editor, withLocalPeople(work, refs, docs), docs, body, saleItems) { saleItems = it }
                }
            } else if (m.screen == "people" && work != null) {
                PeopleDirectory(m, work, withLocalPeople(work, refs, docs).filter { it.kind == "persons" }, body)
            } else if (m.screen == "checks" && work != null) {
                ChecksScreen(m, work, body)
            } else if (m.screen == "products" && work != null) {
                ProductDirectory(m, work, refs, body)
            } else if (m.screen == "prices" && work != null) {
                SalePricesScreen(m, work, refs, body)
            } else if (m.screen == "stocktaking" && work != null) {
                StocktakingScreen(m, work, body)
            } else key(m.screen) {
                Column(body.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    when (m.screen) {
                        "connect" -> Connect(m, work)
                        "login" -> Login(m)
                        "stores" -> {
                            Status(m.status)
                            m.stores.forEach { store ->
                                Action(store.label, m.busy) {
                                    if (work == null) m.selectStore(store)
                                    else pendingStore = OperationConfirmation("تأیید فعال‌سازی کسب‌وکار",
                                        "برنامه اطلاعات مقصد را بارگیری می‌کند و فضای کار فعال را تغییر می‌دهد.",
                                        "تأیید فعال‌سازی", listOf("کسب‌وکار" to store.label, "سرور" to m.loginOrigin)) {
                                        m.selectStore(store)
                                    }
                                }
                            }
                        }
                        "queue" -> if (work != null) Queue(m, work, docs, queue)
                        "invoices" -> if (work != null) Invoices(m, work, docs, queue)
                        "updates" -> GitHubUpdateScreen(versionName)
                        "debt-reminders" -> if (work != null) DebtRemindersScreen(work)
                        "menu" -> if (work != null) OperationsMenu(m, work)
                        else -> if (work != null) Home(m, work, refs, docs, queue)
                    }
                }
            }
        }
    }
    OperationConfirmationDialog(pendingStore, { pendingStore = null }, enabled = !m.busy)
}

@Composable
private fun Connect(m: TarazModel, work: Workspace?) {
    val saved by m.repo.dao.workspaces().collectAsState(emptyList())
    if (saved.isNotEmpty()) Panel {
        SectionTitle("سرورها و فضاهای کار ذخیره‌شده")
        saved.forEach { workspace ->
            OutlinedCard(onClick = { m.openSavedWorkspace(workspace) }, enabled = !m.busy,
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(workspace.name + if (workspace.scope == work?.scope) " · فعال" else "")
                    Text(workspace.origin, style = MaterialTheme.typography.bodySmall)
                    Text("حساب: ${workspace.user} · باز کردن حتی آفلاین", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    Panel {
        Text("نشانی سرور محل کار را وارد کنید یا آن را در شبکهٔ محلی پیدا کنید.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Field("نشانی سرور", m.address, { m.address = it }, KeyboardType.Uri, ltr = true)
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(m.allowHttp, enabled = !m.busy, role = Role.Checkbox, onValueChange = { m.allowHttp = it }),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Checkbox(m.allowHttp, null, enabled = !m.busy)
            Text("اجازهٔ HTTP در شبکهٔ محلی مورد اعتماد")
        }
        Action("آزمایش اتصال", m.busy) { m.test(work, true) }
    }
    Action("جستجوی شبکهٔ محلی", m.busy, secondary = true) { m.discover() }
    m.found.forEach { server ->
        OutlinedCard(onClick = { m.address = server.origin }, enabled = !m.busy, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text(server.name, fontWeight = FontWeight.SemiBold)
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { Text(server.origin) }
            }
        }
    }
    Status(m.status)
}

@Composable
private fun Login(m: TarazModel) {
    var name by remember { mutableStateOf("") }
    var secret by remember(m.challenge) { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var answer by remember(m.captcha) { mutableStateOf("") }
    LaunchedEffect(m.loginOrigin) {
        snapshotFlow { m.busy }.first { !it }
        if (m.challenge.isEmpty()) m.refreshCaptcha()
    }
    Panel {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(m.loginOrigin, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (m.challenge.isEmpty()) {
            Field("نام کاربری", name, { name = it }, ltr = true)
            Field("رمز عبور", secret, { secret = it }, KeyboardType.Password, ltr = true, hidden = !showPassword)
            TextButton(onClick = { showPassword = !showPassword }) {
                Text(if (showPassword) "پنهان کردن رمز" else "نمایش رمز")
            }
            val captcha = m.captcha
            if (captcha != null) {
                val bitmap = remember(captcha) {
                    runCatching {
                        val bytes = android.util.Base64.decode(captcha.string("image").substringAfter(","), android.util.Base64.DEFAULT)
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                    }.getOrNull()
                }
                if (bitmap != null) Image(bitmap, "تصویر کپچا", Modifier.fillMaxWidth().height(80.dp))
                else Notice("تصویر کپچا بارگیری نشد.", error = true)
                Field("کد امنیتی", answer, { answer = it }, KeyboardType.Number, ltr = true)
            }
            if (captcha != null || !m.captchaReady) TextButton(onClick = { m.refreshCaptcha() }, enabled = !m.busy) { Text("دریافت کپچای جدید") }
        } else {
            Field("کد یک‌بار مصرف", secret, { secret = it }, KeyboardType.Number, ltr = true)
        }
        Action(if (m.challenge.isEmpty()) "ورود" else "تأیید کد", m.busy ||
            secret.isBlank() || (m.challenge.isEmpty() && (name.isBlank() || !m.captchaReady || (m.captcha != null && answer.isBlank()))) ||
            (m.challenge.isNotEmpty() && !secret.ascii().matches(Regex("[0-9]{6}")))) {
            val value = secret
            secret = ""
            m.login(name, value, answer)
        }
    }
    Status(m.status)
}

@Composable
private fun Status(status: ConnectionStatus) {
    val colors = MaterialTheme.colorScheme
    Panel {
        for ((label, value) in listOf("شبکه" to status.network, "سرویس تراز" to status.server, "پایگاه داده" to status.database)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                when (value) {
                    true -> StatusPill("در دسترس", colors.primaryContainer, colors.onPrimaryContainer)
                    false -> StatusPill("قطع", colors.errorContainer, colors.onErrorContainer)
                    null -> StatusPill("بررسی نشده", colors.surfaceContainerHigh, colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun Notice(message: String, modifier: Modifier = Modifier, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) colors.errorContainer else colors.secondaryContainer,
        contentColor = if (error) colors.onErrorContainer else colors.onSecondaryContainer,
        shape = MaterialTheme.shapes.medium
    ) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Icon(Icons.Outlined.Info, null, Modifier.size(20.dp))
            Text(message, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun Invoices(m: TarazModel, work: Workspace, docs: List<Document>, queue: List<Outbox>) {
    Panel {
        Action(if (work.permits("canPostSale")) "فاکتور فروش جدید" else "پیش‌نویس فروش جدید",
            m.busy || !work.permits("canCreateSaleInvoice")) { m.begin(work, "invoice", "sale") }
        Action("پیش‌نویس خرید جدید", m.busy || !work.permits("canCreatePurchaseInvoice"), secondary = true) {
            m.begin(work, "invoice", "purchase")
        }
    }
    val invoices = docs.filter { it.kind == "invoice" }
    if (invoices.isEmpty()) Notice("هنوز پیش‌نویسی روی گوشی ذخیره نشده است.")
    invoices.forEach { doc ->
        val form = JSONObject(doc.form)
        val current = queue.firstOrNull { it.localId == doc.id }
        val final = form.string("serverStatus") == "final"
        val display = when {
            final -> "فروش قطعی"
            current?.path == POST_SALE -> "فروش در انتظار ثبت قطعی"
            form.string("type") == "sale" -> "پیش‌نویس فروش"
            else -> "پیش‌نویس خرید"
        }
        Panel {
            SectionTitle(display + " · " + (doc.number ?: doc.id.take(8)).fa())
            Text(form.string("date"), style = MaterialTheme.typography.bodyMedium)
            QueueState(current?.state, current?.let { stateLabel(it.state) } ?: "فرم روی گوشی")
            if (final) Text("ثبت قطعی در سرور تأیید شد")
            else if (current == null || current.state == "ACK") TextButton(
                onClick = { m.begin(work, "invoice", form.string("type"), doc) },
                enabled = !m.busy && work.permits(permission("invoice", form.string("type")))
            ) { Text("باز کردن") }
            else TextButton(onClick = { m.go("queue") }) { Text("وضعیت ارسال") }
        }
    }
}

internal fun timestamp(value: Long): String {
    if (value <= 0) return "هنوز انجام نشده"
    val localDate = java.time.Instant.ofEpochMilli(value).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
    return jalali(localDate) + "  " + SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(value)).fa()
}

@Composable
private fun ConnectionDetails(m: TarazModel, work: Workspace) {
    var pending by remember { mutableStateOf<OperationConfirmation?>(null) }
    Panel {
        SectionTitle(work.name)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(work.origin, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Status(m.status)
    Panel {
        Text("آخرین بارگیری", style = MaterialTheme.typography.labelLarge)
        Text(timestamp(work.downloaded), style = MaterialTheme.typography.bodyMedium)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text("آخرین تأیید همگام‌سازی", style = MaterialTheme.typography.labelLarge)
        Text(timestamp(work.lastSync), style = MaterialTheme.typography.bodyMedium)
    }
    Action("آزمایش اتصال", m.busy, secondary = true) { m.test(work, false) }
    Action("بارگیری دوباره", m.busy, secondary = true) { pending = reloadConfirmation(m, work) }
    Action("تغییر کسب‌وکار", m.busy, secondary = true) { m.switchStore(work) }
    Action("تغییر سرور یا حساب", m.busy, secondary = true) {
        m.address = work.origin
        m.allowHttp = work.origin.startsWith("http://")
        m.go("connect")
    }
    OperationConfirmationDialog(pending, { pending = null }, enabled = !m.busy)
}

private fun reloadConfirmation(m: TarazModel, work: Workspace) = OperationConfirmation(
    "تأیید بارگیری دوباره", "اطلاعات مرجع و مجوزهای این کسب‌وکار از تراز دوباره بارگیری می‌شوند.",
    "تأیید بارگیری", listOf("کسب‌وکار" to work.name, "سرور" to work.origin)
) { m.refresh(work) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Queue(m: TarazModel, work: Workspace, docs: List<Document>, queue: List<Outbox>) {
    var duplicate by remember { mutableStateOf<Outbox?>(null) }
    var conflict by remember { mutableStateOf<Outbox?>(null) }
    var pending by remember { mutableStateOf<OperationConfirmation?>(null) }
    var connectionTab by rememberSaveable(work.scope) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        SegmentedButton(connectionTab.not(), { connectionTab = false },
            SegmentedButtonDefaults.itemShape(0, 2)) { Text("صف ارسال") }
        SegmentedButton(connectionTab, { connectionTab = true },
            SegmentedButtonDefaults.itemShape(1, 2)) { Text("اتصال") }
    }
    if (connectionTab) {
        ConnectionDetails(m, work)
        return
    }
    SectionTitle("عملیات ذخیره‌شده · ${queue.size.toString().fa()}")
    if (queue.isEmpty()) Notice("صف ارسال خالی است.")
    if (queue.any { it.state == "QUEUED" }) Action("ارسال موارد آماده", m.busy) {
        pending = OperationConfirmation("تأیید ارسال صف",
            "عملیات تأییدشدهٔ آماده برای ثبت در تراز ارسال می‌شوند.",
            "تأیید ارسال", listOf("کسب‌وکار" to work.name)) { m.repo.schedule(work.scope) }
    }
    val docsById = remember(docs) { docs.associateBy { it.id } }
    val latestByLocalId = remember(queue) { queue.asReversed().associateBy { it.localId } }
    queue.forEach { task ->
        val doc = docsById[task.localId]
        val parent = task.dependsOn?.let(docsById::get)
        val waiting = parent != null && parent.remoteId == null
        val parentReview = waiting && latestByLocalId[parent?.id]?.state == "REVIEW"
        val state = if (parentReview) "REVIEW" else task.state
        fun confirmRetry() {
            pending = OperationConfirmation("ارسال مجدد عملیات",
                "همین عملیات با شناسهٔ قبلی دوباره برای تراز فرستاده می‌شود.",
                "تأیید تلاش دوباره", listOf("نوع عملیات" to documentLabel(task),
                    "شناسهٔ عملیات" to task.id.take(8).fa(), "کسب‌وکار" to work.name)) { m.retry(work, task) }
        }
        Panel {
            SectionTitle(documentLabel(task) + " · " + (doc?.number ?: task.localId.take(8)).fa())
            Text(timestamp(task.created), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (task.kind == "receipt") {
                val data = JSONObject(task.template)
                val amount = data.string("amount")
                val currency = data.string("currency")
                Text("${amount.money()} $currency", style = MaterialTheme.typography.titleLarge)
                rialEquivalent(amount, currency)?.let { Text("معادل $it", style = MaterialTheme.typography.bodyMedium) }
            }
            QueueState(state, stateLabel(state))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (task.state == "ACK" && task.reason.isBlank()) Text(
                    when {
                        task.path == POST_SALE -> "ثبت قطعی فاکتور در سرور تأیید شد"
                        task.kind == "invoice" -> "پیش‌نویس روی سرور ذخیره شد"
                        else -> "ثبت در سرور تأیید شد"
                    })
                if (waiting) Text(if (parentReview) "پروندهٔ شخص وابسته نیازمند بررسی است." else "در انتظار شناسهٔ شخص از سرور")
                if (task.reason.isNotBlank()) Text(task.reason)
                task.supersedes?.let { Text("اصلاح عملیات ${it.take(8).fa()}") }
                when (task.problem) {
                    "AUTH" -> TextButton({ m.beginReauth(work) }, enabled = !m.busy) { Text("ورود دوباره با همین حساب") }
                    "PERMISSION" -> TextButton({ pending = reloadConfirmation(m, work) }, enabled = !m.busy) { Text("بررسی دوبارهٔ مجوزها") }
                    DUPLICATE -> TextButton({ duplicate = task }, enabled = !m.busy) { Text("بررسی موارد مشابه") }
                    "CONFLICT" -> TextButton({ conflict = task }) { Text("مشاهدهٔ تعارض") }
                    "VALIDATION" -> if (task.state == "REVIEW") {
                        if (task.kind == "receipt" && doc != null) {
                            TextButton({ m.correctReceipt(doc, task) }, enabled = !m.busy) { Text("اصلاح رسید") }
                        } else if (task.path == POST_SALE) {
                            TextButton(::confirmRetry, enabled = !m.busy) { Text("تلاش دوباره پس از رفع خطا") }
                        }
                    }
                    "BACKEND", "UNKNOWN" -> TextButton(::confirmRetry, enabled = !m.busy) { Text("بررسی دوبارهٔ همین عملیات") }
                    "" -> if (task.state == "QUEUED" && !waiting) {
                        TextButton(::confirmRetry, enabled = !m.busy) { Text("تلاش دوباره") }
                    }
                }
            }
        }
    }
    duplicate?.let { task ->
        val detail = runCatching { JSONObject(task.detail) }.getOrNull()
        AlertDialog(onDismissRequest = { duplicate = null }, title = { Text("پرونده‌های مشابه") }, text = {
            Column(Modifier.heightIn(max = 350.dp).verticalScroll(rememberScrollState())) {
                detail?.optJSONArray("matches").objects().forEach { match ->
                    val person = match.getJSONObject("person")
                    Text(person.string("name"), fontWeight = FontWeight.Bold)
                    Text(match.optJSONArray("reasons").objects().joinToString("، ") { it.string("title") })
                    TextButton({
                        duplicate = null
                        pending = OperationConfirmation("تأیید انتخاب پروندهٔ موجود",
                            "عملیات وابسته در صف به پروندهٔ انتخاب‌شده وصل می‌شوند.",
                            "تأیید اتصال پرونده", listOf("شخص" to person.string("name"),
                                "کسب‌وکار" to work.name)) { m.useDuplicate(work, task, person.getString("id")) }
                    }) {
                        Text("انتخاب همین شخص")
                    }
                }
            }
        }, confirmButton = {
            TextButton({
                duplicate = null
                pending = OperationConfirmation("تأیید ثبت پروندهٔ تازه",
                    "تراز پروندهٔ مشابه پیدا کرده است. با تأیید شما، درخواست ایجاد پروندهٔ جداگانه ارسال می‌شود.",
                    "تأیید ایجاد شخص تازه", listOf("کسب‌وکار" to work.name)) { m.useDuplicate(work, task, null) }
            }, enabled = !detail?.string("token").isNullOrBlank()) { Text("ایجاد پروندهٔ تازه") }
        }, dismissButton = { TextButton({ duplicate = null }) { Text("بعداً") } })
    }
    conflict?.let { task ->
        val current = JSONObject(task.detail.ifBlank { "{}" }).optJSONObject("current")
        AlertDialog(onDismissRequest = { conflict = null }, title = { Text("تعارض با سامانه") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(task.reason)
                current?.let {
                    val label = when (it.string("status")) {
                        "draft" -> "پیش‌نویس"
                        "posted", "final", "finalized" -> "قطعی"
                        else -> it.string("status")
                    }
                    Text("وضعیت سرور  $label")
                    Text("نسخهٔ سرور  ${it.string("version").fa()}")
                    if (it.string("invoiceNumber").isNotBlank()) Text("شمارهٔ سند  ${it.string("invoiceNumber").fa()}")
                }
                Text("نسخهٔ روی گوشی حفظ شده است. وضعیت سند را در دفتر بررسی کنید.")
            }
        }, confirmButton = { TextButton({ conflict = null }) { Text("بستن") } })
    }
    OperationConfirmationDialog(pending, { pending = null }, enabled = !m.busy)
}

@Composable
private fun QueueState(state: String?, label: String) {
    val colors = MaterialTheme.colorScheme
    when (state) {
        "REVIEW" -> StatusPill(label, colors.errorContainer, colors.onErrorContainer)
        "ACK" -> StatusPill(label, colors.secondaryContainer, colors.onSecondaryContainer)
        "SENDING" -> StatusPill(label, colors.secondaryContainer, colors.onSecondaryContainer)
        "QUEUED" -> StatusPill(label, colors.tertiaryContainer, colors.onTertiaryContainer)
        else -> StatusPill(label, colors.surfaceContainerHigh, colors.onSurfaceVariant)
    }
}

internal fun stateLabel(state: String) = when (state) {
    "SENDING" -> "در حال ارسال"
    "ACK" -> "تأییدشده"
    "REVIEW" -> "نیازمند بررسی"
    "RESOLVED" -> "بررسی‌شده"
    else -> "در صف"
}

internal fun documentLabel(task: Outbox) = when (task.kind) {
    "person" -> "شخص"
    "invoice" -> when {
        task.path == POST_SALE -> "ثبت قطعی فروش"
        JSONObject(task.template).string("type") == "purchase" -> "پیش‌نویس خرید"
        else -> "پیش‌نویس فروش"
    }
    else -> if (JSONObject(task.template).string("type") == "pay") "رسید پرداخت" else "رسید دریافت"
}

private fun editorLabel(editor: Editor) = when (editor.kind) {
    "person" -> "شخص جدید"
    "invoice" -> when {
        editor.fields.optBoolean("quickSale") -> "فروش سریع"
        editor.fields.string("type") == "purchase" -> "پیش‌نویس خرید"
        else -> "پیش‌نویس فروش"
    }
    else -> if (editor.fields.string("type") == "pay") "ثبت پرداخت" else "ثبت دریافت"
}

private fun withLocalPeople(work: Workspace, refs: List<Reference>, docs: List<Document>) = refs +
    docs.filter { it.kind == "person" }.map { doc ->
        val form = JSONObject(doc.form)
        Reference(work.scope, "persons", "local:${doc.id}", form.string("name"),
            obj("detail" to (doc.number ?: if (doc.remoteId == null) "در انتظار ثبت" else "پروندهٔ موجود"),
                "remoteId" to doc.remoteId, "code" to doc.number, "mobile" to form.string("mobile")).toString())
    }

@Composable
internal fun Action(label: String, disabled: Boolean, secondary: Boolean = false, onClick: () -> Unit) {
    val modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
    val shape = MaterialTheme.shapes.medium
    if (secondary) OutlinedButton(onClick, modifier, enabled = !disabled, shape = shape) { Text(label) }
    else Button(onClick, modifier, enabled = !disabled, shape = shape) { Text(label) }
}

@Composable
internal fun Field(label: String, value: String, change: (String) -> Unit, keyboard: KeyboardType = KeyboardType.Text,
    ltr: Boolean = false, hidden: Boolean = false, leadingIcon: @Composable (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    OutlinedTextField(value, change, label = { Text(label) }, modifier = Modifier.fillMaxWidth(), singleLine = true,
        shape = MaterialTheme.shapes.medium, leadingIcon = leadingIcon,
        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = colors.outline,
            focusedContainerColor = colors.surface, unfocusedContainerColor = colors.surface),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = if (ltr)
            androidx.compose.ui.text.style.TextDirection.Ltr else androidx.compose.ui.text.style.TextDirection.Content),
        visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None)
}

@Composable
internal fun Picker(label: String, selection: String, choices: List<Choice>, selected: (String) -> Unit,
    searchable: Boolean = true) {
    var open by remember { mutableStateOf(false) }
    val value = choices.firstOrNull { it.id == selection }
    val colors = MaterialTheme.colorScheme
    OutlinedCard(onClick = { open = true }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.outlinedCardColors(containerColor = colors.surface),
        border = BorderStroke(1.dp, colors.outline)) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelLarge)
                Text(value?.label ?: "انتخاب کنید", style = MaterialTheme.typography.bodyMedium,
                    color = if (value == null) colors.onSurfaceVariant else colors.onSurface)
                value?.detail?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            Icon(Icons.Outlined.KeyboardArrowDown, null, tint = colors.primary)
        }
    }
    if (open) {
        var query by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (searchable) Field("جستجو", query, { query = it }, leadingIcon = { Icon(Icons.Outlined.Search, null) })
                val matching = remember(choices, query) {
                    choices.filter { it.label.searchKey().contains(query.searchKey()) || it.detail.searchKey().contains(query.searchKey()) }
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
                    if (matching.isEmpty()) item { Text("موردی پیدا نشد.", Modifier.padding(vertical = 12.dp)) }
                    items(matching, key = { it.id }) { choice ->
                        TextButton(onClick = { selected(choice.id); open = false }, modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(choice.label)
                                    if (choice.detail.isNotBlank()) Text(choice.detail, style = MaterialTheme.typography.bodySmall)
                                }
                                if (choice.id == selection) Icon(Icons.Outlined.Check, "انتخاب‌شده")
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton({ open = false }) { Text("بستن") } })
    }
}

