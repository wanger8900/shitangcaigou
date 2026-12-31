package com.canteen.purchase.sync

/**
 * R6-C4：批量审核状态比对的纯逻辑（可 JVM 单测，不触达框架/网络）。
 *
 * 批量接口返回轻量状态；本地已存相同版本/事件/周确认状态即判“无变更”，不逐单拉详情。
 * 版本缺失、不一致、归属不符或批量未覆盖时，再回退单详情补查。
 */
object ReviewBatchMatcher {

    data class LocalSnapshot(
        val effectiveVersion: Int,
        val latestEventVersion: Int,
        val weeklyStatus: String?,
        val voided: Boolean = false
    )

    data class BatchItem(
        val effectiveVersion: Int,
        val latestEventVersion: Int,
        val weeklyStatus: String?,
        val ownerUsername: String?,
        val voided: Boolean
    )

    fun ownerMatches(itemOwner: String?, owner: String): Boolean =
        itemOwner == null || itemOwner.isBlank() || itemOwner == owner

    /** 本地与批量项版本/事件/周确认状态一致即视为无变更，可跳过详情拉取。 */
    fun unchanged(local: LocalSnapshot?, item: BatchItem): Boolean {
        if (local == null) return false
        return local.effectiveVersion == item.effectiveVersion &&
            local.latestEventVersion == item.latestEventVersion &&
            local.weeklyStatus == item.weeklyStatus && local.voided == item.voided
    }

    /** 是否需要回退单详情补查：归属不符、本地缺失或版本有变更。 */
    fun needsDetail(local: LocalSnapshot?, item: BatchItem?, owner: String): Boolean {
        if (item == null) return true
        if (!ownerMatches(item.ownerUsername, owner)) return true
        return !unchanged(local, item)
    }
}
