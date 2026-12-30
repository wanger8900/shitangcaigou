package com.canteen.purchase

import android.content.Context
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/** R4 单列改版：360dp 下所有物品均独占一行，长品名/大金额在行内折行且不裁切。 */
@RunWith(AndroidJUnit4::class)
class DailyLayout360UiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
    }

    private fun enter(tag: String, text: String) {
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag(tag))
        composeRule.onNodeWithTag(tag).performTextInput(text)
        composeRule.waitForIdle()
    }

    private fun summaries() = kotlinx.coroutines.runBlocking { app.repository.observeSummaries().first() }

    private fun waitFormalCount(n: Int) = composeRule.waitUntil(15000) { summaries().count { !it.order.isDraft } == n }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(250)
        val bmp = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败")
        val dir = instrumentation.targetContext.getExternalFilesDir("daily-items-screenshots") ?: error("无目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    @Test
    fun shortItemsTwoColumnsAndLongNameSingleColumnOn360dp() {
        waitTag("purchased_at_field")
        enter("line_name_1", "牛肉")
        enter("line_qty_1", "20")
        enter("line_price_1", "28")
        hideKeyboard()
        SystemClock.sleep(250)
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag("add_line_button"))
        composeRule.onNodeWithTag("add_line_button").performClick()
        composeRule.waitForIdle()
        waitTag("line_name_2", 5000)
        enter("line_name_2", "食用油")
        enter("line_qty_2", "2")
        enter("line_price_2", "85")
        enter("paid_field", "730")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitFormalCount(1)
        val orderNo = summaries().first { !it.order.isDraft }.order.orderNo
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("record_edit_${orderNo}_1")
        val first = composeRule.onNodeWithTag("record_item_${orderNo}_1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val second = composeRule.onNodeWithTag("record_item_${orderNo}_2", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val screenWidth = composeRule.onNodeWithTag("records_list").fetchSemanticsNode().boundsInRoot.width
        assertTrue("R4 要求一件独占整行：first=$first second=$second", kotlin.math.abs(first.top - second.top) >= 4f)
        assertTrue("整行宽度应占满列表内容区（扣除卡片外边距和列表内边距）：screen=$screenWidth first=${first.width}", first.width >= screenWidth - 120f)
        shot("T6_01_360dp物品单列.png")

        // 同日再记一笔长品名大金额，整组回落单列，不裁切。
        val longName = "特级初榨非转基因压榨花生食用油大桶装家庭实惠装"
        composeRule.onNodeWithTag("nav_new").performClick()
        waitTag("line_name_1")
        enter("line_name_1", longName)
        enter("line_qty_1", "1")
        enter("line_price_1", "12345.67")
        enter("paid_field", "12345.67")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitFormalCount(2)
        composeRule.onNodeWithTag("nav_records").performClick()
        val longOrder = summaries().first { s -> !s.order.isDraft && s.lines.any { it.name == longName } }.order.orderNo
        waitTag("record_item_${longOrder}_1")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${longOrder}_1"))
        composeRule.waitForIdle()
        val longTile = composeRule.onNodeWithTag("record_item_${longOrder}_1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val oldTile = composeRule.onNodeWithTag("record_item_${orderNo}_1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("长品名/大金额应整组单列（左边界一致）", oldTile.left, longTile.left, 2f)
        assertTrue("长品名/大金额应整组单列（不同行排列），long=$longTile old=$oldTile", kotlin.math.abs(longTile.top - oldTile.top) >= 4f)
        composeRule.onNodeWithText(longName, useUnmergedTree = true).assertIsDisplayed()
        shot("T6_02_360dp长品名大金额单列不裁切.png")
    }
}