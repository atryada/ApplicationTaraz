package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun EditorView(
    m: TarazModel, work: Workspace, editor: Editor, refs: List<Reference>, docs: List<Document>, modifier: Modifier,
    saleItems: Boolean, onSaleStepChange: (Boolean) -> Unit
) {
    var pending by remember { mutableStateOf<OperationConfirmation?>(null) }
    var validation by remember { mutableStateOf("") }
    val form = editor.fields
    val sale = editor.kind == "invoice" && form.string("type") == "sale"
    val postSale = sale && work.permits("canPostSale")
    val saleLines = if (saleItems) form.optJSONArray("items").objects() else emptyList()
    val current = docs.firstOrNull { it.id == editor.id }
    val update = { fields: JSONObject -> validation = ""; m.update(work, fields) }
    fun set(key: String, value: String) = update(JSONObject(form.toString()).put(key, value))
    fun options(kind: String) = refs.filter { it.kind == kind }.map {
        val info = it.data()
        Choice(it.id, it.name, listOf(info.string("detail"), info.string("code"), info.string("barcode"))
            .filter(String::isNotBlank).joinToString(" · "))
    }

    val focus = LocalFocusManager.current
    val onlyWarehouse = refs.singleOrNull { it.kind == "warehouses" }
    LaunchedEffect(editor.id, onlyWarehouse?.id) {
        if (sale && onlyWarehouse != null && m.editor?.fields?.string("warehouseId") == "") {
            set("warehouseId", onlyWarehouse.id)
        }
    }
    Column(modifier) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (editor.kind) {
                "person" -> {
                    Panel {
                        SectionTitle("مشخصات شخص")
                        Picker("نوع شخص", form.string("type"), listOf(Choice("real", "حقیقی"), Choice("legal", "حقوقی")), { set("type", it) })
                        if (form.string("type") == "legal") {
                            Field("نام شرکت", form.string("companyName"), { set("companyName", it) })
                        } else {
                            Field("نام", form.string("firstName"), { set("firstName", it) })
                            Field("نام خانوادگی", form.string("lastName"), { set("lastName", it) })
                        }
                        Picker("نقش", form.string("role"), personRoleChoices(refs), { set("role", it) })
                        val groups = options("person_groups")
                        if (groups.isNotEmpty()) Picker("گروه", form.string("groupId"), listOf(Choice("", "بدون گروه")) + groups,
                            { set("groupId", it) })
                        Field(if (form.string("type") == "legal") "شناسهٔ ملی شرکت" else "کد ملی",
                            form.string("nationalId"), { set("nationalId", it) }, KeyboardType.Number, ltr = true)
                    }
                    Panel {
                        SectionTitle("اطلاعات تماس")
                        Field("همراه", form.string("mobile"), { set("mobile", it) }, KeyboardType.Phone, ltr = true)
                        Field("تلفن", form.string("phone"), { set("phone", it) }, KeyboardType.Phone, ltr = true)
                        Field("ایمیل", form.string("email"), { set("email", it) }, KeyboardType.Email, ltr = true)
                        Field("نشانی", form.string("address"), { set("address", it) })
                    }
                    val fullName = if (form.string("type") == "legal") form.string("companyName").trim()
                        else listOf(form.string("firstName"), form.string("lastName")).joinToString(" ").trim()
                    val found = if (fullName.isBlank()) null else refs.firstOrNull {
                        it.kind == "persons" && it.name.searchKey() == fullName.searchKey()
                    }
                    if (found != null) Notice("نام مشابه در فهرست گوشی · ${found.name}")
                }
                else -> {
                    val balances = if (editor.kind == "receipt") rememberPersonBalances(m, work) else null
                    if (saleItems) {
                        SaleHeaderSummary(form, refs) { onSaleStepChange(false) }
                        if (saleLines.isEmpty()) Notice("برای شروع، کالا را از فهرست انتخاب کنید.")
                        InvoiceLines(form, refs, work.currency, update, quickSale = true) { m.editor?.fields ?: form }
                    } else Panel {
                        SectionTitle(when {
                            sale -> "۱ از ۲ · سربرگ فاکتور"
                            editor.kind == "receipt" -> "مشخصات رسید"
                            else -> "مشخصات فاکتور"
                        })
                        PersonPicker(form.string("personId"), refs.filter { it.kind == "persons" }, { set("personId", it) },
                            if (work.permits("canManagePersons") && !m.busy) m::newPerson else null, balances, work.currency)
                        PersianDateField(form.string("date"), work, editor.kind == "receipt") { set("date", it) }
                        if (editor.kind == "invoice") {
                            if (current?.remoteId != null) Text("پیش‌نویس شمارهٔ ${current.number.orEmpty().fa()}، نسخهٔ ${current.version.toString().fa()}")
                            Picker("انبار", form.string("warehouseId"), options("warehouses"), { set("warehouseId", it) })
                        }
                    }
                    if (editor.kind == "receipt") {
                        Panel {
                            SectionTitle("مبلغ و منبع وجه")
                            ReceiptAmountField(form.string("amount"), work.currency) { set("amount", it) }
                            val channel = form.string("paymentChannel")
                            Picker("روش پرداخت", channel, listOf(Choice("cashbox", "نقد"), Choice("transfer", "حواله"),
                                Choice("card", "کارت"), Choice("pos", "کارتخوان")), {
                                update(JSONObject(form.toString()).put("paymentChannel", it).removeKey("resourceId"))
                            })
                            val resourceKind = if (channel == "cashbox") "cashboxes" else "accounts"
                            Picker(if (channel == "cashbox") "صندوق" else "حساب بانکی", form.string("resourceId"), options(resourceKind),
                                { set("resourceId", it) })
                        }
                        Panel {
                            SectionTitle("جزئیات تکمیلی")
                            Field("ساعت (اختیاری)", form.string("time"), { set("time", it) }, ltr = true)
                            Field("شمارهٔ پیگیری (اختیاری)", form.string("trackingNumber"), { set("trackingNumber", it) })
                            Field("شرح (اختیاری)", form.string("description"), { set("description", it) })
                        }
                    } else if (!sale) {
                        SectionTitle("اقلام فاکتور")
                        InvoiceLines(form, refs, work.currency, update) { m.editor?.fields ?: form }
                    }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (validation.isNotBlank()) Notice(validation, error = true)
                if (saleItems) {
                    val total = quickSaleTotal(saleLines)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${saleLines.size.toString().fa()} ردیف کالا", style = MaterialTheme.typography.labelLarge)
                        if (saleLines.isNotEmpty() && total != null) {
                            Text("جمع کل: ${total.toPlainString().money()} ${work.currency}",
                                Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                textAlign = TextAlign.End)
                        }
                    }
                    SaleProductPicker(m, work, form, refs, update, primary = saleLines.isEmpty())
                }
                Action(when (editor.kind) {
                    "receipt" -> "مرور و ذخیرهٔ رسید"
                    "invoice" -> when {
                        saleItems -> if (postSale) "بازبینی ثبت قطعی فروش" else "بازبینی پیش‌نویس فروش"
                        sale -> "ادامه به اقلام فاکتور"
                        else -> "ذخیره و قرار دادن در صف"
                    }
                    else -> "ذخیرهٔ شخص"
                }, m.busy || (saleItems && saleLines.isEmpty())) {
                    focus.clearFocus()
                    runCatching {
                        if (sale && !saleItems) {
                            validateSaleHeader(work, form, refs)
                            onSaleStepChange(true)
                        } else {
                            val body = validateAndSerialize(work, editor.id, editor.kind, form, refs)
                            pending = editorConfirmation(work, editor, body, refs, postSale) { m.save(work, editor, body, postSale) }
                        }
                    }.onFailure { validation = it.message ?: "فرم معتبر نیست." }
                }
            }
        }
    }
    OperationConfirmationDialog(pending, { pending = null }, enabled = !m.busy)
}

