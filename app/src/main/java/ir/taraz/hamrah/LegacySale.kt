package ir.taraz.hamrah

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

internal fun JSONObject.isLegacyActive() = string("id").isNotBlank() && optBoolean("isActive", true) &&
    !optBoolean("isDeleted") && string("deletedAt").isBlank() && string("deleted_at").isBlank()

internal fun legacyProduct(row: JSONObject): JSONObject {
    val unit = row.string("unit")
    val secondary = row.string("secondaryUnit")
    val ratio = row.string("unitRatio").toBigDecimalOrNull()
    val units = JSONArray(listOf(obj("name" to unit, "factor" to 1)))
    if (secondary.isNotBlank() && secondary != unit && ratio != null && ratio.signum() > 0) {
        val inferred = listOf("شاخه", "کلاف", "بندیل", "رول", "طاقه").any { it in unit.searchKey() } &&
            listOf("متر", "کیلو", "گرم", "سانت", "cm", "m", "kg").any { it in secondary.searchKey() }
        val divides = row.string("unitRatioDirection").let { if (it.isBlank()) inferred else it == "main_to_secondary" }
        units.put(obj("name" to secondary, "factor" to if (divides) BigDecimal.ONE.divide(ratio, MathContext.DECIMAL128) else ratio))
    }
    return obj("id" to row.getString("id"), "name" to row.getString("name"), "code" to row.string("code"),
        "barcode" to row.string("barcode"), "salePrice" to row.string("salePrice").ifBlank { row.string("price").ifBlank { "0" } },
        "type" to row.string("type").ifBlank { "product" }, "categoryId" to row.string("categoryId"), "category" to row.string("category"),
        "taxPercent" to row.string("taxPercent").ifBlank { "0" }, "units" to units)
}

internal fun legacySaleDraft(data: JSONObject, operation: String, work: Workspace, products: List<Reference>): JSONObject {
    val items = data.getJSONArray("items").objects().mapIndexed { index, item ->
        val reference = products.firstOrNull { it.id == item.string("productId") }?.data()
            ?: error("کالای فاکتور در فهرست محلی نیست.")
        val unit = reference.units().first { it.string("name") == item.string("selectedUnit") }
        val factor = unit.getString("factor").toBigDecimal()
        val quantity = item.getString("quantity").toBigDecimal()
        val price = item.getString("unitPrice").toBigDecimal()
        val gross = quantity * price
        val discount = gross * item.getString("discountPercent").toBigDecimal().movePointLeft(2)
        val tax = (gross - discount) * item.getString("taxPercent").toBigDecimal().movePointLeft(2)
        JSONObject(item.toString()).put("id", "$operation-$index").put("productName", reference.string("name"))
            .put("baseQuantity", quantity * factor).put("baseUnitPrice", price.divide(factor, MathContext.DECIMAL128))
            .put("discount", discount).put("tax", tax).put("totalPrice", gross - discount + tax)
            .put("warehouseId", data.getString("warehouseId"))
    }
    val total = items.fold(BigDecimal.ZERO) { sum, item -> sum + item.getString("totalPrice").toBigDecimal() }
    return JSONObject(data.toString()).put("id", operation).put("version", 1)
        .put("status", "draft").put("isDraft", true).put("customerId", data.getString("personId"))
        .put("currency", work.currency).put("totalAmount", total).put("totalPrice", total)
        .put("items", JSONArray(items))
}

internal const val POST_SALE = "/api/sales/post"

internal fun finalSaleBody(data: JSONObject, operation: String, work: Workspace, old: Document?): JSONObject {
    val warehouse = data.getString("warehouseId")
    val items = data.getJSONArray("items").objects().map { item ->
        val gross = item.getString("quantity").toBigDecimal() * item.getString("unitPrice").toBigDecimal()
        val net = gross * (BigDecimal.ONE - item.getString("discountPercent").toBigDecimal().movePointLeft(2))
        val tax = net * item.getString("taxPercent").toBigDecimal().movePointLeft(2)
        JSONObject(item.toString()).put("warehouseId", warehouse).put("tax", tax)
            .put("totalPrice", (net + tax).setScale(6, RoundingMode.HALF_UP))
    }
    val total = items.fold(BigDecimal.ZERO) { sum, item -> sum + item.getString("totalPrice").toBigDecimal() }
    val invoice = obj("id" to (old?.remoteId ?: operation), "postingId" to operation, "type" to "sale",
        "version" to (old?.version ?: 1), "editing" to (old?.remoteId != null),
        "customerId" to data.getString("personId"), "date" to data.getString("date"),
        "warehouseId" to warehouse, "currency" to work.currency, "totalAmount" to total,
        "items" to JSONArray(items))
    return obj("invoice" to invoice, "settlement" to JSONObject())
}

