package com.canteen.purchase.calc

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** 仅由已正式保存、无冲突且未被作废的本机有效记录构建，不读取草稿。 */
data class PriceHistoryRecord(
    val orderNo: String,
    val ownerUsername: String?,
    val merchant: String,
    val itemName: String,
    val unit: String,
    val price: String,
    val purchasedAtText: String,
    val isConflict: Boolean = false,
    val isVoided: Boolean = false
)

data class PriceSuggestion(
    val orderNo: String,
    val merchant: String,
    val itemName: String,
    val unit: String,
    val price: String,
    val purchasedAtText: String,
    val dateLabel: String,
    val sameMerchant: Boolean,
    val dateTime: LocalDateTime
) {
    val priceDisplay: String get() = PriceHistory.plainPrice(price) ?: price
    val signature: String get() = "$orderNo|$merchant|$itemName|$unit|${priceDisplay}|$purchasedAtText"
}

object PriceHistory {
    private val INPUT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun parsePrice(raw: String): BigDecimal? = try {
        BigDecimal(raw.trim()).takeIf { it >= BigDecimal.ZERO }
    } catch (_: Exception) {
        null
    }

    fun plainPrice(raw: String): String? = parsePrice(raw)?.stripTrailingZeros()?.let {
        if (it.scale() < 0) it.setScale(0, RoundingMode.UNNECESSARY).toPlainString() else it.toPlainString()
    }

    fun sameMoney(a: String, b: String): Boolean {
        val pa = parsePrice(a) ?: return false
        val pb = parsePrice(b) ?: return false
        return pa.compareTo(pb) == 0
    }

    fun parseFormTime(raw: String): LocalDateTime? = try {
        LocalDateTime.parse(raw.trim(), INPUT_FMT)
    } catch (_: Exception) {
        null
    }

    fun normalizeName(raw: String): String = raw.trim().replace(Regex("\\s+"), " ")

    fun validUnit(unit: String): Boolean {
        val u = unit.trim()
        return u.isNotEmpty() && !PurchaseCalculator.isLegacyOnlyUnit(u)
    }

    /**
     * 仅返回当前账号、同品名、有效非旧单位、采购时间不晚于本次时间的最多 limit 项建议。
     * 不按当前默认单位过滤：点“用上次价”时会把历史单位与单价一并带入，由人确认。
     * 同商家优先并可套用；异店只作带商家名的参考，不参与自动套价。
     */
    fun suggestions(
        records: List<PriceHistoryRecord>,
        currentOwner: String?,
        currentMerchant: String,
        itemName: String,
        @Suppress("UNUSED_PARAMETER") currentUnit: String,
        purchasedAtText: String,
        limit: Int = 3
    ): List<PriceSuggestion> {
        val name = normalizeName(itemName)
        val merchantNow = currentMerchant.trim()
        val selectedTime = parseFormTime(purchasedAtText) ?: return emptyList()
        if (name.isEmpty()) return emptyList()
        val matched = records.mapNotNull { record ->
            if (record.ownerUsername != currentOwner) return@mapNotNull null
            if (record.isConflict || record.isVoided) return@mapNotNull null
            if (normalizeName(record.itemName) != name) return@mapNotNull null
            val recordUnit = PurchaseCalculator.displayUnit(record.unit)
            if (!validUnit(recordUnit)) return@mapNotNull null
            val price = parsePrice(record.price) ?: return@mapNotNull null
            if (price <= BigDecimal.ZERO) return@mapNotNull null
            val time = parseFormTime(record.purchasedAtText) ?: return@mapNotNull null
            if (time.isAfter(selectedTime)) return@mapNotNull null
            val sameMerchant = merchantNow.isNotEmpty() && record.merchant.trim() == merchantNow
            PriceSuggestion(
                orderNo = record.orderNo,
                merchant = record.merchant.trim(),
                itemName = name,
                unit = recordUnit,
                price = price.stripTrailingZeros().toPlainString(),
                purchasedAtText = record.purchasedAtText,
                dateLabel = time.format(DateTimeFormatter.ofPattern("MM-dd")),
                sameMerchant = sameMerchant,
                dateTime = time
            )
        }
        return matched.sortedWith(
            compareByDescending<PriceSuggestion> { it.sameMerchant }
                .thenByDescending { it.dateTime }
                .thenBy { it.orderNo }
        ).take(limit)
    }

    /** 同一商家、同品名、同有效单位的最新一条仅用于套价；异店永不为真。 */
    fun exactSameMerchant(suggestions: List<PriceSuggestion>): PriceSuggestion? =
        suggestions.firstOrNull { it.sameMerchant }

    /**
     * 仅在当前行仍是同商家、同品名、同单位、本次价格与上次不同且价格有效时生成行内一次性说明。
     * 改回上次价时返回 null；异店不比较。
     */
    fun priceChangeReminder(last: PriceSuggestion?, currentPrice: String, currentUnit: String): String? {
        if (last == null || !last.sameMerchant) return null
        if (last.unit.trim() != currentUnit.trim()) return null
        val old = parsePrice(last.price) ?: return null
        val now = parsePrice(currentPrice) ?: return null
        if (old.compareTo(now) == 0) return null
        val diff = now.subtract(old).abs().stripTrailingZeros().toPlainString()
        val direction = if (now > old) "多" else "少"
        val unit = PurchaseCalculator.displayUnit(currentUnit)
        return "上次 ${last.priceDisplay} 元/$unit，这次 ${plainPrice(currentPrice)} 元/$unit，$direction $diff 元/$unit"
    }
}