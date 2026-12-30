package com.canteen.purchase

import android.content.Context
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.sync.SyncApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import android.graphics.Bitmap

/**
 * R1 采购人周确认界面联调：验证“收到数据不等于确认”，采购人显式点击后才确认；
 * 新增复称更正后原确认失效并提示重新确认；再次确认后留痕 2 条；管理员只读；随后验证会话失效时详情隐藏。
 * 运行前需清空应用数据并使用干净的隔离服务数据目录。
 */
@RunWith(AndroidJUnit4::class)
class Stage2R1WeeklyConfirmUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18766"
    private val orderNo = "PO-R1-WEEK-001"

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 25000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 25000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitNoText(text: String, substring: Boolean = false, timeout: Long = 25000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty()
        }
    }

    private fun scrollAccountTo(tag: String) {
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun scrollPendingTo(tag: String) {
        composeRule.onNodeWithTag("pending_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun nodeText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        return node.config[SemanticsProperties.Text].joinToString(" ") { it.text }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(250)
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(500)
        composeRule.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r1-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private suspend fun awaitStates(timeoutMs: Long = 35000, predicate: (List<com.canteen.purchase.data.SyncStateEntity>) -> Boolean) {
        withTimeout(timeoutMs) {
            while (true) {
                val states = dao.getSyncStates().filter { it.ownerUsername == "buyer_a" }
                if (predicate(states)) return@withTimeout
                delay(250)
            }
        }
    }

    private fun goBack() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
    }

    @Test
    fun weeklyConfirmationIsExplicitNeedsReconfirmationAndSessionExpiryHidesDetail() {
        assertTrue("请先清空应用数据再运行周确认测试", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_login_button")
        composeRule.onNodeWithTag("sync_service_toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("sync_server_url").performScrollTo().performTextReplacement(serverUrl)
        composeRule.onNodeWithTag("sync_username").performTextReplacement("buyer_a")
        composeRule.onNodeWithTag("sync_password").performTextReplacement("BuyerA-pass-123")
        composeRule.onNodeWithTag("sync_login_button").performClick()
        scrollAccountTo("sync_login_button")
        waitText("测试采购员甲（采购人）")
        SystemClock.sleep(800)

        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = "虚构R1周确认摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2027-01-05 09:20",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "牛肉", "20", "斤", "28")),
                    paid = "560",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            awaitStates { it.size == 1 && it.all { s -> s.status == SyncStatus.CONFIRMED } }
            app.syncManager.refreshWeeklyStatus()
        }
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        scrollPendingTo("pending_weekly_header")
        waitTag("pending_weekly_header")
        waitText("服务端已收到本周 1 单，但采购人尚未显式确认；收到数据不等于确认。", timeout = 25000)
        composeRule.onNodeWithTag("weekly_confirm_button").assertIsEnabled()
        shot("r1_weekly_01_received_unconfirmed.png")

        composeRule.onNodeWithTag("weekly_confirm_button").performClick()
        waitTag("pending_sync_message", timeout = 30000)
        val confirmedMessage = nodeText("pending_sync_message")
        assertTrue("确认成功应显示一次北京时间：$confirmedMessage", confirmedMessage.contains("北京时间") && Regex("北京时间").findAll(confirmedMessage).count() == 1)
        assertTrue("确认时间不得显示 UTC/ISO 原串：$confirmedMessage", !confirmedMessage.contains("T") && !confirmedMessage.contains("+08") && !confirmedMessage.contains("Z"))
        assertTrue(
            "已确认后应隐藏确认按钮",
            composeRule.onAllNodesWithTag("weekly_confirm_button", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        shot("r1_weekly_02_confirmed_explicit.png")

        // 新增一次复称更正：自动上传成功后服务端指纹变化，原确认应失效，界面提示重新确认并标明所属周。
        runBlocking {
            app.repository.recordReweigh(orderNo, 1, "9.5", "公斤", "")
            awaitStates { it.count { s -> s.status == SyncStatus.CONFIRMED } >= 2 }
            app.syncManager.refreshWeeklyStatus()
        }
        scrollPendingTo("pending_weekly_header")
        waitTag("pending_weekly_header")
        waitText("本周资料在确认后有新增或更正，原确认已失效，请重新确认。需重新确认所属周：", substring = true, timeout = 25000)
        assertTrue(
            "需重新确认时应撤下旧成功提示",
            composeRule.onAllNodesWithTag("pending_sync_message", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        waitText("重新确认本周资料")
        composeRule.onNodeWithTag("weekly_confirm_button").assertIsEnabled()
        shot("r1_weekly_03_needs_reconfirmation.png")

        composeRule.onNodeWithTag("weekly_confirm_button").performClick()
        waitTag("pending_sync_message", timeout = 30000)
        val reconfirmedMessage = nodeText("pending_sync_message")
        assertTrue("重新确认成功应显示重新确认与北京时间：$reconfirmedMessage", reconfirmedMessage.contains("重新确认") && reconfirmedMessage.contains("北京时间"))
        assertTrue(
            "重新确认后应再次隐藏确认按钮",
            composeRule.onAllNodesWithTag("weekly_confirm_button", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )

        runBlocking {
            val token = app.syncManager.session.value?.token ?: error("未登录")
            val api = SyncApi()
            val status = withContext(Dispatchers.IO) {
                api.getJson(serverUrl, token, "/api/v1/weekly-confirmations/status")
            }
            assertEquals(200, status.code)
            val json = status.json() ?: error("周确认状态不是 JSON")
            assertEquals("confirmed", json.optString("status"))
            assertEquals(2, json.optInt("confirmation_count"))
            assertEquals(2, json.optJSONArray("confirmation_history")?.length())
            assertTrue(json.optBoolean("confirmed"))
        }

        // 进入采购单详情，再模拟会话在服务端失效（撤销令牌）后刷新状态 → 401 清本地会话，详情内容立即隐藏但原始库保留。
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${orderNo}_1"))
        composeRule.onNodeWithTag("record_item_${orderNo}_1").performClick()
        waitTag("order_detail_list", timeout = 30000)
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasText("复称差异不改变实付金额"))
        waitText("复称差异不改变实付金额", timeout = 20000)
        val tokenBefore = runBlocking { app.syncManager.session.value?.token } ?: error("未登录")
        runBlocking {
            val api = SyncApi()
            withContext(Dispatchers.IO) { api.logout(serverUrl, tokenBefore) }
            app.syncManager.refreshWeeklyStatus()
        }
        composeRule.waitUntil(20000) {
            composeRule.onAllNodesWithText("采购单不存在，或当前账号无权查看", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        waitTag("order_hidden_message")
        composeRule.onNodeWithTag("order_hidden_message").assertIsDisplayed()
        assertNull("会话失效后本地会话应清除", app.syncManager.session.value)
        assertNull("会话失效后 activeOwner 应清空", app.repository.currentOwner())
        assertNull("会话失效后 activeRole 应清空", app.repository.currentRole())
        runBlocking {
            assertTrue("详情隐藏后仓库读取应返回 null", app.repository.getOrder(orderNo) == null)
            assertNotNull("会话失效隐藏不是删除：原始库采购单仍在", dao.getOrder(orderNo))
            assertTrue("复称和照片原始数据仍在", dao.getEventsForOrderOnce(orderNo).isNotEmpty())
        }
        shot("r1_weekly_04_session_expired_detail_hidden.png")
    }
}