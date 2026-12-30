package com.canteen.purchase.data

import com.canteen.purchase.sync.QueuePolicy
import com.canteen.purchase.sync.RecoveryKind

/** 一条已登记本地素材（照片/复称照），用于启动恢复比对。 */
data class RecoveryRecord(
    val key: String,
    val orderNo: String,
    /** 登记的本地成品路径；可空表示仅有队列任务、尚无成品文件。 */
    val filePath: String?,
    /** 同步状态：LOCAL_PENDING / UPLOADING / FAILED / CONFLICT / CONFIRMED 等；可空。 */
    val status: String?
)

/** 启动恢复扫描出的待核对/补证项；只提示，不自动删除用户凭证、不改金额。 */
data class RecoveryItem(
    val key: String,
    val orderNo: String,
    val kind: RecoveryKind,
    /** 可读说明，供界面展示。 */
    val detail: String
)

/**
 * R9-A02 启动恢复比对纯逻辑（可 JVM 单测）。
 *
 * - 已登记且文件在 → REGISTERED；已登记但文件缺失 → MISSING_FILE（提示补证/重传）。
 * - 磁盘上有暂存/成品但无登记记录 → ORPHAN_FILE（提示核对，不自动删除）。
 * - 结果不明（UPLOADING）登记项保留，归类由 [QueuePolicy.classifyLocal] 决定。
 */
object RecoveryScanner {

    fun scan(
        records: List<RecoveryRecord>,
        diskFiles: Set<String>,
        fileExists: (String) -> Boolean
    ): List<RecoveryItem> {
        val recordedPaths = mutableSetOf<String>()
        val items = mutableListOf<RecoveryItem>()

        for (record in records) {
            val path = record.filePath
            if (!path.isNullOrBlank()) recordedPaths.add(path)
            val hasRecord = record.key
            val exists = !path.isNullOrBlank() && fileExists(path)
            val kind = QueuePolicy.classifyLocal(
                state = record.status ?: "",
                hasLocalFile = exists,
                hasRecord = hasRecord
            )
            val detail = when (kind) {
                RecoveryKind.MISSING_FILE -> "已登记但本地成品缺失，需补证或重传：${record.orderNo}"
                RecoveryKind.ORPHAN_FILE -> "本地存在未登记文件，需核对归属：${record.orderNo}"
                RecoveryKind.CONFIRMED -> "已确认回执：${record.orderNo}"
                else -> "待同步：${record.orderNo}"
            }
            items.add(RecoveryItem(record.key, record.orderNo, kind, detail))
        }

        // 磁盘上未被任何登记记录引用的文件 → 孤儿文件，提示核对，不自动清理。
        for (disk in diskFiles) {
            if (disk in recordedPaths) continue
            items.add(
                RecoveryItem(
                    key = "orphan:$disk",
                    orderNo = "",
                    kind = RecoveryKind.ORPHAN_FILE,
                    detail = "本地存在未登记文件，需核对归属：$disk"
                )
            )
        }
        return items
    }
}
