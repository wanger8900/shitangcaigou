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

/**
 * 第三阶段 R1 安卓界面返工联调：
 * 1) 采购人在单据详情提交单价误录更正申请（原单不改，管理员待复核）；
 * 2) 普通未核单不混入“复核与补件”，退回单优先并一步打开；
 * 3) 返回保留回应草稿；提交后显示“已回应，待复核”；
 * 4) 周确认已确认后隐藏按钮且只显示一次北京时间。
 */
@RunWith(AndroidJUnit4::class)
class Stage3R1CorrectionUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18766"
    private val corrOrderNo = "PO-R1-AND-CORR-001"
    private val normalOrderNo = "PO-R1-AND-NORMAL-002"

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

    private fun scrollTo(listTag: String, tag: String, retries: Int = 8) {
        // 退回/草稿任务由 refreshReviewTasks 异步刷新后才组合进 LazyColumn；
        // 单次 performScrollToNode 在节点尚未渲染时会直接定位失败，循环“滚动→等待组合→再滚”消除竞态。
        repeat(retries) { attempt ->
            try {
                composeRule.onNodeWithTag(listTag).performScrollToNode(hasTestTag(tag))
                composeRule.waitForIdle()
                composeRule.waitUntil(2000) {
                    composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                return
            } catch (e: Throwable) {
                if (attempt == retries - 1) throw e
                composeRule.waitForIdle()
                SystemClock.sleep(300)
            }
        }
    }

    private fun nodeText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val sb = StringBuilder()
        fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { sb.append(it.text).append(' ') }
            n.children.forEach(::walk)
        }
        walk(node)
        return sb.toString().trim()
    }

    private fun adminPost(adminToken: String, path: String, body: JSONObject): Int = runBlocking {
        withContext(Dispatchers.IO) {
            SyncApi().postJson(serverUrl, adminToken, path, body).code
        }
    }

    @Test
    fun correctionRequestReviewTaskDraftAndConfirmedWeeklyUi() {
        assertTrue("请先清空应用数据再运行 R1 界面测试", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_login_button")
        composeRule.onNodeWithTag("sync_service_toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("sync_server_url").performScrollTo().performTextReplacement(serverUrl)
        composeRule.onNodeWithTag("sync_username").performTextReplacement("buyer_a")
        composeRule.onNodeWithTag("sync_password").performTextReplacement("BuyerA-pass-123")
        composeRule.onNodeWithTag("sync_login_button").performClick()
        waitText("测试采购员甲（采购人）")
        SystemClock.sleep(800)

        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = corrOrderNo,
                    merchant = "虚构R1更正摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2026-12-28 03:50",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "牛肉", "10", "斤", "30")),
                    paid = "300",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            awaitStates { it.any { s -> s.orderNo == corrOrderNo && s.itemType == "ORDER" && s.status == SyncStatus.CONFIRMED } }
            app.repository.saveOrder(
                OrderForm(
                    orderNo = normalOrderNo,
                    merchant = "虚构R1普通摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2026-12-28 03:55",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "土豆", "20", "斤", "3")),
                    paid = "60",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            awaitStates { states ->
                states.any { s -> s.orderNo == normalOrderNo && s.itemType == "ORDER" && s.status == SyncStatus.CONFIRMED }
            }
            app.syncManager.refreshWeeklyStatus()
        }
        // 普通未核单不得混入“补件与同步异常”列表；新入口在待办页。
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        composeRule.waitForIdle()
        assertTrue(
            "普通未核单不应出现在补件与复核列表",
            composeRule.onAllNodesWithTag("pending_task_supplement_$normalOrderNo", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )

        // 采购人显式确认本周；已确认后隐藏确认按钮且只显示一次北京时间。
        scrollTo("pending_list", "weekly_card")
        waitTag("weekly_confirm_button")
        composeRule.onNodeWithTag("weekly_confirm_button").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithTag("weekly_confirm_button").performClick()
        waitTag("pending_sync_message", timeout = 30000)
        assertTrue(
            "确认后应隐藏确认按钮",
            composeRule.onAllNodesWithTag("weekly_confirm_button", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        val weeklyMsg = nodeText("pending_sync_message")
        assertTrue("确认成功应显示北京时间：$weeklyMsg", weeklyMsg.contains("北京时间"))
        assertTrue("确认时间不得显示 ISO 时区串：$weeklyMsg", !weeklyMsg.contains("T") && !weeklyMsg.contains("+08"))
        runBlocking {
            val token = app.syncManager.session.value?.token ?: error("未登录")
            val status = withContext(Dispatchers.IO) {
                SyncApi().getJson(serverUrl, token, "/api/v1/weekly-confirmations/status")
            }.json() ?: error("周状态不是 JSON")
            assertEquals("confirmed", status.optString("status"))
            assertEquals(2, status.optInt("order_count"))
        }
        shot("r1_android_01_confirmed_hidden_button.png")

        // 到采购记录打开自己采购单，在单据内提交单价 30→28 的更正申请。
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${corrOrderNo}_1"))
        composeRule.onNodeWithTag("record_item_${corrOrderNo}_1").performClick()
        waitTag("order_detail_list", timeout = 30000)
        // R2 在详情顶部新增“原单与当前生效版本”卡片，更正入口下移，先滚动定位再核对可见文案。
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("correction_open_line_1"))
        waitText("采购时间更正", timeout = 30000)
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("correction_open_line_1"))
        composeRule.onNodeWithTag("correction_open_line_1").performClick()
        waitTag("correction_price_input")
        composeRule.onNodeWithTag("correction_price_input").performTextReplacement("28")
        composeRule.onNodeWithTag("correction_reason_input").performTextReplacement("单价误录：实际单价为28元")
        composeRule.onNodeWithTag("correction_basis_input").performTextReplacement("原账照片核对")
        hideKeyboard()
        shot("r1_android_02_correction_dialog.png")
        composeRule.onNodeWithTag("correction_submit_button").performClick()
        waitTag("correction_request_message", timeout = 30000)
        waitText("已提交更正申请，等待管理员复核", substring = true)
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("correction_request_message"))
        shot("r1_android_03_correction_submitted.png")

        runBlocking {
            val api = SyncApi()
            val admin = withContext(Dispatchers.IO) { api.login(serverUrl, "admin_a", "AdminA-pass-789") }
            val adminToken = admin.optString("token")
            assertTrue(adminToken.isNotBlank())
            val detail = withContext(Dispatchers.IO) {
                api.getJson(serverUrl, adminToken, "/api/v1/admin/orders/$corrOrderNo/detail")
            }.json() ?: error("详情不是 JSON")
            assertEquals("300.00", detail.optJSONObject("effective_order")?.optString("subtotal_total"))
            val pending = detail.optJSONObject("review")?.optJSONObject("pending_correction_request")
            assertNotNull("服务端应收到待复核更正申请", pending)
            assertEquals("单价误录：实际单价为28元", pending!!.optString("reason"))
            val buyerToken = app.syncManager.session.value?.token ?: error("未登录")
            val buyerStatus = withContext(Dispatchers.IO) {
                api.getJson(serverUrl, buyerToken, "/api/v1/weekly-confirmations/status")
            }.json() ?: error("周状态不是 JSON")
            assertEquals("提交待复核申请不改变原已确认状态", "confirmed", buyerStatus.optString("status"))

            // 管理员退回普通单补证；刷新后只列需采购人处理的任务，并优先展示退回单。
            val returnResp = adminPost(
                adminToken,
                "/api/v1/admin/orders/$normalOrderNo/review-events",
                JSONObject()
                    .put("event_id", "EV-R1-AND-RETURN-1")
                    .put("action", "return_for_supplement")
                    .put("note", "请补充土豆复称照片")
                    .put("basis", "012 退回补证")
            )
            assertEquals(200, returnResp)
            app.syncManager.refreshReviewTasks()
        }

        goBack()
        waitTag("records_list")
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        scrollTo("pending_list", "pending_task_supplement_$normalOrderNo")
        waitTag("pending_task_supplement_$normalOrderNo")
        waitText("请补充土豆复称照片", substring = true, timeout = 20000)
        assertTrue(
            "仅在等待管理员复核的更正申请单不应以“未核对”混入补件列表",
            composeRule.onAllNodesWithTag("pending_task_supplement_$corrOrderNo", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        shot("r1_android_04_returned_task_priority.png")

        // 一步打开对应单据，返回后填写草稿；再次进入并返回，草稿仍在。
        composeRule.onNodeWithTag("pending_task_open_supplement_$normalOrderNo").performClick()
        waitTag("order_detail_list", timeout = 30000)
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasText("复称差异不改变实付金额"))
        waitText("复称差异不改变实付金额", timeout = 30000)
        goBack()
        waitTag("pending_list")
        scrollTo("pending_list", "review_response_input_$normalOrderNo")
        composeRule.onNodeWithTag("review_response_input_$normalOrderNo")
            .performTextReplacement("已补复称照片，土豆 20 斤复称 10 公斤相符")
        hideKeyboard()
        composeRule.onNodeWithTag("pending_task_open_supplement_$normalOrderNo").performScrollTo().performClick()
        waitTag("order_detail_list", timeout = 30000)
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasText("复称差异不改变实付金额"))
        waitText("复称差异不改变实付金额", timeout = 30000)
        goBack()
        waitTag("pending_list")
        scrollTo("pending_list", "review_response_input_$normalOrderNo")
        val draftText = composeRule.onNodeWithTag("review_response_input_$normalOrderNo").fetchSemanticsNode()
            .config[SemanticsProperties.EditableText].text
        assertEquals("返回后应保留回应草稿", "已补复称照片，土豆 20 斤复称 10 公斤相符", draftText)
        composeRule.onNodeWithTag("review_response_button_$normalOrderNo").performClick()
        // 回应后任务移出待办，只留一次性结果提示。
        waitTag("review_message", timeout = 30000)
        val reviewMessage = nodeText("review_message")
        assertTrue("提交回应后应提示待复核：$reviewMessage", reviewMessage.contains("已回应，待复核") && reviewMessage.contains(normalOrderNo))
        assertTrue(
            "回应后任务应移出待办",
            composeRule.onAllNodesWithTag("pending_task_supplement_$normalOrderNo", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        shot("r1_android_05_draft_retained_and_responded.png")

        runBlocking {
            val api = SyncApi()
            val admin = withContext(Dispatchers.IO) { api.login(serverUrl, "admin_a", "AdminA-pass-789") }
            val adminToken = admin.optString("token")
            val review = withContext(Dispatchers.IO) {
                api.getJson(serverUrl, adminToken, "/api/v1/admin/orders/$normalOrderNo/review")
            }.json() ?: error("复核状态不是 JSON")
            assertEquals("responded", review.optString("status"))
        }
    }
}