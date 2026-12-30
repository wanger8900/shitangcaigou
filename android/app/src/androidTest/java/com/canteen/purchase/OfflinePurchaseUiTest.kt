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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 模拟器上的真实界面端到端自测：离线录单、差额校验、复称、更正原因校验与历史。
 * 运行前需清空应用数据，确保首页为空。
 */
@RunWith(AndroidJUnit4::class)
class OfflinePurchaseUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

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
    fun offlineAcceptanceFlowWithRealComposeUi() {
        // 1. 离线新单：冷启动直接进入记采购，空表数字框无默认值
        waitTag("merchant_field")
        shot("01_home_offline_empty.png")

        // 2. 记采购：牛肉 20 斤 * 28 元 + 食用油 2 桶 * 85 元，实付 728 元
        enterForm("merchant_field", "虚构城东老李牛肉摊")
        enterForm("line_name_1", "牛肉")
        enterForm("line_qty_1", "20")
        enterForm("line_price_1", "28")

        hideKeyboard()
        scrollFormTo("add_line_button")
        composeRule.onNodeWithTag("add_line_button").performClick()
        composeRule.waitForIdle()
        waitTag("line_name_2")
        enterForm("line_name_2", "食用油")
        enterForm("line_qty_2", "2")
        enterForm("line_price_2", "85")
        scrollFormTo("unit_chip_2_桶")
        composeRule.onNodeWithTag("unit_chip_2_桶").performClick()
        composeRule.waitForIdle()

        enterForm("paid_field", "728")
        waitText("少付 ¥ 2.00", substring = true)
        waitText("730.00", substring = true)
        shot("03_form_filled_missing_reason.png")

        // 3. 不填差额说明强行保存应被拒绝，不进入详情
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitText("还不能保存，请检查：")
        waitText("请填写差额说明", substring = true)
        shot("04_validation_missing_reason.png")
        composeRule.onNodeWithTag("save_order_button").assertIsDisplayed()

        // 4. 填差额说明后保存，进入详情，金额应为 730 / 728，本地待同步
        enterForm("diff_reason_field", "商家抹零 2 元")
        shot("05_form_ready_to_save.png")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitText("已保存，可继续记下一家")
        scrollFormTo("view_last_saved_order")
        composeRule.onNodeWithTag("view_last_saved_order").performClick()
        waitText("采购单详情")
        waitText("本地保存 · 待同步 · 未上传")
        waitText("¥ 730.00", substring = true)
        waitText("¥ 728.00", substring = true)
        waitText("差额说明：商家抹零 2 元")
        shot("06_detail_saved_no_photos.png")

        // 5. 清点食用油 2 桶：相符
        scrollDetailTo("reweigh_button_2")
        waitTag("reweigh_button_2")
        composeRule.onNodeWithTag("reweigh_button_2").performClick()
        waitText("复称 · 食用油")
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("2")
        waitText("相符（差异 0 桶）", substring = true)
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        // 新版逐行复称：食用油保存后自动定位下一未称行牛肉；先取消自动弹窗再核对食用油历史。
        waitText("复称 · 牛肉")
        composeRule.onNodeWithText("取消").performClick()
        waitNoTag("reweigh_confirm_button")
        scrollDetailTo("reweigh_button_2")
        waitText("当前第 1 版：实收 2 桶", substring = true)
        shot("07_oil_counted_matched.png")

        // 6. 牛肉复称 9.5 公斤：预览并保存短收 1 斤
        scrollDetailTo("reweigh_button_1")
        composeRule.onNodeWithTag("reweigh_button_1").performClick()
        waitText("复称 · 牛肉")
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("9.5")
        composeRule.onNodeWithTag("reweigh_unit_field").performTextReplacement("公斤")
        waitText("短收 1 斤", substring = true)
        shot("08_reweigh_dialog_short_preview.png")
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitNoTag("reweigh_confirm_button")
        scrollDetailTo("reweigh_button_1")
        waitText("当前第 1 版：实收 9.5 公斤，折合 19 斤", substring = true)
        waitText("短收 1 斤", substring = true)
        shot("09_detail_short_1jin_history_v1.png")

        // 7. 更正值空原因必须被拒绝
        composeRule.onNodeWithTag("reweigh_button_1").performClick()
        waitText("更正复称 · 牛肉")
        composeRule.onNodeWithTag("reweigh_received_field").performTextReplacement("10")
        waitText("相符（差异 0 斤）", substring = true)
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitText("更正复称必须填写非空原因")
        shot("10_correction_requires_reason.png")

        // 8. 填写原因后更正为 10 公斤：相符，保留第 1 版与第 2 版
        composeRule.onNodeWithTag("reweigh_reason_field").performTextInput("首次读数看错秤盘")
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitNoTag("reweigh_confirm_button")
        scrollDetailTo("reweigh_button_1")
        waitText("当前第 2 版：实收 10 公斤，折合 20 斤", substring = true)
        waitText("相符（差异 0 斤）", substring = true)
        waitText("第 2 版 · 更正")
        waitText("原因：首次读数看错秤盘", substring = true)
        waitText("第 1 版 · 首次复称")
        waitText("未填原因", substring = true)
        shot("11_detail_corrected_matched_history.png")

        // 9. 回到顶部核对实付仍是 728 元
        composeRule.onNodeWithTag("order_detail_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        waitText("¥ 728.00", substring = true)
        waitText("复称差异不改变实付金额")
        shot("12_detail_amounts_unchanged.png")

        // 10. 返回记采购新单，切到记录页再次打开原单
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("merchant_field")
        shot("13_after_detail_back_to_new_order.png")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitText("虚构城东老李牛肉摊")
        shot("14_records_list_local_pending.png")
        composeRule.onNodeWithText("虚构城东老李牛肉摊").performClick()
        waitText("采购单详情")
        shot("15_detail_reopened.png")
        scrollDetailTo("reweigh_button_1")
        waitTag("reweigh_button_1")
    }
}