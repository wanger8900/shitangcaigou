package com.canteen.purchase.sync

import com.canteen.purchase.data.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R6-C1/C2：取消状态机/队列规则自动化回归。
 * 覆盖：取消中防重复点击、UPLOADING 回待传、闭锁后自动重启抑制、手动继续解除闭锁、
 * 未闭锁自然断网仍可续传、迟到回执按批次/账号识别；不删数据、不自动周确认。
 */
class SyncCancelPolicyTest {

    @Test
    fun `uploading rolls back to pending on cancel`() {
        assertEquals(SyncStatus.LOCAL_PENDING, SyncCancelPolicy.rollbackOnCancel(SyncStatus.UPLOADING))
    }

    @Test
    fun `nonUploading statuses preserved on cancel`() {
        assertEquals(SyncStatus.CONFIRMED, SyncCancelPolicy.rollbackOnCancel(SyncStatus.CONFIRMED))
        assertEquals(SyncStatus.FAILED, SyncCancelPolicy.rollbackOnCancel(SyncStatus.FAILED))
        assertEquals(SyncStatus.CONFLICT, SyncCancelPolicy.rollbackOnCancel(SyncStatus.CONFLICT))
        assertEquals(SyncStatus.LOCAL_PENDING, SyncCancelPolicy.rollbackOnCancel(SyncStatus.LOCAL_PENDING))
    }

    @Test
    fun `latched blocks auto resume but manual continue allowed`() {
        assertFalse(SyncCancelPolicy.autoResumeAllowed(latched = true, manual = false))
        assertTrue(SyncCancelPolicy.autoResumeAllowed(latched = true, manual = true))
    }

    @Test
    fun `unlatched natural offline still auto retries`() {
        assertTrue(SyncCancelPolicy.autoResumeAllowed(latched = false, manual = false))
        assertTrue(SyncCancelPolicy.autoResumeAllowed(latched = false, manual = true))
    }

    @Test
    fun `duplicate start blocked while syncing`() {
        assertFalse(SyncCancelPolicy.canStartSync(syncing = true))
        assertTrue(SyncCancelPolicy.canStartSync(syncing = false))
    }

    @Test
    fun `late receipt matched by order and owner`() {
        assertTrue(
            SyncCancelPolicy.receiptMatches("O-1", "buyer_a", "O-1", "buyer_a")
        )
        // 单号不符：拒收
        assertFalse(
            SyncCancelPolicy.receiptMatches("O-1", "buyer_a", "O-2", "buyer_a")
        )
        // 账号不符：拒收（防串单）
        assertFalse(
            SyncCancelPolicy.receiptMatches("O-1", "buyer_a", "O-1", "buyer_b")
        )
        // 空批次归属：拒收
        assertFalse(
            SyncCancelPolicy.receiptMatches(null, "buyer_a", "O-1", "buyer_a")
        )
    }
}
