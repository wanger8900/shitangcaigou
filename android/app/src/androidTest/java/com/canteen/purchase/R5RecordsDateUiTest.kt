package com.canteen.purchase

import android.content.Context
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.getOrNull
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.calc.TimeUtils
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * R5 记录页日期不截断（离线隔离数据，不连服务）。
 *
 * 默认不限日期、单条记录两种状态下，日期按钮完整可读：文字不被省略号截断、
 * 按钮边界不越出屏幕；窄屏/大字/跨年范围由按钮独占整行与换行布局承载。
 * 截图落应用外部 files 目录，再由 android_lab.ps1 shots 拉取归档。
 */
@RunWith(AndroidJUnit4::class)
class R5RecordsDateUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp
    private val orderNo = "PO-R5-DATE-001"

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

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(250)
        val bmp = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r5-records-date") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    @Test
    fun dateButtonLabelFullyReadableInRecordsList() {
        val today = TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE)
        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = "虚构日期摊",
                    purchasedAtText = "$today 10:20",
                    lines = listOf(LineForm(lineNo = 1, name = "牛肉", qty = "20", unit = "斤", price = "28")),
                    paid = "560"
                )
            )
        }

        waitTag("nav_records")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitTag("records_date_button")

        val button = composeRule.onNodeWithTag("records_date_button", useUnmergedTree = true).fetchSemanticsNode()
        val rootWidth = composeRule.onRoot().fetchSemanticsNode().boundsInRoot.width
        assertTrue(
            "日期按钮不应越出屏幕：${button.boundsInRoot} root=$rootWidth",
            button.boundsInRoot.left >= 0f && button.boundsInRoot.right <= rootWidth + 1f
        )
        // 按钮内文案以专用标签的文本节点为准。
        val text = composeRule.onAllNodesWithTag("records_date_label", useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { node ->
                node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)
                    .orEmpty().map { it.text }
            }.joinToString(" ")
        assertTrue("日期按钮应显示完整日期入口文案，实际：$text", text.startsWith("日期 ·"))
        assertTrue("日期文案不应被省略号截断：$text", !text.contains("…") && !text.contains("..."))
        shot("R5_日期按钮完整可读_有单.png")

        // 清空筛选后回到不限日期，按钮仍完整可读。
        composeRule.onNodeWithTag("records_filter_clear").performClick()
        composeRule.waitForIdle()
        val cleared = composeRule.onNodeWithTag("records_date_button", useUnmergedTree = true).fetchSemanticsNode()
        assertTrue(
            "清空后日期按钮不应越出屏幕：${cleared.boundsInRoot}",
            cleared.boundsInRoot.left >= 0f && cleared.boundsInRoot.right <= rootWidth + 1f
        )
        shot("R5_日期按钮完整可读_清空后.png")
    }
}
