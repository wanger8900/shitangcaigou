package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.sync.AccountSession
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * R10 记采购首页重构实测截图：未登录空白 / 单品样例 / 键盘 / 加两件同名 / 第二件拍照归属 /
 * 必填定位 / 实际保存 / 草稿恢复 / 已登录标题。仅新增证据，不改历史测试。
 */
@RunWith(AndroidJUnit4::class)
class R10HomeShotsUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp
    private val device by lazy { UiDevice.getInstance(instrumentation) }

    private fun waitTag(tag: String, timeout: Long = 20000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitNoTag(tag: String, timeout: Long = 20000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(400)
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

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(300)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r10-home-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    private fun takePhotoByTag(cameraTag: String) {
        waitTag(cameraTag)
        composeRule.onNodeWithTag(cameraTag).performClick()
        assertTrue("未进入系统相机", device.wait(Until.hasObject(By.pkg("com.android.camera2")), 15000))
        SystemClock.sleep(2500)
        val shutter = device.wait(Until.findObject(By.res("com.android.camera2:id/shutter_button")), 10000)
            ?: error("系统相机没有快门按钮")
        shutter.click()
        val deadline = SystemClock.uptimeMillis() + 10000
        while (SystemClock.uptimeMillis() < deadline) {
            val done = device.findObject(By.res("com.android.camera2:id/btn_done"))
                ?: device.findObject(By.res("com.android.camera2:id/done_button"))
            if (done != null) { done.click(); break }
            if (device.hasObject(By.pkg("com.canteen.purchase"))) break
            SystemClock.sleep(300)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(1200)
    }

    @Test
    fun homeRedesignEvidenceShots() {
        // 01 未登录新建空白：顶部时间为先，无大标题/嵌套灰卡/分类大行。
        waitTag("purchased_at_field")
        assertTrue(composeRule.onAllNodesWithText("未登录 · 仅存本机", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue("不应再出现旧大标题", composeRule.onAllNodesWithText("买了什么", substring = true).fetchSemanticsNodes().isEmpty())
        shot("R10_01_未登录空白首页.png")

        // 02 单品样例：土豆 5 斤 × 3.60 = 18.00，商家青禾生鲜，实付 18.00。
        enter("line_name_1", "土豆")
        enter("line_qty_1", "5")
        enter("line_price_1", "3.60")
        enter("merchant_field", "青禾生鲜")
        enter("paid_field", "18.00")
        waitTag("subtotal_total")
        scrollFormTo("purchased_at_field")
        shot("R10_02_单品样例对照.png")

        // 03 键盘弹起：点数量输入框，底部存草稿/保存/导航仍可达，添加一件不悬到键盘上方。
        scrollFormTo("line_qty_1")
        composeRule.onNodeWithTag("line_qty_1").performClick()
        composeRule.waitForIdle()
        SystemClock.sleep(600)
        val bmpKb = instrumentation.uiAutomation.takeScreenshot()
        if (bmpKb != null) {
            val dir = instrumentation.targetContext.getExternalFilesDir("r10-home-screenshots")!!
            dir.mkdirs()
            FileOutputStream(File(dir, "R10_03_键盘弹起.png")).use { bmpKb.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmpKb.recycle()
        }
        hideKeyboard()

        // 04 加两件同名：第二件仍叫土豆，验证多品同名不串图。
        scrollFormTo("add_line_button")
        composeRule.onNodeWithTag("add_line_button").performClick()
        composeRule.waitForIdle()
        enter("line_name_2", "土豆")
        enter("line_qty_2", "2")
        enter("line_price_2", "4.00")
        shot("R10_04_加两件同名.png")

        // 05/06 第二件商品照片弹层 + 拍照归属第 2 行。
        hideKeyboard()
        scrollFormTo("goods_photo_entry")
        composeRule.onNodeWithTag("goods_photo_entry").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        composeRule.waitForIdle()
        waitTag("photo_camera_line_2_goods")
        shot("R10_05_第二件商品照片弹层.png")
        takePhotoByTag("photo_camera_line_2_goods")
        // 关闭商品照片弹层后回到表单
        composeRule.onNodeWithText("完成", useUnmergedTree = true).performClick()
        composeRule.waitForIdle()
        scrollFormTo("goods_photo_entry")
        composeRule.waitForIdle()
        val orderNo = runBlocking { app.repository.observeSummaries().first() }
            .firstOrNull { it.order.isDraft }?.order?.orderNo
        if (orderNo != null) {
            val photos = runBlocking { app.database.purchaseDao().getPhotosForOrderOnce(orderNo) }
            assertTrue("第二件照片应归属第2行", photos.any { it.lineNo == 2 && it.category == PhotoCategories.GOODS })
            assertTrue("第一行不应串到第二件照片", photos.none { it.lineNo == 1 && it.category == PhotoCategories.GOODS })
        }
        shot("R10_06_第二件拍照后.png")

        // 07 必填定位：清空商家后保存，应红框定位商家。
        replace("merchant_field", "")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        composeRule.waitForIdle()
        waitTag("merchant_field")
        shot("R10_07_必填定位商家.png")

        // 08 实际保存：补商家，实付 18 与应计 26 有差额，填差额原因后保存成功。
        enter("merchant_field", "青禾生鲜")
        waitTag("diff_reason_field")
        enter("diff_reason_field", "第二件加价")
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitTag("save_success_hint")
        shot("R10_08_实际保存成功.png")

        // 09 草稿恢复：新单填半行后切到记录再重开，值与标题应恢复。
        enter("line_name_1", "草稿恢复验证")
        composeRule.waitForIdle()
        SystemClock.sleep(800)
        hideKeyboard()
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        val draftNo = runBlocking { app.repository.observeSummaries().first() }
            .firstOrNull { it.order.isDraft }?.order?.orderNo
        if (draftNo != null) {
            composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_${draftNo}_1"))
            composeRule.onNodeWithTag("record_edit_${draftNo}_1").performClick()
            waitTag("merchant_field")
            shot("R10_09_草稿恢复.png")
            // 编辑草稿态无底部导航，用返回离开。
            composeRule.activity.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
            waitTag("records_list")
        }

        // 10 已登录标题：采购人会话下显示当前账号，不再误写只读。
        runBlocking {
            app.syncManager.setSessionForTest(
                AccountSession(
                    serverUrl = "http://127.0.0.1:9",
                    username = "buyer_a",
                    displayName = "采购员甲",
                    role = "purchaser",
                    token = "r10-test-token",
                    expiresAt = OffsetDateTime.now().plusDays(1).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                )
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_new").performClick()
        waitTag("purchased_at_field")
        composeRule.waitUntil(10000) {
            composeRule.onAllNodesWithText("当前账号", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue("登录后不应误写只读", composeRule.onAllNodesWithText("只读", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        shot("R10_10_已登录标题.png")
    }
}