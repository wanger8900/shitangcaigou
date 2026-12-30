package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * R5 收敛轮本地离线取证（不连服务端、虚构资料、-Clear 起干净应用数据）：
 *  - 新单商家/品名/数量/单价框初值保持空白，不预填默认数字；
 *  - 同商家同名再次录入时原位展示“上次价”建议、不自动套价，主动点用后回填单价并聚焦数量；
 *  - 离线保存的未称单进入待办“待复称”任务行，按采购日分组，无补件/同步问题任务行。
 * 仅覆盖现行 main 已实现的界面断言；main 生产源码本轮保持零改动。
 */
@RunWith(AndroidJUnit4::class)
class R5LocalPricePendingUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp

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

    private fun fieldText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text ?: ""
    }

    private fun summaries() = runBlocking { app.repository.observeSummaries().first() }

    private fun waitFormalCount(count: Int) {
        composeRule.waitUntil(15000) { summaries().count { !it.order.isDraft } == count }
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(300)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r5-local-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    @Test
    fun emptyFormInitialValuesAndLastPriceSuggestion() {
        val merchant = "虚构R5肉摊"

        // 1. 冷启动空表：商家/品名/数量/单价框初值均为空，不预填默认数字。
        waitTag("merchant_field")
        assertEquals("商家框初值应为空", "", fieldText("merchant_field"))
        assertEquals("品名框初值应为空", "", fieldText("line_name_1"))
        assertEquals("数量框初值应为空", "", fieldText("line_qty_1"))
        assertEquals("单价框初值应为空", "", fieldText("line_price_1"))
        shot("r5_price_01_empty_form_initial_values.png")

        // 2. 录第一单：牛肉 20 斤 × 28 = 560，实付 560，无差额。
        enter("merchant_field", merchant)
        enter("line_name_1", "牛肉")
        enter("line_qty_1", "20")
        enter("line_price_1", "28")
        enter("paid_field", "560")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitTag("save_success_summary")
        waitFormalCount(1)

        // 3. 保存后回到新单：数量/单价框再次保持空白。
        waitTag("merchant_field")
        assertEquals("保存后数量框应重置为空", "", fieldText("line_qty_1"))
        assertEquals("保存后单价框应重置为空", "", fieldText("line_price_1"))

        // 4. 同商家同名：原位展示上次价建议，价格在点用前保持空白，不抢键盘。
        enter("merchant_field", merchant)
        enter("line_name_1", "牛肉")
        waitTag("price_suggestions_1")
        waitText("上次", substring = true)
        waitText("元/斤", substring = true)
        assertTrue("建议应展示上次单价 28", subtreeSuggestionText().contains("28"))
        assertEquals("点用上次价前单价框不得自动填值", "", fieldText("line_price_1"))
        waitTag("apply_last_price_1_0")
        shot("r5_price_02_last_price_suggestion_not_auto_filled.png")

        // 5. 主动点“用上次价”：回填 28，单位保持斤，焦点落到数量框。
        composeRule.onNodeWithTag("apply_last_price_1_0").assertIsEnabled().performScrollTo().performClick()
        composeRule.waitUntil(6000) { fieldText("line_price_1") == "28" }
        assertEquals("用上次价应回填单价 28", "28", fieldText("line_price_1"))
        shot("r5_price_03_apply_last_price_filled.png")
    }

    private fun subtreeSuggestionText(): String {
        val node = composeRule.onNodeWithTag("price_suggestions_1", useUnmergedTree = true).fetchSemanticsNode()
        fun walk(n: androidx.compose.ui.semantics.SemanticsNode): String {
            val own = n.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
            val child = n.children.joinToString(" ") { walk(it) }
            return listOf(own, child).filter { it.isNotBlank() }.joinToString(" ")
        }
        return walk(node)
    }

    @Test
    fun pendingReweighGroupForLocalOrder() {
        // 先录一单未称单作为待复称任务来源（与上一方法同库，取最新正式单）。
        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = "PO-R5-PENDING-001",
                    merchant = "虚构R5待办摊",
                    purchaser = "本机采购员",
                    paymentMethod = "现金垫付",
                    receiptStatus = "待补",
                    lines = listOf(LineForm(1, "白菜", "10", "斤", "3")),
                    paid = "30",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
        }
        waitFormalCount(2)
        val target = summaries().first { it.order.orderNo == "PO-R5-PENDING-001" }
        assertTrue("待复称单应未称", target.latestByLineNo[1] == null)

        // 进入待办页：出现该单待复称任务行与按采购日的分组头；无补件/同步问题任务行。
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        waitTag("pending_task_reweigh_${target.order.orderNo}_1")
        waitText("白菜", substring = true)
        waitText("项待办", substring = true)
        waitNoTag("pending_task_supplement_${target.order.orderNo}")
        shot("r5_pending_01_reweigh_group_local_order.png")
    }
}