@Composable
private fun SaleHeaderSummary(form: JSONObject, refs: List<Reference>, onEdit: () -> Unit) {
    val person = refs.firstOrNull { it.kind == "persons" && it.id == form.string("personId") }
    val warehouse = refs.firstOrNull { it.kind == "warehouses" && it.id == form.string("warehouseId") }
    Panel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("۲ از ۲ · اقلام فاکتور", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            TextButton(onClick = onEdit) { Text("ویرایش سربرگ") }
        }
        Text(person?.name ?: "طرف‌حساب نامعتبر", style = MaterialTheme.typography.titleMedium)
        Text("تاریخ: ${form.string("date").fa()}   ·   انبار: ${warehouse?.name ?: "نامعتبر"}",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun editorConfirmation(work: Workspace, editor: Editor, body: JSONObject, refs: List<Reference>, postSale: Boolean,
    onConfirm: () -> Unit): OperationConfirmation {
    fun label(kind: String, id: String) = refs.firstOrNull { it.kind == kind && it.id == id }?.name ?: id
    val business = "کسب‌وکار" to work.name
    val party = "طرف‌حساب" to label("persons", body.string("personId"))
    val date = "تاریخ" to editor.fields.string("date")
    return when (editor.kind) {
        "receipt" -> {
            val direction = if (body.string("type") == "receive") "دریافت" else "پرداخت"
            val source = if (body.string("paymentChannel") == "cashbox") "cashboxes" else "accounts"
            val amount = body.string("amount")
            OperationConfirmation("تأیید رسید $direction",
                "با تأیید شما، رسید در صف ثبت قرار می‌گیرد و با اتصال به تراز ارسال می‌شود. ثبت در تراز می‌تواند ماندهٔ حساب‌ها را تغییر دهد.",
                "تأیید ثبت $direction", listOf("مبلغ" to "${amount.money()} ${work.currency}", party,
                    "حساب یا صندوق" to label(source, body.string("resourceId")),
                    date, business, "معادل ریالی" to rialEquivalent(amount, work.currency).orEmpty(),
                    "شمارهٔ پیگیری" to body.string("trackingNumber"), "شرح" to body.string("description")), onConfirm)
        }
        "person" -> OperationConfirmation("بازبینی پروندهٔ شخص",
            "با تأیید شما، پروندهٔ شخص در صف ثبت قرار می‌گیرد و با اتصال به تراز ارسال می‌شود. نام، نقش و اطلاعات تماس را بررسی کنید.",
            "تأیید ثبت شخص", listOf(business, "نام" to body.string("name"),
                "نوع شخص" to if (body.string("personType") == "legal") "حقوقی" else "حقیقی",
                "نقش" to (personRoleChoices(refs).firstOrNull { it.id == body.string("role") }?.label ?: body.string("role")),
                "گروه" to label("person_groups", body.string("groupId")), "همراه" to body.string("mobile").fa(),
                "تلفن" to body.string("phone").fa(), "ایمیل" to body.string("email")), onConfirm)
        else -> {
            val type = if (body.string("type") == "sale") "فروش" else "خرید"
            val total = if (postSale) finalSaleBody(body, "", work, null).getJSONObject("invoice").string("totalAmount") else ""
            OperationConfirmation(if (postSale) "تأیید ثبت قطعی فاکتور فروش" else "تأیید پیش‌نویس فاکتور $type",
                if (postSale) "فروش به‌صورت نسیه ثبت می‌شود. ثبت قطعی روی موجودی و حساب مشتری اثر می‌گذارد و رسید دریافت صادر نمی‌کند."
                else "با تأیید شما، این نسخهٔ پیش‌نویس در صف ارسال به تراز قرار می‌گیرد.",
                if (postSale) "تأیید ثبت قطعی" else "تأیید ارسال پیش‌نویس",
                listOf("مبلغ فاکتور" to if (postSale) "${total.money()} ${work.currency}" else "", business, party, date,
                    "انبار" to label("warehouses", body.string("warehouseId")),
                    "تعداد ردیف کالا" to (body.optJSONArray("items")?.length() ?: 0).toString().fa()), onConfirm)
        }
    }
}

private fun JSONObject.removeKey(key: String) = apply { remove(key) }

@Composable
private fun InvoiceLines(form: JSONObject, refs: List<Reference>, currency: String, update: (JSONObject) -> Unit,
    quickSale: Boolean = false, latestForm: () -> JSONObject) {
    var pendingRemoval by remember { mutableStateOf<OperationConfirmation?>(null) }
    var expandedLine by remember { mutableIntStateOf(-1) }
    val items = form.optJSONArray("items").objects()
    val products = remember(refs) { refs.filter { it.kind == "products" }.associateBy { it.id } }
    val choices = remember(products, quickSale) { if (quickSale) emptyList() else products.values.map {
        val data = it.data()
        Choice(it.id, it.name, listOf(data.string("code"), data.string("barcode")).filter(String::isNotBlank).joinToString("  "))
    } }
    fun replace(new: List<JSONObject>) = update(JSONObject(form.toString()).put("items", JSONArray(new)))
    fun pick(id: String): JSONObject {
        val product = products.getValue(id).data()
        val firstUnit = product.units().firstOrNull()
        val price = product.string(if (form.string("type") == "sale") "salePrice" else "purchasePrice")
        return obj("productId" to id, "selectedUnit" to firstUnit?.string("name").orEmpty(), "quantity" to "۱",
            "unitPrice" to price.fa(), "discountPercent" to "۰", "taxPercent" to product.string("taxPercent").ifBlank { "0" }.fa())
    }
    items.forEachIndexed { index, line ->
        val reference = products[line.string("productId")]
        val product = reference?.data()
        val selectedUnit = line.string("selectedUnit")
        val productUnits = product?.units().orEmpty()
        fun replaceLine(changed: JSONObject) = replace(items.toMutableList().apply { set(index, changed) })
        fun set(key: String, value: String) {
            replaceLine(JSONObject(line.toString()).put(key, value))
        }
        Panel {
            if (quickSale) {
                SectionTitle(reference?.name ?: "قلم ${(index + 1).toString().fa()}")
                val count = line.string("quantity").decimal()
                val unitPrice = line.string("unitPrice").decimal()
                fun step(delta: Int) {
                    val current = latestForm()
                    val latestItems = current.optJSONArray("items").objects().toMutableList()
                    val item = latestItems.getOrNull(index) ?: return
                    if (item.string("productId") != line.string("productId")) return
                    val next = (item.string("quantity").decimal() ?: return) + delta.toBigDecimal()
                    if (next.signum() <= 0 || next.toPlainString().decimal() == null) return
                    latestItems[index] = JSONObject(item.toString()).put("quantity", next.toPlainString())
                    update(current.withSaleItems(latestItems))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val role = when (productUnits.indexOfFirst { it.string("name") == selectedUnit }) {
                        -1 -> "واحد"
                        0 -> "واحد اصلی"
                        else -> "واحد فرعی"
                    }
                    Text("$role: ${selectedUnit.ifBlank { "—" }}", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    SaleQuantityControls(line.string("quantity").fa(), selectedUnit,
                        count != null, count != null && count > 1.toBigDecimal(), { step(1) }, { step(-1) })
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SaleLineAmount("قیمت واحد", unitPrice, currency, Modifier.weight(1f))
                    val gross = if (count != null && unitPrice != null) count * unitPrice else null
                    SaleLineAmount("مبلغ قبل از تخفیف و مالیات", gross, currency, Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SaleLineAmount("جمع نهایی ردیف", quickSaleTotal(listOf(line)), currency, Modifier.weight(1f), accent = true)
                    TextButton(onClick = { expandedLine = if (expandedLine == index) -1 else index }) {
                        Text(if (expandedLine == index) "بستن جزئیات" else "ویرایش قلم")
                    }
                }
            }
            else Picker("کالا", line.string("productId"), choices, { id ->
                replace(items.toMutableList().apply { set(index, pick(id)) })
            })
            if (!quickSale || expandedLine == index) {
                val units = productUnits.mapIndexed { position, unit ->
                    Choice(unit.string("name"), unit.string("name"),
                        if (quickSale) { if (position == 0) "واحد اصلی" else "واحد فرعی" }
                        else "ضریب ${unit.string("factor").fa()}")
                }
                Picker("واحد", selectedUnit, units, {
                    if (quickSale && product != null) replaceLine(line.changeSaleUnit(product, it))
                    else set("selectedUnit", it)
                })
                Field("تعداد", line.string("quantity"), { set("quantity", it) }, KeyboardType.Decimal, ltr = true)
                Field("قیمت واحد ($currency)", line.string("unitPrice"), { set("unitPrice", it) }, KeyboardType.Decimal, ltr = true)
                Field("تخفیف (درصد)", line.string("discountPercent"), { set("discountPercent", it) },
                    KeyboardType.Decimal, ltr = true)
                Field("مالیات (درصد)", line.string("taxPercent"), { set("taxPercent", it) }, KeyboardType.Decimal, ltr = true)
                TextButton({
                    pendingRemoval = OperationConfirmation("تأیید حذف قلم",
                        "این ردیف از پیش‌نویس محلی فاکتور حذف می‌شود.", "حذف قلم",
                        listOf("کالا" to reference?.name.orEmpty())) {
                        expandedLine = -1
                        replace(items.filterIndexed { position, _ -> position != index })
                    }
                },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("حذف قلم") }
            }
        }
    }
    if (!quickSale) key(items.size) {
        Picker("افزودن کالا با نام، کد یا بارکد", "", choices, { replace(items + pick(it)) })
    }
    OperationConfirmationDialog(pendingRemoval, { pendingRemoval = null })
}

@Composable
private fun SaleLineAmount(label: String, amount: java.math.BigDecimal?, currency: String,
    modifier: Modifier = Modifier, accent: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        Text(amount?.let { "${it.toPlainString().money()} $currency" } ?: "—",
            style = if (accent) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            color = if (accent) colors.primary else colors.onSurface)
    }
}

