package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * R5 二轮 乙-2b：非称重物品按桶/个整件清点，取消后不落事件、不改原数（离线隔离数据）。
 *
 * 构造一桶食用油、一箱鸡蛋（按个清点）；分别打开清点弹窗、填写实收后点“取消”，
 * 断言复称事件表为空、原始数量/单位/单价不变，弹窗关闭后不残留待确认状态。
 */
@RunWith(AndroidJUnit4::class)
class R5Round2ReweighCancelUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()

    private val orderNo = "PO-R2-CANCEL-001"

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitNoTag(tag: String, timeout: Long = 6000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(250)
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(300)
        val bmp = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r5-round2-cancel") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    @Before
    fun setUp() = runBlocking {
        dao.getFormalOrders().forEach { dao.deleteOrder(it.orderNo) }
    }

    private fun seedOrder() = runBlocking {
        dao.upsertOrder(
            OrderEntity(
                orderNo = orderNo,
                purchaser = "测试采购员甲",
                merchant = "虚构二轮清点杂货摊",
                purchasedAt = "2026-12-28T09:40:00+08:00",
                paymentMethod = "现金垫付",
                receiptStatus = "有票据",
                paid = "185",
                refund = "0",
                reimbursed = "0",
                differenceReason = "",
                isDraft = false,
                createdAt = System.currentTimeMillis(),
                savedAt = System.currentTimeMillis(),
                ownerUsername = null
            )
        )
        dao.insertLines(
            listOf(
                OrderLineEntity(orderNo, 1, "食用油", "2", "桶", "85", "170.00"),
                OrderLineEntity(orderNo, 2, "鸡蛋", "6", "个", "2.5", "15.00")
            )
        )
    }

    @Test
    fun `nonWeightCountCancelRecordsNoEventAndKeepsOriginalLines`() {
        seedOrder()

        waitTag("nav_records")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${orderNo}_1"))
        composeRule.onNodeWithTag("record_item_${orderNo}_1").performClick()
        waitText("采购单详情")
        waitTag("order_detail_list")
        composeRule.waitForIdle()

        // 第一行（食用油 · 桶）：打开清点弹窗，填写实收后取消。
        waitTag("reweigh_button_1")
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("reweigh_button_1"))
        composeRule.onNodeWithTag("reweigh_button_1").performClick()
        waitText("清点食用油")
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("2")
        waitText("相符（差异 0 桶）", substring = true)
        shot("R2_清点_第一行_填写后未取消.png")
        composeRule.onNodeWithTag("reweigh_cancel_button").performClick()
        waitNoTag("reweigh_confirm_button")

        // 第二行（鸡蛋 · 个）：打开清点弹窗，填写实收后取消。
        waitTag("reweigh_button_2")
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("reweigh_button_2"))
        composeRule.onNodeWithTag("reweigh_button_2").performClick()
        waitText("清点鸡蛋")
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("5")
        waitText("短收 1 个", substring = true)
        shot("R2_清点_第二行_短收预览后取消.png")
        composeRule.onNodeWithTag("reweigh_cancel_button").performClick()
        waitNoTag("reweigh_confirm_button")

        // 取消后：复称/清点事件表为空，原始两行数量、单位、单价不变。
        runBlocking {
            val events = dao.getEventsForOrderOnce(orderNo)
            assertTrue("取消后不应写入清点事件，实际：${events.size}", events.isEmpty())
            val lines = dao.getLines(orderNo)
            assertEquals(2, lines.size)
            assertEquals("2", lines[0].qty)
            assertEquals("桶", lines[0].unit)
            assertEquals("85", lines[0].price)
            assertEquals("6", lines[1].qty)
            assertEquals("个", lines[1].unit)
            assertEquals("2.5", lines[1].price)
        }
        shot("R2_清点_取消后详情_原数保留.png")
    }
}
