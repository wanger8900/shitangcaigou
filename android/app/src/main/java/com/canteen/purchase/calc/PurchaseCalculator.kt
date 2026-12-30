package com.canteen.purchase.calc

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** 采购核算与复称判断中的输入错误。 */
class PurchaseValidationException(message: String) : IllegalArgumentException(message)

/**
 * 与后端 purchase.py 对齐的十进制采购核算。
 * 金额、数量全部使用 BigDecimal，不经过 Float/Double。
 */
object PurchaseCalculator {
    const val STATUS_MATCHED = "matched"
    const val STATUS_SHORT = "short"
    const val STATUS_OVER = "over"
    const val STATUS_NOT_REWEIGHED = "not_reweighed"
    const val STATUS_INCOMPARABLE_UNIT = "incomparable_unit"

    const val DISPLAY_NOT_WEIGHED = "not_weighed"
    const val DISPLAY_ZERO = "zero"
    const val DISPLAY_SHORT = "short"
    const val DISPLAY_OVER = "over"
    const val DISPLAY_MATCHED = "matched"
    const val DISPLAY_INCOMPARABLE = "incomparable_unit"

    private val ZERO = BigDecimal.ZERO
    private val ZERO_MONEY = BigDecimal("0.00")
    private val CENT = BigDecimal("0.01")
    private val CONVERSION_CONTEXT = MathContext(50, RoundingMode.HALF_UP)
    private val DECIMAL_REGEX = Regex("^[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)$")

    private val WEIGHT_FACTORS: Map<String, BigDecimal> = mapOf(
        "公斤" to BigDecimal("1000"),
        "千克" to BigDecimal("1000"),
        "kg" to BigDecimal("1000"),
        "斤" to BigDecimal("500"),
        "市斤" to BigDecimal("500"),
        "克" to BigDecimal("1"),
        "可" to BigDecimal("1"),
        "g" to BigDecimal("1")
    )

    /** 新采购快捷单位；瓶、升与自定义单位放在“更多单位”。 */
    val QUICK_UNITS: List<String> = listOf("斤", "个", "箱", "桶", "袋", "件")
    val MORE_UNITS: List<String> = listOf("瓶", "升")
    /** 新采购不再提供旧重量单位及缩写；旧单/旧草稿仍可读可复称。 */
    val LEGACY_ONLY_UNITS: Set<String> = setOf("公斤", "千克", "克", "kg", "g", "市斤", "可")

    fun displayUnit(unit: String): String = if (unit.trim() == "可") "克" else unit.trim()

    fun isLegacyOnlyUnit(unit: String): Boolean = unit.trim().lowercase() in LEGACY_ONLY_UNITS

    fun normalizeNewUnitInput(raw: String): String {
        val text = raw.trim()
        return when (text.lowercase()) {
            "可" -> "克"
            "kg" -> "公斤"
            "g" -> "克"
            else -> text
        }
    }

    data class ItemInput(
        val name: String,
        val qty: String,
        val unit: String,
        val price: String,
        val received: String? = null,
        val receivedUnit: String? = null
    )

    data class ItemResult(
        val name: String,
        val qty: String,
        val unit: String,
        val price: String,
        val received: String?,
        val receivedUnit: String?,
        val subtotal: String,
        val receivedInPurchaseUnit: String?,
        val difference: String?,
        val differenceUnit: String?,
        val status: String,
        val statusLabel: String,
        val displayStatus: String,
        val displayLabel: String,
        val differenceReason: String?
    )

    data class Result(
        val items: List<ItemResult>,
        val subtotalTotal: String,
        val paid: String,
        val refund: String,
        val reimbursed: String,
        val unreimbursed: String,
        val warnings: List<String>
    )

    data class LineEvaluation(
        val receivedInPurchaseUnit: String?,
        val difference: String?,
        val differenceUnit: String?,
        val status: String,
        val statusLabel: String,
        val displayStatus: String,
        val displayLabel: String,
        val differenceReason: String?
    )

