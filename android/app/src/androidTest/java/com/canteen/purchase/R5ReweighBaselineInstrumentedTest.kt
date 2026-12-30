package com.canteen.purchase

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.ApprovedCorrectionVersion
import com.canteen.purchase.calc.PurchaseCalculator
import com.canteen.purchase.calc.ReweighBaseline
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.OrderReviewStateEntity
import com.canteen.purchase.data.ReweighEventEntity
import com.canteen.purchase.sync.ReviewSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * R5 复称历史基准三版本场景（离线隔离库，不连服务，虚构数据）。
 *
 * 工单样例：原购 20 斤 → 第一次批准改 18 斤 → 实收 9.5 公斤（19 斤）→ 第二次批准改 16 斤。
 * - 第一次复称（两次批准之间）：当时基准 18 斤，多 1 斤；
 * - 第二次复称（第二次批准后）：当前基准 16 斤，多 3 斤；
 * - 原单 20 斤只作原单对照，不与中间复称时点比较。
 *
 * 数据落 Room（原单行 + 审核快照 + 复称事件），经 [ReviewSnapshot.parse] 与
 * [ReweighBaseline.resolve] 读取，口径与线上展示一致；折算复用 [PurchaseCalculator]。
 */
@RunWith(AndroidJUnit4::class)
class R5ReweighBaselineInstrumentedTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = instrumentation.targetContext.applicationContext as CanteenApp
    private val dao get() = app.database.purchaseDao()

    private val orderNo = "PO-R5-BASE-001"
    private val owner = ""

    private val payload = """
        {
          "status": "confirmed",
          "effective_version": 2,
          "effective_order": {
            "subtotal_total": "480.00",
            "original_subtotal_total": "560.00",
            "items": [
              {
                "line_no": 1,
                "name": "牛肉",
                "unit": "斤",
                "qty": "16",
                "price": "30",
                "subtotal": "480.00",
                "original_qty": "20",
                "original_price": "28",
                "corrected_qty": true,
                "corrected_price": true
              }
            ],
            "correction_versions": [
              {
                "version": 1,
                "created_at": "2026-12-28T04:45:29Z",
                "created_at_beijing": "2026-12-28T12:45:29+08:00",
                "lines": [
                  { "line_no": 1, "field": "qty", "before": "20", "after": "18", "qty": "18" }
                ]
              },
              {
                "version": 2,
                "created_at": "2026-12-28T04:45:31Z",
                "created_at_beijing": "2026-12-28T12:45:31+08:00",
                "lines": [
                  { "line_no": 1, "field": "qty", "before": "18", "after": "16", "qty": "16" }
                ]
              }
            ]
          }
        }
    """.trimIndent()

    @Before
    fun setUp() {
        runBlocking {
            dao.getFormalOrders().forEach { dao.deleteOrder(it.orderNo) }
        }
    }

    private fun seed() {
        runBlocking {
            dao.upsertOrder(
                OrderEntity(
                    orderNo = orderNo,
                    purchaser = "测试采购员甲",
                    merchant = "虚构基准摊",
                    purchasedAt = "2026-12-28T01:30:00+08:00",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    paid = "560",
                    refund = "0",
                    reimbursed = "0",
                    differenceReason = "",
                    isDraft = false,
                    createdAt = 1L,
                    savedAt = 1L,
                    ownerUsername = owner
                )
            )
            dao.insertLines(
                listOf(OrderLineEntity(orderNo, 1, "牛肉", "20", "斤", "28", "560.00"))
            )
            dao.upsertReviewState(
                OrderReviewStateEntity(
                    orderNo = orderNo,
                    ownerUsername = owner,
                    payloadJson = payload,
                    effectiveVersion = 2,
                    latestEventVersion = 2,
                    reviewStatus = "confirmed",
                    correctionStatus = "approved",
                    weekStart = null,
                    weekEnd = null,
                    weeklyStatus = null,
                    syncedAt = 1L
                )
            )
            dao.insertReweigh(
                ReweighEventEntity(
                    eventId = "EV-R5-BASE-1",
                    orderNo = orderNo,
                    lineNo = 1,
                    version = 1,
                    received = "9.5",
                    receivedUnit = "公斤",
                    weighedAt = "2026-12-28T12:45:30+08:00",
                    recordedAt = "2026-12-28T12:45:30+08:00",
                    reason = "虚构首次复称"
                )
            )
            dao.insertReweigh(
                ReweighEventEntity(
                    eventId = "EV-R5-BASE-2",
                    orderNo = orderNo,
                    lineNo = 1,
                    version = 2,
                    received = "9.5",
                    receivedUnit = "公斤",
                    weighedAt = "2026-12-28T12:45:35+08:00",
                    recordedAt = "2026-12-28T12:45:35+08:00",
                    reason = "虚构更正后复称"
                )
            )
        }
    }

    @Test
    fun `historyBaselineMatchesApprovedVersionAtReweighTime`() {
        seed()
        val state = runBlocking { dao.getReviewState(orderNo, owner) }
        assertNotNull("应落离线复核快照", state)
        val snap = ReviewSnapshot.parse(state!!)
        assertNotNull("快照应可解析", snap)
        assertEquals("应解析出两个已批准更正版本", 2, snap!!.correctionVersions.size)

        val versions = snap.correctionVersions.map { v ->
            ApprovedCorrectionVersion(
                version = v.version,
                approvedAt = v.createdAt,
                lineQty = v.lines.filter { it.qty != null }.associate { it.lineNo to it.qty!! }
            )
        }
        val events = runBlocking { dao.getEventsForOrderOnce(orderNo) }
        assertEquals("应有两条复称事件", 2, events.size)

        val first = events.first { it.version == 1 }
        val second = events.first { it.version == 2 }

        val firstBaseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = snap.lines.first { it.lineNo == 1 }.originalQty,
            currentQty = snap.lines.first { it.lineNo == 1 }.effectiveQty,
            correctedQty = true,
            eventTime = first.weighedAt,
            versions = versions,
            latestVersion = snap.effectiveVersion
        )
        assertEquals("第一次复称当时基准应为 18 斤", "18", firstBaseline.qty)
        assertEquals("当时采购", firstBaseline.label)
        val firstEval = PurchaseCalculator.evaluateLine(firstBaseline.qty!!, "斤", first.received, first.receivedUnit)
        assertEquals("19", firstEval.receivedInPurchaseUnit)
        assertEquals("1", firstEval.difference)
        assertEquals(PurchaseCalculator.DISPLAY_OVER, firstEval.displayStatus)

        val secondBaseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = snap.lines.first { it.lineNo == 1 }.originalQty,
            currentQty = snap.lines.first { it.lineNo == 1 }.effectiveQty,
            correctedQty = true,
            eventTime = second.weighedAt,
            versions = versions,
            latestVersion = snap.effectiveVersion
        )
        assertEquals("第二次复称当前基准应为 16 斤", "16", secondBaseline.qty)
        assertEquals("当前生效采购", secondBaseline.label)
        val secondEval = PurchaseCalculator.evaluateLine(secondBaseline.qty!!, "斤", second.received, second.receivedUnit)
        assertEquals("3", secondEval.difference)
        assertEquals(PurchaseCalculator.DISPLAY_OVER, secondEval.displayStatus)
    }

    @Test
    fun `unverifiableOldRecordKeepsReceivedAndFlagsUnverified`() {
        seed()
        val state = runBlocking { dao.getReviewState(orderNo, owner) }
        val snap = ReviewSnapshot.parse(state!!)
        val versions = snap!!.correctionVersions.map { v ->
            ApprovedCorrectionVersion(
                version = v.version,
                approvedAt = v.createdAt,
                lineQty = v.lines.filter { it.qty != null }.associate { it.lineNo to it.qty!! }
            )
        }
        val baseline = ReweighBaseline.resolve(
            lineNo = 1,
            originalQty = "20",
            currentQty = "16",
            correctedQty = true,
            eventTime = "",
            versions = versions,
            latestVersion = 2
        )
        assertEquals(null, baseline.qty)
        assertEquals("待核实", baseline.label)
        assertEquals("当时采购量待核实", baseline.note)
    }
}
