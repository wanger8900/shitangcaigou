package com.canteen.purchase.sync

import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStateEntity
import com.canteen.purchase.data.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R9 队列分列计数、结果不明判定与恢复分类回归。 */
class QueuePolicyTest {

    private fun state(type: String, status: String, key: String) = SyncStateEntity(
        itemKey = key,
        itemType = type,
        orderNo = "PO-1",
        ownerUsername = "buyer",
        status = status,
        attempts = 0,
        lastError = null,
        serverReceivedAt = null,
        updatedAt = 1L
    )

    @Test
    fun `orders photos reweighs counted separately`() {
        val states = listOf(
            state(SyncItemTypes.ORDER, SyncStatus.LOCAL_PENDING, "o1"),
            state(SyncItemTypes.ORDER, SyncStatus.CONFIRMED, "o2"),
            state(SyncItemTypes.PHOTO, SyncStatus.UPLOADING, "p1"),
            state(SyncItemTypes.PHOTO, SyncStatus.FAILED, "p2"),
            state(SyncItemTypes.REWEIGH, SyncStatus.CONFLICT, "r1"),
            state(SyncItemTypes.REWEIGH, SyncStatus.CONFIRMED, "r2")
        )
        val split = QueuePolicy.split(states)
        assertEquals(1, split.orders.pending)
        assertEquals(1, split.orders.confirmed)
        assertEquals(1, split.photos.uploading)
        assertEquals(1, split.photos.failed)
        assertEquals(1, split.reweighs.conflict)
        assertEquals(1, split.reweighs.confirmed)
        // 分列计数不互相顶替：待办照片不计入采购单进度。
        assertEquals(1, split.orders.outstanding)
        assertEquals(2, split.photos.outstanding)
    }

    @Test
    fun `uploading interrupted is unknown outcome`() {
        assertTrue(QueuePolicy.outcomeUnknown(SyncStatus.UPLOADING))
        assertFalse(QueuePolicy.outcomeUnknown(SyncStatus.CONFIRMED))
        assertFalse(QueuePolicy.outcomeUnknown(SyncStatus.LOCAL_PENDING))
        assertFalse(QueuePolicy.outcomeUnknown(SyncStatus.FAILED))
        assertTrue(QueuePolicy.retryByIdempotencyKey(SyncStatus.UPLOADING))
    }

    @Test
    fun `recovery classification distinguishes orphan missing file and confirmed`() {
        assertEquals(RecoveryKind.ORPHAN_FILE, QueuePolicy.classifyLocal(
            SyncStatus.LOCAL_PENDING, hasLocalFile = true, hasRecord = null
        ))
        assertEquals(RecoveryKind.MISSING_FILE, QueuePolicy.classifyLocal(
            SyncStatus.LOCAL_PENDING, hasLocalFile = false, hasRecord = "PH-1"
        ))
        assertEquals(RecoveryKind.CONFIRMED, QueuePolicy.classifyLocal(
            SyncStatus.CONFIRMED, hasLocalFile = true, hasRecord = "PH-2"
        ))
        assertEquals(RecoveryKind.REGISTERED, QueuePolicy.classifyLocal(
            SyncStatus.LOCAL_PENDING, hasLocalFile = true, hasRecord = "PH-3"
        ))
    }
}
