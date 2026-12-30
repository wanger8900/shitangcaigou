package com.canteen.purchase

import android.content.Context
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * D01/D03/T3：无商家正式保存、常用物品精确命中自动带单位、手改单位不回跳、不套别家价；
 * 「我的」只留一条常用物品入口，二级页改名/默认单位立即用于下次录入。
 */
@RunWith(AndroidJUnit4::class)
class DailyCommonItemsUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp
    private val device by lazy { UiDevice.getInstance(instrumentation) }

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitNoTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun waitText(text: String, substring: Boolean = true, timeout: Long = 15000) {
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
        SystemClock.sleep(300)
    }

    private fun scrollFormTo(tag: String) {
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun enter(tag: String, text: String) {
        scrollFormTo(tag)
        composeRule.onNodeWithTag(tag).performTextInput(text)
        composeRule.waitForIdle()
    }

    private fun replace(tag: String, text: String) {
        scrollFormTo(tag)
        composeRule.onNodeWithTag(tag).performTextReplacement(text)
        composeRule.waitForIdle()
    }

    private fun subtreeTexts(node: SemanticsNode): String {
        val own = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
        val childTexts = node.children.joinToString(" ") { subtreeTexts(it) }
        return listOf(own, childTexts).filter { it.isNotBlank() }.joinToString(" ")
    }

    private fun summaries() = kotlinx.coroutines.runBlocking { app.repository.observeSummaries().first() }

    private fun waitFormalCount(count: Int) {
        composeRule.waitUntil(15000) {
            summaries().count { !it.order.isDraft } == count
        }
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(250)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败")
        val dir = instrumentation.targetContext.getExternalFilesDir("daily-items-screenshots") ?: error("无目录")
        dir.mkdirs()
        java.io.FileOutputStream(java.io.File(dir, name)).use { out -> bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    @Test
    fun noMerchantSaveAndCommonItemsSecondLevelFlow() {
        // 1. 无商家录鸡蛋 2 个 × 15 = 30：手选“个”保存，常用库记入鸡蛋/个，但绝不记空商家。
        waitTag("purchased_at_field")
        enter("line_name_1", "鸡蛋")
        // 新交互：数量右侧唯一单位入口点开后才出现常用/更多单位选择。
        scrollFormTo("line_unit_display_1")
        composeRule.onNodeWithTag("line_unit_display_1").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        composeRule.waitForIdle()
        scrollFormTo("unit_chip_1_个")
        composeRule.onNodeWithTag("unit_chip_1_个").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        composeRule.waitForIdle()
        enter("line_qty_1", "2")
        enter("line_price_1", "15")
        enter("paid_field", "30")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitFormalCount(1)
        val first = summaries().first { !it.order.isDraft }
        assertEquals("无商家应保持空字符串而非虚构店名", "", first.order.merchant)
        assertEquals("手选单位个应保存，实际=${first.lines.first().unit}", "个", first.lines.first().unit)
        val common = app.commonData.load(null)
        assertTrue("常用物品应记入鸡蛋", common.items.any { it.name == "鸡蛋" && it.unit == "个" })
        assertTrue("常用商家不得写入空商家", common.merchants.none { it.name.isBlank() })

        // 2. 再次录入：无商家输入“鸡蛋”精确命中启用物品唯一有效单位 -> 零点击自动带“个”，且不显示任何上次价。
        replace("line_name_1", "鸡蛋")
        waitTag("line_unit_display_1")
        val autoUnit = subtreeTexts(composeRule.onNodeWithTag("line_unit_display_1", useUnmergedTree = true).fetchSemanticsNode())
        assertTrue("精确命中常用鸡蛋应自动带单位 个，实际=$autoUnit", autoUnit.contains("个"))
        assertTrue("无商家时不得展示/套用别家上次价", composeRule.onAllNodesWithTag("price_suggestions_1", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        enter("line_qty_1", "2")
        // 手选“箱”后不得被自动匹配回跳成“个”。
        scrollFormTo("line_unit_display_1")
        composeRule.onNodeWithTag("line_unit_display_1").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        composeRule.waitForIdle()
        scrollFormTo("unit_chip_1_箱")
        composeRule.onNodeWithTag("unit_chip_1_箱").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        composeRule.waitForIdle()
        val manualUnit = subtreeTexts(composeRule.onNodeWithTag("line_unit_display_1", useUnmergedTree = true).fetchSemanticsNode())
        assertTrue("手选箱后应保持箱，实际=$manualUnit", manualUnit.contains("箱"))
        enter("line_price_1", "20")
        val priceAfter = composeRule.onNodeWithTag("line_price_1").fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.EditableText)?.text ?: ""
        assertEquals("无商家不得自动填别家价格", "20", priceAfter)
        assertTrue(composeRule.onAllNodesWithTag("price_suggestions_1", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        enter("paid_field", "40")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitFormalCount(2)

        // 3. 记录页空商家省略；我的 → 一条“常用物品 ›” → 独立二级页点行改名。
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        assertTrue(composeRule.onAllNodesWithText("未指定商家", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("mine_common_items_entry")
        assertTrue(composeRule.onAllNodesWithTag("common_items_toggle").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithTag("mine_common_items_entry").performClick()
        waitTag("common_items_list")
        waitTag("common_item_row_鸡蛋")
        shot("D03_01_常用物品二级页.png")
        composeRule.onNodeWithTag("common_item_row_鸡蛋").performClick()
        waitTag("common_item_name_field")
        composeRule.onNodeWithTag("common_item_name_field").performTextReplacement("土鸡蛋")
        composeRule.onNodeWithTag("common_item_unit_field").performTextReplacement("个")
        composeRule.onNodeWithTag("common_item_save").performClick()
        waitTag("common_item_row_土鸡蛋")
        waitNoTag("common_item_row_鸡蛋")
        shot("D03_02_常用物品改名保存.png")

        // 4. 返回我的，再进记采购：新名称即时生效，自动带单位“个”，无需商家。
        device.pressBack()
        waitTag("mine_common_items_entry")
        composeRule.onNodeWithTag("nav_new").performClick()
        waitTag("line_name_1")
        enter("line_name_1", "土鸡蛋")
        waitTag("line_unit_display_1")
        val newAuto = subtreeTexts(composeRule.onNodeWithTag("line_unit_display_1", useUnmergedTree = true).fetchSemanticsNode())
        assertTrue("改名后下次录入即时生效并带单位 个，实际=$newAuto", newAuto.contains("个"))
        shot("D01_01_品名精确命中自动带单位.png")
    }
}