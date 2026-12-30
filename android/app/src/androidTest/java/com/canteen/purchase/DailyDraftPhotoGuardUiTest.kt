package com.canteen.purchase

import android.content.Context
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
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.media.PhotoCategories
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** R3：编辑已有草稿时新拍凭证只在“确认保存”后写回；放弃/返回重开旧照片数量不变。 */
@RunWith(AndroidJUnit4::class)
class DailyDraftPhotoGuardUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp
    private val device by lazy { UiDevice.getInstance(instrumentation) }
    private val draftNo = "PO-20261227-9902"

    private fun waitTag(tag: String, timeout: Long = 20000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitText(text: String, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
    }

    private fun photoCount() = runBlocking { app.database.purchaseDao().getPhotosForOrderOnce(draftNo).size }

    private fun takePhotoByTag(cameraTag: String) {
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag(cameraTag))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(cameraTag).performClick()
        assertTrue("未进入系统相机", device.wait(Until.hasObject(By.pkg("com.android.camera2")), 15000))
        SystemClock.sleep(3000)
        val shutter = device.wait(Until.findObject(By.res("com.android.camera2:id/shutter_button")), 10000)
            ?: error("系统相机没有快门按钮")
        shutter.click()
        val deadline = SystemClock.uptimeMillis() + 10000
        while (SystemClock.uptimeMillis() < deadline) {
            val done = device.findObject(By.res("com.android.camera2:id/btn_done"))
                ?: device.findObject(By.res("com.android.camera2:id/done_button"))
            if (done != null) {
                done.click()
                break
            }
            if (device.hasObject(By.pkg("com.canteen.purchase"))) break
            SystemClock.sleep(300)
        }
        waitText("照片已暂存，确认保存后写入", 30000)
    }

    private fun takeReceiptPhoto() {
        // R10 返工：小票入口改为并排按钮，点开后 chooser 内才有拍照/相册。
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag("photo_entry_order_receipt"))
        composeRule.onNodeWithTag("photo_entry_order_receipt").performClick()
        composeRule.waitForIdle()
        takePhotoByTag("photo_camera_order_receipt")
    }

    private fun takeScaleViaGoods(lineNo: Int) {
        // R10 返工：内联秤面块已移除，秤面照走商品照片弹层。
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag("goods_photo_entry"))
        composeRule.onNodeWithTag("goods_photo_entry").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("photo_camera_line_${lineNo}_scale").performClick()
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
        composeRule.onNodeWithText("完成", useUnmergedTree = true).performClick()
        composeRule.waitForIdle()
        waitText("照片已暂存，确认保存后写入", 30000)
    }

    @Test
    fun existingDraftPhotoOnlyPersistsAfterConfirmedSave() {
        runBlocking {
            app.repository.saveDraft(
                OrderForm(
                    orderNo = draftNo,
                    merchant = "虚构草稿照片店",
                    purchasedAtText = "2026-12-27 10:30",
                    lines = listOf(LineForm(1, "原有牛肉", "20", "斤", "28")),
                    paid = ""
                )
            )
        }
        assertEquals("起点原草稿没有照片", 0, photoCount())
        waitTag("nav_records")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_${draftNo}_1"))
        composeRule.onNodeWithTag("record_edit_${draftNo}_1").performClick()
        waitTag("merchant_field")
        takeReceiptPhoto()
        assertEquals("拍照返回但未确认时数据库仍无新照片", 0, photoCount())

        // 返回放弃：重开原草稿仍是 0 张照片。
        hideKeyboard()
        composeRule.activity.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        waitTag("records_list")
        assertEquals("返回后原草稿照片不变", 0, photoCount())
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_${draftNo}_1"))
        composeRule.onNodeWithTag("record_edit_${draftNo}_1").performClick()
        waitTag("merchant_field")
        assertEquals("重开后原草稿照片仍为 0", 0, photoCount())

        // 再拍一张并确认保存：仅此时写入 1 张；取消确认则仍不写入。
        takeReceiptPhoto()
        hideKeyboard()
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitTag("confirm_save_button")
        composeRule.onNodeWithTag("cancel_save_button").performClick()
        composeRule.waitUntil(5000) {
            composeRule.onAllNodesWithTag("confirm_save_button", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        assertEquals("取消确认不写入照片", 0, photoCount())
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitTag("confirm_save_button")
        composeRule.onNodeWithTag("confirm_save_button").performClick()
        waitTag("records_list")
        composeRule.waitUntil(10000) { photoCount() == 1 }
        assertEquals("确认保存后照片只写入一次", 1, photoCount())
        assertEquals("原草稿文字未被改写", "原有牛肉", runBlocking { app.repository.getLines(draftNo) }.first().name)

        // R2：商品旁快捷拍秤面同样必须暂存；有待确认照片时删行应阻断，避免删行重加后错挂。
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_${draftNo}_1"))
        composeRule.onNodeWithTag("record_edit_${draftNo}_1").performClick()
        waitTag("merchant_field")
        takeScaleViaGoods(1)
        assertEquals("快捷秤面照确认前不写库", 1, photoCount())
        hideKeyboard()
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag("line_more_1"))
        composeRule.onNodeWithTag("line_more_1").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("remove_line_1").performClick()
        waitTag("remove_line_blocked_1")
        assertEquals("阻断删行时原行仍保留", 1, runBlocking { app.repository.getLines(draftNo) }.size)
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitTag("confirm_save_button")
        composeRule.onNodeWithTag("confirm_save_button").performClick()
        waitTag("records_list")
        composeRule.waitUntil(10000) { photoCount() == 2 }
        val photos = runBlocking { app.database.purchaseDao().getPhotosForOrderOnce(draftNo) }
        assertEquals("秤面照应归属第1行且类别正确", 1, photos.count {
            it.lineNo == 1 && it.category == PhotoCategories.SCALE && it.reweighVersion == null
        })
    }
}