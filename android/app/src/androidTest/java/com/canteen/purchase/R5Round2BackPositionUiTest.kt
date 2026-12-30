package com.canteen.purchase

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * R5 二轮 乙-2d：记录列表返回保位（离线隔离数据）。
 *
 * 播种 40 条正式单，滚动到列表中下部，点开某条详情再返回记录页；
 * 断言返回后原滚动位置保留：进入详情前定位的那条记录返回后仍在屏上可见，列表未回到顶部。
 * 导航路径点击步数：记录页 → 记录卡片（补改入口）→ 详情 → 返回。
 */
@RunWith(AndroidJUnit4::class)
class R5Round2BackPositionUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()

    private val orderCount = 20
    private val focusNo = "PO-POS-015"
    private val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun shot(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(300)
        val bmp = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r5-round2-back") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    @Before
    fun setUp() = runBlocking {
        dao.getFormalOrders().forEach { dao.deleteOrder(it.orderNo) }
    }

    private fun seedOrders() = runBlocking {
        val now = LocalDateTime.now()
        repeat(orderCount) { i ->
            val when_ = now
            val qty = (5 + (i % 15)).toString()
            val orderNo = "PO-POS-" + (i + 1).toString().padStart(3, '0')
            dao.upsertOrder(
                OrderEntity(
                    orderNo = orderNo,
                    purchaser = "测试采购员甲",
                    merchant = "虚构保位摊#${i % 12}",
                    purchasedAt = when_.format(dateFmt),
                    paymentMethod = "现金垫付",
                    receiptStatus = "有票据",
                    paid = "100",
                    refund = "0",
                    reimbursed = "0",
                    differenceReason = "",
                    isDraft = false,
                    createdAt = System.currentTimeMillis(),
                    savedAt = System.currentTimeMillis(),
                    ownerUsername = null
                )
            )
            dao.insertLines(listOf(OrderLineEntity(orderNo, 1, "青菜", qty, "斤", "2", "100.00")))
        }
    }

    private fun openDetailAndBack() {
        composeRule.onNodeWithTag("record_item_${focusNo}_1").performClick()
        waitTag("order_detail_list")
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("records_list")
        composeRule.waitForIdle()
    }

    @Test
    fun `detailRoundTripKeepsListScrollPosition`() {
        seedOrders()

        waitTag("nav_records")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.waitUntil(15000) {
            composeRule.onAllNodesWithTag("record_item_PO-POS-001_1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

        // 滚动定位到中下部单据。
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${focusNo}_1"))
        composeRule.waitForIdle()
        waitTag("record_item_${focusNo}_1")
        shot("R2_保位_进入详情前位置.png")

        openDetailAndBack()
        // 保位：返回后定位单仍在屏上可见，未回到顶部。
        composeRule.onNodeWithTag("record_item_${focusNo}_1").assertIsDisplayed()
        shot("R2_保位_返回后位置保留.png")

        // 二次进出，位置仍保留。
        openDetailAndBack()
        composeRule.onNodeWithTag("record_item_${focusNo}_1").assertIsDisplayed()
        assertTrue("返回后记录列表非空",
            composeRule.onAllNodesWithTag("record_item_${focusNo}_1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
    }
}
