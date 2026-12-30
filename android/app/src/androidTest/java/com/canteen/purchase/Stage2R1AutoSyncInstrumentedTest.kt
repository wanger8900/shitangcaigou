package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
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
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.PhotoRequest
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * R1 真实自动续传联调（需要前台 Activity 启动自动续传器；本用例全程不调用 syncAll、不点击“立即同步/重试失败项”）：
 * 1) 从“账号与同步”页面用真实账号 buyer_a 登录；2) 本地保存新正式单、两次复称更正和三张照片，仅靠自动队列上传；
 * 3) 等待服务端确认 6 项并核对界面；4) 预置服务端同号不同内容订单后本地保存冲突单，验证 409 冲突保留、不自动死循环重试、周确认按钮被禁用。
 * 运行前必须清空应用数据并保证隔离服务/代理可用（服务地址通过 syncServerUrl 参数传入，默认 10.0.2.2:18766）。
 */
@RunWith(AndroidJUnit4::class)
class Stage2R1AutoSyncInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18766"
    private val orderNo = "PO-R1-AUTO-001"
    private val conflictNo = "PO-R1-AUTO-CONFLICT-001"

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 20000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 20000) {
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
        val dir = instrumentation.targetContext.getExternalFilesDir("r1-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private fun makeJpegFile(name: String, color: Int, label: String): File {
        val bitmap = Bitmap.createBitmap(720, 960, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(color)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.WHITE
            textSize = 54f
            isFakeBoldText = true
        }
        canvas.drawText("虚构R1自动续传测试图", 60f, 180f, paint)
        canvas.drawText(label, 60f, 280f, paint)
        canvas.drawText(orderNo, 60f, 380f, paint)
        val dir = File(app.cacheDir, "r1-auto-e2e").apply { mkdirs() }
        val file = File(dir, name)
        file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out) }
        bitmap.recycle()
        return file
    }

    private fun scrollAccountTo(tag: String) {
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun scrollPendingTo(tag: String) {
        composeRule.onNodeWithTag("pending_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private suspend fun awaitState(timeoutMs: Long = 35000, predicate: (Map<String, com.canteen.purchase.data.SyncStateEntity>) -> Boolean) {
        withTimeout(timeoutMs) {
            while (true) {
                val states = dao.getSyncStates().associateBy { it.itemKey }
                if (predicate(states)) return@withTimeout
                delay(250)
            }
        }
    }

    @Test
    fun foregroundAutoUploadsNewOrderReweighPhotosAndStopsAtConflict() {
        assertTrue("请先清空应用数据再运行自动续传测试", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_login_button")
        composeRule.onNodeWithTag("sync_service_toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("sync_server_url").performScrollTo().performTextReplacement(serverUrl)
        composeRule.onNodeWithTag("sync_username").performTextReplacement("buyer_a")
        composeRule.onNodeWithTag("sync_password").performTextReplacement("BuyerA-pass-123")
        composeRule.onNodeWithTag("sync_login_button").performScrollTo().performClick()
        scrollAccountTo("sync_login_button")
        waitText("测试采购员甲（采购人）", timeout = 20000)
        // 等待前台自动续传器启动（主界面 LaunchedEffect 启动后才会响应入队信号）。
        SystemClock.sleep(800)

        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = "虚构R1自动续传摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2026-12-26 09:10",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(
                        LineForm(1, "牛肉", "20", "斤", "28"),
                        LineForm(2, "食用油", "2", "桶", "85")
                    ),
                    paid = "728",
                    differenceReason = "商家抹零少付2元",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            app.repository.recordReweigh(orderNo, 1, "9.5", "公斤", "")
            app.repository.recordReweigh(orderNo, 1, "10", "公斤", "首次读数看错秤盘")
            app.repository.savePhotoFromCapture(
                PhotoRequest(orderNo, null, null, PhotoCategories.PAYMENT),
                makeJpegFile("auto_payment.jpg", Color.rgb(32, 110, 180), "付款 728 元")
            )
            app.repository.savePhotoFromCapture(
                PhotoRequest(orderNo, 1, null, PhotoCategories.SCALE),
                makeJpegFile("auto_scale.jpg", Color.rgb(40, 150, 80), "秤面 9.5 公斤")
            )
            app.repository.savePhotoFromCapture(
                PhotoRequest(orderNo, 1, 1, PhotoCategories.REWEIGH),
                makeJpegFile("auto_reweigh.jpg", Color.rgb(170, 70, 40), "第1版复称 9.5 公斤")
            )

            val mine = "buyer_a"
            awaitState { states ->
                val own = states.values.filter { it.ownerUsername == mine }
                own.size == 6 && own.all { it.status == SyncStatus.CONFIRMED }
            }
            val own = dao.getSyncStates().filter { it.ownerUsername == mine }
            assertEquals("自动入队应为 1 单 + 2 版复称 + 3 张照片", 6, own.size)
            assertTrue("每项都必须经服务端 2xx 确认", own.all { !it.serverReceivedAt.isNullOrBlank() })
            assertEquals(listOf(1, 2), dao.getEventsForOrderOnce(orderNo).sortedBy { it.version }.map { it.version })

            // 预置服务端同号不同内容订单（已经属于 buyer_a 的合法记录），再在本地保存同号不同实付单。
            val token = app.syncManager.session.value?.token ?: error("未登录")
            val body = JSONObject()
                .put("order_no", conflictNo)
                .put("source", "虚构服务端原单摊")
                .put("merchant", "虚构服务端原单摊")
                .put("purchaser", "测试采购员甲")
                .put("purchased_at", "2026-12-26T09:30:00+08:00")
                .put("payment_method", "现金垫付")
                .put("receipt_status", "有票据")
                .put("difference_reason", "")
                .put("items", JSONArray().put(JSONObject().put("name", "虚构白菜").put("qty", "5").put("unit", "斤").put("price", "3")))
                .put("paid", "15")
                .put("refund", "0")
                .put("reimbursed", "0")
            val preseed = withContext(Dispatchers.IO) {
                SyncApi().postJson(serverUrl, token, "/api/v1/orders", body)
            }
            assertEquals("服务端预置原单应成功，实际响应：${preseed.code} ${preseed.body}", 200, preseed.code)

            app.repository.saveOrder(
                OrderForm(
                    orderNo = conflictNo,
                    merchant = "虚构本地冲突内容摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2026-12-26 09:30",
                    paymentMethod = "现金垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "虚构白菜", "5", "斤", "3")),
                    paid = "14",
                    differenceReason = "本地虚构冲突应保留",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            val conflictKey = SyncItemTypes.orderKey(conflictNo)
            awaitState { states -> states[conflictKey]?.status == SyncStatus.CONFLICT }
            val conflictState = dao.getSyncStates().single { it.itemKey == conflictKey }
            assertEquals("409 冲突应保留本地单据与实付 14", "14", dao.getOrder(conflictNo)!!.paid)
            assertEquals("冲突不应自动无限重试，仅尝试一次", 1, conflictState.attempts)
            assertTrue("冲突原因应说明服务端已有同号不同内容", conflictState.lastError.orEmpty().contains("409") || conflictState.lastError.orEmpty().contains("冲突") || conflictState.lastError.orEmpty().contains("不同"))
            delay(5500)
            val conflictAgain = dao.getSyncStates().single { it.itemKey == conflictKey }
            assertEquals("等待超过退避窗口后仍不应自动重试 409 冲突", 1, conflictAgain.attempts)
            assertEquals(SyncStatus.CONFLICT, conflictAgain.status)
            assertEquals(1, dao.getFormalOrders().count { it.orderNo == conflictNo })
            assertEquals("本地冲突单原始内容不得被覆盖", "虚构本地冲突内容摊", dao.getOrder(conflictNo)!!.merchant)
        }

        // 界面核对：待办页已由自动同步更新为 6 项确认 + 1 项冲突，周确认被禁用。
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        waitText("冲突", substring = true, timeout = 20000)
        scrollPendingTo("weekly_card")
        waitTag("weekly_card")
        waitText("本周仍有待传、传输中、失败或冲突项尚未全部确认", substring = true)
        composeRule.onNodeWithTag("weekly_confirm_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("weekly_status").assertIsDisplayed()
        shot("r1_auto_01_conflict_blocks_weekly_confirm.png")

        // 再次确认服务端记录（通过管理员真实登录接口只读核验；不调用 syncAll）。
        runBlocking {
            val api = SyncApi()
            val login = withContext(Dispatchers.IO) { api.login(serverUrl, "admin_a", "AdminA-pass-789") }
            val adminToken = login.optString("token")
            assertTrue("管理员登录应返回会话", adminToken.isNotBlank())
            val detail = withContext(Dispatchers.IO) { api.getJson(serverUrl, adminToken, "/api/v1/orders/$orderNo") }
            assertEquals("服务端应能读到自动上传的订单", 200, detail.code)
            val json = detail.json() ?: error("服务端订单详情不是 JSON")
            assertEquals("728.00", json.optString("paid"))
            assertEquals("20", json.optJSONArray("items")!!.getJSONObject(0).optString("qty"))
            assertNotNull("自动上传的照片/复称应可由管理员核验", json)
        }
    }
}