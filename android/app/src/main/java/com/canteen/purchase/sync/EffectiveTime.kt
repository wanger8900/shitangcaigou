package com.canteen.purchase.sync

import com.canteen.purchase.data.OrderEntity

/**
 * R1 改期一致性：列表、筛选、排序、分组、统计与所属周统一优先使用服务端生效采购时间；
 * 尚未同步、待审或驳回时使用原单采购时间；本地原单 purchasedAt 永不改写。
 */
fun effectivePurchasedAt(order: OrderEntity, snapshot: ReviewSnapshot?): String {
    val effective = snapshot?.effectivePurchasedAt?.trim()
    return if (!effective.isNullOrEmpty() && effective != "null") effective else order.purchasedAt
}

fun effectiveTimeMap(snapshots: Collection<ReviewSnapshot>): Map<String, String> =
    snapshots.mapNotNull { snapshot ->
        val time = snapshot.effectivePurchasedAt?.trim()
        if (!time.isNullOrEmpty() && time != "null") snapshot.orderNo to time else null
    }.toMap()