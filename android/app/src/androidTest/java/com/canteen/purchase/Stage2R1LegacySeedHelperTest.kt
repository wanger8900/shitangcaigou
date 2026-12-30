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
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.PhotoRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * R2 覆盖升级取证辅助：在真实第二阶段 R1 v3 旧 APK 进程里执行，生成“已归属 + 已确认单据/照片 + 草稿”。
 * 仅由宿主机在旧包上运行，测试资料全部虚构并指向隔离临时服务。
 */
@RunWith(AndroidJUnit4::class)
class Stage2R1LegacySeedHelperTest {
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18766"
    private val confirmedNo = "PO-R1-UPG-CONF-001"
    private val draftNo = "PO-R1-UPG-DRAFT-001"
    private val pendingNo = "PO-R1-UPG-PENDING-002"

    private fun makeJpeg(name: String): File {
        val bitmap = Bitmap.createBitmap(640, 800, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(42, 120, 190))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 48f
            isFakeBoldText = true
        }
        canvas.drawText("虚构升级照片", 40f, 140f, paint)
        canvas.drawText(confirmedNo, 40f, 240f, paint)
        val dir = File(app.cacheDir, "legacy-r1-seed").apply { mkdirs() }
        val file = File(dir, name)
        file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out) }
        bitmap.recycle()
        return file
    }

    @Test
    fun seedOnlineConfirmedOwnedData() = runBlocking {
        app.syncManager.login(serverUrl, "buyer_a", "BuyerA-pass-123")
        assertNotNull(app.syncManager.session.value)
        app.repository.saveOrder(
            OrderForm(
                orderNo = confirmedNo,
                merchant = "虚构R1旧包已确认牛肉摊",
                purchaser = "测试采购员甲",
                purchasedAtText = "2026-12-26 09:10",
                paymentMethod = "微信垫付",
                receiptStatus = "有票据",
                lines = listOf(LineForm(1, "牛肉", "10", "斤", "30")),
                paid = "300",
                differenceReason = "",
                refund = "0",
                reimbursed = "0"
            )
        )
        val photo = app.repository.savePhotoFromCapture(
            PhotoRequest(confirmedNo, null, null, PhotoCategories.PAYMENT),
            makeJpeg("payment.jpg")
        )
        assertTrue(File(photo.originalPath).isFile && File(photo.watermarkedPath).isFile)
        app.repository.saveDraft(
            OrderForm(
                orderNo = draftNo,
                merchant = "虚构R1旧包草稿摊",
                purchaser = "测试采购员甲",
                purchasedAtText = "2026-12-26 09:20",
                paymentMethod = "现金垫付",
                receiptStatus = "未取票据",
                lines = listOf(LineForm(1, "青菜", "5", "斤", "3")),
                paid = "15",
                differenceReason = "",
                refund = "0",
                reimbursed = "0"
            )
        )
        // 等待自动同步；若当前未触发则调用一次全量同步，确保旧包里该单和照片已确认。
        app.syncManager.syncAll()
        withTimeout(25000) {
            while (true) {
                val orderState = dao.getSyncStates().firstOrNull {
                    it.orderNo == confirmedNo && it.itemKey == SyncItemTypes.orderKey(confirmedNo)
                }
                val photoState = dao.getSyncStates().firstOrNull {
                    it.orderNo == confirmedNo && it.itemType == SyncItemTypes.PHOTO
                }
                if (orderState?.status == SyncStatus.CONFIRMED && photoState?.status == SyncStatus.CONFIRMED) break
                delay(300)
            }
        }
        assertNotNull(app.syncManager.session.value)
        assertTrue(dao.getOrder(confirmedNo)!!.ownerUsername == "buyer_a")
        assertTrue(dao.getOrder(draftNo)!!.ownerUsername == "buyer_a")
    }

    @Test
    fun seedOfflinePendingQueueWithSession() = runBlocking {
        app.syncManager.restore()
        assertNotNull("断网阶段应恢复旧包会话", app.syncManager.session.value)
        app.repository.saveOrder(
            OrderForm(
                orderNo = pendingNo,
                merchant = "虚构R1旧包待传蔬菜摊",
                purchaser = "测试采购员甲",
                purchasedAtText = "2026-12-26 09:40",
                paymentMethod = "微信垫付",
                receiptStatus = "有票据",
                lines = listOf(LineForm(1, "白菜", "8", "斤", "2")),
                paid = "16",
                differenceReason = "",
                refund = "0",
                reimbursed = "0"
            )
        )
        app.repository.savePhotoFromCapture(
            PhotoRequest(pendingNo, null, null, PhotoCategories.PAYMENT),
            makeJpeg("pending_payment.jpg")
        )
        val message = app.syncManager.syncAll()
        assertTrue("断网同步应失败留待传队列：$message", !message.contains("已全部同步"))
        val pendingStates = dao.getSyncStates().filter { it.orderNo == pendingNo }
        assertTrue("应保留待传/失败队列：${pendingStates.map { it.itemKey to it.status }}", pendingStates.isNotEmpty())
        assertTrue("待传队列不得确认", pendingStates.none { it.status == SyncStatus.CONFIRMED })
    }
}