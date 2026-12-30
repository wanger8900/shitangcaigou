package com.canteen.purchase.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R9-A01 提交失败/成功清理清单与幂等纯决策回归。 */
class CommitPlanTest {

    @Test
    fun `failure cleanup only newly staged files, keeps history`() {
        val staged = listOf(
            CommitPlan.StagedFile("files/new_final.jpg", isNew = true),
            CommitPlan.StagedFile("files/old_final.jpg", isNew = false)
        )
        val cleanup = CommitPlan.filesToCleanupOnFailure(staged)
        assertEquals(listOf("files/new_final.jpg"), cleanup)
    }

    @Test
    fun `after commit success nothing is rolled back`() {
        assertTrue(CommitPlan.filesToCleanupAfterSuccess().isEmpty())
    }

    @Test
    fun `existing formal order reused on double submit`() {
        assertTrue(CommitPlan.reuseExistingFormal(existingIsFormal = true))
        assertTrue(!CommitPlan.reuseExistingFormal(existingIsFormal = false))
    }

    @Test
    fun `only owned records are queued`() {
        assertTrue(CommitPlan.shouldQueue(owner = "buyer_a"))
        assertTrue(!CommitPlan.shouldQueue(owner = null))
    }
}
