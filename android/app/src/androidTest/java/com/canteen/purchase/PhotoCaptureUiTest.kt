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
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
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
 * 模拟器真实界面端到端：调用系统相机拍照/取消、系统相册选择器导入/取消、强制水印预览、
 * 复称照与复称版本关联、更正后保留历史照片、重开记录凭证仍在。
 * 运行前需清空应用数据并把虚构付款截图 fake_payment.jpg 作为最新图片推入模拟器相册。
 */
@RunWith(AndroidJUnit4::class)
class PhotoCaptureUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp
    private val device by lazy { UiDevice.getInstance(instrumentation) }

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
        val list = composeRule.onNodeWithTag("order_detail_list")
        list.performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
        // 明细行卡片可能高于一屏：LazyColumn 只能把整张卡片滚到顶部，
        // 需要在卡片内部缓慢上滑（不用默认惯性快滑，避免一滑越过整行），直到目标控件完整显示。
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

    private fun openPreviewAndCapture(
        thumbTag: String,
        expectedMeta: String,
        screenshotName: String,
        expectedContext: String? = null
    ) {
        scrollDetailTo(thumbTag)
        waitTag(thumbTag)
        composeRule.onNodeWithTag(thumbTag).performClick()
        waitText("水印照片预览")
        waitText(expectedMeta, substring = true)
        if (expectedContext != null) waitText(expectedContext, substring = true)
        waitTag("watermark_preview_image")
        // R7：大图可在未加水印原图与强制水印副本间切换，不是只读水印路径。
        composeRule.onNodeWithTag("preview_show_original").performClick()
        waitTag("original_preview_image")
        composeRule.onNodeWithTag("preview_show_watermark").performClick()
        waitTag("watermark_preview_image")
        SystemClock.sleep(600)
        shot(screenshotName)
        composeRule.onNodeWithTag("watermark_preview_close").performClick()
        waitNoTag("watermark_preview_close")
    }

    @Test
    fun photoCancelImportCaptureWatermarkAndVersionHistoryFlow() {
        waitTag("merchant_field")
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
        scrollFormTo("line_unit_display_2")
        composeRule.onNodeWithTag("line_unit_display_2").performClick()
        composeRule.waitForIdle()
        scrollFormTo("unit_chip_2_桶")
        composeRule.onNodeWithTag("unit_chip_2_桶").performClick()
        composeRule.waitForIdle()
        enterForm("paid_field", "728")
        enterForm("diff_reason_field", "商家抹零 2 元")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitText("已保存，可继续记下一家")
        scrollFormTo("view_last_saved_order")
        composeRule.onNodeWithTag("view_last_saved_order").performClick()
        waitText("采购单详情")
        waitText("本地保存 · 待同步 · 未上传")
        waitText("¥ 730.00", substring = true)
        waitText("¥ 728.00", substring = true)

        // 1. 取消拍照：返回后提示待补，不误报成功、不写照片
        scrollDetailTo("photo_camera_receipt")
        waitTag("photo_camera_receipt")
        composeRule.onNodeWithTag("photo_camera_receipt").performClick()
        assertTrue("未进入系统相机", device.wait(Until.hasObject(By.pkg("com.android.camera2")), 15000))
        SystemClock.sleep(1800)
        device.pressBack()
        waitText("已取消拍照，该凭证仍为待补，可稍后重拍", substring = true, timeout = 20000)
        waitText("待补", substring = true)
        assertTrue(
            "取消拍照后不应出现照片缩略图",
            composeRule.onAllNodesWithTag("photo_thumbs_receipt", useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty()
        )
        shot("25_camera_cancel_pending.png")

        // 2. 取消相册选择：仍提示待补
        scrollDetailTo("photo_gallery_receipt")
        composeRule.onNodeWithTag("photo_gallery_receipt").performClick()
        assertTrue(
            "未进入系统相册选择器",
            device.wait(Until.hasObject(By.pkg("com.google.android.providers.media.module")), 15000)
        )
        SystemClock.sleep(1200)
        device.pressBack()
        waitText("已取消选择图片，该凭证仍为待补，可稍后重试", substring = true, timeout = 20000)
        shot("26_gallery_cancel_pending.png")

        // 3. 从系统相册选择最新一张虚构付款截图，生成水印副本并重开大图核对
        scrollDetailTo("photo_gallery_payment")
        composeRule.onNodeWithTag("photo_gallery_payment").performClick()
        assertTrue(
            "未进入系统相册选择器",
            device.wait(Until.hasObject(By.pkg("com.google.android.providers.media.module")), 15000)
        )
        SystemClock.sleep(1500)
        val galleryItem = device.wait(Until.findObject(By.descStartsWith("Photo taken on")), 10000)
            ?: error("相册选择器中没有找到虚构付款截图")
        galleryItem.click()
        waitText("已从相册导入并生成水印副本（时间按导入时间）", substring = true, timeout = 25000)
        scrollDetailTo("photo_thumbs_payment")
        waitTag("photo_thumbs_payment")
        shot("27_payment_screenshot_imported.png")
        openPreviewAndCapture(
            thumbTag = "photo_thumb_payment_0",
            expectedMeta = "类别：付款截图 · 来源：相册导入",
            screenshotName = "28_payment_watermarked_preview.png"
        )

        // 4. 调用真实系统相机拍秤面，返回后生成原图与水印副本
        scrollDetailTo("photo_camera_line1_scale")
        composeRule.onNodeWithTag("photo_camera_line1_scale").performClick()
        assertTrue("未进入系统相机", device.wait(Until.hasObject(By.pkg("com.android.camera2")), 15000))
        SystemClock.sleep(3000)
        val shutter = device.wait(Until.findObject(By.res("com.android.camera2:id/shutter_button")), 10000)
            ?: error("系统相机没有找到快门按钮")
        shutter.click()
        val reviewDeadline = SystemClock.uptimeMillis() + 10000
        while (SystemClock.uptimeMillis() < reviewDeadline) {
            val done = device.findObject(By.res("com.android.camera2:id/btn_done"))
                ?: device.findObject(By.res("com.android.camera2:id/done_button"))
            if (done != null) {
                done.click()
                break
            }
            if (device.hasObject(By.pkg("com.canteen.purchase"))) break
            SystemClock.sleep(300)
        }
        waitText("照片已保存到本机（原图 + 强制水印副本）", substring = true, timeout = 30000)
        waitTag("photo_message_line1_scale")
        scrollDetailTo("photo_thumbs_line1_scale")
        waitTag("photo_thumbs_line1_scale")
        shot("29_scale_photo_captured.png")
        openPreviewAndCapture(
            thumbTag = "photo_thumb_line1_scale_0",
            expectedMeta = "类别：秤面 · 来源：相机拍摄",
            screenshotName = "30_scale_watermarked_preview.png"
        )

        // 5. 牛肉首次复称 9.5 公斤：短收 1 斤；拍复称照并关联第 1 版
        scrollDetailTo("reweigh_button_1")
        composeRule.onNodeWithTag("reweigh_button_1").performClick()
        waitText("复称牛肉")
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("9.5")
        composeRule.onNodeWithTag("reweigh_unit_field").performTextReplacement("公斤")
        waitText("短收 1 斤", substring = true)
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitText("清点食用油")
        composeRule.onNodeWithText("取消").performClick()
        waitNoTag("reweigh_confirm_button")
        scrollDetailTo("photo_camera_line1_reweigh")
        waitText("复称照 · 首次复称照片", substring = true)
        composeRule.onNodeWithTag("photo_camera_line1_reweigh").assertIsDisplayed()
        composeRule.onNodeWithTag("photo_camera_line1_reweigh").performClick()
        assertTrue("未进入系统相机", device.wait(Until.hasObject(By.pkg("com.android.camera2")), 15000))
        SystemClock.sleep(3000)
        val shutter2 = device.wait(Until.findObject(By.res("com.android.camera2:id/shutter_button")), 10000)
            ?: error("系统相机没有找到快门按钮")
        shutter2.click()
        val reviewDeadline2 = SystemClock.uptimeMillis() + 10000
        while (SystemClock.uptimeMillis() < reviewDeadline2) {
            val done = device.findObject(By.res("com.android.camera2:id/btn_done"))
                ?: device.findObject(By.res("com.android.camera2:id/done_button"))
            if (done != null) {
                done.click()
                break
            }
            if (device.hasObject(By.pkg("com.canteen.purchase"))) break
            SystemClock.sleep(300)
        }
        waitText("照片已保存到本机（原图 + 强制水印副本）", substring = true, timeout = 30000)
        waitTag("photo_message_line1_reweigh")
        scrollDetailTo("photo_thumbs_line1_reweigh")
        waitTag("photo_thumbs_line1_reweigh")
        shot("31_reweigh_photo_captured_v1.png")
        openPreviewAndCapture(
            thumbTag = "photo_thumb_line1_reweigh_0",
            expectedMeta = "类别：复称照 · 来源：相机拍摄",
            screenshotName = "r3_32_reweigh_watermarked_preview_v1.png",
            expectedContext = "牛肉 · 首次复称 9.5 公斤"
        )

        // 6. 有原因更正为 10 公斤：相符，保留第 1 版记录和第 1 版复称照
        scrollDetailTo("reweigh_button_1")
        composeRule.onNodeWithTag("reweigh_button_1").performClick()
        waitText("更正实收 · 牛肉")
        composeRule.onNodeWithTag("reweigh_received_field").performTextReplacement("10")
        composeRule.onNodeWithTag("reweigh_reason_field").performTextInput("首次读数看错秤盘")
        waitText("相符（差异 0 斤）", substring = true)
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitText("清点食用油")
        composeRule.onNodeWithText("取消").performClick()
        waitNoTag("reweigh_confirm_button")
        scrollDetailTo("reweigh_button_1")
        waitText("当前实收 10 公斤，折合 20 斤", substring = true)
        waitText("更正后")
        waitText("首次记录照片 1 张", substring = true)
        scrollDetailTo("photo_camera_line1_reweigh")
        waitText("复称照 · 更正后复称照片", substring = true)
        // R7：更正到 10 公斤后再拍一张，新图只绑定更正后版本，不转挂旧图。
        composeRule.onNodeWithTag("photo_camera_line1_reweigh").performClick()
        assertTrue("未进入系统相机", device.wait(Until.hasObject(By.pkg("com.android.camera2")), 15000))
        SystemClock.sleep(2500)
        val shutter3 = device.wait(Until.findObject(By.res("com.android.camera2:id/shutter_button")), 10000)
            ?: error("系统相机没有找到快门按钮")
        shutter3.click()
        val reviewDeadline3 = SystemClock.uptimeMillis() + 10000
        while (SystemClock.uptimeMillis() < reviewDeadline3) {
            val done = device.findObject(By.res("com.android.camera2:id/btn_done"))
                ?: device.findObject(By.res("com.android.camera2:id/done_button"))
            if (done != null) {
                done.click()
                break
            }
            if (device.hasObject(By.pkg("com.canteen.purchase"))) break
            SystemClock.sleep(300)
        }
        waitText("照片已保存到本机（原图 + 强制水印副本）", substring = true, timeout = 30000)
        waitTag("photo_message_line1_reweigh")
        scrollDetailTo("photo_thumbs_line1_reweigh")
        waitTag("photo_thumbs_line1_reweigh")
        waitText("本次更正照片 1 张", substring = true)
        shot("r3_33_reweigh_photo_history_after_correction.png")

        // 7. 金额不因复称和照片改变
        composeRule.onNodeWithTag("order_detail_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        waitText("¥ 728.00", substring = true)
        waitText("复称差异不改变实付金额")
        shot("34_amounts_unchanged_with_photos.png")

        // 8. 返回采购记录再点开，照片凭证与复称照仍在且可看水印大图
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("merchant_field")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        val savedOrderNo = kotlinx.coroutines.runBlocking {
            app.repository.observeSummaries().first().first { !it.order.isDraft }.order.orderNo
        }
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_${savedOrderNo}_1"))
        composeRule.onNodeWithTag("record_edit_${savedOrderNo}_1").performClick()
        waitTag("correction_open_detail")
        composeRule.onNodeWithTag("correction_open_detail").performClick()
        waitText("采购单详情")
        waitText("本地保存 · 待同步 · 未上传")
        scrollDetailTo("photo_thumbs_payment")
        waitTag("photo_thumbs_payment")
        scrollDetailTo("photo_thumbs_line1_scale")
        waitTag("photo_thumbs_line1_scale")
        scrollDetailTo("photo_thumbs_line1_reweigh")
        waitTag("photo_thumbs_line1_reweigh")
        shot("r3_35_reopened_with_photos.png")
        openPreviewAndCapture(
            thumbTag = "history_photo_1_0",
            expectedMeta = "类别：复称照 · 来源：相机拍摄",
            screenshotName = "r3_36_reopened_first_9p5_watermark.png",
            expectedContext = "牛肉 · 首次复称 9.5 公斤"
        )
        // 重开后逐版查看：更正版照片走独立历史入口，旧图不被转挂。
        openPreviewAndCapture(
            thumbTag = "history_photo_2_0",
            expectedMeta = "类别：复称照 · 来源：相机拍摄",
            screenshotName = "r3_37_reopened_corrected_10_watermark.png",
            expectedContext = "牛肉 · 更正后复称 10 公斤"
        )
        runBlocking {
            val reweighPhotos = app.database.purchaseDao().getPhotosForOrderOnce(savedOrderNo)
                .filter { it.category == com.canteen.purchase.media.PhotoCategories.REWEIGH }
            val first = reweighPhotos.filter { it.reweighVersion == 1 }
            val corrected = reweighPhotos.filter { it.reweighVersion == 2 }
            assertEquals("首次复称应独立保存 1 张", 1, first.size)
            assertEquals("更正复称应独立保存 1 张", 1, corrected.size)
            assertTrue("两版水印文件路径不得相同", first.single().watermarkedPath != corrected.single().watermarkedPath)
            assertTrue("首次水印文件应存在", java.io.File(first.single().watermarkedPath).exists())
            assertTrue("更正水印文件应存在", java.io.File(corrected.single().watermarkedPath).exists())
            assertTrue("两版拍摄时间应不同", first.single().eventTime != corrected.single().eventTime)
        }
    }
}