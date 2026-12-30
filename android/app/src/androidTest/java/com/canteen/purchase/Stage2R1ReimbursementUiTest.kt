package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsNotEnabled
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
import com.canteen.purchase.data.SyncStateEntity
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
 * R1 报销权限与旧离线记录联调：启用鉴权的隔离服务上，采购人上报 reimbursed=500 的旧记录必须被拒绝
 * （不落服务端、不改正式余额），安卓保留本地原记录并以不可自动重试的失败项提示；普通零报销新单仍自动同步成功。
 * 运行前需清空应用数据并使用干净隔离服务数据目录。
 */
@RunWith(AndroidJUnit4::class)
class Stage2R1ReimbursementUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18766"
    private val legacyNo = "PO-R1-REIMB-LEGACY-001"
    private val normalNo = "PO-R1-REIMB-NORMAL-001"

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

    private fun scrollAccountTo(tag: String) {
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun scrollPendingTo(tag: String) {
        composeRule.onNodeWithTag("pending_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private suspend fun awaitStates(timeoutMs: Long = 35000, predicate: (Map<String, SyncStateEntity>) -> Boolean) {
        withTimeout(timeoutMs) {
            while (true) {
                val byKey = dao.getSyncStates().associateBy { it.itemKey }
                if (predicate(byKey)) return@withTimeout
                delay(250)
            }
        }
    }

    @Test
    fun purchaserReimbursedIsRejectedNonRetryableWhileZeroReimbursedAutoSyncs() {
        assertTrue("请先清空应用数据再运行报销权限测试", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_login_button")
        composeRule.onNodeWithTag("sync_service_toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("sync_server_url").performScrollTo().performTextReplacement(serverUrl)
        composeRule.onNodeWithTag("sync_username").performTextReplacement("buyer_a")
        composeRule.onNodeWithTag("sync_password").performTextReplacement("BuyerA-pass-123")
        hideKeyboard()
        composeRule.onNodeWithTag("sync_login_button").performScrollTo().performClick()
        scrollAccountTo("sync_login_button")
        waitText("测试采购员甲（采购人）")
        SystemClock.sleep(800)

        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = legacyNo,
                    merchant = "虚构R1旧离线记录摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2026-12-26 09:50",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "牛肉", "20", "斤", "28")),
                    paid = "560",
                    differenceReason = "",
                    refund = "28",
                    reimbursed = "500"
                )
            )
            val legacyKey = "ORDER:$legacyNo"
            awaitStates { it[legacyKey]?.status == SyncStatus.FAILED }
            val legacyState = dao.getSyncStates().single { it.itemKey == legacyKey }
            assertFalse("4xx 报销拒绝应为不可自动重试", legacyState.retryable)
            assertEquals(1, legacyState.attempts)
            assertTrue(
                "应提示采购人不能确认或上报已报销金额，实际：${legacyState.lastError}",
                legacyState.lastError.orEmpty().contains("采购人不能确认或上报已报销金额")
            )
            delay(5500)
            val legacyAgain = dao.getSyncStates().single { it.itemKey == legacyKey }
            assertEquals("不可重试失败不应在退避窗口后自动重试", 1, legacyAgain.attempts)
            val localLegacy = dao.getOrder(legacyNo)
            assertNotNull("旧离线记录必须保留在本地", localLegacy)
            assertEquals("500", localLegacy!!.reimbursed)
            assertEquals("560", localLegacy.paid)
            assertEquals("28", localLegacy.refund)

            // 普通零报销新单应正常自动上传成功。
            app.repository.saveOrder(
                OrderForm(
                    orderNo = normalNo,
                    merchant = "虚构R1零报销正常摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2026-12-26 09:55",
                    paymentMethod = "现金垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "虚构青菜", "10", "斤", "10")),
                    paid = "100",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            val normalKey = "ORDER:$normalNo"
            awaitStates { it[normalKey]?.status == SyncStatus.CONFIRMED }
            assertEquals(1, dao.getSyncStates().count { it.status == SyncStatus.CONFIRMED })
            assertEquals(1, dao.getSyncStates().count { it.status == SyncStatus.FAILED })
        }

        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        waitText("采购人不能确认或上报已报销金额", substring = true)
        scrollPendingTo("weekly_card")
        waitTag("weekly_card")
        waitText("本周仍有待传、传输中、失败或冲突项尚未全部确认", substring = true)
        composeRule.onNodeWithTag("weekly_confirm_button").assertIsNotEnabled()
        shot("r1_reimb_01_legacy_rejected_normal_synced.png")

        runBlocking {
            val api = SyncApi()
            val login = withContext(Dispatchers.IO) { api.login(serverUrl, "admin_a", "AdminA-pass-789") }
            val adminToken = login.optString("token")
            assertTrue(adminToken.isNotBlank())
            val list = withContext(Dispatchers.IO) { api.getJson(serverUrl, adminToken, "/api/v1/orders") }
            assertEquals(200, list.code)
            val orders = JSONArray(list.body)
            assertEquals("服务端只应存在普通零报销新单，旧报销自述单不得落库", 1, orders.length())
            val only = orders.getJSONObject(0)
            assertEquals(normalNo, only.optString("order_no"))
            assertEquals("0.00", only.optString("reimbursed"))
            assertEquals("100.00", only.optString("unreimbursed"))
            assertTrue("旧报销自述单不应出现在管理员订单列表", (0 until orders.length()).none {
                orders.getJSONObject(it).optString("order_no") == legacyNo
            })
            // 管理员周汇总不应因旧单被计入已收到/已确认，且不得把首单当已确认。
            val summary = withContext(Dispatchers.IO) { api.getJson(serverUrl, adminToken, "/api/v1/admin/weekly-summary") }
            assertEquals(200, summary.code)
            val summaryJson = summary.json() ?: error("无周汇总 JSON")
            val purchasers = summaryJson.optJSONArray("purchasers") ?: error("周汇总缺少 purchasers")
            val buyerRow = (0 until purchasers.length())
                .map { purchasers.getJSONObject(it) }
                .single { it.optString("username") == "buyer_a" }
            assertEquals("received_unconfirmed", buyerRow.optString("status"))
            assertFalse("收到数据不等于采购人确认", buyerRow.optBoolean("confirmed"))
            assertEquals(1, buyerRow.optJSONArray("order_nos")?.length())
            assertEquals(normalNo, buyerRow.optJSONArray("order_nos")?.optString(0))
            assertFalse("缺照片/复称时 complete 必须为 false", buyerRow.optBoolean("complete"))
            val buyerB = (0 until purchasers.length())
                .map { purchasers.getJSONObject(it) }
                .single { it.optString("username") == "buyer_b" }
            assertEquals("无数据采购人应为 not_received，不能自动显示零采购", "not_received", buyerB.optString("status"))
        }
    }
}