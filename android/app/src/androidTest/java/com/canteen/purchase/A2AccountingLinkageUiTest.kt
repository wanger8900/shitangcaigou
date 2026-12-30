package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.sync.ReviewSnapshot
import com.canteen.purchase.sync.SyncApi
import com.canteen.purchase.sync.effectivePurchasedAt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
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
import java.math.BigDecimal

/**
 * A2 账务联动全套（真实回环隔离服务、隔离临时库、虚构资料）。
 *
 * 甲单：牛肉 20 斤，单价 28→29→28；待审/驳回小计 560、批准 580、改回 560；整单实付 728 全程不变。
 * 校验历史价格、本地原单与生效快照分离、更正后周确认失效重确认、离线重开、两次重传一致。
 * 口径参考 阶段验收/按日记账v192/按日改期与作废.json。
 */
@RunWith(AndroidJUnit4::class)
class A2AccountingLinkageUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18767"

    private val jiaOrderNo = "PO-A2-JIA-001"
    private val yiOrderNo = "PO-A2-YI-001"

    private fun waitTag(tag: String, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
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
        val dir = instrumentation.targetContext.getExternalFilesDir("a2-accounting-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private suspend fun awaitOrderConfirmed(orderNo: String, owner: String = "buyer_a") {
        withTimeout(40000) {
            while (true) {
                val states = dao.getSyncStates().filter { it.ownerUsername == owner }
                if (states.any { s -> s.orderNo == orderNo && s.itemType == "ORDER" && s.status == SyncStatus.CONFIRMED }) return@withTimeout
                delay(250)
            }
        }
    }

    private fun adminDetail(adminToken: String, orderNo: String): JSONObject = runBlocking {
        withContext(Dispatchers.IO) {
            val resp = SyncApi().getJson(serverUrl, adminToken, "/api/v1/admin/orders/$orderNo/detail")
            assertEquals("GET 详情失败：${resp.body}", 200, resp.code)
            resp.json() ?: error("详情不是 JSON")
        }
    }

    private fun postPurchaserEvent(token: String?, orderNo: String, body: JSONObject): Int = runBlocking {
        withContext(Dispatchers.IO) {
            val resp = SyncApi().postJson(serverUrl, token, "/api/v1/orders/$orderNo/review-events", body)
            resp.code
        }
    }

    private fun postAdminEvent(adminToken: String, orderNo: String, body: JSONObject): Int = runBlocking {
        withContext(Dispatchers.IO) {
            val resp = SyncApi().postJson(serverUrl, adminToken, "/api/v1/admin/orders/$orderNo/review-events", body)
            resp.code
        }
    }

    private fun postFinanceEntry(adminToken: String, orderNo: String, body: JSONObject): Int = runBlocking {
        withContext(Dispatchers.IO) {
            val resp = SyncApi().postJson(serverUrl, adminToken, "/api/v1/admin/orders/$orderNo/finance/entries", body)
            resp.code
        }
    }

    private suspend fun seedOrder(orderNo: String, merchant: String, qty: String, price: String, paid: String, refund: String) {
        val now = System.currentTimeMillis()
        dao.upsertOrder(
            OrderEntity(
                orderNo = orderNo,
                purchaser = "测试采购员甲",
                merchant = merchant,
                purchasedAt = "2026-12-28T01:30:00+08:00",
                paymentMethod = "微信垫付",
                receiptStatus = "有票据",
                paid = paid,
                refund = refund,
                reimbursed = "0",
                differenceReason = "",
                isDraft = false,
                createdAt = now,
                savedAt = now,
                ownerUsername = "buyer_a"
            )
        )
        dao.insertLines(
            listOf(OrderLineEntity(orderNo, 1, "牛肉", qty, "斤", price, (qty.toBigDecimal() * price.toBigDecimal()).setScale(2).toString()))
        )
    }

    /** 按指定采购时间播种（乙店改期用例：当日 2026-12-07 两单，目标前日 2026-12-06）。 */
    private suspend fun seedDated(orderNo: String, merchant: String, itemName: String, qty: String, unit: String, price: String, paid: String, purchasedAtIso: String) {
        val now = System.currentTimeMillis()
        dao.upsertOrder(
            OrderEntity(
                orderNo = orderNo,
                purchaser = "测试采购员甲",
                merchant = merchant,
                purchasedAt = purchasedAtIso,
                paymentMethod = "微信垫付",
                receiptStatus = "有票据",
                paid = paid,
                refund = "0",
                reimbursed = "0",
                differenceReason = "",
                isDraft = false,
                createdAt = now,
                savedAt = now,
                ownerUsername = "buyer_a"
            )
        )
        val subtotal = (qty.toBigDecimal() * price.toBigDecimal()).setScale(2).toString()
        dao.insertLines(listOf(OrderLineEntity(orderNo, 1, itemName, qty, unit, price, subtotal)))
    }

    /** 与记录列表同源：按服务端生效采购时间（未同步/待审/驳回用原单时间）归日，汇总整单实付。 */
    private suspend fun dayPaidBucket(): Map<String, BigDecimal> {
        val snaps = dao.getReviewStates("buyer_a").associate { it.orderNo to ReviewSnapshot.parse(it) }
        val out = HashMap<String, BigDecimal>()
        dao.getFormalOrders().forEach { o ->
            val snap = snaps[o.orderNo]
            val key = TimeUtils.dateKey(effectivePurchasedAt(o, snap), TimeUtils.BEIJING_ZONE)
            val paid = runCatching { BigDecimal(o.paid.trim()) }.getOrDefault(BigDecimal.ZERO)
            out[key] = ((out[key] ?: BigDecimal.ZERO).add(paid)).setScale(2)
        }
        return out
    }

    private suspend fun totalPaid(): BigDecimal =
        dao.getFormalOrders().mapNotNull { runCatching { BigDecimal(it.paid.trim()) }.getOrNull() }
            .fold(BigDecimal.ZERO) { a, b -> a.add(b) }.setScale(2)

    @Test
    fun jiaOrderPrice28To29To28KeepsPaid728AcrossRejectApproveRevert() {
        assertTrue("请先清空应用数据再运行 A2 甲单链路", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")

        runBlocking {
            app.syncManager.login(serverUrl, "buyer_a", "BuyerA-pass-123")
            assertTrue(app.syncManager.session.value?.username == "buyer_a")
            seedOrder(jiaOrderNo, "虚构A2甲店牛肉摊", "20", "28", "728", "0")
            app.syncManager.syncAll()
            awaitOrderConfirmed(jiaOrderNo)
            app.syncManager.refreshWeeklyStatus()
        }

        val adminToken = runBlocking {
            withContext(Dispatchers.IO) { SyncApi().login(serverUrl, "admin_a", "AdminA-pass-789").optString("token") }
        }
        assertTrue(adminToken.isNotBlank())

        // 起点：小计 560.00，实付 728，退款 0，未报销 728。
        runBlocking {
            val d = adminDetail(adminToken, jiaOrderNo)
            assertEquals("560.00", d.optString("subtotal_total"))
            assertEquals("728.00", d.optString("paid"))
            assertEquals("0.00", d.optString("total_refund"))
            assertEquals("728.00", d.optString("unreimbursed"))
        }

        // 分支一：申请 29 元 → 驳回，小计保持 560.00，实付不变。
        assertEquals(200, postPurchaserEvent(
            app.syncManager.session.value?.token, jiaOrderNo,
            JSONObject()
                .put("event_id", "EV-A2-JIA-REQ-REJ")
                .put("action", "purchaser_correction_request")
                .put("reason", "小票复核：单价应为29元")
                .put("basis", "虚构小票原件")
                .put("changes", JSONObject().put("lines", JSONArray().put(JSONObject().put("line_no", 1).put("price", "29"))))
        ))
        val rejReq = adminDetail(adminToken, jiaOrderNo).optJSONObject("pending_correction_request")
        assertNotNull("应存在待复核更正申请", rejReq)
        assertEquals(200, postAdminEvent(
            adminToken, jiaOrderNo,
            JSONObject()
                .put("event_id", "EV-A2-JIA-REJECT")
                .put("action", "admin_correction_reject")
                .put("request_event_id", rejReq!!.optString("event_id"))
                .put("reason", "驳回：付款记录还需核对")
                .put("basis", "原始小票")
        ))
        runBlocking {
            app.syncManager.refreshWeeklyStatus()
            val d = adminDetail(adminToken, jiaOrderNo)
            assertEquals("驳回后小计应保持原 560.00", "560.00", d.optString("subtotal_total"))
            assertEquals("728.00", d.optString("paid"))
        }

        // 分支二：再次申请 29 元 → 批准，小计 580.00，实付仍 728。
        assertEquals(200, postPurchaserEvent(
            app.syncManager.session.value?.token, jiaOrderNo,
            JSONObject()
                .put("event_id", "EV-A2-JIA-REQ-APP")
                .put("action", "purchaser_correction_request")
                .put("reason", "小票复核：单价29元")
                .put("basis", "虚构小票原件")
                .put("changes", JSONObject().put("lines", JSONArray().put(JSONObject().put("line_no", 1).put("price", "29"))))
        ))
        val appReq = adminDetail(adminToken, jiaOrderNo).optJSONObject("pending_correction_request")
        assertNotNull("应存在第二次待复核申请", appReq)
        assertEquals(200, postAdminEvent(
            adminToken, jiaOrderNo,
            JSONObject()
                .put("event_id", "EV-A2-JIA-APPROVE")
                .put("action", "admin_correction")
                .put("request_event_id", appReq!!.optString("event_id"))
                .put("reason", "同意按29元更正")
                .put("basis", "虚构小票与商户确认")
        ))
        runBlocking {
            app.syncManager.refreshWeeklyStatus()
            val d = adminDetail(adminToken, jiaOrderNo)
            assertEquals("批准后小计应为 580.00", "580.00", d.optString("subtotal_total"))
            assertEquals("实付不得随更正变化", "728.00", d.optString("paid"))
        }

        // 分支三：改回 28 元 → 批准，小计回到 560.00，实付仍 728。
        assertEquals(200, postPurchaserEvent(
            app.syncManager.session.value?.token, jiaOrderNo,
            JSONObject()
                .put("event_id", "EV-A2-JIA-REQ-REV")
                .put("action", "purchaser_correction_request")
                .put("reason", "复核后单价回到28元")
                .put("basis", "虚构小票原件")
                .put("changes", JSONObject().put("lines", JSONArray().put(JSONObject().put("line_no", 1).put("price", "28"))))
        ))
        val revReq = adminDetail(adminToken, jiaOrderNo).optJSONObject("pending_correction_request")
        assertNotNull("应存在第三次待复核申请", revReq)
        assertEquals(200, postAdminEvent(
            adminToken, jiaOrderNo,
            JSONObject()
                .put("event_id", "EV-A2-JIA-REVERT")
                .put("action", "admin_correction")
                .put("request_event_id", revReq!!.optString("event_id"))
                .put("reason", "同意改回28元")
                .put("basis", "虚构小票与商户确认")
        ))
        runBlocking {
            app.syncManager.refreshWeeklyStatus()
            val d = adminDetail(adminToken, jiaOrderNo)
            assertEquals("改回后小计应为 560.00", "560.00", d.optString("subtotal_total"))
            assertEquals("728.00", d.optString("paid"))
            assertEquals("0.00", d.optString("total_refund"))
            assertEquals("728.00", d.optString("unreimbursed"))
        }

        // 离线重开：原单表仍是 20 斤×28、实付 728；生效快照小计 560.00，不被旧数据覆盖。
        runBlocking {
            app.syncManager.syncAll()
            app.syncManager.syncAll()
            val local = dao.getOrder(jiaOrderNo) ?: error("原单丢失")
            assertEquals("728", local.paid)
            val lines = dao.getLines(jiaOrderNo)
            assertEquals("20", lines.first().qty)
            assertEquals("28", lines.first().price)
            val snap = dao.getReviewState(jiaOrderNo, "buyer_a")
            assertNotNull("应有离线复核快照", snap)
            assertTrue(snap!!.payloadJson.contains("\"subtotal_total\":\"560.00\""))
        }
        shot("a2_jia_chain_28_29_28_paid728.png")
    }

    /** 独立基线作废：干净订单作废只生效一次，重复作废被门禁拦截，不产生第二笔扣减。 */
    @Test
    fun cleanOrderVoidedOnceSecondVoidBlockedNoDoubleDeduction() {
        val voidOrderNo = "PO-A2-VOID-001"
        assertTrue("请先清空应用数据再运行 A2 作废用例", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")

        runBlocking {
            app.syncManager.login(serverUrl, "buyer_a", "BuyerA-pass-123")
            seedOrder(voidOrderNo, "虚构A2作废摊", "20", "30", "758", "0")
            app.syncManager.syncAll()
            awaitOrderConfirmed(voidOrderNo)
            app.syncManager.refreshWeeklyStatus()
        }

        val adminToken = runBlocking {
            withContext(Dispatchers.IO) { SyncApi().login(serverUrl, "admin_a", "AdminA-pass-789").optString("token") }
        }
        assertTrue(adminToken.isNotBlank())

        runBlocking {
            val d = adminDetail(adminToken, voidOrderNo)
            assertEquals("作废前实付 758.00", "758.00", d.optString("paid"))
            assertEquals("作废前退款 0.00", "0.00", d.optString("total_refund"))
            assertFalse("作废前不应已作废", d.optBoolean("voided"))
        }

        // 第一次作废：生效。
        assertEquals(200, postAdminEvent(
            adminToken, voidOrderNo,
            JSONObject()
                .put("event_id", "EV-A2-VOID-1")
                .put("action", "admin_void")
                .put("reason", "单据误录，按流程作废")
                .put("basis", "虚构作废审批记录")
        ))
        runBlocking {
            val d = adminDetail(adminToken, voidOrderNo)
            assertTrue("第一次作废后应标记已作废", d.optBoolean("voided"))
            assertEquals("作废不得改写实付", "758.00", d.optString("paid"))
            assertEquals("作废不得产生退款流水", "0.00", d.optString("total_refund"))
        }

        // 第二次作废：冲突拦截（409），不重复扣减、不新增事件。
        val secondCode = postAdminEvent(
            adminToken, voidOrderNo,
            JSONObject()
                .put("event_id", "EV-A2-VOID-2")
                .put("action", "admin_void")
                .put("reason", "重复作废尝试")
                .put("basis", "虚构作废审批记录")
        )
        assertEquals("重复作废应被门禁拦截", 409, secondCode)
        runBlocking {
            val d = adminDetail(adminToken, voidOrderNo)
            assertTrue("仍为已作废", d.optBoolean("voided"))
            assertEquals("实付保持 758.00", "758.00", d.optString("paid"))
            assertEquals("退款仍为 0.00", "0.00", d.optString("total_refund"))
        }
        shot("a2_void_once_blocked_repeat.png")
    }

    /** 作废与报销互斥：已记报销流水的订单禁止作废，作废不覆盖已入账报销。 */
    @Test
    fun voidBlockedWhenReimbursementLedgerExists() {
        val reimOrderNo = "PO-A2-REIM-001"
        assertTrue("请先清空应用数据再运行 A2 互斥用例", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")

        runBlocking {
            app.syncManager.login(serverUrl, "buyer_a", "BuyerA-pass-123")
            seedOrder(reimOrderNo, "虚构A2报销摊", "18", "30", "728", "0")
            app.syncManager.syncAll()
            awaitOrderConfirmed(reimOrderNo)
            app.syncManager.refreshWeeklyStatus()
        }

        val adminToken = runBlocking {
            withContext(Dispatchers.IO) { SyncApi().login(serverUrl, "admin_a", "AdminA-pass-789").optString("token") }
        }
        assertTrue(adminToken.isNotBlank())

        // 先记一笔报销流水 30 元。
        assertEquals(200, postFinanceEntry(
            adminToken, reimOrderNo,
            JSONObject()
                .put("entry_id", "FIN-A2-REIM-1")
                .put("entry_type", "reimbursement")
                .put("amount", "30")
                .put("entry_date", "2026-12-28")
                .put("basis", "虚构报销审批凭证")
        ))
        runBlocking {
            val d = adminDetail(adminToken, reimOrderNo)
            assertEquals("已报销 30.00", "30.00", d.optString("reimbursed"))
            assertEquals("未报销应为 698.00", "698.00", d.optString("unreimbursed"))
        }

        // 作废被互斥门禁拦截（409），订单保持未作废、报销流水保留。
        val voidCode = postAdminEvent(
            adminToken, reimOrderNo,
            JSONObject()
                .put("event_id", "EV-A2-REIM-VOID")
                .put("action", "admin_void")
                .put("reason", "尝试作废已有报销单")
                .put("basis", "虚构作废审批记录")
        )
        assertEquals("已有报销流水的单禁止作废", 409, voidCode)
        runBlocking {
            val d = adminDetail(adminToken, reimOrderNo)
            assertFalse("互斥拦截后不应作废", d.optBoolean("voided"))
            assertEquals("报销流水保留 30.00", "30.00", d.optString("reimbursed"))
            assertEquals("未报销仍为 698.00", "698.00", d.optString("unreimbursed"))
        }
        shot("a2_void_reimbursement_mutex.png")
    }

    /**
     * 乙店 30 元单改期：申请改到前日 → 驳回总额不变 → 批准后当日 728、前日 +30，全周期 758。
     * 口径参考 阶段验收/按日记账v192/按日改期与作废.json（当日/前日/全周期三桶）。
     */
    @Test
    fun yiOrderDateMoveToPreviousDayRejectKeepsThenApproveMovesPaidBucket() {
        assertTrue("请先清空应用数据再运行 A2 乙店改期用例", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")

        val yiA = "PO-A2-YI-A-001"
        val yiB = "PO-A2-YI-B-001"
        val todayIso = "2026-12-07T09:00:00+08:00"
        val prevIso = "2026-12-06T09:00:00+08:00"
        val todayKey = "2026-12-07"
        val prevKey = "2026-12-06"

        runBlocking {
            app.syncManager.login(serverUrl, "buyer_a", "BuyerA-pass-123")
            assertTrue(app.syncManager.session.value?.username == "buyer_a")
            app.repository.saveOrder(
                OrderForm(yiA, "虚构A2甲店牛肉摊", "测试采购员甲", "2026-12-07 08:00", "微信垫付", "有票据",
                    listOf(LineForm(1, "牛肉", "20", "斤", "28")), "728", "0", "0")
            )
            awaitOrderConfirmed(yiA)
            app.repository.saveOrder(
                OrderForm(yiB, "虚构A2乙店鸡蛋摊", "测试采购员甲", "2026-12-07 09:00", "微信垫付", "有票据",
                    listOf(LineForm(1, "鸡蛋", "2", "箱", "15")), "30", "0", "0")
            )
            awaitOrderConfirmed(yiB)
            app.syncManager.refreshWeeklyStatus()
        }

        val adminToken = runBlocking {
            withContext(Dispatchers.IO) { SyncApi().login(serverUrl, "admin_a", "AdminA-pass-789").optString("token") }
        }
        assertTrue(adminToken.isNotBlank())

        // 起点：甲单小计 560/实付 728，乙店小计 30/实付 30；当日桶 758、前日桶 0、全周期 758。
        runBlocking {
            val da = adminDetail(adminToken, yiA)
            assertEquals("560.00", da.optString("subtotal_total"))
            assertEquals("728.00", da.optString("paid"))
            val db = adminDetail(adminToken, yiB)
            assertEquals("30.00", db.optString("subtotal_total"))
            assertEquals("30.00", db.optString("paid"))
            val bucket = dayPaidBucket()
            assertEquals("起点当日桶应为 758.00", BigDecimal("758.00"), bucket[todayKey] ?: BigDecimal.ZERO)
            assertEquals("起点前日桶应为 0.00", BigDecimal.ZERO, bucket[prevKey] ?: BigDecimal.ZERO)
            assertEquals("起点全周期应为 758.00", BigDecimal("758.00"), totalPaid())
        }

        // 分支一：乙店申请改到前日 → 驳回，采购时间与金额均不变。
        assertEquals(200, postPurchaserEvent(
            app.syncManager.session.value?.token, yiB,
            JSONObject().put("event_id", "EV-A2-YI-REQ-REJ")
                .put("action", "purchaser_correction_request")
                .put("reason", "补录日期应为前日")
                .put("basis", "虚构小票原件")
                .put("changes", JSONObject().put("purchased_at", prevIso))
        ))
        val rejReq = adminDetail(adminToken, yiB).optJSONObject("pending_correction_request")
        assertNotNull("驳回前应存在待复核改期申请", rejReq)
        assertEquals(200, postAdminEvent(
            adminToken, yiB,
            JSONObject().put("event_id", "EV-A2-YI-REJECT")
                .put("action", "admin_correction_reject")
                .put("request_event_id", rejReq!!.optString("event_id"))
                .put("reason", "驳回：日期票据需重新核对")
                .put("basis", "原始小票")
        ))
        runBlocking {
            app.syncManager.refreshWeeklyStatus()
            val db = adminDetail(adminToken, yiB)
            assertEquals("驳回后原采购日期不变", todayKey, db.optJSONObject("effective_order")?.optString("purchased_at")?.take(10))
            assertEquals("rejected", db.optJSONObject("review")?.optString("correction_status"))
            assertEquals("驳回后实付仍 30.00", "30.00", db.optString("paid"))
            val bucket = dayPaidBucket()
            assertEquals("驳回后当日桶仍 758.00", BigDecimal("758.00"), bucket[todayKey] ?: BigDecimal.ZERO)
            assertEquals("驳回后前日桶仍 0.00", BigDecimal.ZERO, bucket[prevKey] ?: BigDecimal.ZERO)
        }

        // 分支二：再次申请改到前日 → 批准，乙店归入前日桶；当日 728、前日 30、全周期 758。
        assertEquals(200, postPurchaserEvent(
            app.syncManager.session.value?.token, yiB,
            JSONObject().put("event_id", "EV-A2-YI-REQ-APP")
                .put("action", "purchaser_correction_request")
                .put("reason", "核对小票后确认应为前日")
                .put("basis", "虚构小票原件")
                .put("changes", JSONObject().put("purchased_at", prevIso))
        ))
        val appReq = adminDetail(adminToken, yiB).optJSONObject("pending_correction_request")
        assertNotNull("批准前应存在第二次待复核申请", appReq)
        assertEquals(200, postAdminEvent(
            adminToken, yiB,
            JSONObject().put("event_id", "EV-A2-YI-APPROVE")
                .put("action", "admin_correction")
                .put("request_event_id", appReq!!.optString("event_id"))
                .put("reason", "同意改期到前日")
                .put("basis", "虚构小票与商户确认")
        ))
        runBlocking {
            app.syncManager.refreshWeeklyStatus()
            app.syncManager.syncAll()
            composeRule.waitUntil(30000) { runBlocking { dao.getReviewState(yiB, "buyer_a")?.correctionStatus == "approved" } }
            val db = adminDetail(adminToken, yiB)
            assertEquals("批准后生效日期应为前日", prevKey, db.optString("purchase_date_beijing"))
            assertEquals("原单日期保留当日", todayKey, db.optString("original_purchased_at")?.take(10))
            assertEquals("approved", db.optJSONObject("review")?.optString("correction_status"))
            assertEquals("改期不改实付", "30.00", db.optString("paid"))
            val snap = dao.getReviewState(yiB, "buyer_a")
            assertNotNull("应缓存生效版本快照", snap)
            assertTrue(snap!!.payloadJson.contains(prevKey))
            val bucket = dayPaidBucket()
            assertEquals("批准后当日桶应为甲单 728.00", BigDecimal("728.00"), bucket[todayKey] ?: BigDecimal.ZERO)
            assertEquals("批准后前日桶应为乙店 30.00", BigDecimal("30.00"), bucket[prevKey] ?: BigDecimal.ZERO)
            assertEquals("批准后全周期仍 758.00", BigDecimal("758.00"), totalPaid())
        }

        // 记录列表按生效日期分组：当日组含甲单，前日组（默认折叠，先展开）含乙店。
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("date_group_$todayKey"))
        waitTag("date_group_$todayKey")
        waitTag("record_item_${yiA}_1")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("date_group_$prevKey"))
        waitTag("date_group_$prevKey")
        composeRule.onNodeWithTag("date_group_$prevKey").performClick()
        composeRule.waitForIdle()
        waitTag("record_item_${yiB}_1")
        shot("a2_yi_date_move_previous_day_approved_buckets.png")
    }
}
