package com.canteen.purchase.calc

import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.sync.EffectiveLineSnapshot
import com.canteen.purchase.sync.ReviewSnapshot

/**
 * 安卓各页统一读取“当前生效值”的唯一入口：按稳定单号 + 稳定行号匹配审核快照，
 * 不把申请中、已驳回或被作废的版本提前覆盖原值；空价/半填草稿不折算成 0.00。
 */
object EffectiveValues {
    fun line(snapshot: ReviewSnapshot?, lineNo: Int): EffectiveLineSnapshot? =
        snapshot?.lines?.firstOrNull { it.lineNo == lineNo }

    fun name(snapshot: ReviewSnapshot?, line: OrderLineEntity): String =
        line(snapshot, line.lineNo)?.name?.takeIf { it.isNotBlank() } ?: line.name

    fun qty(snapshot: ReviewSnapshot?, line: OrderLineEntity): String =
        line(snapshot, line.lineNo)?.effectiveQty?.takeIf { it.isNotBlank() } ?: line.qty

    fun unit(snapshot: ReviewSnapshot?, line: OrderLineEntity): String =
        line(snapshot, line.lineNo)?.unit?.takeIf { it.isNotBlank() } ?: line.unit

    fun price(snapshot: ReviewSnapshot?, line: OrderLineEntity): String =
        line(snapshot, line.lineNo)?.effectivePrice?.takeIf { it.isNotBlank() } ?: line.price

    fun subtotal(snapshot: ReviewSnapshot?, line: OrderLineEntity, isDraft: Boolean): String {
        if (isDraft) return draftSubtotal(line)
        val effective = line(snapshot, line.lineNo)?.effectiveSubtotal?.trim().orEmpty()
        if (effective.isNotEmpty()) return normalizeMoney(effective) ?: effective
        // 旧正式单或未取到快照时使用已存小计；空值不回退成 0.00。
        val stored = line.subtotal.trim()
        if (stored.isNotEmpty()) return normalizeMoney(stored) ?: stored
        return draftSubtotal(line)
    }

    /** 草稿从原始数量/单价重算；旧草稿曾把无价保存成 0.00，这里不读取旧小计。 */
    fun draftSubtotal(line: OrderLineEntity): String {
        val qtyRaw = line.qty.trim()
        val priceRaw = line.price.trim()
        if (qtyRaw.isEmpty() || priceRaw.isEmpty()) return ""
        return try {
            val qty = PurchaseCalculator.parseDecimal(qtyRaw, "数量")
            val price = PurchaseCalculator.parseNonNegative(priceRaw, "单价")
            PurchaseCalculator.formatMoney(PurchaseCalculator.roundMoney(qty.multiply(price)))
        } catch (_: Exception) {
            ""
        }
    }

    fun normalizeMoney(raw: String): String? {
        val value = raw.trim().toBigDecimalOrNull() ?: return null
        return PurchaseCalculator.formatMoney(value)
    }

    fun isVoided(snapshot: ReviewSnapshot?): Boolean = snapshot?.voided == true
}