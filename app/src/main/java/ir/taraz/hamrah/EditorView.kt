package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun EditorView(
    m: TarazModel, work: Workspace, editor: Editor, refs: List<Reference>, docs: List<Document>, modifier: Modifier
) {
    var pending by remember { mutableStateOf<JSONObject?>(null) }
    var validation by remember { mutableStateOf("") }
    val form = editor.fields
    val current = docs.firstOrNull { it.id == editor.id }
    val update = { fields: JSONObject -> validation = ""; m.update(work, fields) }
    fun set(key: String, value: String) = update(JSONObject(form.toString()).put(key, value))
    fun options(kind: String) = refs.filter { it.kind == kind }.map {
        val info = it.data()
        Choice(it.id, it.name, listOf(info.string("detail"), info.string("code"), info.string("barcode"))
            .filter(String::isNotBlank).joinToString(" · "))
    }

    val focus = LocalFocusManager.current
    Column(modifier) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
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
                    Panel {
                        SectionTitle(if (editor.kind == "receipt") "مشخصات رسید" else "مشخصات فاکتور")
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
                    } else {
                        SectionTitle("اقلام فاکتور")
                        InvoiceLines(form, refs, work.currency, update)
                    }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (validation.isNotBlank()) Notice(validation, error = true)
                Action(when (editor.kind) {
                    "receipt" -> "مرور و ذخیرهٔ رسید"
                    "invoice" -> "ذخیره و قرار دادن در صف"
                    else -> "ذخیرهٔ شخص"
                }, m.busy) {
                    focus.clearFocus()
                    val result = runCatching { validateAndSerialize(work, editor.id, editor.kind, form, refs) }
                    result.onSuccess { if (editor.kind == "receipt") pending = it else m.save(work, editor, it) }
                        .onFailure { validation = it.message ?: "فرم معتبر نیست." }
                }
            }
        }
    }
    pending?.let { body ->
        AlertDialog(onDismissRequest = { pending = null }, title = { Text("خلاصهٔ رسید") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (body.string("type") == "receive") "دریافت" else "پرداخت")
                Text("طرف‌حساب  ${options("persons").firstOrNull { it.id == body.string("personId") }?.label.orEmpty()}")
                val sources = options(if (body.string("paymentChannel") == "cashbox") "cashboxes" else "accounts")
                Text("منبع وجه  ${sources.firstOrNull { it.id == body.string("resourceId") }?.label.orEmpty()}")
                Text("تاریخ  ${form.string("date")}")
                val amount = body.string("amount")
                Text("${amount.money()} ${work.currency}", style = MaterialTheme.typography.titleLarge)
                rialEquivalent(amount, work.currency)?.let { Text("معادل $it") }
            }
        }, confirmButton = {
            Button({ pending = null; m.save(work, editor, body) }, enabled = !m.busy) { Text("ذخیره روی گوشی") }
        }, dismissButton = { TextButton({ pending = null }) { Text("ویرایش") } })
    }
}

private fun JSONObject.removeKey(key: String) = apply { remove(key) }

@Composable
private fun InvoiceLines(form: JSONObject, refs: List<Reference>, currency: String, update: (JSONObject) -> Unit) {
    val items = form.optJSONArray("items").objects()
    val products = refs.filter { it.kind == "products" }
    val choices = products.map {
        val data = it.data()
        Choice(it.id, it.name, listOf(data.string("code"), data.string("barcode")).filter(String::isNotBlank).joinToString("  "))
    }
    fun replace(new: List<JSONObject>) = update(JSONObject(form.toString()).put("items", JSONArray(new)))
    fun pick(id: String): JSONObject {
        val product = products.first { it.id == id }.data()
        val firstUnit = product.units().firstOrNull()
        val price = product.string(if (form.string("type") == "sale") "salePrice" else "purchasePrice")
        return obj("productId" to id, "selectedUnit" to firstUnit?.string("name").orEmpty(), "quantity" to "۱",
            "unitPrice" to price.fa(), "discountPercent" to "۰", "taxPercent" to product.string("taxPercent").ifBlank { "0" }.fa())
    }
    items.forEachIndexed { index, line ->
        val product = products.firstOrNull { it.id == line.string("productId") }?.data()
        fun set(key: String, value: String) {
            val changed = JSONObject(line.toString()).put(key, value)
            replace(items.toMutableList().apply { set(index, changed) })
        }
        Panel {
            Picker("کالا", line.string("productId"), choices, { id ->
                replace(items.toMutableList().apply { set(index, pick(id)) })
            })
            val units = product?.units().orEmpty().map {
                Choice(it.string("name"), it.string("name"), "ضریب ${it.string("factor").fa()}")
            }
            Picker("واحد", line.string("selectedUnit"), units, { set("selectedUnit", it) })
            Field("تعداد", line.string("quantity"), { set("quantity", it) }, KeyboardType.Decimal, ltr = true)
            Field("قیمت واحد ($currency)", line.string("unitPrice"), { set("unitPrice", it) }, KeyboardType.Decimal, ltr = true)
            Field("تخفیف (درصد)", line.string("discountPercent"), { set("discountPercent", it) },
                KeyboardType.Decimal, ltr = true)
            Field("مالیات (درصد)", line.string("taxPercent"), { set("taxPercent", it) }, KeyboardType.Decimal, ltr = true)
            TextButton({ replace(items.filterIndexed { position, _ -> position != index }) },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("حذف قلم") }
        }
    }
    key(items.size) {
        Picker("افزودن کالا با نام، کد یا بارکد", "", choices, { replace(items + pick(it)) })
    }
}

