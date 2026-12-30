package com.canteen.purchase.sync

import com.canteen.purchase.data.SyncStatus

/**
 * R6-C1/C2：同步取消/续传/回执归属的纯决策规则（可 JVM 单测）。
 * 不触达框架、网络与数据库；不删照片与本地数据，不触发周确认。
 */
object SyncCancelPolicy {

    /**
     * 主动取消时的状态回滚：仅把留在 UPLOADING 的项退回本地待传；
     * 已确认/失败/冲突/待传项保持原样，不撤回、不删除、不计失败。
     */
    fun rollbackOnCancel(status: String): String =
        if (status == SyncStatus.UPLOADING) SyncStatus.LOCAL_PENDING else status

    /**
     * 闭锁后是否允许自动续传：主动取消闭锁期间，自动（网络/前台/定时）重启被抑制，
     * 只有本人手动继续可解除闭锁并只传剩余项。
     */
    fun autoResumeAllowed(latched: Boolean, manual: Boolean): Boolean = !latched || manual

    /** 防重复点击：同步进行中（含取消等待中）不允许再次发起。 */
    fun canStartSync(syncing: Boolean): Boolean = !syncing

    /** 迟到回执按原批次/账号识别：单号与账号都一致才接受，避免串单。 */
    fun receiptMatches(expectedOrderNo: String?, expectedOwner: String?, orderNo: String, owner: String): Boolean =
        expectedOrderNo == orderNo && expectedOwner == owner
}
