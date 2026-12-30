package com.canteen.purchase.sync

import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStateEntity
import com.canteen.purchase.data.SyncStatus

/**
 * R9 同步队列分列与恢复判定纯规则（可 JVM 单测，不触达框架/网络/数据库）。
 *
 * - 采购单与照片进度分列计数；复称/异常定位到具体单件（由调用方按 itemKey/orderNo 取明细）。
 * - 暂停闭锁按服务+账号持久化（见 [AppStateStore]）；自动续传仍受闭锁抑制。
 * - 结果不明（UPLOADING 中断）不撤回已收项，按稳定标识查对或同标识重试。
 */
object QueuePolicy {

    /** 分类型、分状态的待办计数；照片与采购单互不顶替计数。 */
    data class TypeCount(
        val pending: Int = 0,
        val uploading: Int = 0,
        val failed: Int = 0,
        val conflict: Int = 0,
        val confirmed: Int = 0
    ) {
        /** 仍需上传/处理的项（不含已确认、不含冲突与失败之外的待人工项）。 */
        val outstanding: Int get() = pending + uploading + failed + conflict
    }

    data class QueueSplit(
        val orders: TypeCount = TypeCount(),
        val photos: TypeCount = TypeCount(),
        val reweighs: TypeCount = TypeCount()
    )

    private fun bucket(status: String): TypeCount {
        val (pending, uploading, failed, conflict, confirmed) = when (status) {
            SyncStatus.LOCAL_PENDING -> arrayOf(1, 0, 0, 0, 0)
            SyncStatus.UPLOADING -> arrayOf(0, 1, 0, 0, 0)
            SyncStatus.FAILED -> arrayOf(0, 0, 1, 0, 0)
            SyncStatus.CONFLICT -> arrayOf(0, 0, 0, 1, 0)
            SyncStatus.CONFIRMED -> arrayOf(0, 0, 0, 0, 1)
            else -> arrayOf(0, 0, 0, 0, 0)
        }
        return TypeCount(pending, uploading, failed, conflict, confirmed)
    }

    private fun TypeCount.plus(other: TypeCount) = TypeCount(
        pending = pending + other.pending,
        uploading = uploading + other.uploading,
        failed = failed + other.failed,
        conflict = conflict + other.conflict,
        confirmed = confirmed + other.confirmed
    )

    /** 按 itemType 分列汇总；采购单、复称、照片各自独立计数，不合并成一个总进度。 */
    fun split(states: List<SyncStateEntity>): QueueSplit {
        var orders = TypeCount()
        var photos = TypeCount()
        var reweighs = TypeCount()
        for (state in states) {
            when (state.itemType) {
                SyncItemTypes.ORDER -> orders = orders.plus(bucket(state.status))
                SyncItemTypes.PHOTO -> photos = photos.plus(bucket(state.status))
                SyncItemTypes.REWEIGH -> reweighs = reweighs.plus(bucket(state.status))
                else -> Unit
            }
        }
        return QueueSplit(orders, photos, reweighs)
    }

    /**
     * 中断后结果不明的项是否需要查对/重试：仅 UPLOADING 在进程中断后视为结果不明；
     * 已确认/待传/失败/冲突保持原样，不撤回、不清除。
     */
    fun outcomeUnknown(status: String): Boolean = status == SyncStatus.UPLOADING

    /** 结果不明项按稳定标识重试/查对；同一 client 标识不重复新增记录。 */
    fun retryByIdempotencyKey(status: String): Boolean = outcomeUnknown(status)

    /**
     * 启动恢复分类：用于给用户可见提示，不静默改写订单/复称/金额。
     * 见 [RecoveryKind]。
     */
    fun classifyLocal(state: String, hasLocalFile: Boolean, hasRecord: String?): RecoveryKind {
        val recorded = !hasRecord.isNullOrBlank()
        return when {
            recorded && !hasLocalFile -> RecoveryKind.MISSING_FILE
            !recorded && hasLocalFile -> RecoveryKind.ORPHAN_FILE
            state == SyncStatus.CONFIRMED -> RecoveryKind.CONFIRMED
            recorded -> RecoveryKind.REGISTERED
            else -> RecoveryKind.PENDING
        }
    }
}

/** 启动恢复时本地素材/记录的分类；只提示核对与补证，不自动清理旧账。 */
enum class RecoveryKind {
    /** 已登记且有本地文件（历史待传/已确认按状态另判）。 */
    REGISTERED,
    /** 有本地临时/成品文件但无登记记录：提示核对，不自动删除。 */
    ORPHAN_FILE,
    /** 已登记但缺本地文件：提示补证/重传。 */
    MISSING_FILE,
    /** 已回执确认。 */
    CONFIRMED,
    /** 待传历史项。 */
    PENDING
}
