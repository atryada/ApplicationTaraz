package ir.taraz.hamrah

internal fun checkStatusLabel(status: String) = when (status) {
    "draft" -> "پیش‌نویس"
    "pending" -> "در انتظار ثبت"
    "received" -> "دریافت‌شده"
    "issued" -> "صادرشده"
    "delivered" -> "تحویل‌شده"
    "accepted" -> "تأیید گیرنده"
    "returned_to_issuer" -> "عودت به صادرکننده"
    "in_clearing" -> "در جریان وصول"
    "deposited" -> "واگذار به بانک"
    "cashed", "cleared" -> "وصول‌شده"
    "bounced" -> "برگشت‌خورده"
    "bounced_assigned" -> "برگشت پس از واگذاری"
    "returned" -> "عودت‌داده‌شده"
    "assigned" -> "واگذارشده"
    "re_assigned" -> "واگذاری مجدد"
    "legal_action" -> "اقدام حقوقی"
    "stop_payment" -> "دستور عدم پرداخت"
    "lost" -> "مفقودی"
    "overdue" -> "سررسید گذشته"
    "cancelled", "canceled", "voided" -> "باطل‌شده"
    "settled_other_way" -> "تسویه از راه دیگر"
    "rejected" -> "ردشده"
    else -> "وضعیت نامشخص"
}

// Compatibility for ERP versions without the mobile check list metadata. The server validates every transition.
private val issuedTransitions = mapOf(
    "pending" to listOf("issued", "cancelled"),
    "issued" to listOf("delivered", "in_clearing", "cashed", "bounced", "cancelled"),
    "delivered" to listOf("in_clearing", "cashed", "bounced", "stop_payment", "lost", "overdue", "cancelled"),
    "in_clearing" to listOf("cashed", "bounced"),
    "bounced" to listOf("re_assigned", "legal_action", "settled_other_way", "cancelled"),
    "re_assigned" to listOf("cashed", "bounced", "cancelled"),
    "legal_action" to listOf("settled_other_way", "cancelled"),
    "stop_payment" to listOf("delivered", "cancelled"),
    "lost" to listOf("delivered", "cancelled"),
    "overdue" to listOf("in_clearing", "cashed", "bounced", "cancelled")
)
private val digitalTransitions = issuedTransitions + mapOf(
    "issued" to listOf("accepted", "returned_to_issuer", "in_clearing", "cancelled"),
    "accepted" to listOf("in_clearing", "cashed", "bounced", "returned_to_issuer"),
    "returned_to_issuer" to listOf("issued", "cancelled"),
    "in_clearing" to listOf("cashed", "bounced", "returned_to_issuer"),
    "stop_payment" to listOf("accepted", "cancelled")
)
private val receivedTransitions = mapOf(
    "pending" to listOf("received", "returned", "cancelled"),
    "received" to listOf("deposited", "assigned", "cashed", "returned", "cancelled"),
    "deposited" to listOf("cashed", "bounced", "received"),
    "in_clearing" to listOf("cashed", "bounced", "received"),
    "assigned" to listOf("cashed", "bounced_assigned"),
    "bounced_assigned" to listOf("returned", "legal_action", "settled_other_way"),
    "bounced" to listOf("returned", "deposited", "legal_action", "settled_other_way", "cancelled"),
    "legal_action" to listOf("returned", "settled_other_way", "cancelled")
)

internal fun legacyCheckTransitions(direction: CheckDirection, status: String, digital: Boolean, approval: String): List<String> {
    if (approval == "pending_approval" || approval == "rejected") return emptyList()
    val transitions = when {
        direction == CheckDirection.RECEIVED -> receivedTransitions
        digital -> digitalTransitions
        else -> issuedTransitions
    }
    return transitions[status].orEmpty()
}

internal fun checkNeedsBank(direction: CheckDirection, current: String, target: String) =
    target == "deposited" || (target == "cashed" && direction == CheckDirection.RECEIVED && current != "assigned")

