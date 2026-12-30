package com.canteen.purchase

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.EffectiveValues
import com.canteen.purchase.calc.PurchaseCalculator
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.OrderReviewStateEntity
import com.canteen.purchase.sync.ReviewSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * R4 收尾 c：跨“更正批准时间”分界的复称基准仪器断言（隔离虚构数据，不连服务）。
 *
 * 场景：牛肉原单 20 斤 × 28 元；管理员批准更正为 18 斤 × 30 元；实收 9.5 公斤（19 斤）。
 * - 当前生效基准（18 斤）：实收折合 19 斤，多 1 斤（短/多以当前生效版本为准）。
 * - 历史基准（原采购 20 斤）：实收折合 19 斤，短 1 斤（历史回看不被生效版本覆盖）。
 * - 未称（received 为空）与实收为零（received = 0）必须分开判定。
 *
 * 数据落 Room（原单行 + 审核快照实体），再经 [ReviewSnapshot.parse] 与 [EffectiveValues] 读取，
 * 与线上展示口径一致；数值折算复用 [PurchaseCalculator.evaluateLine]。
 */
@RunWith(AndroidJUnit4::class)
class ReweighBoundarySplitInstrumentedTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = instrumentation.targetContext.applicationContext as CanteenApp
    private val dao get() = app.database.purchaseDao()

    private val orderNo = "PO-C-BOUNDARY-001"

    @Before
    fun setUp() {
        runBlocking {
            assertTrue("请先清空应用数据再运行分界用例", dao.getFormalOrders().isEmpty())
        }
    }

    @Test
    fun historyUsesOriginal20JinShort1CurrentUsesEffective18JinOver1() {
        val payload = """
            {
              "status": "confirmed",
              "effective_version": 1,
              "effective_order": {
                "subtotal_total": "540.00",
                "original_subtotal_total": "560.00",
                "items": [
                  {
                    "line_no": 1,
                    "name": "牛肉",
                    "unit": "斤",
                    "qty": "18",
                    "price": "30",
                    "subtotal": "540.00",
                    "original_qty": "20",
                    "original_price": "28",
                    "corrected_qty": true,
                    "corrected_price": true
                  }
                ]
              },
              "effective_reweighs": {
                "items": [
                  {
                    "line_no": 1,
                    "current_received": "9.5",
                    "current_received_unit": "公斤",
                    "difference": "1",
                    "difference_unit": "斤",
                    "status_label": "多收",
                    "current_version": 1
                  }
                ]
              }
            }
        """.trimIndent()

        runBlocking {
            dao.upsertOrder(
                OrderEntity(
                    orderNo = orderNo,
                    purchaser = "测试采购员甲",
                    merchant = "虚构分界摊",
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
                    ownerUsername = ""
                )
            )
            dao.insertLines(
                listOf(OrderLineEntity(orderNo, 1, "牛肉", "20", "斤", "28", "560.00"))
            )
            dao.upsertReviewState(
                OrderReviewStateEntity(
                    orderNo = orderNo,
                    ownerUsername = "",
                    payloadJson = payload,
                    effectiveVersion = 1,
                    latestEventVersion = 1,
                    reviewStatus = "confirmed",
                    correctionStatus = "corrected",
                    weekStart = null,
                    weekEnd = null,
                    weeklyStatus = null,
                    syncedAt = 1L
                )
            )
        }

        val state = runBlocking { dao.getReviewState(orderNo, "") }
        assertNotNull("应落离线复核快照", state)
        val snap = ReviewSnapshot.parse(state)
        assertNotNull("快照应可解析", snap)
        val line = snap!!.lines.firstOrNull { it.lineNo == 1 }
        assertNotNull("快照应含第 1 行", line)

        // 快照同时保留原基准 20 斤与生效基准 18 斤。
        assertEquals("历史基准应为原 20 斤", "20", line!!.originalQty)
        assertEquals("当前生效基准应为 18 斤", "18", line.effectiveQty)

        val originalLine = runBlocking { dao.getLine(orderNo, 1) }!!
        // EffectiveValues 对外取生效值 18，不回退原单行的 20。
        assertEquals("生效数量应为 18 斤", "18", EffectiveValues.qty(snap, originalLine))
        assertEquals("原单行仍保留 20 斤", "20", originalLine.qty)

        // 当前生效基准 18 斤：9.5 公斤 = 19 斤，多 1 斤。
        val currentEval = PurchaseCalculator.evaluateLine("18", "斤", "9.5", "公斤")
        assertEquals("19", currentEval.receivedInPurchaseUnit)
        assertEquals("1", currentEval.difference)
        assertEquals(PurchaseCalculator.STATUS_OVER, currentEval.status)
        assertEquals(PurchaseCalculator.DISPLAY_OVER, currentEval.displayStatus)
        assertEquals("多收", currentEval.displayLabel)

        // 历史基准原 20 斤：同一份实收 19 斤，短 1 斤。
        val historyEval = PurchaseCalculator.evaluateLine("20", "斤", "9.5", "公斤")
        assertEquals("19", historyEval.receivedInPurchaseUnit)
        assertEquals("-1", historyEval.difference)
        assertEquals(PurchaseCalculator.STATUS_SHORT, historyEval.status)
        assertEquals(PurchaseCalculator.DISPLAY_SHORT, historyEval.displayStatus)
        assertEquals("短收", historyEval.displayLabel)
    }

    @Test
    fun notWeighedAndZeroReceivedAreDistinct() {
        // 未称：received 为 null / 空白。
        val notWeighed = PurchaseCalculator.evaluateLine("20", "斤", null, "斤")
        assertEquals(PurchaseCalculator.STATUS_NOT_REWEIGHED, notWeighed.status)
        assertEquals(PurchaseCalculator.DISPLAY_NOT_WEIGHED, notWeighed.displayStatus)
        assertEquals("未称", notWeighed.displayLabel)
        assertNull(notWeighed.receivedInPurchaseUnit)
        assertNull(notWeighed.difference)

        val blank = PurchaseCalculator.evaluateLine("20", "斤", "  ", "斤")
        assertEquals(PurchaseCalculator.DISPLAY_NOT_WEIGHED, blank.displayStatus)

        // 实收为零：received = "0"，是有效复称结果，不得与未称混同。
        val zero = PurchaseCalculator.evaluateLine("20", "斤", "0", "斤")
        assertEquals(PurchaseCalculator.STATUS_SHORT, zero.status)
        assertEquals(PurchaseCalculator.DISPLAY_ZERO, zero.displayStatus)
        assertEquals("实收为零", zero.displayLabel)
        assertEquals("-20", zero.difference)
    }
}
