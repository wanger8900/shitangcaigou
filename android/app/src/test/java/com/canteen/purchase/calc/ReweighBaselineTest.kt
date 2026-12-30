package com.canteen.purchase.calc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R5 复称历史基准按“商品 + 复称时点已批准版本”还原（纯 JVM，隔离虚构数据）。
 *
 * 工单样例：原购 20 斤 → 第一次批准改 18 斤 → 实收 9.5 公斤（19 斤）→ 第二次批准改 16 斤。
 * - 复称时点在第一次批准后、第二次批准前：当时基准 18 斤，多 1 斤；
 * - 第二次批准后再复称：当前基准 16 斤，多 3 斤；
 * - 第一次批准前复称：原采购 20 斤，短 1 斤；20 斤只作为原单对照。
 */
class ReweighBaselineTest {

    private val v1 = ApprovedCorrectionVersion(
        version = 1,
        approvedAt = "2026-12-28T12:45:29+08:00",
        lineQty = mapOf(1 to "18")
    )
    private val v2 = ApprovedCorrectionVersion(
        version = 2,
        approvedAt = "2026-12-28T12:45:31+08:00",
        lineQty = mapOf(1 to "16")
    )
    private val versions = listOf(v1, v2)

    @Test
    fun `reweighBetweenFirstAndSecondApproval uses 18斤 as baseline`() {
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "16",
            correctedQty = true,
            eventTime = "2026-12-28T12:45:30+08:00",
            versions = versions,
            latestVersion = 2
        )
        assertEquals("18", baseline.qty)
        assertEquals("当时采购", baseline.label)
        assertNull(baseline.note)

