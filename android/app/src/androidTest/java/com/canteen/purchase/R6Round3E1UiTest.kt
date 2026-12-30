package com.canteen.purchase

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.OrderReviewStateEntity
import com.canteen.purchase.data.ReweighEventEntity
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.OffsetDateTime

/**
 * R6 第三轮 E1：损坏/不可还原的复称历史在详情界面保留实收并标注“当时采购量待核实”。
 * 离线隔离库、虚构数据；不连服务、不访问正式数据。
 */
@RunWith(AndroidJUnit4::class)
class R6Round3E1UiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = instrumentation.targetContext.applicationContext as CanteenApp
    private val dao get() = app.database.purchaseDao()

    private val orderNo = "PO-R6-E1-001"
    private val owner = ""

    private val now = OffsetDateTime.now()
    private val payload = """
        {
          "status": "confirmed",
          "effective_version": 1,
          "effective_order": {
            "subtotal_total": "480.00",
            "original_subtotal_total": "560.00",
            "items": [
              { "line_no": 1, "name": "牛肉", "unit": "斤", "qty": "16", "price": "30",
                "subtotal": "480.00", "original_qty": "20", "original_price": "28",
                "corrected_qty": true, "corrected_price": false }
            ],
            "correction_versions": [
              { "version": 1, "created_at": "损坏的审批时间", "created_at_beijing": "损坏的审批时间",
                "lines": [ { "line_no": 1, "field": "qty", "before": "20", "after": "18", "qty": "18" } ] }
            ]
          }
        }
    """.trimIndent()

    @Before
    fun setUp() {
        runBlocking { dao.getFormalOrders().forEach { dao.deleteOrder(it.orderNo) } }
    }

    private fun seed() = runBlocking {
        dao.upsertOrder(
            OrderEntity(
                orderNo = orderNo,
                purchaser = "测试采购员甲",
                merchant = "虚构待核实摊",
                purchasedAt = now.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                paymentMethod = "微信垫付",
                receiptStatus = "有票据",
                paid = "560",
                refund = "0",
                reimbursed = "0",
                differenceReason = "",
                isDraft = false,
                createdAt = 1L,
                savedAt = 1L,
                ownerUsername = null
            )
        )
        dao.insertLines(listOf(OrderLineEntity(orderNo, 1, "牛肉", "20", "斤", "28", "560.00")))
        dao.upsertReviewState(
            OrderReviewStateEntity(
                orderNo = orderNo,
                ownerUsername = owner,
                payloadJson = payload,
                effectiveVersion = 1,
                latestEventVersion = 1,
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
                eventId = "EV-R6-E1-1",
                orderNo = orderNo,
                lineNo = 1,
                version = 1,
                received = "9.5",
                receivedUnit = "公斤",
                weighedAt = now.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                recordedAt = now.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                reason = "虚构损坏历史复称"
            )
        )
    }

    private fun shot(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(250)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("模拟器截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r3-screenshots") ?: error("无法取得截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    @Test
    fun damagedHistoryKeepsReceivedAndShowsUnverifiedNote() {
        seed()
        composeRule.onNodeWithTag("nav_records").performClick()
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${orderNo}_1"))
        composeRule.waitUntil(12000) {
            composeRule.onAllNodesWithTag("record_item_${orderNo}_1").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("record_item_${orderNo}_1").performClick()
        composeRule.waitUntil(12000) {
            composeRule.onAllNodesWithTag("order_detail_list").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasText("当时采购量待核实"))
        composeRule.waitUntil(12000) {
            composeRule.onAllNodesWithText("当时采购量待核实").fetchSemanticsNodes().isNotEmpty()
        }
        shot("E1_损坏历史当时采购量待核实.png")
    }
}
