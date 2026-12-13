package ir.taraz.hamrah

import android.icu.util.Calendar
import android.icu.util.ULocale
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.Locale

private fun persianCalendar() = Calendar.getInstance(ULocale("fa_IR@calendar=persian"))
internal fun jalaliMonthLength(year: Int, month: Int): Int = persianCalendar().apply {
    clear()
    set(year, month - 1, 1)
}.getActualMaximum(Calendar.DAY_OF_MONTH)
internal fun Workspace.financialPeriods(): List<ClosedRange<String>> =
    JSONArray(periods).objects().map { it.string("startDate")..it.string("endDate") }

internal fun personRoleChoices(refs: List<Reference>): List<Choice> =
    refs.filter { it.kind == "person_roles" }.map { Choice(it.id, it.name) }.ifEmpty {
        listOf(Choice("customer", "مشتری"), Choice("supplier", "تأمین‌کننده"),
            Choice("colleague", "همکار / بازاریاب"), Choice("employee", "پرسنل / کارمند"))
    }
internal fun jalali(date: LocalDate = LocalDate.now()): String {
    val g = Calendar.getInstance(ULocale("en_US@calendar=gregorian")).apply {
        clear()
        set(date.year, date.monthValue - 1, date.dayOfMonth, 12, 0)
    }
    val p = persianCalendar().apply { timeInMillis = g.timeInMillis }
    return String.format(Locale.ROOT, "%04d/%02d/%02d", p.get(Calendar.YEAR),
        p.get(Calendar.MONTH) + 1, p.get(Calendar.DAY_OF_MONTH)).fa()
}
internal fun String.gregorian(): LocalDate {
    val parts = trim().ascii().split("/")
    require(parts.size == 3 && parts.all { it.matches(Regex("[0-9]{1,4}")) }) { "تاریخ شمسی را کامل وارد کنید." }
    return try {
        val p = persianCalendar().apply {
            isLenient = false
            clear()
            set(parts[0].toInt(), parts[1].toInt() - 1, parts[2].toInt(), 12, 0)
        }
        require(parts[0].toInt() in 1200..1600)
        val g = Calendar.getInstance(ULocale("en_US@calendar=gregorian")).apply { timeInMillis = p.timeInMillis }
        LocalDate.of(g.get(Calendar.YEAR), g.get(Calendar.MONTH) + 1, g.get(Calendar.DAY_OF_MONTH))
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("تاریخ شمسی معتبر نیست.", e)
    }
}

private fun JSONObject.required(key: String, label: String) = string(key).trim().also {
    require(it.isNotBlank()) { "$label را انتخاب یا وارد کنید." }
}

private fun JSONObject.invoiceWarehouse(refs: List<Reference>) = required("warehouseId", "انبار").also { id ->
    require(refs.any { it.kind == "warehouses" && it.id == id }) { "انبار مجاز را انتخاب کنید." }
}

private fun JSONObject.selectedPerson(refs: List<Reference>) = required("personId", "طرف‌حساب").also { id ->
    require(refs.any { it.kind == "persons" && it.id == id }) { "طرف‌حساب فعال را انتخاب کنید." }
}

private fun JSONObject.operationDate(work: Workspace, receipt: Boolean = false): String {
    val date = string("date").gregorian().toString()
    val periods = work.financialPeriods()
    if (receipt || periods.isNotEmpty()) require(periods.any { date in it }) {
        "تاریخ باید در دورهٔ مالی باز باشد."
    }
    return date
}

internal fun validateSaleHeader(work: Workspace, form: JSONObject, refs: List<Reference>) {
    require(work.permits(permission("invoice", "sale"))) { "مجوز فرم در دسترس نیست." }
    form.selectedPerson(refs)
    form.operationDate(work)
    form.invoiceWarehouse(refs)
}

