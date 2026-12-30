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

import androidx.room.withTransaction
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity

/** Only for an empty test emulator. No fixture data is bundled with the app. */
@RunWith(AndroidJUnit4::class)
class DirectoryReferenceUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp

    private fun seed(limit: Int) {
        org.junit.Assume.assumeTrue(android.os.Build.MODEL.contains("sdk", true) ||
            android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        org.junit.Assume.assumeTrue(runBlocking { app.repository.observeSummaries().first().isEmpty() })
        val json = instrumentation.context.assets.open("reference-directory.json").bufferedReader().use { it.readText() }
        val rows = org.json.JSONObject(json).getJSONArray("items")
        val dao = app.database.purchaseDao()
        runBlocking {
            app.database.withTransaction {
                repeat(limit) { i ->
                    val row = rows.getJSONObject(i)
                    val id = row.getString("id")
                    val paid = row.getLong("amountFen").toBigDecimal().movePointLeft(2).toPlainString()
                    dao.upsertOrder(OrderEntity(orderNo = id, purchaser = "林晓", merchant = row.getString("merchant"),
                        purchasedAt = row.getString("date") + "T" + row.getString("time") + ":00+08:00", paymentMethod = "微信",
                        receiptStatus = "有票据", paid = paid, refund = "0", reimbursed = "0", differenceReason = "",
                        isDraft = false, createdAt = System.currentTimeMillis(), savedAt = System.currentTimeMillis(), ownerUsername = null))
                    dao.insertLines(listOf(OrderLineEntity(orderNo = id, lineNo = 1, name = row.getString("name"),
                        qty = row.getString("quantity"), unit = row.getString("unit"),
                        price = row.getLong("priceFen").toBigDecimal().movePointLeft(2).toPlainString(), subtotal = paid)))
                }
            }
        }
    }
    @Test fun secondaryScreens() {
        val url = InstrumentationRegistry.getArguments().getString("syncServerUrl")
        org.junit.Assume.assumeTrue(url == "http://10.0.2.2:19286")
        seed(3)
        fun shot(number: String) {
            composeRule.waitForIdle()
            composeRule.runOnUiThread {
                val view = composeRule.activity.currentFocus
                view?.let { composeRule.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0) }
            }
            SystemClock.sleep(650)
            val image = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败")
            java.io.File(app.getExternalFilesDir("secondary-check"), "$number.png").outputStream().use {
                image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            image.recycle()
        }

        fun click(tag: String) {
            composeRule.waitUntil(10000) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithTag(tag).performClick()
            composeRule.waitForIdle()
        }
        fun scrollClick(parent: String, tag: String) {
            composeRule.onNodeWithTag(parent).performScrollToNode(hasTestTag(tag))
            click(tag)
        }
        val device = UiDevice.getInstance(instrumentation)
        click("nav_pending")
        scrollClick("pending_list", "pending_task_open_reweigh_CG1226002_1")
        composeRule.onNodeWithTag("reweigh_received_field").performClick()
        composeRule.onNodeWithTag("reweigh_received_field").performTextReplacement("1")
        composeRule.waitForIdle()
        SystemClock.sleep(700)
        val view = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败")
        java.io.File(app.getExternalFilesDir("secondary-check"), "B.png").outputStream().use {
            view.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        view.recycle()
        composeRule.onNodeWithTag("reweigh_confirm_button").assertIsDisplayed()
        click("reweigh_cancel_button")
        click("nav_records")
        click("records_nav_today")
        shot("date")
        composeRule.onNodeWithTag("records_search_field").performTextReplacement("土豆")
        composeRule.waitForIdle()
        scrollClick("records_list", "record_item_CG1226001_1")
        composeRule.waitUntil(8000) { composeRule.onAllNodesWithTag("order_detail_list").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("order_detail_list").performScrollToIndex(0)
        shot("04")
        scrollClick("order_detail_list","detail_photo_overview")
        shot("07")
        composeRule.onNodeWithText("照片与票据").assertIsDisplayed()
        device.pressBack()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reweigh_received_field").assertIsDisplayed()
        composeRule.onNodeWithTag("reweigh_received_field").performClick()
        composeRule.onNodeWithTag("reweigh_received_field").performTextReplacement("4.8")
        composeRule.waitForIdle()
        SystemClock.sleep(700)
        val preview = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败")
        java.io.File(app.getExternalFilesDir("secondary-check"), "05-input.png").outputStream().use {
            preview.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        preview.recycle()
        composeRule.onNodeWithTag("reweigh_confirm_button").assertIsDisplayed()
        composeRule.waitForIdle()
        SystemClock.sleep(400)
        if (device.hasObject(By.pkg("com.google.android.inputmethod.latin")) || device.hasObject(By.pkg("com.android.inputmethod.latin"))) {
            device.pressBack()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("reweigh_received_field").assertExists()
        shot("05")
        composeRule.onNodeWithTag("reweigh_confirm_button").assertIsDisplayed()
        assertTrue(composeRule.onNodeWithTag("reweigh_confirm_button").fetchSemanticsNode().boundsInWindow.bottom <= device.displayHeight)
        composeRule.onNodeWithText("短收 0.2 斤", substring = true).assertExists()
        click("detail_photo_overview")
        device.pressBack()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reweigh_received_field").assertTextContains("4.8")
        click("reweigh_confirm_button")
        assertTrue(device.wait(Until.hasObject(By.pkg("com.android.camera2")), 15000))
        device.pressBack()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reweigh_received_field").assertTextContains("4.8")
        click("reweigh_confirm_button")
        assertTrue(device.wait(Until.hasObject(By.pkg("com.android.camera2")), 15000))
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
        composeRule.waitUntil(15000) { composeRule.onAllNodesWithText("本次已拍", substring = true).fetchSemanticsNodes().isNotEmpty() }
        shot("05-photo")
        click("reweigh_confirm_button")
        SystemClock.sleep(3000)
        shot("05-result")
        composeRule.waitUntil(20000) { composeRule.onAllNodesWithText("已复称").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onAllNodesWithText("18.00", substring = true).assertCountEquals(1)
        shot("04-saved")
        runBlocking {
            val saved = app.repository.observeEvents("CG1226001").first().single()
            val photo = app.repository.observePhotos("CG1226001").first().single()
            assertEquals(saved.version, photo.reweighVersion)
            assertEquals(saved.lineNo, photo.lineNo)
            assertTrue(java.io.File(photo.originalPath).length() > 0)
        }
        composeRule.waitForIdle()
        device.pressBack()
        composeRule.waitForIdle()
        scrollClick("records_list", "record_edit_CG1226001_1")
        composeRule.waitUntil(8000) { composeRule.onAllNodesWithTag("correction_qty_input").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("correction_qty_input").performTextReplacement("6")
        composeRule.waitForIdle()
        SystemClock.sleep(400)
        if (device.hasObject(By.pkg("com.google.android.inputmethod.latin")) || device.hasObject(By.pkg("com.android.inputmethod.latin"))) {
            device.pressBack()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("correction_qty_input").assertExists()
        shot("06")
        composeRule.onNodeWithTag("correction_submit_button").assertIsDisplayed()
        assertTrue(composeRule.onNodeWithTag("correction_submit_button").fetchSemanticsNode().boundsInWindow.bottom <= device.displayHeight)
        click("correction_cancel")
        composeRule.waitForIdle()
        click("nav_mine")
        runBlocking { app.syncManager.login(url!!, "buyer_a", "BuyerA-pass-123", false, false) }
        composeRule.waitUntil(15000) { composeRule.onAllNodesWithTag("sync_username").fetchSemanticsNodes().isEmpty() }
        shot("03")
        // Hold the isolated test queue while checking its grouped presentation.
        val notifySync = app.repository.onSyncNeeded
        app.repository.onSyncNeeded = null
        runBlocking {
            app.repository.claimUnownedOrders("buyer_a")
            app.repository.refreshRecovery()
        }
        composeRule.waitForIdle()
        composeRule.waitForIdle()
        assertEquals(3, runBlocking { app.database.purchaseDao().getSyncStates().count { it.orderNo == "CG1226001" && it.status != "CONFIRMED" } })
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasText("待同步 3 项", substring = true))
        composeRule.onAllNodesWithText("CG1226001").assertCountEquals(1)
        composeRule.onAllNodesWithText("暂无已归属当前账号的采购资料可同步").assertCountEquals(0)
        shot("sync")
        click("nav_pending")
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("本机待核对", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("整单 · 同步问题").assertCountEquals(0)
        shot("pending")
        app.repository.onSyncNeeded = notifySync
        click("nav_mine")
        for ((label, code) in listOf("本周确认" to "10", "复核与补件" to "12")) {
            composeRule.onNodeWithTag("account_list").performScrollToNode(hasText(label))
            composeRule.onNodeWithText(label).performClick()
            shot(code)
            device.pressBack()
            composeRule.waitForIdle()
        }
    }

    @Test fun directoryReference() {
        seed(656)
        fun shot(number: String) {
            composeRule.waitForIdle()
            composeRule.runOnUiThread {
                val view = composeRule.activity.currentFocus
                view?.let { composeRule.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0) }
            }
            SystemClock.sleep(650)
            val image = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败")
            java.io.File(app.getExternalFilesDir("directory-check"), "$number.png").outputStream().use {
                image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            image.recycle()
        }
        composeRule.onNodeWithTag("nav_records").performClick()
        composeRule.waitUntil(15000) { composeRule.onAllNodesWithTag("records_level_tabs").fetchSemanticsNodes().isNotEmpty() }
        shot("02")
        composeRule.onNodeWithText("年").performClick()
        composeRule.waitUntil(15000) { composeRule.onAllNodesWithText("656 条").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("record_bucket_2026").assertExists()
        composeRule.onNodeWithTag("record_bucket_2025").assertExists()
        shot("13")
        composeRule.onNodeWithTag("period_paid").assertTextEquals("¥45,486.00")
        for ((name, number) in listOf("月" to "14","周" to "11","条目" to "15")) {
            composeRule.onNodeWithText(name).performClick()
            shot(number)
        }
        composeRule.onNodeWithTag("records_search_field").performTextReplacement("土豆")
        UiDevice.getInstance(instrumentation).let { if (it.hasObject(By.pkg("com.google.android.inputmethod.latin"))) it.pressBack() }
        shot("16")
        composeRule.onNodeWithTag("matches_count").assertTextEquals("全部时间 · 找到 48 条")
    }
}


