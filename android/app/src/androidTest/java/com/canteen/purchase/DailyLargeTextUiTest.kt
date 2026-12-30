package com.canteen.purchase

import android.content.Context
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** T6（1.5 倍系统字号）：记采购与按日记录保持可达、不左右裁切。 */
@RunWith(AndroidJUnit4::class)
class DailyLargeTextUiTest {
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

    @Test
    fun largeTextKeepsFormAndDailyRecordsInsideScreen() {
        composeRule.waitUntil(10000) { composeRule.activity.resources.configuration.fontScale >= 1.45f }
        waitTag("purchased_at_field")
        val paidBounds = composeRule.onNodeWithTag("purchased_at_field").fetchSemanticsNode().boundsInRoot
        val rootWidth = composeRule.onRoot().fetchSemanticsNode().boundsInRoot.width
        assertTrue("1.5倍字号时间入口不应越出屏幕：$paidBounds / $rootWidth", paidBounds.left >= 0f && paidBounds.right <= rootWidth + 1f)
        enter("line_name_1", "牛肉")
        enter("line_qty_1", "20")
        enter("line_price_1", "28")
        enter("paid_field", "560")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        composeRule.waitUntil(15000) { summaries().count { !it.order.isDraft } == 1 }
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        val order = summaries().first { !it.order.isDraft }.order.orderNo
        waitTag("record_item_${order}_1")
        val tile = composeRule.onNodeWithTag("record_item_${order}_1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("1.5倍字号记录物品不应左右裁切：tile=$tile rootWidth=$rootWidth", tile.left >= 0f && tile.right <= rootWidth + 1f)
        val header = composeRule.onAllNodesWithTag("date_header_text_${com.canteen.purchase.calc.TimeUtils.dateKey(com.canteen.purchase.calc.TimeUtils.beijingNowIso(), com.canteen.purchase.calc.TimeUtils.BEIJING_ZONE)}", useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("1.5倍字号日期头仍可见", header.isNotEmpty())
        val bmp = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败")
        val dir = instrumentation.targetContext.getExternalFilesDir("daily-items-screenshots") ?: error("无目录")
        dir.mkdirs()
        java.io.FileOutputStream(File(dir, "T6_03_1.5倍字号按日记录不裁切.png")).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }
}