package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * R5 收敛轮在线隔离库取证（虚构资料、-Clear 起干净应用数据、FreshServer 隔离服务）：
 * 单据上传被服务端确认（CONFIRMED）后，再次手动触发一次全量同步；
 * 已确认项不应被重传，本地尝试次数不增加，服务端仍只有这一单（幂等不重复建单）。
 * 离线重开（进程死亡/强停后单据、草稿、归属、会话与待传队列恢复）由既有
 * PersistedReopenUiTest / Stage2R1OwnershipReopenUiTest / Stage2R1UpgradeVerifyTest 覆盖，不在本类重复。
 * main 生产源码本轮保持零改动。
 */
@RunWith(AndroidJUnit4::class)
class R5RetransmitIdempotencyUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CanteenApp
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18766"
    private val orderNo = "PO-R5-IDEM-001"

    private fun waitTag(tag: String, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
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
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r5-idem-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    private suspend fun awaitState(timeoutMs: Long = 30000, predicate: (com.canteen.purchase.data.SyncStateEntity?) -> Boolean) {
        withTimeout(timeoutMs) {
            while (true) {
                val state = dao.getSyncStates().singleOrNull { it.itemKey == "ORDER:$orderNo" }
                if (predicate(state)) return@withTimeout
                delay(250)
            }
        }
    }

    @Test
    fun secondSyncAfterConfirmedDoesNotRetransmitOrDuplicate() {
        assertTrue("请先清空应用数据再运行", runBlocking { dao.getFormalOrders().isEmpty() })

        // 登录采购人甲。
        waitTag("nav_mine")
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_login_button")
        composeRule.onNodeWithTag("sync_service_toggle").performScrollTo().performClick()
        waitTag("sync_server_url")
        composeRule.onNodeWithTag("sync_server_url").performScrollTo().performTextReplacement(serverUrl)
        composeRule.onNodeWithTag("sync_username").performScrollTo().performTextReplacement("buyer_a")
        composeRule.onNodeWithTag("sync_password").performScrollTo().performTextReplacement("BuyerA-pass-123")
        hideKeyboard()
        composeRule.onNodeWithTag("sync_login_button").performScrollTo().performClick()
        waitText("测试采购员甲（采购人）", timeout = 25000)
        SystemClock.sleep(800)

        // 存一单，等待自动续传被服务端确认。
        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = "虚构R5幂等摊",
                    purchaser = "测试采购员甲",
                    paymentMethod = "现金垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "土豆", "10", "斤", "2")),
                    paid = "20",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            awaitState(timeoutMs = 40000) { state -> state?.status == SyncStatus.CONFIRMED }
        }
        val before = runBlocking { dao.getSyncStates().single { it.itemKey == "ORDER:$orderNo" } }
        assertEquals(SyncStatus.CONFIRMED, before.status)
        assertTrue("首传应至少尝试一次", before.attempts >= 1)
        shot("r5_idem_01_first_upload_confirmed.png")

        // 二次手动触发全量同步：已确认项不得重传，尝试次数不增加。
        runBlocking { app.syncManager.syncAll() }
        composeRule.waitForIdle()
        SystemClock.sleep(1000)
        val after = runBlocking { dao.getSyncStates().single { it.itemKey == "ORDER:$orderNo" } }
        assertEquals(SyncStatus.CONFIRMED, after.status)
        assertEquals("二次同步不得对已确认单增加尝试次数", before.attempts, after.attempts)
        assertTrue("二次同步后不应残留失败提示", after.lastError.isNullOrBlank())

        // 服务端核对：仍恰有 1 单，orderNo 与金额一致，不得重复建单。
        runBlocking {
            val api = SyncApi()
            val login = withContext(Dispatchers.IO) { api.login(serverUrl, "admin_a", "AdminA-pass-789") }
            val token = login.optString("token")
            assertTrue(token.isNotBlank())
            val list = withContext(Dispatchers.IO) { api.getJson(serverUrl, token, "/api/v1/orders") }
            assertEquals(200, list.code)
            val orders = JSONArray(list.body)
            assertEquals("二次同步后服务端应恰有 1 单，不能重复", 1, orders.length())
            assertEquals(orderNo, orders.getJSONObject(0).optString("order_no"))
            assertEquals("20.00", orders.getJSONObject(0).optString("paid"))
        }
        shot("r5_idem_02_second_sync_no_duplicate.png")
    }
}
