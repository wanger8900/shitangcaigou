package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 真实进程重启复验：不适用本测试前，先由外部脚本对已保存数据的应用执行 am force-stop，
 * 再运行本测试。验证原有采购单、复称更正历史、三张照片（付款截图/秤面/复称照）水印副本仍在。
 */
@RunWith(AndroidJUnit4::class)
class PersistedReopenUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 20000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 20000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitNoTag(tag: String, timeout: Long = 20000) {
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

    private fun scrollDetailTo(tag: String) {
        val list = composeRule.onNodeWithTag("order_detail_list")
        list.performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
        repeat(12) {
            val shown = runCatching {
                composeRule.onNodeWithTag(tag).assertIsDisplayed()
            }.isSuccess
            if (shown) return
            if (composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()) {
                list.performScrollToNode(hasTestTag(tag))
                composeRule.waitForIdle()
            }
            list.performTouchInput {
                swipeUp(startY = height * 0.62f, endY = height * 0.36f, durationMillis = 700)
            }
            composeRule.waitForIdle()
            SystemClock.sleep(350)
        }
        composeRule.onNodeWithTag(tag).assertIsDisplayed()
    }

    @Test
    fun forceStoppedAppReopensWithOrderHistoryAndPhotosIntact() {
        // 1. 强制停止后冷启动：直接进入记采购，不把旧单自动塞入新单
        waitTag("merchant_field")
        check(composeRule.onAllNodesWithText("牛肉", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
            "强停重开后新单不应沿用旧单内容"
        }
        shot("37_force_stop_new_order_persisted.png")

        // 2. 记录：1 条正式单，2 行中 1 行已复称
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitText("虚构城东老李牛肉摊")
        waitText("待复称 1 项")
        waitText("牛肉 20斤、食用油 2桶")
        waitText("实付 ¥ 728")
        shot("38_force_stop_records_persisted.png")

        // 3. 重开正式单详情：金额、差额说明、复称历史仍在
        composeRule.onNodeWithText("虚构城东老李牛肉摊").performClick()
        waitText("采购单详情")
        waitText("本地保存 · 待同步 · 未上传")
        waitText("¥ 730.00", substring = true)
        waitText("¥ 728.00", substring = true)
        waitText("差额说明：商家抹零 2 元")
        shot("39_force_stop_detail_amounts.png")

        scrollDetailTo("reweigh_button_1")
        waitText("第 1 行 · 牛肉")
        waitText("当前第 2 版：实收 10 公斤，折合 20 斤", substring = true)
        waitText("相符（差异 0 斤）", substring = true)
        waitText("第 2 版 · 更正")
        waitText("第 1 版 · 首次复称")
        waitText("短收 1 斤", substring = true)
        waitText("本版复称照 1 张", substring = true)
        shot("40_force_stop_detail_history_persisted.png")

        // 4. 付款截图、秤面照、复称照三张凭证水印副本仍在
        scrollDetailTo("photo_thumbs_payment")
        waitTag("photo_thumbs_payment")
        scrollDetailTo("photo_thumbs_line1_scale")
        waitTag("photo_thumbs_line1_scale")
        scrollDetailTo("photo_thumbs_line1_reweigh")
        waitTag("photo_thumbs_line1_reweigh")
        waitText("关联第 1 版复称", substring = true)
        shot("41_force_stop_detail_all_photos_persisted.png")

        // 5. 重开后仍能查看复称照强制水印大图，且保留第 1 版复称关联
        scrollDetailTo("photo_thumb_line1_reweigh_0")
        composeRule.onNodeWithTag("photo_thumb_line1_reweigh_0").performClick()
        waitText("水印照片预览")
        waitText("类别：复称照 · 来源：相机拍摄", substring = true)
        waitText("关联第 1 版复称", substring = true)
        waitTag("watermark_preview_image")
        SystemClock.sleep(600)
        shot("42_force_stop_watermark_preview_persisted.png")
        composeRule.onNodeWithTag("watermark_preview_close").performClick()
        waitNoTag("watermark_preview_close")

        // 6. 第 2 行食用油仍未复称，状态没有被错误覆盖
        composeRule.onNodeWithTag("order_detail_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        scrollDetailTo("reweigh_button_2")
        waitText("第 2 行 · 食用油")
        waitText("未称", substring = true)

        // 7. 应计/实付仍不因复称变化
        composeRule.onNodeWithTag("order_detail_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        waitText("¥ 730.00", substring = true)
        waitText("¥ 728.00", substring = true)
        waitText("复称差异不改变实付金额")
    }
}