package com.canteen.purchase.sync

import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.SyncStateEntity
import com.canteen.purchase.data.SyncStatus

/**
 * 第三阶段：周确认按“单据所属北京时间自然周”圈定范围。
 * 旧周的待传/失败/冲突不阻塞新周；同一周内任一待传/失败/冲突仍阻止确认。
 */
data class WeeklyScope(
    val weekStart: String,
    val orders: List<OrderEntity>,
    val relevantStates: List<SyncStateEntity>,
    val allConfirmed: Boolean,
    val pendingCount: Int,
    val failedCount: Int,
    val conflictCount: Int
)

object WeeklyPeriod {
    fun scope(
        orders: List<OrderEntity>,
        states: List<SyncStateEntity>,
        owner: String,
        weekStart: String,
        effectivePurchasedAtByOrder: Map<String, String> = emptyMap()
    ): WeeklyScope {
        val weekOrders = orders.filter { order ->
            val effectiveAt = effectivePurchasedAtByOrder[order.orderNo]?.takeIf { it.isNotBlank() } ?: order.purchasedAt
            !order.isDraft &&
                order.ownerUsername == owner &&
                TimeUtils.beijingWeekStartOf(effectiveAt) == weekStart
        }
        val orderNos = weekOrders.map { it.orderNo }.toSet()
        val relevant = states.filter { it.ownerUsername == owner && it.orderNo in orderNos }
        val pending = relevant.count {
            it.status == SyncStatus.LOCAL_PENDING || it.status == SyncStatus.UPLOADING
        }
        val failed = relevant.count { it.status == SyncStatus.FAILED }
        val conflict = relevant.count { it.status == SyncStatus.CONFLICT }
        val allConfirmed = weekOrders.isNotEmpty() &&
            relevant.isNotEmpty() &&
            relevant.all { it.status == SyncStatus.CONFIRMED }
        return WeeklyScope(
            weekStart = weekStart,
            orders = weekOrders,
            relevantStates = relevant,
            allConfirmed = allConfirmed,
            pendingCount = pending,
            failedCount = failed,
            conflictCount = conflict
        )
    }
}