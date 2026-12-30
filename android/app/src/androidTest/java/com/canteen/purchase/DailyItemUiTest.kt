package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.canteen.purchase.calc.TimeUtils
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 按日记账与物品明细（v1.9.0）模拟器实测：
 * T1 按日目录/同日多店/筛选不重复实付；T2 草稿仅一处标签+编辑确认取消；
 * T4 首错自动展开聚焦/就地红框/实付必填；T5 待办按日计数、复称保存自动下一项与计数回落。
 */
@RunWith(AndroidJUnit4::class)
class DailyItemUiTest {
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
        SystemClock.sleep(350)
    }

    private fun scrollFormTo(tag: String) {
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun scrollRecordsTo(tag: String) {
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag(tag))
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

    private fun addLine() {
        hideKeyboard()
        scrollFormTo("add_line_button")
        composeRule.onNodeWithTag("add_line_button").performClick()
        composeRule.waitForIdle()
    }

    private fun summaries() = kotlinx.coroutines.runBlocking { app.repository.observeSummaries().first() }

    private fun waitOrderCount(formal: Int, draft: Int) {
        composeRule.waitUntil(15000) {
            val list = summaries()
            list.count { !it.order.isDraft } == formal && list.count { it.order.isDraft } == draft
        }
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(250)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("daily-items-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    private fun todayKey(): String = TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE)

    @Test
    fun dailyDirectoryDraftValidationAndPendingFlow() {
        val today = todayKey()
        // D01：冷启动直接记采购，顶部时间为先，无本机称呼/常用物品墙/票据三选一。
        waitTag("purchased_at_field")
        waitText("未登录 · 仅存本机")
        assertTrue(composeRule.onAllNodesWithTag("local_display_name_field").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("common_items_toggle").fetchSemanticsNodes().isEmpty())

        // T1 第一单：甲店 牛肉 20 斤 × 28 = 560，食用油 2 桶 × 85 = 170，实付 728，抹零原因 2。
        enter("line_name_1", "牛肉")
        enter("line_qty_1", "20")
        enter("line_price_1", "28")
        addLine()
        enter("line_name_2", "食用油")
        enter("line_qty_2", "2")
        enter("line_price_2", "85")
        enter("merchant_field", "甲店")
        enter("paid_field", "728")
        waitTag("diff_reason_field")
        enter("diff_reason_field", "抹零2")
        shot("T1_01_甲店多物品与差额原因.png")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitOrderCount(1, 0)
        waitTag("save_success_hint")

        // T1 第二单：乙店 鸡蛋 2 箱 × 15 = 30，实付 30。（商家必填为现行规则，补填乙店后保存。）
        replace("line_name_1", "鸡蛋")
        replace("line_qty_1", "2")
        replace("line_price_1", "15")
        replace("paid_field", "30")
        enter("merchant_field", "乙店")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitOrderCount(2, 0)

        // 记录：一天一条目录，3 条可见物品，日实付 758；无“再记一单”复制入口。
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("date_group_$today")
        waitTag("record_items_$today")
        val header = composeRule.onNodeWithText("3条", substring = true, useUnmergedTree = true).fetchSemanticsNode()
        assertTrue(header.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text }.contains("758"))
        assertTrue(composeRule.onAllNodesWithText("再记一单", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("牛肉", substring = false, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("食用油", substring = false, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("鸡蛋", substring = false, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        shot("T1_02_记录按日目录三件双列.png")

        // 筛选甲店：只应出现匹配条数，不再输出“整日实付”造成重复统计；清除筛选后恢复。
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitTag("records_filter_panel")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("filter_merchant_甲店"))
        composeRule.onNodeWithTag("filter_merchant_甲店").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("records_list").performScrollToIndex(0)
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitNoTag("records_filter_panel")
        composeRule.onNodeWithTag("records_list").performScrollToIndex(1)
        composeRule.waitForIdle()
        val emptyNodes = composeRule.onAllNodesWithTag("records_empty", useUnmergedTree = true).fetchSemanticsNodes()
        val headerNodes = composeRule.onAllNodesWithTag("date_group_$today", useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("筛选甲店后应保留日期目录，而不是空结果（empty=${emptyNodes.size}, header=${headerNodes.size}）", headerNodes.isNotEmpty() && emptyNodes.isEmpty())
        val filteredHeader = composeRule.onNodeWithTag("date_header_text_$today", useUnmergedTree = true).fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text }
        assertTrue("筛选时日期头应显示匹配条数2并隐藏整日实付，实际=$filteredHeader", filteredHeader.contains("2条") && !filteredHeader.contains("758"))
        composeRule.onNodeWithTag("records_list").performScrollToIndex(0)
        composeRule.onNodeWithTag("records_filter_clear").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("records_list").performScrollToIndex(1)
        composeRule.waitForIdle()

        // 点正式物品“编辑”：直接打开该物品的更正确认弹窗，显示原值与影响范围；取消不改值、返回仍在原日展开。
        val meatOrder = summaries().first { s -> !s.order.isDraft && s.lines.any { it.name == "牛肉" } }.order.orderNo
        scrollRecordsTo("record_edit_${meatOrder}_1")
        composeRule.onNodeWithTag("record_edit_${meatOrder}_1").performClick()
        waitText("编辑牛肉")
        waitTag("correction_before_value")
        assertTrue(composeRule.onAllNodesWithTag("correction_after_value").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("取消", useUnmergedTree = true).performClick()
        waitTag("record_items_$today")
        assertTrue(composeRule.onAllNodesWithText("食用油", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())

        // T2：同日再记一单有品名未填单价的草稿：当天 4 条、草稿仅一处标签、日实付仍 758。
        composeRule.onNodeWithTag("nav_new").performClick()
        waitTag("line_name_1")
        enter("line_name_1", "无价草稿")
        hideKeyboard()
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitOrderCount(2, 1)
        waitTag("date_group_$today")
        composeRule.waitUntil(10000) {
            composeRule.onAllNodesWithText("4条", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val dayGroupText = composeRule.onNodeWithTag("date_header_text_$today", useUnmergedTree = true).fetchSemanticsNode()
        val headerTexts = dayGroupText.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text }
        assertTrue("日期头应显示 4 条且实付仍 758，实际=$headerTexts", headerTexts.contains("4条") && headerTexts.contains("758"))
        assertEquals("同一草稿只显示一处草稿标签", 1, composeRule.onAllNodesWithText("草稿", useUnmergedTree = true).fetchSemanticsNodes().size)
        shot("T2_01_同日含未填单价草稿与日实付758.png")

        // 草稿编辑：点物品直接回表单；保存修改先弹确认，取消保留输入，确认后才落盘。
        val draftNo = summaries().first { it.order.isDraft }.order.orderNo
        scrollRecordsTo("record_edit_${draftNo}_1")
        composeRule.onNodeWithTag("record_edit_${draftNo}_1").performClick()
        waitTag("line_name_1")
        assertEquals("无价草稿", fieldText("line_name_1"))
        hideKeyboard()
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitText("确认保存草稿修改？")
        composeRule.onNodeWithTag("cancel_save_button").performClick()
        waitNoTag("confirm_save_button")
        assertEquals("取消后输入仍在", "无价草稿", fieldText("line_name_1"))
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitTag("confirm_save_button")
        composeRule.onNodeWithTag("confirm_save_button").performClick()
        waitOrderCount(2, 1)
        waitTag("date_group_$today")

        // T4：三行同单，第二行缺单价、第三行缺数量、未填实付；保存定位首错字段并就地红框，修正后定位实付。
        composeRule.onNodeWithTag("nav_new").performClick()
        waitTag("line_name_1")
        enter("line_name_1", "牛肉")
        enter("line_qty_1", "20")
        enter("line_price_1", "28")
        addLine()
        enter("line_name_2", "牛肉")
        enter("line_qty_2", "2")
        // 第二行缺单价
        addLine()
        enter("line_name_3", "鸡蛋")
        // 第三行缺数量
        enter("line_price_3", "15")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitTag("line_price_error_2")
        composeRule.onNodeWithTag("line_price_2").assertIsFocused()
        scrollFormTo("line_qty_error_3")
        assertTrue(composeRule.onAllNodesWithTag("line_qty_error_3").fetchSemanticsNodes().isNotEmpty())
        shot("T4_01_首错红框定位且输入照片保留.png")
        replace("line_price_2", "85")
        replace("line_qty_3", "2")
        // 实付仍未填：应定位实付并报错，不保存。
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitTag("paid_error")
        composeRule.waitUntil(8000) {
            composeRule.onNodeWithTag("paid_field").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true
        }
        assertTrue("缺实付时不能正式保存", summaries().count { !it.order.isDraft } == 2)
        enter("paid_field", "760")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitOrderCount(3, 1)

        // T5：今日待办按日一次计数（前两单3件 + 新单3件 = 6 项待办）；点第一件直接进入复称弹窗。
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_day_$today")
        composeRule.waitUntil(10000) {
            composeRule.onAllNodesWithText("6 项待办", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val newOrder = summaries().first { !it.order.isDraft && it.lines.any { l -> l.name == "鸡蛋" } && it.lines.any { l -> l.name == "牛肉" } }.order.orderNo
        scrollFormToPending("pending_task_open_reweigh_${newOrder}_1")
        composeRule.onNodeWithTag("pending_task_open_reweigh_${newOrder}_1").performClick()
        waitText("复称牛肉")
        // D06：弹窗标题无行号/版本号；保存后自动定位下一未称件，文案只用商品名。
        composeRule.onNodeWithTag("reweigh_received_field").performTextReplacement("19.5")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitTag("reweigh_next_notice")
        val notice = subtreeTexts(composeRule.onNodeWithTag("reweigh_next_notice", useUnmergedTree = true).fetchSemanticsNode())
        assertTrue("自动下一项文案应无行号版本号，实际=$notice", notice.contains("已自动定位下一项") && !notice.contains("第 ") && !notice.contains("行"))
        waitText("复称牛肉")
        composeRule.onNodeWithText("取消", useUnmergedTree = true).performClick()
        waitTag("order_detail_list")
        device.pressBack()
        waitTag("pending_day_$today")
        composeRule.waitUntil(10000) {
            composeRule.onAllNodesWithText("5 项待办", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        shot("T5_01_按日待办完成一件后计数5.png")
    }

    private fun subtreeTexts(node: androidx.compose.ui.semantics.SemanticsNode): String {
        val own = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
        val childTexts = node.children.joinToString(" ") { subtreeTexts(it) }
        return listOf(own, childTexts).filter { it.isNotBlank() }.joinToString(" ")
    }

    private fun scrollFormToPending(tag: String) {
        composeRule.onNodeWithTag("pending_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }
}