        val eval = PurchaseCalculator.evaluateLine(baseline.qty!!, "斤", "9.5", "公斤")
        assertEquals("19", eval.receivedInPurchaseUnit)
        assertEquals("1", eval.difference)
        assertEquals(PurchaseCalculator.DISPLAY_OVER, eval.displayStatus)
    }

    @Test
    fun `reweighAfterSecondApproval uses current 16斤`() {
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "16",
            correctedQty = true,
            eventTime = "2026-12-28T12:45:35+08:00",
            versions = versions,
            latestVersion = 2
        )
        assertEquals("16", baseline.qty)
        assertEquals("当前生效采购", baseline.label)

        val eval = PurchaseCalculator.evaluateLine(baseline.qty!!, "斤", "9.5", "公斤")
        assertEquals("3", eval.difference)
        assertEquals(PurchaseCalculator.DISPLAY_OVER, eval.displayStatus)
    }

    @Test
    fun `reweighBeforeFirstApproval uses original 20斤`() {
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "16",
            correctedQty = true,
            eventTime = "2026-12-28T12:45:20+08:00",
            versions = versions,
            latestVersion = 2
        )
        assertEquals("20", baseline.qty)
        assertEquals("原采购", baseline.label)

        val eval = PurchaseCalculator.evaluateLine(baseline.qty!!, "斤", "9.5", "公斤")
        assertEquals("-1", eval.difference)
        assertEquals(PurchaseCalculator.DISPLAY_SHORT, eval.displayStatus)
    }

    @Test
    fun `otherLineCorrectionDoesNotChangeThisLineBaseline`() {
        val other = listOf(
            ApprovedCorrectionVersion(1, "2026-12-28T12:45:29+08:00", mapOf(2 to "18")),
            ApprovedCorrectionVersion(2, "2026-12-28T12:45:31+08:00", mapOf(2 to "16"))
        )
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "20",
            correctedQty = false,
            eventTime = "2026-12-28T12:45:30+08:00",
            versions = other,
            latestVersion = 2
        )
        assertEquals("20", baseline.qty)
        assertEquals("采购", baseline.label)
    }

    @Test
    fun `missingEventTimeWithCorrectionMarksBaselineUnverified`() {
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "16",
            correctedQty = true,
            eventTime = "",
            versions = versions,
            latestVersion = 2
        )
        assertNull(baseline.qty)
        assertEquals("待核实", baseline.label)
        assertEquals("当时采购量待核实", baseline.note)
    }

    @Test
    fun `knownChangedButNoApprovedHistoryMarksUnverified`() {
        // R7：已知改量但完全没有可解析的本行已批准版本（待审/驳回/本地缺历史）：
        // 历史不可还原，标待核实，不回退原量误报短称。
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "20",
            correctedQty = true,
            eventTime = "2026-12-28T12:45:30+08:00",
            versions = emptyList(),
            latestVersion = 0
        )
        assertNull(baseline.qty)
        assertEquals("待核实", baseline.label)
        assertEquals("当时采购量待核实", baseline.note)
    }


    @Test
    fun `noCorrectionUsesCurrentQty`() {
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "20",
            correctedQty = false,
            eventTime = "2026-12-28T12:45:30+08:00",
            versions = emptyList(),
            latestVersion = 0
        )
        assertEquals("20", baseline.qty)
        assertEquals("采购", baseline.label)
        assertNull(baseline.note)
    }

    @Test
    fun `corruptedApprovedAtMarksUnverifiedNotOriginalShort`() {
        // R6-E1：审批时间损坏，无法排定先后，保留实收并标待核实，不得退回 20 报短 1。
        val broken = listOf(
            ApprovedCorrectionVersion(1, "not-a-timestamp", mapOf(1 to "18"))
        )
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "16",
            correctedQty = true,
            eventTime = "2026-12-28T12:45:30+08:00",
            versions = broken,
            latestVersion = 1
        )
        assertNull(baseline.qty)
        assertEquals("待核实", baseline.label)
        assertEquals("当时采购量待核实", baseline.note)
    }

    @Test
    fun `onlyLaterVersionRemainsMarksUnverified`() {
        // R6-E1：历史版本只剩后一次（v2=16），缺 v1=18，无法还原当时基准 → 待核实。
        val onlyLater = listOf(v2)
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "16",
            correctedQty = true,
            eventTime = "2026-12-28T12:45:30+08:00",
            versions = onlyLater,
            latestVersion = 2,
            completeHistory = false
        )
        assertNull(baseline.qty)
        assertEquals("待核实", baseline.label)
        assertEquals("当时采购量待核实", baseline.note)
    }

    @Test
    fun `approvalEventNumbers2And4AreNotCountForCompleteness`() {
        // R7：实际审批事件为第 2、4 版（中间可能有申请/驳回），版本号不等于批准条数。
        val second = ApprovedCorrectionVersion(2, "2026-12-28T12:45:31+08:00", mapOf(1 to "18"))
        val fourth = ApprovedCorrectionVersion(4, "2026-12-28T12:45:36+08:00", mapOf(1 to "16"))
        val full = listOf(second, fourth)

        // 实收 19 斤在第一次批准后、第二次批准前：当时基准 18，当时多 1。
        val between = ReweighBaseline.resolve(
            1, "20", "16", true, "2026-12-28T12:45:33+08:00", full, latestVersion = 4
        )
        assertEquals("18", between.qty)
        assertEquals("当时采购", between.label)

        // 第二次批准后：当前基准 16，当前多 3。
        val after = ReweighBaseline.resolve(
            1, "20", "16", true, "2026-12-28T12:45:40+08:00", full, latestVersion = 4
        )
        assertEquals("16", after.qty)
        assertEquals("当前生效采购", after.label)

        // 实收早于第一次批准：历史完整，按原采购 20。
        val beforeFirst = ReweighBaseline.resolve(
            1, "20", "16", true, "2026-12-28T11:00:00+08:00", full, latestVersion = 4
        )
        assertEquals("20", beforeFirst.qty)
        assertEquals("原采购", beforeFirst.label)
    }

    @Test
    fun `fullHistoryBeforeFirstApprovalStillUsesOriginal`() {
        // 版本记录齐全、复称时点早于第一次批准：仍按原采购 20 斤对照，不误判待核实。
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "16",
            correctedQty = true,
            eventTime = "2026-12-28T12:45:20+08:00",
            versions = versions,
            latestVersion = 2
        )
        assertEquals("20", baseline.qty)
        assertEquals("原采购", baseline.label)
    }
}