    fun parseDecimal(raw: String, field: String): BigDecimal {
        val text = raw.trim()
        if (text.isEmpty()) {
            throw PurchaseValidationException("$field 不能为空")
        }
        if (!DECIMAL_REGEX.matches(text)) {
            throw PurchaseValidationException("$field 不是合法的十进制数字：$raw")
        }
        return try {
            BigDecimal(text)
        } catch (e: NumberFormatException) {
            throw PurchaseValidationException("$field 不是合法的十进制数字：$raw")
        }
    }

    fun parseNonNegative(raw: String, field: String): BigDecimal {
        val value = parseDecimal(raw, field)
        if (value < ZERO) {
            throw PurchaseValidationException("$field 不能为负数")
        }
        return value
    }

    fun roundMoney(value: BigDecimal): BigDecimal {
        val rounded = value.setScale(2, RoundingMode.HALF_UP)
        return if (rounded.compareTo(ZERO) == 0) ZERO_MONEY else rounded
    }

    fun formatMoney(value: BigDecimal): String = roundMoney(value).toPlainString()

    fun formatQuantity(value: BigDecimal): String {
        if (value.compareTo(ZERO) == 0) return "0"
        val stripped = value.stripTrailingZeros()
        return if (stripped.scale() < 0) stripped.setScale(0).toPlainString() else stripped.toPlainString()
    }

    private fun unitKey(unit: String): String = unit.trim().lowercase()

    private fun convertWeight(value: BigDecimal, fromFactor: BigDecimal, toFactor: BigDecimal): BigDecimal {
        val grams = value.multiply(fromFactor)
        val converted = grams.divide(toFactor, CONVERSION_CONTEXT)
        return if (converted.compareTo(ZERO) == 0) BigDecimal.ZERO else converted.stripTrailingZeros()
    }

    /**
     * 判断一行复称结果。received 为 null 或空白表示未称；received = "0" 是有效复称。
     */
    fun evaluateLine(
        qtyRaw: String,
        unitRaw: String,
        receivedRaw: String?,
        receivedUnitRaw: String?
    ): LineEvaluation {
        val unit = unitRaw.trim()
        if (unit.isEmpty()) {
            throw PurchaseValidationException("采购单位不能为空")
        }
        val qty = parseDecimal(qtyRaw, "采购数量")
        if (qty <= ZERO) {
            throw PurchaseValidationException("采购数量必须大于 0")
        }

        if (receivedRaw == null || receivedRaw.isBlank()) {
            return LineEvaluation(
                receivedInPurchaseUnit = null,
                difference = null,
                differenceUnit = null,
                status = STATUS_NOT_REWEIGHED,
                statusLabel = "未复称",
                displayStatus = DISPLAY_NOT_WEIGHED,
                displayLabel = "未称",
                differenceReason = "未复称"
            )
        }

        val received = parseNonNegative(receivedRaw, "复称数量")
        val receivedUnit = receivedUnitRaw?.trim().orEmpty()
        if (receivedUnit.isEmpty()) {
            throw PurchaseValidationException("填写复称数量时必须选择或填写复称单位")
        }

        val purchaseKey = unitKey(unit)
        val receivedKey = unitKey(receivedUnit)
        val purchaseFactor = WEIGHT_FACTORS[purchaseKey]
        val receivedFactor = WEIGHT_FACTORS[receivedKey]

        var receivedInPurchaseUnit: BigDecimal? = null
        var difference: BigDecimal? = null

        if (purchaseFactor != null && receivedFactor != null) {
            receivedInPurchaseUnit = convertWeight(received, receivedFactor, purchaseFactor)
            difference = receivedInPurchaseUnit.subtract(qty)
        } else if (purchaseFactor == null && receivedFactor == null && purchaseKey == receivedKey) {
            receivedInPurchaseUnit = received
            difference = received.subtract(qty)
        }

        if (difference == null) {
            return LineEvaluation(
                receivedInPurchaseUnit = null,
                difference = null,
                differenceUnit = null,
                status = STATUS_INCOMPARABLE_UNIT,
                statusLabel = "单位不可比较",
                displayStatus = DISPLAY_INCOMPARABLE,
                displayLabel = "单位不可比",
                differenceReason = "单位不可比较"
            )
        }

        val zeroReceived = received.compareTo(ZERO) == 0
        val status: String
        val statusLabel: String
        val displayStatus: String
        val displayLabel: String
        when {
            difference.compareTo(ZERO) == 0 -> {
                status = STATUS_MATCHED
                statusLabel = "数量一致"
                displayStatus = DISPLAY_MATCHED
                displayLabel = "相符"
            }
            difference < ZERO -> {
                status = STATUS_SHORT
                statusLabel = "短收"
                displayStatus = if (zeroReceived) DISPLAY_ZERO else DISPLAY_SHORT
                displayLabel = if (zeroReceived) "实收为零" else "短收"
            }
            else -> {
                status = STATUS_OVER
                statusLabel = "多收"
                displayStatus = DISPLAY_OVER
                displayLabel = "多收"
            }
        }

        return LineEvaluation(
            receivedInPurchaseUnit = formatQuantity(receivedInPurchaseUnit!!),
            difference = formatQuantity(difference!!),
            differenceUnit = unit,
            status = status,
            statusLabel = statusLabel,
            displayStatus = displayStatus,
            displayLabel = displayLabel,
            differenceReason = null
        )
    }

