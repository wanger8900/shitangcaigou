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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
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
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * R1 前台断网恢复自动续传联调：Activity 保持前台，先用系统飞行模式真正断网，使采购人登录期间新建正式单自动失败；
 * 随后恢复网络，不重开应用、不调用 syncAll、不点击任何同步按钮，自动退避/网络回调应完成上传并被服务端确认。
 * 运行前需清空应用数据并使用干净隔离服务/代理。
 */
@RunWith(AndroidJUnit4::class)
class Stage2R1ForegroundNetworkRecoveryUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18766"
    private val orderNo = "PO-R1-NET-RECOVER-001"

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(200)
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

    private fun setAirplaneMode(enabled: Boolean) {
        val value = if (enabled) "enable" else "disable"
        val pfd = instrumentation.uiAutomation.executeShellCommand("cmd connectivity airplane-mode $value")
        pfd.close()
        val pfd2 = instrumentation.uiAutomation.executeShellCommand("settings put global airplane_mode_on ${if (enabled) 1 else 0}")
        pfd2.close()
        SystemClock.sleep(1800)
    }

    private fun scrollAccountTo(tag: String) {
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun scrollPendingTo(tag: String) {
        composeRule.onNodeWithTag("pending_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private suspend fun awaitState(timeoutMs: Long = 30000, predicate: (com.canteen.purchase.data.SyncStateEntity?) -> Boolean) {
        withTimeout(timeoutMs) {
            while (true) {
                val orderState = dao.getSyncStates().singleOrNull { it.itemKey == "ORDER:$orderNo" }
                if (predicate(orderState)) return@withTimeout
                delay(250)
            }
        }
    }

    @Test
    fun foregroundNetworkOutageFailureRecoversAutomaticallyWithoutRestartOrSyncTap() {
        assertTrue("请先清空应用数据再运行断网恢复测试", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_login_button")
        composeRule.onNodeWithTag("sync_service_toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("sync_server_url").performScrollTo().performTextReplacement(serverUrl)
        composeRule.onNodeWithTag("sync_username").performScrollTo().performTextReplacement("buyer_a")
        composeRule.onNodeWithTag("sync_password").performScrollTo().performTextReplacement("BuyerA-pass-123")
        hideKeyboard()
        composeRule.onNodeWithTag("sync_login_button").performScrollTo().performClick()
        scrollAccountTo("sync_login_button")
        waitText("测试采购员甲（采购人）", timeout = 25000)
        SystemClock.sleep(800)

        setAirplaneMode(true)
        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = "虚构R1断网恢复摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2026-12-26 10:05",
                    paymentMethod = "现金垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "牛肉", "20", "斤", "28")),
                    paid = "560",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            awaitState { state ->
                state != null && state.status == SyncStatus.FAILED && state.retryable && state.attempts >= 1
            }
            val failed = dao.getSyncStates().single { it.itemKey == "ORDER:$orderNo" }
            assertTrue("断网失败应为可自动重试", failed.retryable)
            assertTrue("应记录断网失败原因", !failed.lastError.isNullOrBlank())
            assertNotNull("断网失败不得丢失本地单据", dao.getOrder(orderNo))
        }
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        // 断网失败入队项在现行待办页归入“整单 · 同步问题”分组。
        waitTag("pending_task_sync_$orderNo")
        waitText("同步问题", substring = true)
        shot("r1_net_01_foreground_network_down_failed.png")

        // 前台恢复网络：不重启应用、不点“立即同步”、测试也不调用 syncAll；仅依赖自动退避/网络回调。
        setAirplaneMode(false)
        runBlocking {
            awaitState(timeoutMs = 40000) { state -> state?.status == SyncStatus.CONFIRMED }
            val recovered = dao.getSyncStates().single { it.itemKey == "ORDER:$orderNo" }
            assertEquals(SyncStatus.CONFIRMED, recovered.status)
            assertTrue("断网失败后应至少再次尝试成功", recovered.attempts >= 2)
            assertTrue("成功后不应残留失败提示，实际：${recovered.lastError}", recovered.lastError.isNullOrBlank())
            assertTrue("服务端应返回确认接收时间", !recovered.serverReceivedAt.isNullOrBlank())
        }
        // 该单采购日为 12-26，属上一自然周；本周确认卡片本周无单，不做强周确认文案断言。
        scrollPendingTo("pending_weekly_header")
        waitTag("pending_weekly_header")
        shot("r1_net_02_auto_recovered_without_restart_or_tap.png")

        runBlocking {
            val api = SyncApi()
            val login = withContext(Dispatchers.IO) { api.login(serverUrl, "admin_a", "AdminA-pass-789") }
            val token = login.optString("token")
            assertTrue(token.isNotBlank())
            val list = withContext(Dispatchers.IO) { api.getJson(serverUrl, token, "/api/v1/orders") }
            assertEquals(200, list.code)
            val orders = JSONArray(list.body)
            assertEquals("自动恢复后服务端应恰有 1 单，不能重复", 1, orders.length())
            assertEquals(orderNo, orders.getJSONObject(0).optString("order_no"))
            assertEquals("560.00", orders.getJSONObject(0).optString("paid"))
        }
    }
}