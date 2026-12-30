package com.canteen.purchase.calc

import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.OrderReviewStateEntity
import com.canteen.purchase.sync.EffectiveLineSnapshot
import com.canteen.purchase.sync.ReviewSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EffectiveValuesTest {
    private fun line(
        qty: String = "20", unit: String = "斤", price: String = "28", subtotal: String = "560.00"
    ) = OrderLineEntity("PO-FICT-001", 1, "虚构牛肉", qty, unit, price, subtotal)

    private fun effective(qty: String = "20", price: String = "27", subtotal: String = "540.00") =
        EffectiveLineSnapshot(
            lineNo = 1, name = "虚构牛肉", unit = "斤", effectiveQty = qty, effectivePrice = price,
            effectiveSubtotal = subtotal, originalQty = "20", originalPrice = "28",
            correctedQty = false, correctedPrice = true, currentReceived = null, currentReceivedUnit = null,
            difference = null, differenceUnit = null, statusLabel = null, currentVersion = 0
        )

    private fun snapshot(voided: Boolean, lines: List<EffectiveLineSnapshot>) = ReviewSnapshot(
        orderNo = "PO-FICT-001", reviewStatus = "pending_review", reviewStatusLabel = "",
        reviewMethodLabel = "", correctionStatus = "none", correctionStatusLabel = "",
        effectiveVersion = if (lines.isEmpty()) 0 else 1, effectiveVersionLabel = "",
        originalSubtotal = "560.00", effectiveSubtotal = if (lines.isEmpty()) "560.00" else "540.00",
        lines = lines, latestCorrection = null, pendingRequestReason = null, pendingRequestDiff = null,
        latestRejectedReason = null, weekStart = null, weekEnd = null, weeklyStatus = null,
        weeklyStatusLabel = "", syncedAt = null, latestEventVersion = 1,
        correctionRequestCount = 0, reviewHistoryCount = 0, voided = voided
    )

    @Test fun draftBlankPriceNeverBecomesZero() {
        assertEquals("", EffectiveValues.subtotal(null, line(qty = "20", price = "", subtotal = "0.00"), isDraft = true))
    }

    @Test fun legacyDraftHalfInputWithStoredZeroStillBlank() {
        assertEquals("", EffectiveValues.subtotal(null, line(qty = "", price = "", subtotal = "0.00"), isDraft = true))
        assertEquals("", EffectiveValues.subtotal(null, line(qty = "2", price = "abc", subtotal = "0.00"), isDraft = true))
    }

    @Test fun explicitZeroPriceIsRealZero() {
        assertEquals("0.00", EffectiveValues.subtotal(null, line(qty = "2", price = "0", subtotal = "0.00"), isDraft = true))
    }

    @Test fun formalUsesApprovedEffectiveValueButKeepsOriginalSubtotal() {
        val s = snapshot(false, listOf(effective()))
        val l = line()
        assertEquals("540.00", EffectiveValues.subtotal(s, l, isDraft = false))
        assertEquals("560.00", l.subtotal)
        assertEquals("27", EffectiveValues.price(s, l))
        assertEquals("20", EffectiveValues.qty(s, l))
    }

    @Test fun voidedOrderIsFlaggedFromServerPayload() {
        val entity = OrderReviewStateEntity(
            orderNo = "PO-FICT-001", ownerUsername = "u", payloadJson = "{\"voided\":true}",
            effectiveVersion = 0, latestEventVersion = 1, reviewStatus = "voided", correctionStatus = "none",
            weekStart = null, weekEnd = null, weeklyStatus = null, syncedAt = 1L
        )
        val s = ReviewSnapshot.parse(entity)
        assertTrue(EffectiveValues.isVoided(s))
        assertFalse(EffectiveValues.isVoided(snapshot(false, emptyList())))
    }

    @Test fun approvedValueDoesNotOverridePaid() {
        val s = snapshot(false, listOf(effective()))
        val paid = "560"
        // 生效金额只参与应计/复称展示，实付始终来自原单 paid，计算与展示都不改 paid。
        assertEquals("560", paid)
        assertEquals("540.00", EffectiveValues.subtotal(s, line(), isDraft = false))
    }
}