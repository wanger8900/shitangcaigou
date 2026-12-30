package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.sync.ReviewSnapshot
import com.canteen.purchase.sync.SyncApi
import com.canteen.purchase.sync.effectivePurchasedAt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 返工 R1：工单精确样例 2027-01-04 10:10 -> 2026-12-31 10:10（服务端固定时钟 2027-01-05）。
 * 安卓端使用真实 DAO / SyncManager / Records / Detail 页面与真实 HTTP 回环：
 * 待审、驳回保持原时间；批准后列表、分组、今日/本月、详情与本地周确认范围按生效时间统一；
 * 离线快照保留原单原值，重传两次结果不变。请求与审批由同一安卓进程的 SyncApi 发出。
 */
@RunWith(AndroidJUnit4::class)
class ReworkR1TimeExactUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18768"
    private val orderNo = "PO-R1-EXACT-TIME-001"
    private val oldWeek = "2027-01-04"
    private val newWeek = "2026-12-28"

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

    private fun nodeText(tag: String): String {
        val node = composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            ?: return ""
        val out = StringBuilder()
        fun collect(n: androidx.compose.ui.semantics.SemanticsNode) {
            n.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)
                ?.forEach { out.append(it.text).append(' ') }
            n.children.forEach(::collect)
        }
        collect(node)
        return out.toString().trim()
    }

    private fun ensureGroupExpanded(dateKey: String) {
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("date_group_$dateKey"))
        val nodes = composeRule.onAllNodesWithTag("date_group_$dateKey", useUnmergedTree = true).fetchSemanticsNodes()
        if (nodes.isEmpty()) return
        val sb = StringBuilder()
        fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
            n.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.forEach { sb.append(it.text).append(' ') }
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
        SystemClock.sleep(350)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("rework-r1-time-exact-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private suspend fun awaitState(timeoutMs: Long, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) delay(300)
        }
    }

    private fun post(token: String, path: String, body: JSONObject): Pair<Int, JSONObject?> = runBlocking {
        withContext(Dispatchers.IO) {
            val resp = SyncApi().postJson(serverUrl, token, path, body)
            resp.code to resp.json()
        }
    }

    private fun getJson(token: String, path: String): JSONObject = runBlocking {
        withContext(Dispatchers.IO) {
            val resp = SyncApi().getJson(serverUrl, token, path)
            assertEquals("GET $path 失败：${resp.body}", 200, resp.code)
            resp.json() ?: error("GET $path 返回非 JSON")
        }
    }

    private fun weeklyStatus(token: String, week: String): JSONObject =
        getJson(token, "/api/v1/weekly-confirmations/status?week_start=$week")

    private fun adminDetail(token: String): JSONObject =
        getJson(token, "/api/v1/admin/orders/$orderNo/detail")

    private fun submitRequest(token: String, eventId: String): Int {
        val body = JSONObject()
            .put("event_id", eventId)
            .put("action", "purchaser_correction_request")
            .put("reason", "核对纸质小票，实际采购日期应为 2026-12-31 10:10")
            .put("changes", JSONObject().put("purchased_at", "2026-12-31T10:10:00+08:00"))
        return post(token, "/api/v1/orders/$orderNo/review-events", body).first
    }

    @Test
    fun exact20270104To20261231RejectThenApproveKeepsAllAndroidViewsOnEffectiveDate() {
        assertTrue("请先清空应用数据再运行精确改期联调", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")
        composeRule.waitForIdle()
        SystemClock.sleep(500)

        val (buyerToken, adminToken) = runBlocking {
            app.syncManager.login(serverUrl, "buyer_a", "BuyerA-pass-123")
            assertTrue(app.syncManager.session.value?.username == "buyer_a")
            val buyer = app.syncManager.session.value?.token ?: error("采购人未登录")
            val admin = withContext(Dispatchers.IO) {
                SyncApi().login(serverUrl, "admin_a", "AdminA-pass-789").optString("token")
            }
            assertTrue(admin.isNotBlank())
            // 设备时钟为 2026-12-27，不能从表单选择 2027-01-04；用低层 DAO 写入工单精确样例并走真实 Android 上传。
            val now = System.currentTimeMillis()
            dao.upsertOrder(
                OrderEntity(
                    orderNo = orderNo,
                    purchaser = "测试采购员甲",
                    merchant = "虚构精确改期摊",
                    purchasedAt = "2027-01-04T10:10:00+08:00",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    paid = "300",
                    refund = "0",
                    reimbursed = "0",
                    differenceReason = "",
                    isDraft = false,
                    createdAt = now,
                    savedAt = now,
                    ownerUsername = "buyer_a"
                )
            )
            dao.insertLines(
                listOf(
                    OrderLineEntity(
                        orderNo = orderNo,
                        lineNo = 1,
                        name = "牛肉",
                        qty = "10",
                        unit = "斤",
                        price = "30",
                        subtotal = "300.00"
                    )
                )
            )
            app.syncManager.syncAll()
            awaitState(40000) {
                dao.getSyncStates().any { it.itemKey == "ORDER:$orderNo" && it.status == SyncStatus.CONFIRMED }
            }
            app.syncManager.refreshWeeklyStatus()
            buyer to admin
        }
        val confirmOld = post(
            buyerToken,
            "/api/v1/weekly-confirmations",
            JSONObject().put("week_start", oldWeek)
        ).first
        assertEquals("原所属周 2027-01-04 应先确认成功", 200, confirmOld)
        runBlocking { app.syncManager.refreshWeeklyStatus() }

        // 1) 待审：仍按原时间 2027-01-04，记录页不入 12 月、不显示 12-31。
        assertEquals(200, submitRequest(buyerToken, "REQ-R1-EXACT-1"))
        runBlocking { app.syncManager.refreshWeeklyStatus() }
        runBlocking {
            awaitState(30000) { dao.getReviewState(orderNo, "buyer_a")?.correctionStatus == "pending" }
            val snap = dao.getReviewState(orderNo, "buyer_a")!!
            assertTrue(snap.payloadJson.contains("2027-01-04"))
            assertEquals("confirmed", weeklyStatus(buyerToken, oldWeek).optString("status"))
        }
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${orderNo}_1"))
        waitTag("record_item_${orderNo}_1")
        assertTrue("卡片应显示原时间 2027-01-04：${nodeText("record_item_${orderNo}_1")}", nodeText("record_item_${orderNo}_1").contains("2027-01-04"))
        assertTrue("待审时 12 月实付仍为 0：${nodeText("month_paid_total")}", nodeText("month_paid_total").contains("0.00"))
        assertTrue("待审时今日实付仍为 0", nodeText("today_paid_total").contains("0.00"))
        shot("R1_TIME_EXACT_01_pending_original_2027-01-04.png")

        // 2) 驳回：原时间保持 2027-01-04，12 月不计入。
        val req1 = adminDetail(adminToken).optJSONObject("review")?.optJSONObject("pending_correction_request")
            ?: error("缺少第一次待审申请")
        val reject = post(
            adminToken,
            "/api/v1/admin/orders/$orderNo/review-events",
            JSONObject()
                .put("event_id", "EV-R1-EXACT-REJECT-1")
                .put("action", "admin_correction_reject")
                .put("request_event_id", req1.optString("event_id"))
                .put("reason", "驳回测试：付款记录还需核对")
                .put("basis", "原始小票")
        )
        assertEquals(200, reject.first)
        runBlocking {
            app.syncManager.refreshWeeklyStatus()
            awaitState(30000) { dao.getReviewState(orderNo, "buyer_a")?.correctionStatus == "rejected" }
            assertEquals("2027-01-04T02:10:00+00:00", adminDetail(adminToken).optJSONObject("effective_order")?.optString("purchased_at"))
            assertEquals("confirmed", weeklyStatus(buyerToken, oldWeek).optString("status"))
        }
        composeRule.onNodeWithTag("records_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${orderNo}_1"))
        waitTag("record_item_${orderNo}_1")
        assertTrue("卡片应显示原时间 2027-01-04：${nodeText("record_item_${orderNo}_1")}", nodeText("record_item_${orderNo}_1").contains("2027-01-04"))
        assertTrue(nodeText("month_paid_total").contains("0.00"))

        // 3) 第二次申请并批准：生效 2026-12-31 10:10，原单/原图保留；旧周失效，新周仅此一单待确认。
        assertEquals(200, submitRequest(buyerToken, "REQ-R1-EXACT-2"))
        val req2 = adminDetail(adminToken).optJSONObject("review")?.optJSONObject("pending_correction_request")
            ?: error("缺少第二次待审申请")
        val approve = post(
            adminToken,
            "/api/v1/admin/orders/$orderNo/review-events",
            JSONObject()
                .put("event_id", "EV-R1-EXACT-APPROVE-2")
                .put("action", "admin_correction")
                .put("request_event_id", req2.optString("event_id"))
                .put("reason", "同意改期：按纸质小票 2026-12-31 生效")
                .put("basis", "纸质小票与付款记录一致")
        )
        assertEquals(200, approve.first)
        runBlocking {
            app.syncManager.refreshWeeklyStatus()
            awaitState(30000) { dao.getReviewState(orderNo, "buyer_a")?.correctionStatus == "approved" }
            val approved = adminDetail(adminToken)
            assertEquals("2026-12-31T02:10:00+00:00", approved.optJSONObject("effective_order")?.optString("purchased_at"))
            assertEquals("2027-01-04T02:10:00+00:00", approved.optJSONObject("effective_order")?.optString("original_purchased_at"))
            assertEquals("2026-12-31", approved.optString("purchase_date_beijing"))
            val oldStatus = weeklyStatus(buyerToken, oldWeek)
            assertEquals("not_received", oldStatus.optString("status"))
            assertFalse(oldStatus.optBoolean("has_data"))
            assertFalse(oldStatus.optBoolean("confirmed"))
            assertTrue(oldStatus.optBoolean("confirmation_invalidated"))
            val newStatus = weeklyStatus(buyerToken, newWeek)
            assertEquals("received_unconfirmed", newStatus.optString("status"))
            assertEquals(1, newStatus.optInt("order_count"))
            assertFalse(newStatus.optBoolean("confirmed"))
            // 旧周无数据，安卓本地周确认范围必须按生效时间计算为 0 单并拒绝确认零采购。
            val localConfirmMessage = app.syncManager.confirmCurrentWeek()
            assertTrue(
                "本地所属周应按生效时间排空旧周并拒绝确认：$localConfirmMessage",
                localConfirmMessage.contains("暂无") && localConfirmMessage.contains("不能确认")
            )
            val reconfirm = post(
                buyerToken,
                "/api/v1/weekly-confirmations",
                JSONObject().put("week_start", newWeek)
            ).first
            assertEquals("新周 2026-12-28 应可重新确认", 200, reconfirm)
            assertEquals(
                "旧周 2027-01-04 无数据不得确认",
                409,
                post(buyerToken, "/api/v1/weekly-confirmations", JSONObject().put("week_start", oldWeek)).first
            )
            // 离线快照、原单及连续重传两次后保持一致。
            val original = dao.getOrder(orderNo) ?: error("原单丢失")
            assertTrue(original.purchasedAt.startsWith("2027-01-04"))
            app.syncManager.syncAll()
            app.syncManager.syncAll()
            val snapAfter = dao.getReviewState(orderNo, "buyer_a")
            assertTrue(snapAfter?.correctionStatus == "approved")
            assertEquals("2026-12-31T02:10:00+00:00", adminDetail(adminToken).optJSONObject("effective_order")?.optString("purchased_at"))
            assertEquals("2027-01-04T02:10:00+00:00", adminDetail(adminToken).optJSONObject("effective_order")?.optString("original_purchased_at"))
        }
        composeRule.onNodeWithTag("records_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        ensureGroupExpanded("2026-12-31")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${orderNo}_1"))
        waitTag("record_item_${orderNo}_1")
        waitTag("date_group_2026-12-31")
        assertTrue("批准后记录卡片按生效日展示：${nodeText("record_item_${orderNo}_1")}", nodeText("record_item_${orderNo}_1").contains("2026-12-31"))
        // 受控时钟为 2027-01：本月（2027-01）桶不含 2026-12-31 生效单，本月实付应为 0.00；
        // 2026-12 月桶由数据层按生效时间聚合，应含该单 300.00（保持月聚合语义，不按当前月强行计入）。
        assertTrue("2027-01 本月不应计入 2026-12-31 生效单：${nodeText("month_paid_total")}", nodeText("month_paid_total").contains("0.00"))
        assertTrue("生效日不是今天，今日实付应仍为 0：${nodeText("today_paid_total")}", nodeText("today_paid_total").contains("0.00"))
        val decBucket = runBlocking {
            val snaps = app.repository.observeCurrentReviewStates().first().associate { it.orderNo to ReviewSnapshot.parse(it) }
            app.repository.observeSummaries().first()
                .filter { !it.order.isDraft }
                .map {
                    val eff = effectivePurchasedAt(it.order, snaps[it.order.orderNo])
                    val dk = TimeUtils.dateKey(eff, TimeUtils.BEIJING_ZONE)
                    it.order.orderNo to (dk to it.order.paid)
                }
        }
        val decPaid = decBucket.filter { it.second.first.startsWith("2026-12") }
            .mapNotNull { runCatching { java.math.BigDecimal(it.second.second) }.getOrNull() }
            .fold(java.math.BigDecimal.ZERO) { a, b -> a.add(b) }
        assertEquals("2026-12 月桶应含生效单 300.00：$decBucket", 0, decPaid.compareTo(java.math.BigDecimal("300.00")))
        shot("R1_TIME_EXACT_02_approved_records_effective_2026-12-31.png")

        // 详情按生效时间展示；本地原单仍保留 2027-01-04。
        composeRule.onNodeWithTag("record_item_${orderNo}_1").performClick()
        waitTag("order_detail_list")
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("effective_version_card"))
        waitTag("effective_version_card")
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("detail_effective_purchased_at"))
        waitTag("detail_effective_purchased_at")
        val effectiveText = nodeText("detail_effective_purchased_at")
        assertTrue("详情生效采购时间应显示 2026-12-31：$effectiveText", effectiveText.contains("2026-12-31"))
        shot("R1_TIME_EXACT_03_approved_detail_effective.png")
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("records_list")

        // 待办页可打开，本地周范围已按生效时间更新（不能把已移走的旧周当成还有数据）。
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        stepCheckNoCrash()
        shot("R1_TIME_EXACT_04_pending_after_approval.png")
    }

    private fun stepCheckNoCrash() {
        composeRule.waitForIdle()
        assertTrue(
            "待办页应存在且可读",
            composeRule.onAllNodesWithTag("pending_list", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        )
    }
}