package com.canteen.purchase

import android.content.Context
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * R10 返工实测（单一顺序流程，避免跨用例状态污染）：
 * 首屏不滚动达标 / 逐字段漏填定位与可见性（不手动滚动）/ 有提示条漏商家 /
 * 同名第二件漏填与补正 / 票据·秤面走真实入口的类别归属 / 次级菜单删除。
 * 运行环境 975×1950 @400（390×780dp）、font_scale=1.0。
 */
@RunWith(AndroidJUnit4::class)
class R10ReworkUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp
    private val device by lazy { UiDevice.getInstance(instrumentation) }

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

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(300)
    }

    private fun clickSave() {
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
    }

    private fun waitFocused(tag: String) {
        composeRule.waitUntil(8000) {
            composeRule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true
        }
        composeRule.waitForIdle()
        SystemClock.sleep(300)
    }

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertFirstScreenFit() {
        hideKeyboard()
        composeRule.onNodeWithTag("order_form_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        SystemClock.sleep(300)
        listOf("merchant_field", "subtotal_total", "photo_entry_order_receipt", "photo_entry_order_payment", "save_order_button")
            .forEach { composeRule.onNodeWithTag(it).assertIsDisplayed() }
    }

    private fun checkReceiptBounds() {
        val bar = composeRule.onNodeWithTag("save_order_button").getUnclippedBoundsInRoot()
        val list = composeRule.onNodeWithTag("order_form_list").getUnclippedBoundsInRoot()
        for (tag in listOf("photo_entry_order_receipt", "photo_entry_order_payment")) {
            val box = composeRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            assertTrue("$tag $box outside $list above $bar",
                box.left >= list.left && box.right <= list.right &&
                box.top >= list.top && box.bottom <= list.bottom && box.bottom <= bar.top)
        }
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(250)
        if (name.startsWith("RW_01") || name.startsWith("RW_02")) checkReceiptBounds()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败")
        val dir = instrumentation.targetContext.getExternalFilesDir("r10-rework-screenshots") ?: error("无目录")
        dir.mkdirs()
        java.io.File(dir, name).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun takePhotoByTag(tag: String) {
        composeRule.onNodeWithTag(tag).performClick()
        assertTrue("未进入系统相机", device.wait(Until.hasObject(By.pkg("com.android.camera2")), 15000))
        SystemClock.sleep(3000)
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
    }

    private fun summaries() = runBlocking { app.repository.observeSummaries().first() }
    private fun formalCount() = summaries().count { !it.order.isDraft }

    @Test
    fun reworkHomeVerification() {
        val base = formalCount()

        // A. 空白首屏不滚动达标（无历史、无横幅）。
        assertFirstScreenFit()
        shot("RW_01_空白首屏.png")

        // A2. 土豆单品首屏不滚动达标（fresh 无历史上次价/常用商家 chip）+ 无内联秤面/单品小计。
        enter("line_name_1", "土豆")
        enter("line_qty_1", "5")
        enter("line_price_1", "3.60")
        enter("merchant_field", "青禾生鲜")
        replace("paid_field", "18.00")
        assertFirstScreenFit()
        shot("RW_02_土豆单品首屏.png")
        assertTrue("首屏不应有内联秤面块", composeRule.onAllNodesWithTag("line_scale_camera_1").fetchSemanticsNodes().isEmpty())
        assertTrue("首屏不应有单品小计", composeRule.onAllNodesWithTag("line_subtotal_1").fetchSemanticsNodes().isEmpty())
        clickSave()
        composeRule.waitUntil(15000) { formalCount() == base + 1 }

        // B. 逐字段漏填：保存后不手动滚动，目标聚焦且可见、错误文字可见。
        waitTag("line_name_1")
        clickSave()
        waitFocused("line_name_1")
        composeRule.onNodeWithTag("line_name_1").assertIsFocused().assertIsDisplayed()
        shot("RW_03_漏品名定位.png")
        enter("line_name_1", "土豆")
        clickSave()
        waitFocused("line_qty_1")
        composeRule.onNodeWithTag("line_qty_1").assertIsFocused().assertIsDisplayed()
        shot("RW_04_漏数量定位.png")
        enter("line_qty_1", "2")
        clickSave()
        waitFocused("line_price_1")
        composeRule.onNodeWithTag("line_price_1").assertIsFocused().assertIsDisplayed()
        composeRule.onNodeWithTag("line_price_error_1").assertIsDisplayed()
        shot("RW_05_漏单价定位.png")
        enter("line_price_1", "1.6")
        clickSave()
        waitFocused("merchant_field")
        composeRule.onNodeWithTag("merchant_field").assertIsFocused().assertIsDisplayed()
        composeRule.onNodeWithTag("merchant_error").assertIsDisplayed()
        shot("RW_06_漏商家可见.png")
        enter("merchant_field", "虚构菜摊")
        clickSave()
        waitFocused("paid_field")
        composeRule.onNodeWithTag("paid_field").assertIsFocused().assertIsDisplayed()
        composeRule.onNodeWithTag("paid_error").assertIsDisplayed()
        shot("RW_07_漏实付可见.png")
        replace("paid_field", "3.00")
        clickSave()
        waitFocused("diff_reason_field")
        composeRule.onNodeWithTag("diff_reason_field").assertIsFocused().assertIsDisplayed()
        composeRule.onNodeWithTag("diff_reason_error").assertIsDisplayed()
        shot("RW_08_漏差额原因可见.png")
        enter("diff_reason_field", "抹零")
        clickSave()
        composeRule.waitUntil(15000) { formalCount() == base + 2 }
        assertEquals("3.00", summaries().filter { !it.order.isDraft }.maxByOrNull { it.order.orderNo }!!.order.paid)

        // D. 同名第二件漏单价：定位第二件，补正后保存。
        waitTag("line_name_1")
        enter("line_name_1", "土豆")
        enter("line_qty_1", "2")
        enter("line_price_1", "1.6")
        composeRule.onNodeWithTag("add_line_button").performSemanticsAction(SemanticsActions.OnClick)
        waitTag("line_name_2")
        enter("line_name_2", "土豆")
        enter("line_qty_2", "2")
        enter("merchant_field", "虚构菜摊")
        replace("paid_field", "6.40")
        clickSave()
        waitFocused("line_price_2")
        composeRule.onNodeWithTag("line_price_2").assertIsFocused().assertIsDisplayed()
        composeRule.onNodeWithTag("line_price_error_2").assertIsDisplayed()
        shot("RW_09_同名第二件漏单价定位.png")
        enter("line_price_2", "1.6")
        clickSave()
        composeRule.waitUntil(15000) { formalCount() == base + 3 }
        val two = summaries().filter { !it.order.isDraft }.maxByOrNull { it.order.orderNo }!!
        assertEquals(2, two.lines.size)
        assertEquals("6.40", two.order.paid)
        assertTrue("两件小计各 3.20", two.lines.all { it.subtotal == "3.20" })

        // E. 票据/秤面走真实入口：类别与归属断言。
        waitTag("line_name_1")
        enter("line_name_1", "土豆")
        enter("line_qty_1", "2")
        enter("line_price_1", "1.6")
        scrollFormTo("goods_photo_entry")
        composeRule.onNodeWithTag("goods_photo_entry").performSemanticsAction(SemanticsActions.OnClick)
        waitTag("photo_camera_line_1_scale")
        takePhotoByTag("photo_camera_line_1_scale")
        composeRule.onNodeWithText("完成", useUnmergedTree = true).performClick()
        composeRule.waitForIdle()
        scrollFormTo("photo_entry_order_receipt")
        composeRule.onNodeWithTag("photo_entry_order_receipt").performClick()
        waitTag("photo_camera_order_receipt")
        scrollFormTo("photo_camera_order_receipt")
        shot("RW_10_票据点选入口.png")
        takePhotoByTag("photo_camera_order_receipt")
        enter("merchant_field", "虚构菜摊")
        replace("paid_field", "3.20")
        clickSave()
        composeRule.waitUntil(15000) { formalCount() == base + 4 }
        val third = summaries().filter { !it.order.isDraft }.maxByOrNull { it.order.orderNo }!!
        val photos = runBlocking { app.database.purchaseDao().getPhotosForOrderOnce(third.order.orderNo) }
        val desc = photos.joinToString { "${it.category}/L${it.lineNo}/v${it.reweighVersion}" }
        assertTrue("应有秤面且归属第1行，实际=[$desc] order=${third.order.orderNo}", photos.any { it.lineNo == 1 && it.category == PhotoCategories.SCALE })
        assertTrue("应有小票且 lineNo 为空，实际=[$desc]", photos.any { it.lineNo == null && it.category == PhotoCategories.RECEIPT })
        shot("RW_11_真实入口票据与秤面.png")

        // F. 删除收进次级菜单后仍可删除第二件。
        waitTag("line_name_1")
        enter("line_name_1", "土豆")
        composeRule.onNodeWithTag("add_line_button").performSemanticsAction(SemanticsActions.OnClick)
        waitTag("line_name_2")
        enter("line_name_2", "白菜")
        scrollFormTo("line_more_2")
        composeRule.onNodeWithTag("line_more_2").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("remove_line_2").performClick()
        composeRule.waitUntil(8000) { composeRule.onAllNodesWithTag("line_name_2").fetchSemanticsNodes().isEmpty() }
        assertTrue(composeRule.onAllNodesWithTag("line_name_1").fetchSemanticsNodes().isNotEmpty())
        shot("RW_12_次级菜单删除第二件.png")

        // G. 有草稿提示条时漏商家仍滚到可见（索引扣除提示条）。
        enter("merchant_field", "虚构菜摊")
        composeRule.waitUntil(8000) { summaries().any { it.order.isDraft } }
        composeRule.onNodeWithTag("nav_records").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_new").performSemanticsAction(SemanticsActions.OnClick)
        waitTag("continue_draft_button")
        enter("line_name_1", "土豆")
        enter("line_qty_1", "2")
        enter("line_price_1", "1.6")
        replace("paid_field", "3.20")
        clickSave()
        waitFocused("merchant_field")
        composeRule.onNodeWithTag("merchant_field").assertIsFocused().assertIsDisplayed()
        composeRule.onNodeWithTag("merchant_error").assertIsDisplayed()
        shot("RW_13_有提示条漏商家可见.png")
    }

    @Test
    fun directoryScreens() {
        fun tap(tag: String) {
            waitTag(tag)
            composeRule.onNodeWithTag(tag).performClick()
            composeRule.waitForIdle()
        }
        tap("nav_records")
        waitTag("records_level_tabs")
        shot("02.png")
        for ((label, number) in listOf("年" to "13", "月" to "14", "周" to "11", "条目" to "15")) {
            composeRule.onNodeWithText(label).performClick()
            shot("$number.png")
        }
        composeRule.onNodeWithTag("records_search_field").performTextReplacement("土豆")
        shot("16.png")
        tap("nav_pending")
        waitTag("pending_search_field")
        shot("01.png")
        composeRule.onNodeWithText("月").performClick()
        shot("17.png")
        tap("nav_mine")
        waitTag("sync_username")
        shot("08.png")
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasTestTag("mine_common_items_entry"))
        tap("mine_common_items_entry")
        shot("09.png")
    }
}