    fun calculate(
        items: List<ItemInput>,
        paidRaw: String,
        refundRaw: String = "0",
        reimbursedRaw: String = "0"
    ): Result {
        if (items.isEmpty()) {
            throw PurchaseValidationException("采购单不能为空，至少需要一项物品")
        }

        val paid = roundMoney(parseNonNegative(paidRaw, "实付金额"))
        val refund = roundMoney(parseNonNegative(refundRaw, "退款金额"))
        val reimbursed = roundMoney(parseNonNegative(reimbursedRaw, "已报销金额"))

        var subtotalTotal = ZERO_MONEY
        val results = ArrayList<ItemResult>(items.size)

        items.forEachIndexed { index, item ->
            val prefix = "第 ${index + 1} 项物品"
            val name = item.name.trim()
            if (name.isEmpty()) {
                throw PurchaseValidationException("$prefix 的品名不能为空")
            }
            val unit = item.unit.trim()
            if (unit.isEmpty()) {
                throw PurchaseValidationException("$prefix 的采购单位不能为空")
            }
            val qty = parseDecimal(item.qty, "$prefix 的采购数量")
            if (qty <= ZERO) {
                throw PurchaseValidationException("$prefix 的采购数量必须大于 0")
            }
            val price = parseNonNegative(item.price, "$prefix 的单价")
            val subtotal = roundMoney(qty.multiply(price))
            subtotalTotal = subtotalTotal.add(subtotal).setScale(2, RoundingMode.HALF_UP)

            val evaluation = evaluateLine(item.qty, item.unit, item.received, item.receivedUnit)
            val received = if (item.received.isNullOrBlank()) null else formatQuantity(parseNonNegative(item.received, "$prefix 的复称数量"))
            val receivedUnit = if (received == null) null else item.receivedUnit?.trim()

            results.add(
                ItemResult(
                    name = name,
                    qty = formatQuantity(qty),
                    unit = unit,
                    price = formatQuantity(price),
                    received = received,
                    receivedUnit = receivedUnit,
                    subtotal = formatMoney(subtotal),
                    receivedInPurchaseUnit = evaluation.receivedInPurchaseUnit,
                    difference = evaluation.difference,
                    differenceUnit = evaluation.differenceUnit,
                    status = evaluation.status,
                    statusLabel = evaluation.statusLabel,
                    displayStatus = evaluation.displayStatus,
                    displayLabel = evaluation.displayLabel,
                    differenceReason = evaluation.differenceReason
                )
            )
        }

        var unreimbursed = paid.subtract(refund).subtract(reimbursed).setScale(2, RoundingMode.HALF_UP)
        if (unreimbursed.compareTo(ZERO) == 0) {
            unreimbursed = ZERO_MONEY
        }
        val warnings = ArrayList<String>()
        if (unreimbursed < ZERO) {
            warnings.add("未报销余额为负：${formatMoney(unreimbursed)} 元（已报销金额超过实付减退款）。")
        }

        return Result(
            items = results,
            subtotalTotal = formatMoney(subtotalTotal),
            paid = formatMoney(paid),
            refund = formatMoney(refund),
            reimbursed = formatMoney(reimbursed),
            unreimbursed = formatMoney(unreimbursed),
            warnings = warnings
        )
    }
}