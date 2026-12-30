package com.canteen.purchase

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** R6 真实隔离服务联调：两件同名待称 + 服务端结构化整单补票 → 待办 3 条，刷新重开不重复/不换绑。 */
@RunWith(AndroidJUnit4::class)
class ReworkR1PendingStructuredUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()
    private val app get() = composeRule.activity.applicationContext as CanteenApp
    private val dao get() = app.database.purchaseDao()
    private val serverUrl get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18767"
    private val orderNo = "PO-R1-R6-001"

    private fun waitTag(tag: String, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitText(text: String, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }


    @Test
    fun returnedStructuredReceiptAndTwoSameNameWeighTasksShowThreeAndRemainStableAfterRelogin() {
        assertTrue("请先清空应用数据再运行 R6 测试", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_pending")
        runBlocking {
            app.syncManager.login(serverUrl, "buyer_a", "BuyerA-pass-123")
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = "虚构R6猪肉摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = TimeUtils.nowInputText(TimeUtils.BEIJING_ZONE),
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(
                        LineForm(1, "猪肉", "5", "斤", "20"),
                        LineForm(2, "猪肉", "5", "斤", "20")
                    ),
                    paid = "200",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            withTimeout(40000) {
                while (true) {
                    val states = dao.getSyncStates().filter { it.ownerUsername == "buyer_a" }
                    if (states.any { it.orderNo == orderNo && it.itemType == "ORDER" && it.status == SyncStatus.CONFIRMED }) break
                    delay(250)
                }
            }
            val api = SyncApi()
            val admin = withContext(Dispatchers.IO) { api.login(serverUrl, "admin_a", "AdminA-pass-789") }
            val resp = withContext(Dispatchers.IO) {
                api.postJson(
                    serverUrl,
                    admin.optString("token"),
                    "/api/v1/admin/orders/$orderNo/review-events",
                    JSONObject()
                        .put("event_id", "EV-R1-R6-RETURN-1")
                        .put("action", "return_for_supplement")
                        .put("note", "请补齐两件猪肉复称及整单票据")
                        .put("reason", "资料不完整")
                        .put("basis", "R1 R6 联调")
                        .put("supplement_items", JSONArray().put(JSONObject().put("category", "receipt")))
                )
            }
            assertEquals("管理员结构化退回应成功：${resp.body}", 200, resp.code)
            app.syncManager.refreshReviewTasks()
            val tasks = app.syncManager.reviewTasks.value.filter { it.orderNo == orderNo }
            assertEquals("应解析出 1 条含结构化 supplement_items 的退回任务", 1, tasks.size)
            assertEquals("仅一项整单补票，不能猜其他缺图", 1, tasks.first().supplementItems.size)
            assertEquals("receipt", tasks.first().supplementItems.first().category)
            assertEquals(null, tasks.first().supplementItems.first().lineNo)
        }
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_task_reweigh_${orderNo}_1")
        waitTag("pending_task_reweigh_${orderNo}_2")
        waitTag("pending_task_supplement_${orderNo}_0_receipt")
        waitText("整单 · 补票")
        waitText("第1份", 10000)
        waitText("第2份", 10000)
        val today = TimeUtils.nowInputText(TimeUtils.BEIJING_ZONE).take(10)
        waitText("3 项待办", 10000)
        composeRule.onNodeWithTag("pending_day_count_$today", useUnmergedTree = true).assertTextContains("3 项待办", substring = true)

        // 刷新/重新刷新任务后仍 3 条，不重复、不换成旧服务端“整单待补件”猜测项。
        runBlocking { app.syncManager.refreshReviewTasks() }
        composeRule.waitForIdle()
        assertEquals(1, composeRule.onAllNodesWithTag("pending_task_reweigh_${orderNo}_1", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(1, composeRule.onAllNodesWithTag("pending_task_reweigh_${orderNo}_2", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(1, composeRule.onAllNodesWithTag("pending_task_supplement_${orderNo}_0_receipt", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertTrue(
            "结构化补票存在时不得再出现笼统猜测任务",
            composeRule.onAllNodesWithTag("pending_task_supplement_${orderNo}", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
    }
}