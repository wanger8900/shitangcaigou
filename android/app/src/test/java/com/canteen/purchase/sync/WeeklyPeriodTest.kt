package com.canteen.purchase.sync

import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStateEntity
import com.canteen.purchase.data.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第三阶段纯 JVM 单测：按北京时间自然周筛选同步状态，旧周失败不阻塞新周。 */
class WeeklyPeriodTest {
    private fun order(orderNo: String, purchasedAt: String, owner: String? = "buyer_a") = OrderEntity(
        orderNo = orderNo,
        purchaser = "测试采购员甲",
        merchant = "虚构摊",
        purchasedAt = purchasedAt,
        paymentMethod = "微信垫付",
        receiptStatus = "有票据",
        paid = "560",
        refund = "0",
        reimbursed = "0",
        differenceReason = "",
        isDraft = false,
        createdAt = 1_000L,
        savedAt = 2_000L,
        ownerUsername = owner
    )

    private fun state(orderNo: String, status: String, owner: String? = "buyer_a") = SyncStateEntity(
        itemKey = SyncItemTypes.orderKey(orderNo),
        itemType = SyncItemTypes.ORDER,
        orderNo = orderNo,
        ownerUsername = owner,
        status = status,
        attempts = 1,
        lastError = null,
        serverReceivedAt = null,
        updatedAt = 1_000L,
        retryable = true
    )

    @Test
    fun beijingWeekBoundariesHandleSundayMondayAndUtcOffsets() {
        // 2026-12-06 是周日，23:30 仍属于 2026-11-30 开始的周
        assertEquals("2026-11-30", TimeUtils.beijingWeekStartOf("2026-12-06T23:30:00+08:00"))
        assertEquals("2026-11-30", TimeUtils.beijingWeekStartOf("2026-12-06T15:30:00Z"))
        // UTC 16:30 已是北京时间周一 00:30，应归入新周
        assertEquals("2026-12-07", TimeUtils.beijingWeekStartOf("2026-12-06T16:30:00Z"))
        assertEquals("2026-12-07", TimeUtils.beijingWeekStartOf("2026-12-07T00:10:00+08:00"))
        assertEquals("2026-12-06", TimeUtils.beijingWeekEnd("2026-11-30"))
    }

    @Test
    fun oldWeekFailedOrPendingStateDoesNotBlockNewWeekConfirmation() {
        val orders = listOf(
            order("PO-OLD-WEEK", "2026-12-20T23:50:00+08:00"), // 周日，属 2026-12-14 周
            order("PO-NEW-WEEK", "2026-12-21T00:10:00+08:00")  // 周一，属 2026-12-21 周
        )
        val states = listOf(
            state("PO-OLD-WEEK", SyncStatus.FAILED),
            state("PO-OLD-WEEK", SyncStatus.CONFLICT),
            state("PO-NEW-WEEK", SyncStatus.CONFIRMED)
        )
        val newScope = WeeklyPeriod.scope(orders, states, "buyer_a", "2026-12-21")
        assertEquals(listOf("PO-NEW-WEEK"), newScope.orders.map { it.orderNo })
        assertEquals(1, newScope.relevantStates.size)
        assertEquals(0, newScope.failedCount)
        assertEquals(0, newScope.conflictCount)
        assertTrue(newScope.allConfirmed)

        val oldScope = WeeklyPeriod.scope(orders, states, "buyer_a", "2026-12-14")
        assertEquals(listOf("PO-OLD-WEEK"), oldScope.orders.map { it.orderNo })
        assertEquals(2, oldScope.relevantStates.size)
        assertFalse(oldScope.allConfirmed)
    }

    @Test
    fun sameWeekFailedPendingOrConflictStillBlocksAndOtherOwnersAreIgnored() {
        val orders = listOf(
            order("PO-WEEK-A", "2026-12-23T09:00:00+08:00"),
            order("PO-WEEK-B", "2026-12-24T10:00:00+08:00"),
            order("PO-OTHER-OWNER", "2026-12-23T11:00:00+08:00", owner = "buyer_b"),
            order("PO-UNOWNED", "2026-12-23T12:00:00+08:00", owner = null)
        )
        val states = listOf(
            state("PO-WEEK-A", SyncStatus.CONFIRMED),
            state("PO-WEEK-B", SyncStatus.LOCAL_PENDING),
            state("PO-OTHER-OWNER", SyncStatus.FAILED, owner = "buyer_b"),
            state("PO-UNOWNED", SyncStatus.CONFLICT, owner = null)
        )
        val scope = WeeklyPeriod.scope(orders, states, "buyer_a", "2026-12-21")
        assertEquals(listOf("PO-WEEK-A", "PO-WEEK-B"), scope.orders.map { it.orderNo })
        assertEquals(2, scope.relevantStates.size)
        assertEquals(1, scope.pendingCount)
        assertFalse(scope.allConfirmed)

        val conflictScope = WeeklyPeriod.scope(
            orders,
            listOf(
                state("PO-WEEK-A", SyncStatus.CONFIRMED),
                state("PO-WEEK-B", SyncStatus.CONFLICT)
            ),
            "buyer_a",
            "2026-12-21"
        )
        assertEquals(1, conflictScope.conflictCount)
        assertFalse(conflictScope.allConfirmed)
    }

    @Test
    fun effectiveTimeMapAndEffectivePurchasedAtPreferApprovedTime() {
        val original = order("PO-EFF", "2027-01-04T10:10:00+08:00")
        val entity = com.canteen.purchase.data.OrderReviewStateEntity(
            orderNo = "PO-EFF",
            ownerUsername = "buyer_a",
            payloadJson = """{"status":"normal","effective_version":2,"effective_order":{"purchased_at":"2026-12-31T10:10:00+08:00","original_purchased_at":"2027-01-04T10:10:00+08:00","purchased_at_changed":true}}""",
            effectiveVersion = 2,
            latestEventVersion = 0,
            reviewStatus = "normal",
            correctionStatus = "",
            weekStart = null,
            weekEnd = null,
            weeklyStatus = null,
            syncedAt = 1L
        )
        val snapshot = ReviewSnapshot.parse(entity) ?: error("快照应可解析")
        assertEquals("2026-12-31T10:10:00+08:00", effectivePurchasedAt(original, snapshot))
        assertEquals("2027-01-04T10:10:00+08:00", effectivePurchasedAt(original, null))
        assertEquals(mapOf("PO-EFF" to "2026-12-31T10:10:00+08:00"), effectiveTimeMap(listOf(snapshot)))
        // 批准前（原单）在第 2027-01-04 周；批准后（生效版本）归 2026-12-28 周，旧周不再包含该单。
        assertEquals("2027-01-04", TimeUtils.beijingWeekStartOf(original.purchasedAt))
        val approved = WeeklyPeriod.scope(
            listOf(original), emptyList(), "buyer_a", "2026-12-28", effectiveTimeMap(listOf(snapshot))
        )
        assertEquals(listOf("PO-EFF"), approved.orders.map { it.orderNo })
        val oldWeek = WeeklyPeriod.scope(
            listOf(original), emptyList(), "buyer_a", "2027-01-04", effectiveTimeMap(listOf(snapshot))
        )
        assertTrue(oldWeek.orders.isEmpty())
    }

    @Test
    fun emptyWeekCannotBeConfirmed() {
        val scope = WeeklyPeriod.scope(emptyList(), emptyList(), "buyer_a", "2026-12-21")
        assertEquals(0, scope.orders.size)
        assertFalse(scope.allConfirmed)
    }
}