internal fun validateAndSerialize(work: Workspace, id: String, kind: String, form: JSONObject, refs: List<Reference>): JSONObject {
    fun required(key: String, label: String) = form.required(key, label)
    fun hasReference(type: String, key: String) = refs.any { it.kind == type && it.id == key }
    val type = form.string("type")
    require(work.permits(permission(kind, type))) { "مجوز فرم در دسترس نیست." }
    return when (kind) {
        "person" -> {
            val legal = type == "legal"
            val first = if (legal) null else required("firstName", "نام")
            val last = if (legal) null else required("lastName", "نام خانوادگی")
            val company = if (legal) required("companyName", "نام شرکت") else null
            val role = required("role", "نقش")
            require(personRoleChoices(refs).any { it.id == role }) { "نقش فعال را انتخاب کنید." }
            val group = form.string("groupId").takeIf { it.isNotBlank() }
            require(group == null || hasReference("person_groups", group)) { "گروه فعال را انتخاب کنید." }
            val mobile = form.string("mobile").trim().ascii().takeIf { it.isNotBlank() }
            val phone = form.string("phone").trim().ascii().takeIf { it.isNotBlank() }
            val national = form.string("nationalId").trim().ascii().takeIf { it.isNotBlank() }
            val email = form.string("email").trim().takeIf { it.isNotBlank() }
            require(mobile == null || mobile.matches(Regex("(09[0-9]{9}|\\+989[0-9]{9})"))) { "شمارهٔ همراه معتبر نیست." }
            require(phone == null || phone.matches(Regex("\\+?[0-9][0-9 -]{6,19}"))) { "شمارهٔ تلفن معتبر نیست." }
            require(national == null || national.matches(Regex(if (legal) "[0-9]{11}" else "[0-9]{10}"))) {
                "کد یا شناسهٔ ملی معتبر نیست."
            }
            require(email == null || android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()) { "ایمیل معتبر نیست." }
            val identifier = "p-mobile-$id"
            obj("id" to identifier, "personMutationId" to identifier, "personType" to if (legal) "legal" else "real",
                "firstName" to first, "lastName" to last, "companyName" to company,
                "name" to (company ?: "$first $last"), "role" to role, "roles" to JSONArray(listOf(role)),
                "groupId" to group, "mobile" to mobile, "phone" to phone, "email" to email,
                "nationalId" to national, "address" to form.string("address").trim().takeIf { it.isNotBlank() },
                "initialBalance" to 0, "initialBalanceType" to "settled")
        }
        "receipt" -> {
            val channel = required("paymentChannel", "روش پرداخت")
            val resource = required("resourceId", "منبع وجه")
            require(channel in listOf("cashbox", "transfer", "card", "pos") &&
                hasReference(if (channel == "cashbox") "cashboxes" else "accounts", resource)) { "منبع وجه فعال را انتخاب کنید." }
            val amount = form.string("amount").decimal()
            require(amount != null && amount.signum() > 0) { "مبلغ مثبت و معتبر وارد کنید." }
            require(work.currency.isNotBlank()) { "ارز پایه در دسترس نیست." }
            val time = form.string("time").trim().ascii()
            require(time.isEmpty() || time.matches(Regex("([01][0-9]|2[0-3]):[0-5][0-9]"))) { "ساعت را مانند ۱۰:۳۰ وارد کنید." }
            obj("type" to type, "personId" to form.selectedPerson(refs), "paymentChannel" to channel, "resourceId" to resource,
                "amount" to amount, "currency" to work.currency, "date" to form.operationDate(work, receipt = true),
                "time" to time.takeIf { it.isNotEmpty() }, "trackingNumber" to form.string("trackingNumber").trim().ascii(),
                "description" to form.string("description").trim())
        }
        else -> {
            val warehouse = form.invoiceWarehouse(refs)
            val lines = form.optJSONArray("items").objects()
            require(lines.isNotEmpty()) { "حداقل یک قلم کالا وارد کنید." }
            val items = lines.mapIndexed { index, line ->
                val product = refs.firstOrNull { it.kind == "products" && it.id == line.string("productId") }?.data()
                val unit = line.string("selectedUnit")
                val quantity = line.string("quantity").decimal()
                val price = line.string("unitPrice").decimal()
                val discount = line.string("discountPercent").decimal()
                val tax = line.string("taxPercent").decimal()
                require(product != null && product.units().any { it.string("name") == unit } &&
                    quantity != null && quantity.signum() > 0 && price != null && discount != null &&
                    discount <= 100.toBigDecimal() && tax != null && tax <= 100.toBigDecimal()) {
                    "قلم ${(index + 1).toString().fa()}، واحد، تعداد، قیمت یا درصد نامعتبر دارد."
                }
                obj("productId" to line.string("productId"), "selectedUnit" to unit, "quantity" to quantity,
                    "unitPrice" to price, "discountPercent" to discount, "taxPercent" to tax)
            }
            obj("type" to type, "personId" to form.selectedPerson(refs), "warehouseId" to warehouse, "date" to form.operationDate(work),
                "items" to JSONArray(items))
        }
    }
}

internal fun JSONObject.units(): List<JSONObject> = optJSONArray("units").objects().ifEmpty {
    string("unit").takeIf { it.isNotBlank() }?.let { listOf(obj("name" to it, "factor" to 1)) }.orEmpty()
}

