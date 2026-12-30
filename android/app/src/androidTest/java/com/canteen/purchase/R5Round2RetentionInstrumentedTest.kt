package com.canteen.purchase

import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.OrderReviewStateEntity
import com.canteen.purchase.data.PhotoEntity
import com.canteen.purchase.data.ReweighEventEntity
import com.canteen.purchase.data.SyncStateEntity
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.data.SyncItemTypes
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * R5 二轮：离线 Room 保留取证（不连服务，虚构数据）。
 *
 * 覆盖乙-3：复称事件、FAILED/LOCAL_PENDING 同步队列、审核状态、归属在落库后重开查询仍保留；
 * 同时在数据层核对乙-2a：同名两行中仅第二行挂行级照片，第一行不串图。
 */
@RunWith(AndroidJUnit4::class)
class R5Round2RetentionInstrumentedTest {

    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()

    private val confirmedNo = "PO-R2-RET-001"
    private val pendingNo = "PO-R2-RET-002"
    private val owner = "buyer_a"
    private val photoId = "PH-R2-RET-L2"

    @Before
    fun setUp() = runBlocking {
        dao.getFormalOrders().forEach { dao.deleteOrder(it.orderNo) }
        dao.getAllPhotos().forEach { dao.deleteOrder(it.orderNo) }
    }

    private fun seed() = runBlocking {
        dao.upsertOrder(
            OrderEntity(
                orderNo = confirmedNo,
                purchaser = "测试采购员甲",
                merchant = "虚构二轮保留摊",
                purchasedAt = "2026-12-28T09:10:00+08:00",
                paymentMethod = "微信垫付",
                receiptStatus = "有票据",
                paid = "75",
                refund = "0",
                reimbursed = "0",
                differenceReason = "",
                isDraft = false,
                createdAt = 1L,
                savedAt = 1L,
                ownerUsername = owner
            )
        )
        dao.insertLines(
            listOf(
                OrderLineEntity(confirmedNo, 1, "鸡蛋", "10", "斤", "5", "50.00"),
                OrderLineEntity(confirmedNo, 2, "鸡蛋", "5", "斤", "5", "25.00")
            )
        )
        // 仅第二行挂实物照，行号 2。
        dao.insertPhoto(
            PhotoEntity(
                photoId = photoId,
                orderNo = confirmedNo,
                lineNo = 2,
                reweighVersion = null,
                category = "实物",
                source = "相机拍摄",
                originalPath = "/data/user/0/com.canteen.purchase/files/photos/originals/$photoId.jpg",
                watermarkedPath = "/data/user/0/com.canteen.purchase/files/photos/watermarked/$photoId.jpg",
                eventTime = "2026-12-28 09:11:00",
                eventTimeEpochMs = 1L,
                createdAt = 1L
            )
        )
        // 第二行复称/清点事件。
        dao.insertReweigh(
            ReweighEventEntity(
                eventId = "EV-R2-RET-1",
                orderNo = confirmedNo,
                lineNo = 2,
                version = 1,
                received = "5",
                receivedUnit = "斤",
                weighedAt = "2026-12-28T09:12:00+08:00",
                recordedAt = "2026-12-28T09:12:00+08:00",
                reason = "虚构二轮复称"
            )
        )
        // 审核快照保留。
        dao.upsertReviewState(
            OrderReviewStateEntity(
                orderNo = confirmedNo,
                ownerUsername = owner,
                payloadJson = """{"status":"confirmed"}""",
                effectiveVersion = 1,
                latestEventVersion = 1,
                reviewStatus = "confirmed",
                correctionStatus = "none",
                weekStart = "2026-12-28",
                weekEnd = "2027-01-03",
                weeklyStatus = "confirmed",
                syncedAt = 1L
            )
        )
        // 第二条单：待传 LOCAL_PENDING，含 FAILED 照片队列。
        dao.upsertOrder(
            OrderEntity(
                orderNo = pendingNo,
                purchaser = "测试采购员甲",
                merchant = "虚构二轮待传摊",
                purchasedAt = "2026-12-28T09:20:00+08:00",
                paymentMethod = "现金垫付",
                receiptStatus = "未取票据",
                paid = "16",
                refund = "0",
                reimbursed = "0",
                differenceReason = "",
                isDraft = false,
                createdAt = 2L,
                savedAt = 2L,
                ownerUsername = owner
            )
        )
        dao.insertLines(listOf(OrderLineEntity(pendingNo, 1, "白菜", "8", "斤", "2", "16.00")))
        dao.upsertSyncState(
            SyncStateEntity(
                itemKey = SyncItemTypes.orderKey(pendingNo),
                itemType = SyncItemTypes.ORDER,
                orderNo = pendingNo,
                ownerUsername = owner,
                status = SyncStatus.LOCAL_PENDING,
                attempts = 1,
                lastError = "隔离环境未联网",
                serverReceivedAt = null,
                updatedAt = 2L,
                retryable = true
            )
        )
        dao.upsertSyncState(
            SyncStateEntity(
                itemKey = SyncItemTypes.photoKey("PH-R2-RET-FAIL"),
                itemType = SyncItemTypes.PHOTO,
                orderNo = pendingNo,
                ownerUsername = owner,
                status = SyncStatus.FAILED,
                attempts = 3,
                lastError = "5xx 临时失败，待退避重试",
                serverReceivedAt = null,
                updatedAt = 3L,
                retryable = true
            )
        )
        dao.upsertSyncState(
            SyncStateEntity(
                itemKey = SyncItemTypes.orderKey(confirmedNo),
                itemType = SyncItemTypes.ORDER,
                orderNo = confirmedNo,
                ownerUsername = owner,
                status = SyncStatus.CONFIRMED,
                attempts = 1,
                lastError = null,
                serverReceivedAt = "2026-12-28T01:13:00Z",
                updatedAt = 1L,
                retryable = true
            )
        )
    }

