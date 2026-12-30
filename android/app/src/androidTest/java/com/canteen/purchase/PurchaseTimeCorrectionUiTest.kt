package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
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
import org.json.JSONObject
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
 * A07 安卓采购时间更正界面联调（现场日期 2026-12-27 下，将跨年样例平移一年）：
 * 原单 2026-01-04 10:10（周日，所属周 2025-12-29 至 2026-01-04）→ 2026-12-27 之后不能在日历选择未来，
 * 因此使用等价跨年/跨月/跨周样例 2026-01-04 → 2025-12-27 10:10（周六，所属周 2025-12-22 至 2025-12-28）。
 * 验证：界面时间选择器申请→管理员驳回原值不动→再次申请→管理员批准→生效版本更新且按北京时间重新归周。
 * 精确的 2027-01-04 → 2026-12-31 由后端受控时钟测试 test_purchase_stage3_time_correction 覆盖。
 */
@RunWith(AndroidJUnit4::class)
class PurchaseTimeCorrectionUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18767"
    private val orderNo = "PO-A07-TIME-001"
    private val oldWeek = "2025-12-29"
    private val newWeek = "2025-12-22"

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

    private fun nodeText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val sb = StringBuilder()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { sb.append(it.text).append(' ') }
            n.children.forEach(::walk)
        }
        walk(node)
        return sb.toString().trim()
    }

    private fun ensureGroupExpanded(dateKey: String) {
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("date_group_$dateKey"))
        val nodes = composeRule.onAllNodesWithTag("date_group_$dateKey", useUnmergedTree = true).fetchSemanticsNodes()
        if (nodes.isEmpty()) return
        val sb = StringBuilder()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { sb.append(it.text).append(' ') }
            n.children.forEach(::walk)
        }
        walk(nodes[0])
        if (sb.toString().contains("展开")) {
            composeRule.onNodeWithTag("date_group_$dateKey").performClick()
            composeRule.waitForIdle()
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
        SystemClock.sleep(400)
        composeRule.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r1-correction-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private suspend fun awaitConfirmed() {
        withTimeout(40000) {
            while (true) {
                val states = dao.getSyncStates().filter { it.ownerUsername == "buyer_a" }
                if (states.any { it.itemKey == "ORDER:$orderNo" && it.status == SyncStatus.CONFIRMED }) return@withTimeout
                delay(250)
            }
        }
    }

    private fun scrollDetailTo(tag: String) {
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun adminPost(token: String, path: String, body: JSONObject): Int = runBlocking {
        withContext(Dispatchers.IO) {
            SyncApi().postJson(serverUrl, token, path, body).code
        }
    }

    private fun adminDetail(token: String): JSONObject = runBlocking {
        withContext(Dispatchers.IO) {
            SyncApi().getJson(serverUrl, token, "/api/v1/admin/orders/$orderNo/detail").json()
                ?: error("管理员详情不是 JSON")
        }
    }

    private fun weeklyStatus(token: String, week: String): JSONObject = runBlocking {
        withContext(Dispatchers.IO) {
            SyncApi().getJson(serverUrl, token, "/api/v1/weekly-confirmations/status?week_start=$week").json()
                ?: error("周状态不是 JSON")
        }
    }

    private fun submitTimeCorrection(reason: String, basis: String, shotPrefix: String) {
        scrollDetailTo("time_correction_open")
        composeRule.onNodeWithTag("time_correction_open").performClick()
        waitTag("time_correction_selected")
        composeRule.onNodeWithTag("time_correction_pick").performClick()
        waitTag("correction_time_picker_selection")
        // Material3 日历的月份切换按钮未暴露独立标签；按顶部工具栏中两个 40dp 图标的左一个定位“上一月”。
        val clicks = composeRule.onAllNodes(hasClickAction(), useUnmergedTree = true)
        val clickNodes = clicks.fetchSemanticsNodes()
        val prevIndex = clickNodes.indices
            .filter { index ->
                val node = clickNodes[index]
                val text = node.config.getOrNull(SemanticsProperties.Text)
                val desc = node.config.getOrNull(SemanticsProperties.ContentDescription)
                val tag = node.config.getOrNull(SemanticsProperties.TestTag)
                val bounds = node.boundsInRoot
                text.isNullOrEmpty() && desc.isNullOrEmpty() && tag == null &&
                    bounds.width in 80f..150f && bounds.height in 80f..150f && bounds.top in 350f..600f
            }
            .minByOrNull { clickNodes[it].boundsInRoot.left }
            ?: error("未找到日历上一月按钮")
        clicks[prevIndex].performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("December 27, 2025", substring = true) and hasClickAction()).performClick()
        composeRule.waitUntil(10000) {
            nodeText("correction_time_picker_selection").contains("2025年12月27日")
        }
        assertTrue(
            "选日期应保留原时分 10:10：${nodeText("correction_time_picker_selection")}",
            nodeText("correction_time_picker_selection").contains("10:10")
        )
        composeRule.onNodeWithTag("correction_time_picker_done").performClick()
        waitTag("time_correction_reason")
        composeRule.onNodeWithTag("time_correction_reason").performTextReplacement(reason)
        composeRule.onNodeWithTag("time_correction_basis").performTextReplacement(basis)
        hideKeyboard()
        shot("${shotPrefix}.png")
        composeRule.onNodeWithTag("time_correction_submit").performClick()
        waitTag("correction_request_message", timeout = 30000)
        waitText("已提交采购时间更正申请，等待管理员复核", substring = true)
    }

    @Test
    fun timeCorrectionRejectKeepsOriginalThenApproveMovesWeekAndEffectiveVersion() {
        assertTrue("请先清空应用数据再运行时间更正测试", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_login_button")
        composeRule.onNodeWithTag("sync_service_toggle").performClick()
        composeRule.onNodeWithTag("sync_server_url").performTextReplacement(serverUrl)
        composeRule.onNodeWithTag("sync_username").performTextReplacement("buyer_a")
        composeRule.onNodeWithTag("sync_password").performTextReplacement("BuyerA-pass-123")
        hideKeyboard()
        composeRule.onNodeWithTag("sync_login_button").performClick()
        waitText("测试采购员甲（采购人）")
        SystemClock.sleep(600)

        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = "虚构跨年改期摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2026-01-04 10:10",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "牛肉", "10", "斤", "30")),
                    paid = "300",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            awaitConfirmed()
            app.syncManager.refreshWeeklyStatus()
            val token = app.syncManager.session.value?.token ?: error("未登录")
            val confirm = withContext(Dispatchers.IO) {
                SyncApi().postJson(serverUrl, token, "/api/v1/weekly-confirmations", JSONObject().put("week_start", oldWeek))
            }
            assertEquals("原所属周应先确认成功：${confirm.body}", 200, confirm.code)
        }
        val buyerToken = runBlocking { app.syncManager.session.value?.token ?: error("未登录") }
        val adminToken = runBlocking {
            withContext(Dispatchers.IO) { SyncApi().login(serverUrl, "admin_a", "AdminA-pass-789").optString("token") }
        }
        assertTrue(adminToken.isNotBlank())

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${orderNo}_1"))
        composeRule.onNodeWithTag("record_item_${orderNo}_1").performClick()
        waitTag("order_detail_list")
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("effective_version_card"))
        waitTag("effective_version_card")

        // 第一次申请：选择器跨年选到 2025-12-27（保留原时分 10:10），等待管理员驳回。
        submitTimeCorrection("补录时把 12 月 27 日误录成 1 月 4 日", "原始小票日期 2025-12-27", "A07_01_request_rejected_pending")
        val req1 = adminDetail(adminToken).optJSONObject("review")?.optJSONObject("pending_correction_request")
        assertNotNull("服务端应收到第一次待复核申请", req1)
        assertEquals("2025-12-27T02:10:00+00:00", req1!!.optJSONObject("changes")?.optString("purchased_at"))
        assertEquals("pending", req1.optString("status"))
        assertNotNull("申请中应保留原采购时间", adminDetail(adminToken).optJSONObject("effective_order")?.optString("purchased_at"))
        assertEquals("confirmed", weeklyStatus(buyerToken, oldWeek).optString("status"))

        val rejectCode = adminPost(
            adminToken,
            "/api/v1/admin/orders/$orderNo/review-events",
            JSONObject()
                .put("event_id", "EV-A07-AND-REJECT-1")
                .put("action", "admin_correction_reject")
                .put("request_event_id", req1.optString("event_id"))
                .put("reason", "驳回测试：原始票据日期需重新核对")
                .put("basis", "原始小票")
        )
        assertEquals(200, rejectCode)
        runBlocking { app.syncManager.refreshWeeklyStatus() }
        composeRule.waitUntil(30000) {
            composeRule.onAllNodesWithTag("correction_rejected_note", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        scrollDetailTo("correction_rejected_note")
        assertTrue(
            "驳回后不得出现生效采购时间变更提示",
            composeRule.onAllNodesWithTag("detail_effective_purchased_at", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        val rejected = adminDetail(adminToken)
        assertEquals("2026-01-04T02:10:00+00:00", rejected.optJSONObject("effective_order")?.optString("purchased_at"))
        assertEquals("rejected", rejected.optJSONObject("review")?.optString("correction_status"))
        assertEquals("confirmed", weeklyStatus(buyerToken, oldWeek).optString("status"))
        shot("A07_02_rejected_original_unchanged")

        // 第二次申请：再次通过同一时间选择器改到 2025-12-27，管理员批准。
        submitTimeCorrection("核对纸质小票后确认应为 2025-12-27", "纸质小票与付款记录一致", "A07_03_request_approved_pending")
        val req2 = adminDetail(adminToken).optJSONObject("review")?.optJSONObject("pending_correction_request")
        assertNotNull("服务端应收到第二次待复核申请", req2)
        val approveCode = adminPost(
            adminToken,
            "/api/v1/admin/orders/$orderNo/review-events",
            JSONObject()
                .put("event_id", "EV-A07-AND-APPROVE-2")
                .put("action", "admin_correction")
                .put("request_event_id", req2!!.optString("event_id"))
                .put("reason", "同意改期：跨年跨月跨周生效")
                .put("basis", "原始小票 2025-12-27 10:10")
        )
        assertEquals(200, approveCode)
        runBlocking { app.syncManager.refreshWeeklyStatus() }
        composeRule.waitUntil(30000) {
            runBlocking { dao.getReviewState(orderNo, "buyer_a")?.correctionStatus == "approved" }
        }
        scrollDetailTo("detail_effective_purchased_at")
        waitTag("detail_effective_purchased_at")
        val effectiveTime = nodeText("detail_effective_purchased_at")
        assertTrue("详情应显示批准后的生效采购时间 2025-12-27：$effectiveTime", effectiveTime.contains("2025-12-27"))
        val approved = adminDetail(adminToken)
        assertEquals("2025-12-27T02:10:00+00:00", approved.optJSONObject("effective_order")?.optString("purchased_at"))
        assertEquals("2026-01-04T02:10:00+00:00", approved.optJSONObject("effective_order")?.optString("original_purchased_at"))
        assertEquals("approved", approved.optJSONObject("review")?.optString("correction_status"))
        assertEquals("2025-12-27", approved.optString("purchase_date_beijing"))

        // 原周有已确认记录但调出后无数据：失效且不自动确认零采购；新周有数据需采购人重新确认。
        val oldStatus = weeklyStatus(buyerToken, oldWeek)
        assertEquals("not_received", oldStatus.optString("status"))
        assertFalse(oldStatus.optBoolean("has_data"))
        assertFalse(oldStatus.optBoolean("confirmed"))
        assertTrue(oldStatus.optBoolean("confirmation_invalidated"))
        val newStatus = weeklyStatus(buyerToken, newWeek)
        assertEquals("received_unconfirmed", newStatus.optString("status"))
        assertEquals(1, newStatus.optInt("order_count"))
        assertTrue(newStatus.optBoolean("has_data"))
        assertFalse(newStatus.optBoolean("confirmed"))
        assertFalse("新周从未确认过，首次收到改期单为待确认而非二次重确认", newStatus.optBoolean("needs_reconfirmation"))

        // 本地离线快照与最新生效值一致；原单表原值仍保留。
        runBlocking {
            val local = dao.getOrder(orderNo) ?: error("原单丢失")
            assertTrue("原单本地采购时间应保留 2026-01-04", local.purchasedAt.startsWith("2026-01-04"))
            assertEquals("300", local.paid)
            val snap = dao.getReviewState(orderNo, "buyer_a")
            assertNotNull("应缓存最新生效版本", snap)
            assertTrue("生效快照应记录 2025-12-27 生效时间", snap!!.payloadJson.contains("2025-12-27"))
            assertTrue("生效版本应递增", snap.effectiveVersion > 0)
        }
        shot("A07_04_approved_effective_time_and_week")

        // 返工 R1：记录页列表日期与日期分组按生效时间 2025-12-27 展示。
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("records_list")
        ensureGroupExpanded("2025-12-27")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${orderNo}_1"))
        waitTag("record_item_${orderNo}_1")
        waitTag("date_group_2025-12-27")
        assertTrue(
            "记录卡片应展示生效日期 2025-12-27：${nodeText("record_item_${orderNo}_1")}",
            nodeText("record_item_${orderNo}_1").contains("2025-12-27")
        )
        // 日期范围筛选（按生效时间命中/清空/跨月边界）已由 R4RecordsSingleColumnUiTest 跨月范围用例覆盖；
        // 本旧用例原先依赖已移除的 filter_start_date/filter_end_date 文本框，不再保留该段旧交互。
        composeRule.onNodeWithTag("records_filter_clear").performClick()
        composeRule.waitForIdle()
        shot("A07_05_approved_records_effective_date")
    }
}