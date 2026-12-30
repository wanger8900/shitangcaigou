package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.sync.SyncApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 第三阶段安卓联调：
 * 1) 旧周失败不阻塞新周周确认（按单据所属北京时间自然周筛选）；
 * 2) 采购人查看退回补证任务、打开单据追加复称补件、回应并留痕；
 * 3) 采购人不能确认报销/核对/封账（由后端权限测试覆盖，Android 仅调用回应接口）。
 * 运行前清空应用数据并使用干净的隔离服务数据目录（buyer_a/buyer_b/admin_a）。
 */
@RunWith(AndroidJUnit4::class)
class Stage3WeeklyReviewInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18767"

    private val oldOrderNo = "PO-S3-AND-OLD-001"
    private val newOrderNo = "PO-S3-AND-NEW-001"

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
        SystemClock.sleep(250)
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(500)
        composeRule.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("stage3-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private suspend fun awaitStates(timeoutMs: Long = 40000, predicate: (List<com.canteen.purchase.data.SyncStateEntity>) -> Boolean) {
        withTimeout(timeoutMs) {
            while (true) {
                val states = dao.getSyncStates().filter { it.ownerUsername == "buyer_a" }
                if (predicate(states)) return@withTimeout
                delay(250)
            }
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

    private fun goBack() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
    }

    @Test
    fun oldWeekFailureDoesNotBlockNewWeekAndPurchaserCanViewSupplementAndRespond() {
        assertTrue("请先清空应用数据再运行第三阶段安卓联调", runBlocking { dao.getFormalOrders().isEmpty() })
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
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")

        val today = LocalDate.now(TimeUtils.BEIJING_ZONE)
        val currentWeekStart = TimeUtils.currentBeijingWeekStart()
        val oldWeekDate = LocalDate.parse(currentWeekStart).minusDays(7)
        val beijingNow = LocalDateTime.now(TimeUtils.BEIJING_ZONE)
        // 使用已经过去的当天时刻，避免测试在凌晨/上午运行时撞上“不能晚于当前时间”的真实规则。
        val safeTodayTime = if (beijingNow.hour == 0 && beijingNow.minute < 10) {
            beijingNow.minusMinutes(2)
        } else {
            beijingNow.toLocalDate().atTime(0, 5)
        }
        val newWeekIso = safeTodayTime.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")) + "+08:00"
        val oldWeekIso = "${oldWeekDate}T09:00:00+08:00"

        runBlocking {
            // 旧周单据正常同步后，人为把本地旧周同步状态置为失败（retryable=false，模拟旧周遗留失败）。
            app.repository.saveOrder(
                OrderForm(
                    orderNo = oldOrderNo,
                    merchant = "虚构旧周菜摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = oldWeekIso,
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "青菜", "10", "斤", "4")),
                    paid = "40",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            awaitStates { states ->
                states.any { it.orderNo == oldOrderNo && it.itemType == SyncItemTypes.ORDER && it.status == SyncStatus.CONFIRMED }
            }
            val oldState = dao.getSyncState(SyncItemTypes.orderKey(oldOrderNo)) ?: error("旧周状态缺失")
            dao.upsertSyncState(
                oldState.copy(
                    status = SyncStatus.FAILED,
                    attempts = 1,
                    lastError = "模拟旧周遗留失败（不应阻塞新周周确认）",
                    retryable = false
                )
            )
            app.repository.saveOrder(
                OrderForm(
                    orderNo = newOrderNo,
                    merchant = "虚构新周肉摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = newWeekIso,
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "牛肉", "20", "斤", "28")),
                    paid = "560",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            awaitStates { states ->
                states.any { it.orderNo == newOrderNo && it.itemType == SyncItemTypes.ORDER && it.status == SyncStatus.CONFIRMED }
            }
        }

        scrollPendingTo("weekly_card")
        waitTag("weekly_card")
        waitText("本地所属周采购单 1 张", substring = true, timeout = 30000)
        waitText("服务端已收到本周 1 单，但采购人尚未显式确认；收到数据不等于确认。", timeout = 30000)
        composeRule.onNodeWithTag("weekly_confirm_button").assertIsEnabled()
        shot("s3_android_01_old_week_failure_does_not_block.png")

        composeRule.onNodeWithTag("weekly_confirm_button").performClick()
        composeRule.waitUntil(30000) {
            composeRule.onAllNodesWithTag("weekly_confirm_button", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        shot("s3_android_02_new_week_confirmed.png")
        runBlocking {
            val token = app.syncManager.session.value?.token ?: error("未登录")
            val status = withContext(Dispatchers.IO) {
                SyncApi().getJson(serverUrl, token, "/api/v1/weekly-confirmations/status")
            }
            assertEquals(200, status.code)
            val json = status.json() ?: error("周确认状态不是 JSON")
            assertEquals("confirmed", json.optString("status"))
            assertEquals(1, json.optInt("order_count"))
            assertEquals(1, json.optInt("confirmation_count"))
        }

        // 管理员退回补证；采购人在安卓账号页查看任务
        runBlocking {
            val api = SyncApi()
            val admin = withContext(Dispatchers.IO) { api.login(serverUrl, "admin_a", "AdminA-pass-789") }
            val adminToken = admin.optString("token")
            val resp = withContext(Dispatchers.IO) {
                api.postJson(
                    serverUrl,
                    adminToken,
                    "/api/v1/admin/orders/$newOrderNo/review-events",
                    JSONObject()
                        .put("event_id", "EV-AND-RETURN-1")
                        .put("action", "return_for_supplement")
                        .put("note", "请补充牛肉复称并说明补件情况")
                        .put("basis", "012 退回补证")
                )
            }
            assertEquals(200, resp.code)
            app.syncManager.refreshReviewTasks()
        }
        scrollPendingTo("review_tasks_card")
        waitTag("review_tasks_card")
        waitTag("review_task_$newOrderNo")
        waitText("请补充牛肉复称并说明补件情况", substring = true, timeout = 30000)
        shot("s3_android_03_review_task_visible.png")

        // 待办卡片一次直达对应单据，页面仍显示“复称差异不改变实付金额”，返回后原文待办位置仍在
        scrollPendingTo("review_task_$newOrderNo")
        composeRule.onNodeWithTag("review_open_order_$newOrderNo").performClick()
        waitTag("order_detail_list", timeout = 30000)
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasText("复称差异不改变实付金额"))
        waitText("复称差异不改变实付金额", timeout = 30000)
        runBlocking {
            app.repository.recordReweigh(newOrderNo, 1, "10", "公斤", "")
            awaitStates { states ->
                states.any { it.orderNo == newOrderNo && it.itemType == SyncItemTypes.REWEIGH && it.status == SyncStatus.CONFIRMED }
            }
        }
        goBack()
        waitTag("pending_list")
        scrollPendingTo("review_task_$newOrderNo")
        waitTag("review_response_input_$newOrderNo")
        composeRule.onNodeWithTag("review_response_input_$newOrderNo")
            .performTextReplacement("已补牛肉复称：10公斤；差额为抹零，原实付 560 元不变")
        hideKeyboard()
        composeRule.onNodeWithTag("review_response_button_$newOrderNo").performClick()
        waitText("已回应，待复核：$newOrderNo", substring = true, timeout = 30000)
        composeRule.waitUntil(30000) {
            composeRule.onAllNodesWithTag("review_task_$newOrderNo", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        shot("s3_android_04_review_responded_with_supplement.png")

        runBlocking {
            val api = SyncApi()
            val admin = withContext(Dispatchers.IO) { api.login(serverUrl, "admin_a", "AdminA-pass-789") }
            val adminToken = admin.optString("token")
            val review = withContext(Dispatchers.IO) {
                api.getJson(serverUrl, adminToken, "/api/v1/admin/orders/$newOrderNo/review")
            }
            assertEquals(200, review.code)
            val json = review.json() ?: error("复核状态不是 JSON")
            assertEquals("responded", json.optString("status"))
            assertEquals("purchaser", json.optJSONObject("latest_event")?.optString("role"))
            assertTrue(json.optJSONObject("latest_event")?.optString("note")?.contains("已补牛肉复称") == true)
            val reweighs = withContext(Dispatchers.IO) {
                api.getJson(serverUrl, adminToken, "/api/v1/admin/orders/$newOrderNo/detail")
            }.json() ?: error("详情不是 JSON")
            val firstLine = reweighs.optJSONObject("reweighs")?.optJSONArray("items")?.optJSONObject(0)
            assertNotNull(firstLine)
            assertEquals(1, firstLine!!.optInt("current_version"))
            assertEquals("matched", firstLine.optString("status"))
        }
    }
}