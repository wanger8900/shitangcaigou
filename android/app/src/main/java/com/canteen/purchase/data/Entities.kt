package com.canteen.purchase.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "orders")
data class OrderEntity(
    @PrimaryKey val orderNo: String,
    val purchaser: String,
    val merchant: String,
    val purchasedAt: String,
    val paymentMethod: String,
    val receiptStatus: String,
    val paid: String,
    val refund: String,
    val reimbursed: String,
    val differenceReason: String,
    val isDraft: Boolean,
    val createdAt: Long,
    val savedAt: Long?,
    /** R1：创建/正式保存时的登录采购人；null 表示尚未归属的旧离线资料。 */
    val ownerUsername: String? = null
)

@Entity(
    tableName = "order_lines",
    primaryKeys = ["orderNo", "lineNo"],
    foreignKeys = [
        ForeignKey(
            entity = OrderEntity::class,
            parentColumns = ["orderNo"],
            childColumns = ["orderNo"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class OrderLineEntity(
    val orderNo: String,
    val lineNo: Int,
    val name: String,
    val qty: String,
    val unit: String,
    val price: String,
    val subtotal: String,
    /** 物品分类；旧数据为 NULL，读取/上送时归一为「其他」。 */
    val category: String? = null
)

@Entity(
    tableName = "reweigh_events",
    primaryKeys = ["eventId"],
    foreignKeys = [
        ForeignKey(
            entity = OrderEntity::class,
            parentColumns = ["orderNo"],
            childColumns = ["orderNo"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["orderNo", "lineNo", "version"], unique = true),
        Index(value = ["orderNo", "lineNo"])
    ]
)
data class ReweighEventEntity(
    val eventId: String,
    val orderNo: String,
    val lineNo: Int,
    val version: Int,
    val received: String,
    val receivedUnit: String,
    val weighedAt: String,
    val recordedAt: String,
    val reason: String
)

@Entity(
    tableName = "sync_states",
    indices = [Index("orderNo")]
)
data class SyncStateEntity(
    @PrimaryKey val itemKey: String,
    val itemType: String,
    val orderNo: String,
    val ownerUsername: String?,
    val status: String,
    val attempts: Int,
    val lastError: String?,
    val serverReceivedAt: String?,
    val updatedAt: Long,
    /** R1：网络/5xx 可自动退避重试；4xx 业务拒绝不可重试，避免冲突死循环。 */
    val retryable: Boolean = true
)

object SyncStatus {
    const val LOCAL_PENDING = "LOCAL_PENDING"
    const val UPLOADING = "UPLOADING"
    const val FAILED = "FAILED"
    const val CONFLICT = "CONFLICT"
    const val CONFIRMED = "CONFIRMED"
}

object SyncItemTypes {
    const val ORDER = "ORDER"
    const val REWEIGH = "REWEIGH"
    const val PHOTO = "PHOTO"

    fun orderKey(orderNo: String) = "$ORDER:$orderNo"
    fun reweighKey(eventId: String) = "$REWEIGH:$eventId"
    fun photoKey(photoId: String) = "$PHOTO:$photoId"
}

/**
 * R2：按账号离线保存服务端审核结果、当前生效版本与所属周确认状态。
 * payloadJson 为服务端 /api/v1/orders/{orderNo}/review 的完整响应快照；
 * 不与本地原单表混写，旧离线原单/草稿/复称/照片永不被服务端新版覆盖。
 */
@Entity(
    tableName = "order_review_states",
    primaryKeys = ["orderNo", "ownerUsername"]
)
data class OrderReviewStateEntity(
    val orderNo: String,
    val ownerUsername: String,
    val payloadJson: String,
    val effectiveVersion: Int,
    val latestEventVersion: Int,
    val reviewStatus: String,
    val correctionStatus: String,
    val weekStart: String?,
    val weekEnd: String?,
    val weeklyStatus: String?,
    val syncedAt: Long
)

@Entity(
    tableName = "photos",
    primaryKeys = ["photoId"],
    foreignKeys = [
        ForeignKey(
            entity = OrderEntity::class,
            parentColumns = ["orderNo"],
            childColumns = ["orderNo"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("orderNo")]
)
data class PhotoEntity(
    val photoId: String,
    val orderNo: String,
    val lineNo: Int?,
    val reweighVersion: Int?,
    val category: String,
    val source: String,
    val originalPath: String,
    val watermarkedPath: String,
    val eventTime: String,
    val eventTimeEpochMs: Long,
    val createdAt: Long,
    /** R9 v1 单图协议：成品 JPEG 字节 SHA-256；旧双图记录为 null。 */
    val finalSha256: String? = null,
    /** R9 v1 成品字节数；旧记录为 null。 */
    val finalSize: Long? = null,
    /** R9 v1 成品像素宽/高；旧记录为 null。 */
    val width: Int? = null,
    val height: Int? = null,
    /** R9 v1 协议标识：`r9-single-v1`；历史双图记录为 null。 */
    val protocol: String? = null
)