package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.TimeUtils
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 采购录入改版 A01～A05 离线真机/模拟器界面验收入口（虚构资料）。
 * 运行前清空应用数据；全程只操作界面，数据核对使用本应用隔离数据库。
 */
@RunWith(AndroidJUnit4::class)
class PurchaseRedesignUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitNoTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty()
        }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(900)
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(250)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("模拟器截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("redesign-screenshots")
            ?: error("无法取得截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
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

    private fun scrollDetailTo(tag: String) {
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun fieldText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text ?: ""
    }

    private fun assertTagContains(tag: String, text: String) {
        composeRule.onNodeWithTag(tag, useUnmergedTree = true).assertTextContains(text, substring = true)
    }

    private fun summaries() = runBlocking { app.repository.observeSummaries().first() }

    @Test
    fun offlineRedesignA01ToA05Flow() {
        // A01 冷启动直达记采购：零次跳转，四项底栏、空表不落草稿
        waitTag("merchant_field")
        waitTag("nav_new"); waitTag("nav_pending"); waitTag("nav_records"); waitTag("nav_mine")
        check(fieldText("line_qty_1").isEmpty()) { "空表数字框应为空" }
        shot("A01_01_冷启动记采购_空表数字框空白.png")

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_empty")
        waitText("还没有采购记录")
        shot("A01_02_空表不生成草稿.png")
        composeRule.onNodeWithTag("nav_new").performClick()
        waitTag("merchant_field")

        // A01 切页后草稿不丢：填商家自动草稿，切到待办/记录/我的再回记采购，继续草稿可恢复
        enter("merchant_field", "虚构城东老李牛肉摊")
        scrollFormTo("draft_status_text")
        waitTag("draft_status_text")
        composeRule.waitUntil(8000) {
            composeRule.onAllNodesWithText("草稿已自动保存", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        shot("A01_03_待办页_未登录也能离线记录.png")
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("account_list")
        shot("A01_04_我的页_账号与常用资料.png")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitText("草稿（未入账）")
        shot("A01_05_记录页_草稿不计入统计.png")
        composeRule.onNodeWithTag("nav_new").performClick()
        waitTag("continue_draft_button")
        composeRule.onNodeWithTag("continue_draft_button").performClick()
        waitTag("merchant_field")
        composeRule.waitUntil(8000) { fieldText("merchant_field").contains("虚构城东老李牛肉摊") }
        check(summaries().any { it.order.isDraft && it.order.merchant == "虚构城东老李牛肉摊" })

        // A04 新单位限制：新采购没有公斤/克；自定义输入“公斤”被明确拒绝
        scrollFormTo("unit_more_1")
        composeRule.onNodeWithTag("unit_more_1").performScrollTo().performClick()
        waitTag("line_unit_1")
        composeRule.onNodeWithTag("line_unit_1").performScrollTo().performTextInput("公斤")
        waitTag("line_unit_error_1")
        composeRule.waitUntil(8000) {
            composeRule.onAllNodesWithTag("unit_more_chip_1_瓶", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        shot("A04_01_新采购拒绝旧公斤单位.png")
        composeRule.onNodeWithTag("unit_chip_1_斤").performScrollTo().performClick()
        composeRule.waitForIdle()

        // A02 时间选择：采购时间 -> 昨天 -> 取消不改；再选昨天完成；选未来时刻被拒（逻辑单测），新单不沿用过去日期
        scrollFormTo("purchased_at_field")
        composeRule.onNodeWithTag("purchased_at_field").performClick()
        waitTag("purchased_time_yesterday")
        shot("A02_01_采购时间选择器.png")
        composeRule.onNodeWithTag("purchased_time_yesterday").performClick()
        composeRule.onNodeWithTag("purchased_time_cancel").performClick()
        waitNoTag("purchased_time_cancel")
        composeRule.onNodeWithTag("purchased_at_display", useUnmergedTree = true).assertTextContains("今天", substring = true)
        composeRule.onNodeWithTag("purchased_at_field").performClick()
        waitTag("purchased_time_yesterday")
        composeRule.onNodeWithTag("purchased_time_yesterday").performClick()
        composeRule.onNodeWithTag("purchased_time_done").performClick()
        waitNoTag("purchased_time_done")
        composeRule.onNodeWithTag("purchased_at_display", useUnmergedTree = true).assertTextContains("昨天", substring = true)
        shot("A02_02_补昨天同一时刻完成.png")

        // A03 两行录入：牛肉 20 斤 × 28 + 食用油 2 桶 × 85，实付 728，应计 730，抹零 2 元
        scrollFormTo("line_name_1")
        enter("line_name_1", "牛肉")
        enter("line_qty_1", "20")
        enter("line_price_1", "28")
        hideKeyboard()
        scrollFormTo("add_line_button")
        composeRule.onNodeWithTag("add_line_button").performClick()
        composeRule.waitForIdle()
        scrollFormTo("line_name_2")
        waitTag("line_name_2")
        enter("line_name_2", "食用油")
        enter("line_qty_2", "2")

        // 半填行不能结算：此时保存必须被拒且不生成第二张正式单
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitText("还不能保存，请检查：")
        shot("A03_01_半填行就地报错不能结算.png")
        val beforeCount = summaries().count { !it.order.isDraft }
        check(beforeCount == 0) { "半填行不应正式保存" }

        scrollFormTo("unit_chip_2_桶")
        composeRule.onNodeWithTag("unit_chip_2_桶").performScrollTo().performClick()
        enter("line_price_2", "85")
        scrollFormTo("paid_field")
        enter("paid_field", "728")
        waitText("少付 ¥ 2.00", substring = true)
        assertTagContains("subtotal_total", "730.00")
        shot("A03_02_两行应计730_实付728需差额说明.png")

        enter("diff_reason_field", "商家抹零 2 元")
        shot("A03_03_填差额说明后保存前.png")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitTag("save_success_hint")
        waitText("已保存，可继续记下一家")
        waitTag("nav_pending")
        shot("A03_04_保存成功_标题恢复记采购_可继续记下一家.png")
        check(summaries().count { !it.order.isDraft } == 1) { "连续保存仅一单" }

        // 新单恢复：采购时间回到今天，数字空白，无旧照片；连续保存不重复
        scrollFormTo("line_qty_1")
        check(fieldText("line_qty_1").isEmpty()) { "保存后新单数量应为空" }
        scrollFormTo("purchased_at_field")
        composeRule.onNodeWithTag("purchased_at_display", useUnmergedTree = true).assertTextContains("今天", substring = true)
        shot("A03_05_保存后新单不沿用昨天和旧数字.png")

        // 查看上一单：单号自动生成仅详情展示，金额 730 / 728
        scrollFormTo("view_last_saved_order")
        composeRule.onNodeWithTag("view_last_saved_order").performClick()
        waitTag("order_detail_list")
        waitTag("detail_order_no")
        waitText("¥ 730.00", substring = true)
        waitText("¥ 728.00", substring = true)
        waitText("差额说明：商家抹零 2 元")
        shot("A03_06_详情_单号仅详情显示_金额一致.png")

        // A04 复称食用油 2 桶相符；牛肉先 9.5 公斤短 1 斤，再更正 10 公斤相符，两版记录保留、实付不变
        scrollDetailTo("reweigh_button_2")
        composeRule.onNodeWithTag("reweigh_button_2").performClick()
        waitText("复称 · 食用油")
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("2")
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        // 保存后自动定位下一未称行：食用油保存后直接进入牛肉复称弹窗
        waitText("复称 · 牛肉")
        shot("A04_02_保存食用油后自动定位下一未称行.png")
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("9.5")
        composeRule.onNodeWithTag("reweigh_unit_field").performTextReplacement("公斤")
        waitText("短收 1 斤", substring = true)
        shot("A04_03_旧单公斤短收1斤预览.png")
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitNoTag("reweigh_confirm_button")
        scrollDetailTo("reweigh_button_1")
        waitText("当前第 1 版：实收 9.5 公斤，折合 19 斤", substring = true)
        shot("A04_03_复称第1版短收1斤保留.png")

        composeRule.onNodeWithTag("reweigh_button_1").performClick()
        waitText("更正复称 · 牛肉")
        composeRule.onNodeWithTag("reweigh_received_field").performTextReplacement("10")
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitText("更正复称必须填写非空原因")
        composeRule.onNodeWithTag("reweigh_reason_field").performTextInput("首次读数看错秤盘")
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitNoTag("reweigh_confirm_button")
        scrollDetailTo("reweigh_button_1")
        waitText("当前第 2 版：实收 10 公斤，折合 20 斤", substring = true)
        waitText("第 2 版 · 更正")
        waitText("原因：首次读数看错秤盘", substring = true)
        waitText("第 1 版 · 首次复称")
        shot("A04_04_复称第2版相符_两版记录与原因保留.png")
        composeRule.onNodeWithTag("order_detail_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        waitText("¥ 728.00", substring = true)

        // 返回：从详情返回全新单（不是半填旧状态）；待办显示全部已复称摘要
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("merchant_field")
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_reweigh_done_summary")
        check(composeRule.onAllNodesWithTag("pending_group_reweigh", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
            "全部复称后应隐藏待复称分组"
        }
        shot("A04_05_待办_全部复称后隐藏待复称分组.png")

        // A05 记录页筛选/搜索、复制再记一单：只带商家与品名、单位和重选，无旧数字/照片
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitText("虚构城东老李牛肉摊")
        composeRule.onNodeWithTag("records_search_field").performTextReplacement("牛肉")
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitTag("filter_reweigh_DONE")
        composeRule.onNodeWithTag("filter_reweigh_DONE").performClick()
        shot("A05_01_记录页筛选条件展开.png")
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitTag("record_reorder_${summaries().first { !it.order.isDraft }.order.orderNo}")
        waitText("已复称 2/2", substring = true)
        shot("A05_01b_记录页筛选结果_已复称2比2.png")
        val formalNo = summaries().first { !it.order.isDraft }.order.orderNo
        composeRule.onNodeWithTag("record_reorder_$formalNo").performScrollTo().performClick()
        waitTag("merchant_field")
        waitText("继续编辑草稿")
        // 新录入页不再展示旧提示“一次结账记一单”，改为核对再记一单仍落在同一套商品行表单并保留空数字规则。
        waitTag("line_name_1")
        waitTag("line_qty_1")
        waitTag("line_price_1")
        composeRule.waitUntil(8000) { fieldText("merchant_field") == "虚构城东老李牛肉摊" }
        check(fieldText("line_name_1") == "牛肉") { "应复制品名" }
        check(fieldText("line_qty_1").isEmpty()) { "新单不应带旧数量" }
        check(fieldText("line_price_1").isEmpty()) { "新单不应带旧单价" }
        waitText("小计：—（补全本行后显示）", substring = false)
        shot("A05_02_再记一单_只带商家品名单位_无旧数字照片.png")
        scrollFormTo("paid_field")
        check(fieldText("paid_field").isEmpty()) { "复制新单实付应为空" }

        // 改草稿并保存草稿：数量价格为空可存草稿，不进入正式账目
        enter("line_qty_1", "15")
        enter("line_price_1", "30")
        hideKeyboard()
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitTag("records_list")
        // 返回记录页仍保留此前搜索与筛选；打开筛选并清空后，一正式一草稿均可见
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitTag("records_search_field")
        shot("A05_03_保存草稿返回记录_筛选条件仍保留.png")
        composeRule.onNodeWithTag("records_filter_clear").performClick()
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitText("草稿（未入账）")
        waitText("虚构城东老李牛肉摊")
        val allSummaries = summaries()
        check(allSummaries.count { it.order.isDraft } == 1) {
            "再记一单应只生成一张草稿，实际=" + allSummaries.map { "${it.order.orderNo}:${it.order.merchant}:draft=${it.order.isDraft}" }
        }
        check(allSummaries.count { !it.order.isDraft } == 1) { "正式单仍应只有一张" }
        shot("A05_04_最终记录页_一正式一草稿.png")
        hideKeyboard()
    }
}