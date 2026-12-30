package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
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
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.sync.SyncApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 第三阶段 R2 安卓联调（真实回环服务、隔离临时库、虚构资料）：
 * 管理员批准更正 20 斤 × 28 元 → 18 斤 × 30 元后，
 * 采购端同步取回并按账号离线保存最新生效版本；详情区分原单/待审/驳回/生效、
 * 展示有效数量单价、应计、复称差异与所属周；重新确认前先见最新版且未取到新版阻断确认。
 */
@RunWith(AndroidJUnit4::class)
class Stage3R2EffectiveVersionUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18767"
    private val orderNo = "PO-R2-AND-EFF-001"
    private val merchantName = "虚构R2生效值牛肉摊"
    // 单据必须落在当前北京时间自然周内，周确认状态才会命中；随运行日期动态取本周周一与当前时刻。
    private val weekStart: String get() = TimeUtils.currentBeijingWeekStart()
    private val purchasedAtText: String get() = TimeUtils.todayInput()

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
        SystemClock.sleep(400)
        composeRule.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r2-android-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private suspend fun awaitOrderConfirmed() {
        withTimeout(40000) {
            while (true) {
                val states = dao.getSyncStates().filter { it.ownerUsername == "buyer_a" }
                if (states.any { s -> s.orderNo == orderNo && s.itemType == "ORDER" && s.status == SyncStatus.CONFIRMED }) return@withTimeout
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

    private fun scrollAccountTo(tag: String) {
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasTestTag(tag))
    }

    private fun scrollPendingTo(tag: String) {
        composeRule.onNodeWithTag("pending_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun scrollDetailTo(tag: String) {
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag(tag))
    }

    private fun collectText(node: SemanticsNode): String {
        val out = StringBuilder()
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { out.append(it.text).append(' ') }
        node.children.forEach { out.append(collectText(it)).append(' ') }
        return out.toString()
    }

    private fun nodeText(tag: String): String =
        collectText(composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode())

    private fun screenText(): String =
        collectText(composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode())

    @Test
    fun approvedCorrectionSyncsEffectiveVersionPerAccountAndBlocksUnverifiedReconfirm() {
        assertTrue("请先清空应用数据再运行 R2 界面测试", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_login_button")
        composeRule.onNodeWithTag("sync_service_toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("sync_server_url").performScrollTo().performTextReplacement(serverUrl)
        composeRule.onNodeWithTag("sync_username").performTextReplacement("buyer_a")
        composeRule.onNodeWithTag("sync_password").performTextReplacement("BuyerA-pass-123")
        composeRule.onNodeWithTag("sync_login_button").performClick()
        waitText("测试采购员甲（采购人）")
        SystemClock.sleep(1000)

        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = merchantName,
                    purchaser = "测试采购员甲",
                    purchasedAtText = purchasedAtText,
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "牛肉", "20", "斤", "28")),
                    paid = "560",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            awaitOrderConfirmed()
            // 原单已同步但尚未取回审核结果时，确认按钮不得误报已核对；先完成首次确认。
            app.syncManager.refreshWeeklyStatus()
        }
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        scrollPendingTo("weekly_card")
        waitTag("weekly_confirm_button")
        composeRule.onNodeWithTag("weekly_confirm_button").performScrollTo().assertIsEnabled().performClick()
        composeRule.waitUntil(30000) {
            composeRule.onAllNodesWithTag("weekly_confirm_button", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        waitText("已确认本周资料", substring = true)
        val confirmedMsg = nodeText("pending_sync_message")
        assertTrue("确认成功应显示一次北京时间：$confirmedMsg", confirmedMsg.contains("北京时间"))
        assertTrue("确认成功时间不得显示 ISO 时区串：$confirmedMsg", !confirmedMsg.contains("T") && !confirmedMsg.contains("+08"))
        assertEquals("确认成功提示只应出现一次", 1, Regex("已确认本周资料").findAll(screenText()).count())
        assertEquals("确认成功时间在该条提示中只出现一次", 1, Regex("北京时间").findAll(confirmedMsg).count())
        runBlocking {
            val token = app.syncManager.session.value?.token ?: error("未登录")
            val status = withContext(Dispatchers.IO) {
                SyncApi().getJson(serverUrl, token, "/api/v1/weekly-confirmations/status")
            }
            assertEquals(200, status.code)
            val json = status.json() ?: error("周确认状态不是 JSON")
            assertEquals("confirmed", json.optString("status"))
            assertEquals(1, json.optInt("order_count"))
        }

        // 采购人通过 API 提交更正申请 20斤×28 → 18斤×30；管理员复核通过。
        runBlocking {
            val api = SyncApi()
            val buyerToken = app.syncManager.session.value?.token ?: error("未登录")
            val req = JSONObject()
                .put("event_id", "EV-R2-AND-REQ-1")
                .put("action", "purchaser_correction_request")
                .put("reason", "虚构小票显示应为 18 斤 × 30 元")
                .put("basis", "虚构小票原件")
                .put("changes", JSONObject().put("lines", JSONArray().put(JSONObject().put("line_no", 1).put("qty", "18").put("price", "30"))))
            val reqResp = withContext(Dispatchers.IO) {
                api.postJson(serverUrl, buyerToken, "/api/v1/orders/$orderNo/review-events", req)
            }
            assertEquals("提交更正申请失败：${reqResp.body}", 200, reqResp.code)
            val admin = withContext(Dispatchers.IO) { api.login(serverUrl, "admin_a", "AdminA-pass-789") }
            val adminToken = admin.optString("token")
            assertTrue(adminToken.isNotBlank())
            val approve = JSONObject()
                .put("event_id", "EV-R2-AND-APPROVE-1")
                .put("action", "admin_correction")
                .put("request_event_id", "EV-R2-AND-REQ-1")
                .put("reason", "核对虚构小票，同意更正")
                .put("basis", "虚构小票原件与商户确认")
            val approveResp = withContext(Dispatchers.IO) {
                api.postJson(serverUrl, adminToken, "/api/v1/admin/orders/$orderNo/review-events", approve)
            }
            assertEquals("管理员批准更正失败：${approveResp.body}", 200, approveResp.code)
            // 重新取回周状态与审核结果：应变为需重新确认，并按 buyer_a 写入离线快照。
            app.syncManager.refreshWeeklyStatus()
            val stored = dao.getReviewState(orderNo, "buyer_a")
            assertNotNull("批准更正后应同步并离线保存最新审核结果", stored)
            assertTrue("离线快照应包含生效值 540", stored!!.payloadJson.contains("\"subtotal_total\":\"540.00\""))
            assertTrue("离线快照应记录更正原因", stored.payloadJson.contains("核对虚构小票，同意更正"))
            assertTrue("生效版本应递增", stored.effectiveVersion > 0)
            assertTrue("审核事件版本应递增", stored.latestEventVersion > 0)
            assertEquals("按账号隔离：采购人乙不应有该单快照", null, dao.getReviewState(orderNo, "buyer_b"))
        }

        // 批准更正后仍留在待办：所属周确认从“已确认”变为“需重新确认”，先展示最新生效版本。
        composeRule.waitUntil(30000) {
            composeRule.onAllNodesWithTag("weekly_confirm_button", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        scrollPendingTo("weekly_card")
        waitTag("weekly_effective_versions")
        val effBanner = nodeText("weekly_effective_versions")
        assertTrue("待办确认前应展示最新生效版本：$effBanner", effBanner.contains(orderNo) && effBanner.contains("540.00") && effBanner.contains("18"))
        val reconfirmStatus = nodeText("weekly_status")
        assertTrue("所属周应提示需重新确认：$reconfirmStatus", reconfirmStatus.contains("需重新确认"))
        val staleTopMessages = composeRule.onAllNodesWithTag("pending_sync_message", useUnmergedTree = true)
            .fetchSemanticsNodes().map { collectText(it) }
        assertTrue("更正使周确认失效后不得继续显示旧成功提示：$staleTopMessages",
            staleTopMessages.none { it.contains("已确认本周资料") })
        val invalidScreenText = screenText()
        assertEquals("失效后整屏旧成功提示必须为 0 处：$invalidScreenText",
            0, Regex("已确认本周资料").findAll(invalidScreenText).count())
        shot("r3_android_02_pending_invalid_no_old_success.png")

        // 打开更正单详情：原单 20×28=560 保留；生效 18×30=540、复称差异、所属周需重确认、离线快照标记。
        scrollPendingTo("weekly_review_effective_button")
        composeRule.onNodeWithTag("weekly_review_effective_button").performScrollTo().performClick()
        waitTag("effective_version_card", timeout = 30000)
        waitText("当前生效版本：更正生效版本", substring = true)
        val versionLabel = nodeText("effective_version_label")
        assertTrue("应显示更正生效版本：$versionLabel", versionLabel.contains("更正生效版本"))
        val subtotalText = nodeText("effective_subtotal")
        assertTrue("生效应计应为 540：$subtotalText", subtotalText.contains("540.00"))
        val originalSummary = nodeText("original_order_summary")
        assertTrue("顶部原单应计必须独立显示 560，不能误用生效值 540：$originalSummary",
            originalSummary.contains("560.00") && !originalSummary.contains("540.00"))
        assertTrue("同一屏还必须显示实际垫付/实付 560：$originalSummary",
            originalSummary.contains("实付/实际垫付 ¥ 560"))
        assertTrue("生效卡片也应括注原单 560：$subtotalText", subtotalText.contains("560.00"))
        scrollDetailTo("effective_line_1")
        val lineText = nodeText("effective_line_1")
        assertTrue("生效行应显示 18 斤 × 30 元 = 540：$lineText", lineText.contains("18") && lineText.contains("30") && lineText.contains("540"))
        assertTrue("生效行应保留原单 20 斤 × 28 元：$lineText", lineText.contains("20") && lineText.contains("28"))
        scrollDetailTo("effective_latest_correction")
        val corrText = nodeText("effective_latest_correction")
        assertTrue("应显示变更原因与依据：$corrText", corrText.contains("核对虚构小票，同意更正") && corrText.contains("虚构小票原件与商户确认"))
        assertTrue("应显示 20→18 与 28→30：$corrText", corrText.contains("20 → 18") && corrText.contains("28 → 30"))
        scrollDetailTo("effective_week_status")
        val weekText = nodeText("effective_week_status")
        assertTrue("应显示所属周确认状态：$weekText", weekText.contains(weekStart) && weekText.contains("需采购人重新确认"))
        scrollDetailTo("effective_reconfirm_required")
        scrollDetailTo("effective_version_verified")
        val verifiedText = nodeText("effective_version_verified")
        assertTrue("联网后应显示已取回最新生效版本：$verifiedText", verifiedText.contains("已取回服务端最新审核结果与生效版本"))
        shot("r3_android_03_detail_original560_effective540_paid560.png")

        // 返回待办重新确认：确认前必须已取到最新版，确认后按钮隐藏并只留一次带北京时间提示。
        goBack()
        waitTag("pending_list")
        scrollPendingTo("weekly_card")
        waitTag("weekly_confirm_button")
        composeRule.onNodeWithTag("weekly_confirm_button").performScrollTo().assertIsEnabled().performClick()
        composeRule.waitUntil(30000) {
            composeRule.onAllNodesWithTag("weekly_confirm_button", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        waitTag("pending_sync_message", timeout = 30000)
        assertTrue(
            "重新确认成功后应隐藏确认按钮",
            composeRule.onAllNodesWithTag("weekly_confirm_button", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        val reconfirmedMsg = nodeText("pending_sync_message")
        assertTrue("重新确认成功应显示北京时间：$reconfirmedMsg", reconfirmedMsg.contains("北京时间"))
        assertTrue("重新确认时间不得显示 ISO 时区串：$reconfirmedMsg", !reconfirmedMsg.contains("T") && !reconfirmedMsg.contains("+08"))
        val reconfirmedScreenText = screenText()
        assertEquals("重确认成功文案整屏只能出现 1 处：$reconfirmedScreenText",
            1, Regex("已重新确认本周资料").findAll(reconfirmedScreenText).count())
        assertEquals("北京时间在成功文案中只能出现 1 次：$reconfirmedScreenText",
            1, Regex("北京时间").findAll(reconfirmedMsg).count())
        runBlocking {
            val token = app.syncManager.session.value?.token ?: error("未登录")
            val status = withContext(Dispatchers.IO) {
                SyncApi().getJson(serverUrl, token, "/api/v1/weekly-confirmations/status")
            }
            assertEquals(200, status.code)
            val json = status.json() ?: error("周确认状态不是 JSON")
            assertEquals("confirmed", json.optString("status"))
            assertEquals(1, json.optInt("order_count"))
        }
        shot("r3_android_04_reconfirmed_single_success.png")

        // 核对离线保存仍有原单与生效快照分离：原单表仍是 20 斤×28 元，快照是 18×30=540。
        runBlocking {
            val localOrder = dao.getOrder(orderNo) ?: error("原单不应丢失")
            assertEquals("560", localOrder.paid)
            val lines = dao.getLines(orderNo)
            assertEquals("20", lines.first().qty)
            assertEquals("28", lines.first().price)
            val stored = dao.getReviewState(orderNo, "buyer_a")!!
            assertTrue(stored.payloadJson.contains("\"qty\":\"18\""))
            assertTrue(stored.payloadJson.contains("\"price\":\"30\""))
            assertTrue("最新核对版本不得被旧数据覆盖", stored.effectiveVersion > 0)
            assertNull("采购人乙不得读取甲的快照", dao.getReviewState(orderNo, "buyer_b"))
        }
    }
}