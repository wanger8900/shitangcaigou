package com.canteen.purchase

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.PhotoRequest
import com.canteen.purchase.sync.SyncApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 返工 R1：用安卓真实生成的请求验证删首行后 server line_no 全链路。
 * 建单白菜(1)+牛肉(2)+大米(3)，删白菜后本地保留行 2、3；同步服务端仍为 2、3，
 * 对行 2、行 3 分别复称并附秤面照，重传两次后照片/复称仍各归其主且无重复。
 */
@RunWith(AndroidJUnit4::class)
class ReworkR1LineNoSyncUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18767"
    private val orderNo = "PO-R1-LINENO-001"

    private fun makeJpeg(name: String, color: Int, label: String): File {
        val bitmap = Bitmap.createBitmap(640, 800, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(color)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.WHITE
            textSize = 48f
            isFakeBoldText = true
        }
        canvas.drawText(label, 40f, 160f, paint)
        val dir = File(app.cacheDir, "rework-r1-lineno-seed").apply { mkdirs() }
        val file = File(dir, name)
        file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out) }
        bitmap.recycle()
        return file
    }

    private suspend fun awaitStates(timeoutMs: Long, predicate: (List<com.canteen.purchase.data.SyncStateEntity>) -> Boolean) {
        withTimeout(timeoutMs) {
            while (true) {
                if (predicate(dao.getSyncStates())) return@withTimeout
                delay(300)
            }
        }
    }

    private fun adminDetail(token: String): JSONObject = runBlocking {
        withContext(Dispatchers.IO) {
            val resp = SyncApi().getJson(serverUrl, token, "/api/v1/admin/orders/$orderNo/detail")
            assertEquals("读取管理员详情失败：${resp.body}", 200, resp.code)
            resp.json() ?: error("管理员详情非 JSON")
        }
    }

    @Test
    fun deletedFirstLineKeepsServerLineNoAndPhotosReweighsMatchAfterRetransmit() {
        assertTrue("请先清空应用数据再运行删行行号联调", runBlocking { dao.getFormalOrders().isEmpty() })
        composeRule.waitUntil(15000) {
            composeRule.onAllNodesWithTag("nav_new", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        SystemClock.sleep(500)
        runBlocking {
            app.syncManager.login(serverUrl, "buyer_a", "BuyerA-pass-123")
            assertTrue("登录测试采购账号失败", app.syncManager.session.value?.username == "buyer_a")
            // 白菜(1)、牛肉(2)、大米(3) 建单后删掉第 1 行，本地只保存行 2、3；真实同步请求应从 line_no=2 起。
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = "虚构R1删行摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2026-12-26 09:10",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(
                        LineForm(2, "牛肉", "20", "斤", "28"),
                        LineForm(3, "大米", "10", "斤", "6")
                    ),
                    paid = "620",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            app.syncManager.syncAll()
            awaitStates(40000) { states ->
                states.any { it.orderNo == orderNo && it.itemType == "ORDER" && it.status == SyncStatus.CONFIRMED }
            }
            val order = dao.getOrder(orderNo) ?: error("本地订单丢失")
            assertEquals("buyer_a", order.ownerUsername)
            assertEquals(listOf(2, 3), dao.getLines(orderNo).map { it.lineNo })

            val rwBeef = app.repository.recordReweigh(orderNo, 2, "20", "斤", "")
            val rwRice = app.repository.recordReweigh(orderNo, 3, "10", "斤", "")
            val photoBeef = app.repository.savePhotoFromCapture(
                PhotoRequest(orderNo, 2, null, PhotoCategories.SCALE),
                makeJpeg("beef-scale.jpg", Color.rgb(180, 40, 40), "牛肉 20斤 秤面")
            )
            val photoRice = app.repository.savePhotoFromCapture(
                PhotoRequest(orderNo, 3, null, PhotoCategories.SCALE),
                makeJpeg("rice-scale.jpg", Color.rgb(40, 130, 70), "大米 10斤 秤面")
            )
            assertEquals(2, photoBeef.lineNo)
            assertEquals(3, photoRice.lineNo)
            app.syncManager.syncAll()
            awaitStates(45000) { states ->
                val relevant = states.filter { it.orderNo == orderNo }
                relevant.isNotEmpty() && relevant.all { it.status == SyncStatus.CONFIRMED }
            }

            val admin = withContext(Dispatchers.IO) { SyncApi().login(serverUrl, "admin_a", "AdminA-pass-789") }
            val adminToken = admin.optString("token")
            assertTrue("管理员登录失败", adminToken.isNotBlank())
            val first = adminDetail(adminToken)
            val items = first.optJSONObject("order_detail")?.optJSONArray("items") ?: error("缺少明细")
            assertEquals(2, items.length())
            assertEquals(2, items.getJSONObject(0).optInt("line_no"))
            assertEquals("牛肉", items.getJSONObject(0).optString("name"))
            assertEquals(3, items.getJSONObject(1).optInt("line_no"))
            assertEquals("大米", items.getJSONObject(1).optString("name"))
            val rwItems = first.optJSONObject("reweighs")?.optJSONArray("items") ?: error("缺少复称")
            val rwByLine = (0 until rwItems.length()).map { rwItems.getJSONObject(it) }
                .associateBy { it.optInt("line_no") }
            assertEquals(setOf(2, 3), rwByLine.keys)
            assertEquals("20", rwByLine[2]?.optString("current_received"))
            assertEquals("10", rwByLine[3]?.optString("current_received"))
            val photos = first.optJSONArray("photos") ?: error("缺少照片")
            val photoRows = (0 until photos.length()).map { photos.getJSONObject(it) }
                .filter { it.optString("category") == "scale" }
            assertEquals("应仅有行 2、3 两张秤面照", 2, photoRows.size)
            assertEquals(setOf(2, 3), photoRows.map { it.optInt("line_no") }.toSet())
            assertTrue("每张照片应有独立回执 ID", photoRows.map { it.optString("photo_id") }.toSet().size == 2)
            assertEquals(2, rwByLine.size)
            assertEquals("本地复称事件应保留行 2、3 各 1 条", 2, dao.getEventsForOrderOnce(orderNo).size)
            assertTrue(dao.getEventsForOrderOnce(orderNo).any { it.lineNo == 2 && it.eventId == rwBeef.eventId })
            assertTrue(dao.getEventsForOrderOnce(orderNo).any { it.lineNo == 3 && it.eventId == rwRice.eventId })

            // 重传两次：已确认不新增服务端记录、复称/照片数量不翻倍，行归属仍一致。
            app.syncManager.syncAll()
            app.syncManager.syncAll()
            val second = adminDetail(adminToken)
            val itemsAfter = second.optJSONObject("order_detail")?.optJSONArray("items") ?: error("缺少明细")
            val rwAfter = second.optJSONObject("reweighs")?.optJSONArray("items") ?: error("缺少复称")
            val photosAfter = second.optJSONArray("photos") ?: error("缺少照片")
            assertEquals(2, itemsAfter.length())
            assertEquals(2, rwAfter.length())
            assertEquals(2, (0 until photosAfter.length()).map { photosAfter.getJSONObject(it) }
                .count { it.optString("category") == "scale" })
            assertEquals(setOf(2, 3), (0 until rwAfter.length()).map { rwAfter.getJSONObject(it).optInt("line_no") }.toSet())
            assertEquals(setOf(2, 3), (0 until photosAfter.length()).map { photosAfter.getJSONObject(it) }
                .filter { it.optString("category") == "scale" }
                .map { it.optInt("line_no") }.toSet())
        }
    }
}