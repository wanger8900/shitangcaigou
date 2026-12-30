package com.canteen.purchase

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.data.SyncStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 阶段二升级验证：在模拟器上先安装第一阶段交付 APK（versionCode 1），
 * 用旧版界面测试生成真实旧库（采购单、复称历史、照片）后，直接覆盖安装 R1 阶段二 APK。
 * 本用例在离线（飞行模式）下验证 Room 1→2→3→4 自动迁移：旧单、复称、照片仍在，原业务不变，
 * 新增列 ownerUsername/retryable 不破坏旧数据，且升级后仍能离线新建未归属采购单；不登录、不联网。
 */
@RunWith(AndroidJUnit4::class)
class Stage2MigrationUpgradeTest {
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()

    @Test
    fun upgradeFromStage1KeepsOldDataAndAllowsOfflineUse() = runBlocking {
        assertEquals("旧库升级后应为 Room v4（1→2→3→4）", 4, app.database.openHelper.readableDatabase.version)
        assertNull("升级后未登录状态", app.repository.currentOwner())
        assertTrue("升级本身不应自动创建同步状态或上传任何旧单", dao.getSyncStates().isEmpty())

        val oldOrders = dao.getFormalOrders()
        assertEquals("第一阶段应保留 1 张旧正式采购单", 1, oldOrders.size)
        val order = oldOrders.single()
        assertNull("第一阶段旧单默认为未归属，采购人登录后须显式认领", order.ownerUsername)
        assertEquals("虚构城东老李牛肉摊", order.merchant)
        assertEquals("728", order.paid)
        assertEquals("商家抹零 2 元", order.differenceReason)
        val lines = dao.getLines(order.orderNo).sortedBy { it.lineNo }
        assertEquals(listOf("牛肉", "食用油"), lines.map { it.name })
        assertEquals(listOf("20", "2"), lines.map { it.qty })
        assertEquals(listOf("斤", "桶"), lines.map { it.unit })
        assertEquals(listOf("28", "85"), lines.map { it.price })
        assertEquals(listOf("560.00", "170.00"), lines.map { it.subtotal })

        val events = dao.getEventsForOrderOnce(order.orderNo).filter { it.lineNo == 1 }.sortedBy { it.version }
        assertEquals("旧版两次复称历史应完整保留", listOf(1, 2), events.map { it.version })
        assertEquals("9.5", events[0].received)
        assertEquals("公斤", events[0].receivedUnit)
        assertEquals("10", events[1].received)
        assertEquals("首次读数看错秤盘", events[1].reason)

        val photos = dao.getPhotosForOrderOnce(order.orderNo)
        assertEquals("第一阶段三种佐证照片应保留", 3, photos.size)
        assertEquals(setOf("付款截图", "秤面", "复称照"), photos.map { it.category }.toSet())
        for (photo in photos) {
            assertTrue("迁移后原图路径应可读：${photo.originalPath}", File(photo.originalPath).isFile)
            assertTrue("迁移后水印图路径应可读：${photo.watermarkedPath}", File(photo.watermarkedPath).isFile)
        }
        val oldSummaries = app.repository.observeSummaries().first()
        assertEquals(listOf(order.orderNo), oldSummaries.map { it.order.orderNo })
        assertEquals(2, oldSummaries.single().totalLines)

        // 升级后保持离线继续用：新增一张虚构采购单，不登录也可保存
        val newNo = "PO-UPGRADE-OFFLINE-002"
        app.repository.saveOrder(
            OrderForm(
                orderNo = newNo,
                merchant = "虚构升级后离线测试摊",
                purchaser = "测试采购员",
                purchasedAtText = "2026-12-26 10:00",
                paymentMethod = "现金垫付",
                receiptStatus = "有票据",
                lines = listOf(LineForm(1, "虚构青菜", "3", "斤", "4")),
                paid = "12",
                differenceReason = "",
                refund = "0",
                reimbursed = "0"
            )
        )
        val after = dao.getFormalOrders().sortedBy { it.orderNo }
        assertEquals(2, after.size)
        assertEquals(listOf(order.orderNo, newNo).sorted(), after.map { it.orderNo })
        assertEquals("12.00", dao.getLines(newNo).single().subtotal)
        // 再次核对旧单与旧照片未受升级或新增离线单影响
        assertEquals(3, dao.getPhotosForOrderOnce(order.orderNo).size)
        assertEquals(2, dao.getEventsForOrderOnce(order.orderNo).count { it.lineNo == 1 })
        assertTrue("新增离线单在未登录时不应凭空变成已同步状态", dao.getSyncStates().none { it.orderNo == newNo && it.status == SyncStatus.CONFIRMED })
        assertTrue("升级后未登录，所有同步状态应为空", dao.getSyncStates().isEmpty())
        assertNotNull(app.repository.observeSummaries().first().firstOrNull { it.order.orderNo == newNo })
    }
}