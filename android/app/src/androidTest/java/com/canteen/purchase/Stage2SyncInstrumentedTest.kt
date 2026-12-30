package com.canteen.purchase

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.data.PhotoEntity
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStateEntity
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.PhotoRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 阶段二真实联调（分阶段执行，由宿主机脚本按顺序控制网络/代理/进程强停）：
 * 1 离线录单与佐证；2 真实登录并确认旧离线资料归属；3 断网同步失败且不丢数据；
 * 4 恢复连接但照片上传中途断流（代理切断）→ 不得显示全部同步；
 * 5 force-stop 重开后恢复会话重试 → 全部确认；6 重复同步、退出、账号隔离。
 *
 * 服务地址由 instrumentation 参数 syncServerUrl 提供（默认指向本机代理 http://10.0.2.2:18766）。
 * 测试只使用隔离临时库与虚构文本，不接触任何真实数据。
 */
@RunWith(AndroidJUnit4::class)
class Stage2SyncInstrumentedTest {
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val args get() = InstrumentationRegistry.getArguments()
    private val serverUrl: String get() = args.getString("syncServerUrl") ?: "http://10.0.2.2:18766"
    private val orderNo = "PO-STAGE2-E2E-001"

    private fun makeJpegFile(name: String, color: Int, label: String): File {
        val bitmap = Bitmap.createBitmap(720, 960, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(color)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.WHITE
            textSize = 54f
            isFakeBoldText = true
        }
        canvas.drawText("虚构测试图", 60f, 180f, paint)
        canvas.drawText(label, 60f, 280f, paint)
        canvas.drawText(orderNo, 60f, 380f, paint)
        val dir = File(app.cacheDir, "stage2-e2e").apply { mkdirs() }
        val file = File(dir, name)
        file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out) }
        bitmap.recycle()
        return file
    }

    private fun mine(states: List<SyncStateEntity>): List<SyncStateEntity> =
        states.filter { it.ownerUsername == "buyer_a" }

    @Test
    fun phase1SeedOfflineOrderAndEvidence() = runBlocking {
        assertTrue("请先清空应用数据再开始阶段二联调", dao.getFormalOrders().isEmpty())
        assertTrue(dao.getAllPhotos().isEmpty())

        val form = OrderForm(
            orderNo = orderNo,
            merchant = "虚构城东老李牛肉摊",
            purchaser = "测试采购员甲",
            purchasedAtText = "2026-12-26 08:30",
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
        app.repository.saveOrder(form)
        val first = app.repository.recordReweigh(orderNo, 1, "9.5", "公斤", "")
        assertEquals(1, first.version)
        val second = app.repository.recordReweigh(orderNo, 1, "10", "公斤", "首次读数看错秤盘")
        assertEquals(2, second.version)
        assertEquals(listOf(1, 2), dao.getEventsForOrderOnce(orderNo).sortedBy { it.version }.map { it.version })

        val paymentFile = makeJpegFile("payment.jpg", Color.rgb(32, 110, 180), "付款 728 元")
        val payment = app.repository.savePhotoFromCapture(
            PhotoRequest(orderNo, null, null, PhotoCategories.PAYMENT), paymentFile
        )
        val scaleFile = makeJpegFile("scale.jpg", Color.rgb(40, 150, 80), "秤面 9.5 公斤")
        val scale = app.repository.savePhotoFromCapture(
            PhotoRequest(orderNo, 1, null, PhotoCategories.SCALE), scaleFile
        )
        val reweighFile = makeJpegFile("reweigh_v1.jpg", Color.rgb(170, 70, 40), "第1版复称 9.5 公斤")
        val reweighPhoto = app.repository.savePhotoFromCapture(
            PhotoRequest(orderNo, 1, 1, PhotoCategories.REWEIGH), reweighFile
        )

        assertEquals(listOf(orderNo), dao.getFormalOrders().map { it.orderNo })
        assertEquals(2, dao.getLines(orderNo).size)
        assertEquals(listOf(payment, scale, reweighPhoto).map { it.photoId }, dao.getAllPhotos().map { it.photoId })
        for (photo in listOf(payment, scale, reweighPhoto)) {
            assertTrue("原图应存在：${photo.photoId}", File(photo.originalPath).isFile)
            assertTrue("水印图应存在：${photo.photoId}", File(photo.watermarkedPath).isFile)
            assertTrue(File(photo.originalPath).length() > 0)
            assertTrue(File(photo.watermarkedPath).length() > 0)
        }
        assertTrue("离线阶段不应有同步状态", dao.getSyncStates().isEmpty())
        assertNull("未登录不应有 activeOwner", app.repository.currentOwner())
        assertEquals("商家抹零少付2元", dao.getOrder(orderNo)!!.differenceReason)
    }

    @Test
    fun phase2LoginAndClaimUnownedOfflineData() = runBlocking {
        app.syncManager.login(serverUrl, "buyer_a", "BuyerA-pass-123")
        assertNotNull(app.syncManager.session.value)
        assertEquals("purchaser", app.syncManager.session.value!!.role)
        assertEquals("buyer_a", app.repository.currentOwner())

        val claimed = app.syncManager.claimUnownedOrders()
        assertEquals(1, claimed)
        val states = dao.getSyncStates()
        assertEquals(6, states.size)
        assertTrue(states.all { it.ownerUsername == "buyer_a" })
        assertTrue(states.all { it.status == SyncStatus.LOCAL_PENDING })
        assertTrue(states.all { it.attempts == 0 })
        val rows = app.repository.observeSummaries().first()
        assertEquals(listOf(orderNo), rows.map { it.order.orderNo })
        assertTrue("确认归属后不应再列为待确认旧单", app.repository.observeUnownedFormalOrders().first().isEmpty())
    }

    @Test
    fun phase3SyncWhileOfflineFailsWithoutLoss() = runBlocking {
        app.syncManager.restore()
        val session = app.syncManager.session.value
        assertNotNull("断网重试应恢复已保存会话", session)
        assertEquals("buyer_a", session!!.username)

        val message = app.syncManager.syncAll()
        assertFalse("断网时不能显示全部同步：$message", message.contains("已全部同步"))
        assertTrue("断网提示应说明未全部同步：$message", message.contains("未全部同步"))

        val states = mine(dao.getSyncStates())
        assertEquals(6, states.size)
        assertEquals(0, states.count { it.status == SyncStatus.CONFIRMED })
        val orderState = states.single { it.itemKey == SyncItemTypes.orderKey(orderNo) }
        assertEquals(SyncStatus.FAILED, orderState.status)
        assertTrue(orderState.attempts >= 1)
        assertTrue("断网后订单失败原因应保留", !orderState.lastError.isNullOrBlank())
        assertTrue("断网不应丢失本地照片文件", dao.getAllPhotos().all { File(it.originalPath).isFile && File(it.watermarkedPath).isFile })
    }

    @Test
    fun phase4InterruptedPhotoUploadIsNotAllConfirmed() = runBlocking {
        app.syncManager.restore()
        assertNotNull(app.syncManager.session.value)
        val message = app.syncManager.syncAll()
        assertFalse("照片中断时不得显示全部同步：$message", message.contains("已全部同步"))
        assertTrue("应提示未全部同步：$message", message.contains("未全部同步"))

        val states = mine(dao.getSyncStates())
        assertEquals(6, states.size)
        val orderState = states.single { it.itemType == SyncItemTypes.ORDER }
        val reweighStates = states.filter { it.itemType == SyncItemTypes.REWEIGH }
        val photoStates = states.filter { it.itemType == SyncItemTypes.PHOTO }
        assertEquals(SyncStatus.CONFIRMED, orderState.status)
        assertEquals(2, reweighStates.size)
        assertTrue(
            "复称响应可能因连接中断呈失败，但不应仍在传输中或待传",
            reweighStates.all { it.status == SyncStatus.CONFIRMED || it.status == SyncStatus.FAILED }
        )
        assertEquals(3, photoStates.size)
        assertTrue("断流后照片应为失败而非已确认", photoStates.all { it.status == SyncStatus.FAILED })
        assertTrue(photoStates.all { !it.lastError.isNullOrBlank() })
        assertTrue(photoStates.all { it.attempts == 1 })
        val confirmedCount = states.count { it.status == SyncStatus.CONFIRMED }
        assertTrue("中断阶段已确认项应少于全单 6 项，实际 $confirmedCount", confirmedCount in 1..5)
        assertTrue("至少应有 3 项以上失败/未确认", states.count { it.status != SyncStatus.CONFIRMED } >= 3)
    }

    @Test
    fun phase5ReopenAndRetryCompletesAll() = runBlocking {
        // 宿主机在阶段 4 与 5 之间执行 am force-stop，本用例处于全新进程。
        assertEquals("重开后未登录前 activeOwner 应初始为空", null, app.repository.currentOwner())
        val beforeRestore = mine(dao.getSyncStates())
        assertEquals("重开后本地同步状态应持久保留", 6, beforeRestore.size)
        val confirmedBefore = beforeRestore.count { it.status == SyncStatus.CONFIRMED }
        assertTrue("重开后应保留此前部分已确认项，实际 $confirmedBefore", confirmedBefore in 1..5)
        assertTrue("重开后应保留失败/待重试项", beforeRestore.any { it.status == SyncStatus.FAILED || it.status == SyncStatus.LOCAL_PENDING })
        assertTrue("中断时照片仍未确认", beforeRestore.filter { it.itemType == SyncItemTypes.PHOTO }.all { it.status != SyncStatus.CONFIRMED })

        app.syncManager.restore()
        assertEquals("buyer_a", app.syncManager.session.value?.username)
        assertEquals("buyer_a", app.repository.currentOwner())
        assertEquals(listOf(orderNo), app.repository.observeSummaries().first().map { it.order.orderNo })

        val message = app.syncManager.syncAll()
        assertEquals("已全部同步：服务端已确认接收 6 项", message)
        val states = mine(dao.getSyncStates())
        assertEquals(6, states.size)
        assertTrue(states.all { it.status == SyncStatus.CONFIRMED })
        assertTrue(states.all { it.serverReceivedAt != null && it.serverReceivedAt!!.isNotBlank() })
        assertTrue("已确认后不应保留错误", states.all { it.lastError.isNullOrBlank() })
        assertTrue(app.repository.observeUnownedFormalOrders().first().isEmpty())
    }

    @Test
    fun phase6RepeatedSyncLogoutAndAccountIsolation() = runBlocking {
        app.syncManager.restore()
        val before = dao.getSyncStates().associateBy { it.itemKey }
        val again = app.syncManager.syncAll()
        assertEquals("已全部同步：服务端已确认接收 6 项", again)
        val after = dao.getSyncStates().associateBy { it.itemKey }
        assertEquals("已确认项重复同步不应再次上传或增加尝试次数", before.mapValues { it.value.attempts }, after.mapValues { it.value.attempts })
        assertEquals(before.mapValues { it.value.serverReceivedAt }, after.mapValues { it.value.serverReceivedAt })

        app.syncManager.logout()
        assertNull(app.syncManager.session.value)
        assertNull(app.repository.currentOwner())
        assertNull("退出后本机登录会话应清除", app.sessionStore.load())
        assertTrue("退出后本地离线采购单仍保留", dao.getOrder(orderNo) != null)
        assertTrue("退出后已归属采购单、摘要、详情、复称与照片均对界面隐藏", app.repository.observeSummaries().first().isEmpty())
        assertNull(app.repository.observeOrder(orderNo).first())
        assertNull(app.repository.getOrder(orderNo))
        assertTrue(app.repository.observeLines(orderNo).first().isEmpty())
        assertTrue(app.repository.observeEvents(orderNo).first().isEmpty())
        assertTrue(app.repository.observePhotos(orderNo).first().isEmpty())
        assertEquals("退出隐藏不是删除：原始照片仍在库中", 3, dao.getPhotosForOrderOnce(orderNo).size)

        app.syncManager.login(serverUrl, "buyer_b", "BuyerB-pass-456")
        assertEquals("buyer_b", app.repository.currentOwner())
        assertTrue("采购员乙不应看到采购员甲的采购单", app.repository.observeSummaries().first().isEmpty())
        assertTrue(app.repository.getOrder(orderNo) == null)
        assertEquals(0, app.syncManager.claimUnownedOrders())
        assertTrue("已有归属的资料不能被乙重新认领", mine(dao.getSyncStates()).all { it.ownerUsername == "buyer_a" })
        assertTrue(app.syncManager.syncAll().contains("暂无已归属当前账号的采购资料可同步"))
        app.syncManager.logout()

        app.syncManager.login(serverUrl, "admin_a", "AdminA-pass-789")
        assertEquals("admin", app.syncManager.session.value!!.role)
        assertTrue("管理员在本机只读，不接手采购单", app.repository.observeSummaries().first().isEmpty())
        assertTrue(app.syncManager.syncAll().contains("暂无已归属当前账号的采购资料可同步"))
        try {
            app.repository.saveDraft(com.canteen.purchase.calc.OrderForm(orderNo = "PO-R1-ADMIN-DENY", merchant = "虚构管理员写入测试", purchaser = "管理员", purchasedAtText = "2026-12-26 10:00", paymentMethod = "现金垫付", receiptStatus = "有票据", lines = listOf(com.canteen.purchase.calc.LineForm(1, "虚构青菜", "1", "斤", "2")), paid = "2", differenceReason = ""))
            fail("管理员不应能写采购草稿")
        } catch (e: Exception) {
            assertTrue(e.message.orEmpty().contains("管理员为只读角色"))
        }
        try {
            app.syncManager.claimUnownedOrders()
            fail("管理员不应能认领未归属资料")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("只读"))
        }
        app.syncManager.logout()
        assertNotNull("所有账号退出后本地原始资料仍在", dao.getOrder(orderNo))
        assertTrue("退出后已归属数据仍隐藏，重新登录采购人甲可恢复可见", app.repository.observeSummaries().first().isEmpty())
    }
}