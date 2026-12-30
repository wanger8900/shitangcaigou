package com.canteen.purchase

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.calc.TimeUtils
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** T6：1/3/5 件常规短内容固定等宽双列；奇数末件与首件等宽，单个也只占半宽。 */
@RunWith(AndroidJUnit4::class)
class DailyLayoutOddUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()
    private val app get() = composeRule.activity.applicationContext as CanteenApp

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun oneThreeFiveItemsAllKeepHalfWidthAndOddLastAligned() {
        val day1 = "2026-12-26 11:00"
        val day3 = "2026-12-25 11:00"
        val day5 = "2026-12-24 11:00"
        runBlocking {
            app.repository.saveOrder(OrderForm(orderNo = "PO-20261227-9801", purchasedAtText = day1, lines = listOf(LineForm(1, "单件土豆", "2", "斤", "5")), paid = "10"))
            app.repository.saveOrder(OrderForm(orderNo = "PO-20261227-9802", purchasedAtText = day3, lines = listOf(
                LineForm(1, "三件甲", "2", "斤", "5"), LineForm(2, "三件乙", "1", "袋", "12"), LineForm(3, "三件丙", "3", "个", "4")
            ), paid = "34"))
            app.repository.saveOrder(OrderForm(orderNo = "PO-20261227-9803", purchasedAtText = day5, lines = listOf(
                LineForm(1, "五件甲", "2", "斤", "5"), LineForm(2, "五件乙", "1", "袋", "12"), LineForm(3, "五件丙", "3", "个", "4"),
                LineForm(4, "五件丁", "1", "块", "8"), LineForm(5, "五件戊", "2", "把", "6")
            ), paid = "54"))
        }
        waitTag("nav_records")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        // 三个不同采购日各自独立等宽双列：展开 12/25、12/24（12/26 默认展开）。
        waitTag("date_group_2026-12-25")
        composeRule.onNodeWithTag("date_group_2026-12-25").performClick()
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("date_group_2026-12-24"))
        composeRule.onNodeWithTag("date_group_2026-12-24").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_PO-20261227-9803_5"))
        composeRule.waitForIdle()
        val screen = composeRule.onNodeWithTag("records_list").fetchSemanticsNode().boundsInRoot
        val half = screen.width / 2f
        fun bounds(tag: String) = composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("date_group_2026-12-26"))
        composeRule.waitForIdle()
        val single = bounds("record_item_PO-20261227-9801_1")
        assertTrue("单个也应只占半宽：$single / screen=$screen", single.width <= half + 2f)
        assertTrue("单个不得拉满整行：$single", single.right < screen.left + screen.width - 8f)

        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("date_group_2026-12-25"))
        composeRule.waitForIdle()
        val t31 = bounds("record_item_PO-20261227-9802_1")
        val t32 = bounds("record_item_PO-20261227-9802_2")
        val t33 = bounds("record_item_PO-20261227-9802_3")
        assertEquals("三件首末宽度一致", t31.width, t33.width, 2f)
        assertEquals("三件末件回到左列", t31.left, t33.left, 2f)
        assertTrue("三件前两件同排", kotlin.math.abs(t31.top - t32.top) < 4f)
        assertTrue("三件第三件换行", t33.top > t31.top + 4f)

        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("date_group_2026-12-24"))
        composeRule.waitForIdle()
        val f1 = bounds("record_item_PO-20261227-9803_1")
        val f5 = bounds("record_item_PO-20261227-9803_5")
        assertEquals("五件首末宽度一致", f1.width, f5.width, 2f)
        assertEquals("五件末件与首件等宽并回左列", f1.left, f5.left, 2f)
        assertTrue("五件末件应在第三行", f5.top > f1.top + 20f)
        assertTrue("五件每件不超过半宽", listOf(f1, f5).all { it.width <= half + 2f })
    }
}