    @Test
    fun `photosReweighEventsReviewAndQueueRetainedAfterReopen`() {
        seed()

        // 模拟重开：重新从 DAO 拉取，不沿用内存对象。
        val orders = runBlocking { dao.getFormalOrders() }
        assertEquals("应有两条正式单", 2, orders.size)
        assertTrue(orders.any { it.orderNo == confirmedNo && it.ownerUsername == owner })
        assertTrue(orders.any { it.orderNo == pendingNo && it.ownerUsername == owner })

        // 行级照片归属：仅第二行，第一行不串。
        val photos = runBlocking { dao.getPhotosForOrderOnce(confirmedNo) }
        assertEquals("已确认单应有一张行级照片", 1, photos.size)
        val photo = photos.first()
        assertEquals(2, photo.lineNo)
        assertEquals(confirmedNo, photo.orderNo)
        assertEquals("实物", photo.category)
        val line1Photos = photos.filter { it.lineNo == 1 }
        assertTrue("第一行不应有照片", line1Photos.isEmpty())

        // 复称事件按行保留。
        val events = runBlocking { dao.getEventsForOrderOnce(confirmedNo) }
        assertEquals("应有一条第二行复称事件", 1, events.size)
        assertEquals(2, events.first().lineNo)
        assertEquals("5", events.first().received)

        // 审核快照保留。
        val review = runBlocking { dao.getReviewState(confirmedNo, owner) }
        assertNotNull("审核状态应保留", review)
        assertEquals("confirmed", review!!.reviewStatus)
        assertEquals("2026-12-28", review.weekStart)

        // 同步队列：LOCAL_PENDING / FAILED / CONFIRMED 三类状态与错误信息保留。
        val states = runBlocking { dao.getSyncStates() }
        val byKey = states.associateBy { it.itemKey }
        val pending = byKey[SyncItemTypes.orderKey(pendingNo)]
        assertNotNull("待传单队列应保留", pending)
        assertEquals(SyncStatus.LOCAL_PENDING, pending!!.status)
        assertEquals("隔离环境未联网", pending.lastError)

        val failedPhoto = byKey[SyncItemTypes.photoKey("PH-R2-RET-FAIL")]
        assertNotNull("失败照片队列应保留", failedPhoto)
        assertEquals(SyncStatus.FAILED, failedPhoto!!.status)
        assertEquals(3, failedPhoto.attempts)
        assertEquals("5xx 临时失败，待退避重试", failedPhoto.lastError)

        val confirmedState = byKey[SyncItemTypes.orderKey(confirmedNo)]
        assertEquals(SyncStatus.CONFIRMED, confirmedState!!.status)

        // 模拟再次重开：直接从 DAO 拉取父单，归属与单号仍保留（观察流按当前会话可见性过滤，
        // 离线未登录会话下不等同于库存留存，故以 DAO 直查为准）。
        val reopenedConfirmed = runBlocking { dao.getOrder(confirmedNo) }
        assertNotNull("已确认单重开应仍在库", reopenedConfirmed)
        assertEquals(owner, reopenedConfirmed!!.ownerUsername)
        val reopenedPending = runBlocking { dao.getOrder(pendingNo) }
        assertNotNull("待传单重开应仍在库", reopenedPending)
    }
}
