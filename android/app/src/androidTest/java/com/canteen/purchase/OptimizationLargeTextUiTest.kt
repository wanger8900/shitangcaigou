package com.canteen.purchase

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 360dp 小屏 + 1.5 倍字号（仅测试进程内字体缩放）下的采购新界面冒烟：
 * 上次价建议卡、用上次价按钮、数量/单价/单位芯片不横向溢出，触控高度达标并留实拍。
 * 运行前由外部临时把模拟器显示设为 945x2100@420dpi（360dp 宽），结束后 reset。
 */
@RunWith(AndroidJUnit4::class)
class OptimizationLargeTextUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun fieldText(tag: String): String =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text ?: ""

    private fun hideIme(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(700)
    }

    private fun shot(name: String) {
        SystemClock.sleep(350)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("optimization-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    @Test
    fun smallScreenLargeFontSuggestionCardStaysInsideAndTouchable() {
        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = "PO-OPT-LARGE-001",
                    merchant = "老李肉摊",
                    purchaser = "林姐",
                    receiptStatus = "待补",
                    paid = "560",
                    lines = listOf(LineForm(1, "牛肉", "20", "斤", "28"))
                )
            )
        }
        val intent = Intent(app, MainActivity::class.java).putExtra("test_font_scale", 1.5f)
        val scenario = ActivityScenario.launch<MainActivity>(intent)
        try {
            composeRule.waitForIdle()
            waitTag("merchant_field")
            composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag("merchant_field"))
            composeRule.onNodeWithTag("merchant_field").performTextInput("老李肉摊")
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag("line_name_1"))
            composeRule.onNodeWithTag("line_name_1").performTextInput("牛肉")
            composeRule.waitForIdle()
            waitTag("price_suggestions_1")
            waitTag("apply_last_price_1_0")
            SystemClock.sleep(400)
            // 输入法此时确定已弹起，返回键只收起键盘，退出底栏的“添加一件”悬浮条后再留证。
            UiDevice.getInstance(instrumentation).pressBack()
            composeRule.waitForIdle()
            SystemClock.sleep(800)
            shot("OPT_19_360dp_1.5倍字号_上次价建议不溢出.png")

            val root = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
            val density = app.resources.displayMetrics.density
            for (tag in listOf("price_suggestions_1", "apply_last_price_1_0", "line_qty_1", "line_price_1")) {
                val b = composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertTrue("360dp 大字号下 $tag 左侧越界 bounds=$b root=$root", b.left >= root.left - 1f)
                assertTrue("360dp 大字号下 $tag 右侧越界 bounds=$b root=$root", b.right <= root.right + 1f)
                assertTrue("360dp 大字号下 $tag 不应零宽 bounds=$b", b.width > 0f)
                if (tag == "apply_last_price_1_0") {
                    assertTrue("用上次价按钮触控高度应≥44dp，实际=${b.height / density}dp", b.height + 0.5f >= 44f * density)
                }
            }

            composeRule.onNodeWithTag("apply_last_price_1_0").performSemanticsAction(SemanticsActions.OnClick)
            composeRule.waitForIdle()
            composeRule.waitUntil(6000) { fieldText("line_price_1") == "28" }
            composeRule.waitUntil(6000) {
                composeRule.onNodeWithTag("line_qty_1").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true
            }
            SystemClock.sleep(400)
            hideIme(scenario)
            shot("OPT_20_360dp_1.5倍字号_用上次价后带入并聚焦数量.png")
            composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag("unit_chip_1_桶"))
            composeRule.onNodeWithTag("unit_chip_1_桶").performScrollTo()
            composeRule.waitForIdle()
            hideIme(scenario)
            SystemClock.sleep(300)
            for (tag in listOf("unit_chip_1_斤", "unit_chip_1_桶")) {
                val b = composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertTrue("带入后 $tag 左右越界 bounds=$b root=$root", b.right <= root.right + 1f && b.left >= root.left - 1f)
                assertTrue("$tag 触控高度应≥44dp，实际=${b.height / density}dp", b.height + 0.5f >= 44f * density)
            }
            shot("OPT_21_360dp_1.5倍字号_单位芯片不溢出且可点.png")
        } finally {
            scenario.close()
        }
    }
}