package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 模拟器界面边界用例：同名多行、零实收 vs 未称、单位不可比、空凭证待补、草稿续填转正。
 * 每个测试方法运行前由外部脚本清空应用数据。
 */
@RunWith(AndroidJUnit4::class)
class EdgeCasesUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 12000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 12000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitNoTag(tag: String, timeout: Long = 12000) {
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
        SystemClock.sleep(300)
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(300)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
            ?: error("模拟器截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("screenshots")
            ?: error("无法取得截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private fun scrollFormTo(tag: String) {
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun enterForm(tag: String, text: String) {
        scrollFormTo(tag)
        composeRule.onNodeWithTag(tag).performTextInput(text)
        composeRule.waitForIdle()
    }

    private fun replaceForm(tag: String, text: String) {
        scrollFormTo(tag)
        composeRule.onNodeWithTag(tag).performTextReplacement(text)
        composeRule.waitForIdle()
    }

    private fun scrollDetailTo(tag: String) {
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    @Test
    fun sameNameLinesZeroUnweighedAndIncomparableUnitFlow() {
        waitTag("merchant_field")
        enterForm("merchant_field", "虚构同名鸡蛋摊")
        enterForm("line_name_1", "鸡蛋")
        enterForm("line_qty_1", "10")
        enterForm("line_price_1", "5")
        hideKeyboard()
        scrollFormTo("add_line_button")
        composeRule.onNodeWithTag("add_line_button").performClick()
        composeRule.waitForIdle()
        waitTag("line_name_2")
        enterForm("line_name_2", "鸡蛋")
        enterForm("line_qty_2", "5")
        enterForm("line_price_2", "5")
        enterForm("paid_field", "75")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitText("已保存，可继续记下一家")
        scrollFormTo("view_last_saved_order")
        composeRule.onNodeWithTag("view_last_saved_order").performClick()
        waitText("采购单详情")
        waitText("¥ 75.00", substring = true)

        // 未拍任何照片时，单据凭证明确显示待补，仍可正常保存
        scrollDetailTo("photo_camera_receipt")
        waitTag("photo_camera_receipt")
        waitTag("photo_gallery_payment")
        waitText("待补", substring = true)
        shot("16_no_photos_pending_slots.png")

        // 第 1 行鸡蛋复称 0 斤：实收为零，和未称分开
        scrollDetailTo("reweigh_button_1")
        // 详情行卡片标题仅渲染品名（detail_line_title_<行号>），功能描述未要求“第 N 行 · 品名”前缀。
        waitTag("detail_line_title_1")
        waitText("未称", substring = true)
        composeRule.onNodeWithTag("reweigh_button_1").performClick()
        waitText("复称鸡蛋")
        waitText("原采购 10 斤", substring = true)
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("0")
        waitText("实收为零（少 10 斤）", substring = true)
        shot("17_zero_received_dialog_preview.png")
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        // 保存第 1 行后逐行复称自动打开第 2 行同名鸡蛋弹窗，先取消以核对第 1 行零实收历史。
        waitText("复称鸡蛋")
        composeRule.onNodeWithText("取消").performClick()
        waitNoTag("reweigh_confirm_button")
        scrollDetailTo("reweigh_button_1")
        waitText("当前实收 0 斤", substring = true)
        waitText("实收为零（少 10 斤）", substring = true)
        shot("18_same_name_line1_zero_ready_for_photo.png")

        // 第 2 行同名鸡蛋先填不可比单位“件”，必须明确提示并拒绝落库
        scrollDetailTo("reweigh_button_2")
        waitTag("detail_line_title_2")
        composeRule.onNodeWithTag("reweigh_button_2").performClick()
        waitText("复称鸡蛋")
        waitText("原采购 5 斤", substring = true)
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("4")
        composeRule.onNodeWithTag("reweigh_unit_field").performTextReplacement("件")
        waitText("单位不可比，无法换算差异", substring = true)
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitText("单位不可比：采购单位为「斤」", substring = true)
        shot("19_incomparable_unit_rejected.png")
        composeRule.onNodeWithTag("reweigh_confirm_button").assertIsDisplayed()

        // 改回可比较的斤并改为相符的 5 斤，只影响第 2 行，第 1 行仍为零实收
        composeRule.onNodeWithTag("reweigh_unit_field").performTextReplacement("斤")
        waitText("短收 1 斤", substring = true)
        composeRule.onNodeWithTag("reweigh_received_field").performTextReplacement("5")
        waitText("相符（差异 0 斤）", substring = true)
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitNoTag("reweigh_confirm_button")
        scrollDetailTo("reweigh_button_2")
        waitText("当前实收 5 斤", substring = true)
        waitText("相符（差异 0 斤）", substring = true)
        shot("20_same_name_line2_matched.png")

        scrollDetailTo("reweigh_button_1")
        waitText("当前实收 0 斤", substring = true)
        waitText("实收为零（少 10 斤）", substring = true)

        // 复称不改变原采购金额与实付
        composeRule.onNodeWithTag("order_detail_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        waitText("¥ 75.00", substring = true)
        waitText("复称差异不改变实付金额")
        shot("21_amounts_unchanged_after_zero_and_matched.png")
    }

    @Test
    fun draftSaveResumeConvertAndSingleRecordFlow() {
        waitTag("merchant_field")
        enterForm("merchant_field", "虚构早市青菜摊")
        enterForm("line_name_1", "青菜")
        enterForm("line_qty_1", "3")
        enterForm("line_price_1", "2.5")
        enterForm("paid_field", "7.5")
        hideKeyboard()
        composeRule.onNodeWithTag("save_draft_button").performClick()

        // 草稿保存后进入记录页，只有一张草稿，不计入今日/本月实付。
        // 现行记录卡片：标题品名、副标题“商家 · 数量单位 × ¥单价 · 时间”、草稿徽章。
        waitTag("records_list")
        val draftNo = runBlocking {
            app.repository.observeSummaries().first().first { it.order.isDraft }.order.orderNo
        }
        waitTag("record_draft_badge_$draftNo")
        waitText("青菜")
        waitText("虚构早市青菜摊", substring = true)
        shot("22_records_draft_only.png")
        check(composeRule.onAllNodesWithText("虚构早市青菜摊", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size == 1) {
            "草稿保存后应只有一张记录"
        }

        // 点开草稿继续编辑，再正式保存，不生成第二张单
        composeRule.onNodeWithTag("record_item_${draftNo}_1").performClick()
        waitText("编辑草稿")
        waitText("保存采购单")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        // 既有草稿再正式保存先弹确认，点“确认保存”才落盘。
        waitTag("confirm_save_button")
        composeRule.onNodeWithTag("confirm_save_button").performClick()
        waitText("已保存，可继续记下一家")
        waitText("记采购")
        scrollFormTo("view_last_saved_order")
        composeRule.onNodeWithTag("view_last_saved_order").performClick()
        waitText("采购单详情")
        waitText("¥ 7.50", substring = true)
        shot("23_draft_converted_to_order_detail.png")

        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("merchant_field")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitText("虚构早市青菜摊", substring = true)
        waitNoTag("record_draft_badge_$draftNo")
        shot("24_records_single_formal_order.png")

        // 再次点开是正式单详情，不是编辑草稿
        composeRule.onNodeWithTag("record_item_${draftNo}_1").performClick()
        waitText("采购单详情")
        waitText("¥ 7.50", substring = true)
    }
}