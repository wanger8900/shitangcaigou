package com.canteen.purchase.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface PurchaseDao {
    @Query(
        "SELECT * FROM orders ORDER BY CASE WHEN isDraft = 1 THEN 1 ELSE 0 END, " +
            "COALESCE(savedAt, createdAt) DESC, createdAt DESC"
    )
    fun observeOrders(): Flow<List<OrderEntity>>

    @Query("SELECT * FROM orders WHERE orderNo = :orderNo LIMIT 1")
    fun observeOrder(orderNo: String): Flow<OrderEntity?>

    @Query("SELECT * FROM orders WHERE orderNo = :orderNo LIMIT 1")
    suspend fun getOrder(orderNo: String): OrderEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOrder(order: OrderEntity)

    /** 原地更新采购单，不删除父行，避免外键级联误删草稿已拍的照片或同步状态。 */
    @Update
    suspend fun updateOrder(order: OrderEntity): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOrder(order: OrderEntity): Long

    @Query("DELETE FROM orders WHERE orderNo = :orderNo")
    suspend fun deleteOrder(orderNo: String)

    @Query("UPDATE orders SET ownerUsername = :owner WHERE orderNo = :orderNo")
    suspend fun updateOrderOwner(orderNo: String, owner: String?)

    @Query("DELETE FROM order_lines WHERE orderNo = :orderNo")
    suspend fun deleteLines(orderNo: String)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertLines(lines: List<OrderLineEntity>)

    @Query("SELECT * FROM order_lines ORDER BY orderNo, lineNo")
    fun observeAllLines(): Flow<List<OrderLineEntity>>

    @Query("SELECT * FROM order_lines WHERE orderNo = :orderNo ORDER BY lineNo")
    fun observeLines(orderNo: String): Flow<List<OrderLineEntity>>

    @Query("SELECT * FROM order_lines WHERE orderNo = :orderNo ORDER BY lineNo")
    suspend fun getLines(orderNo: String): List<OrderLineEntity>

    @Query("SELECT * FROM order_lines WHERE orderNo = :orderNo AND lineNo = :lineNo LIMIT 1")
    suspend fun getLine(orderNo: String, lineNo: Int): OrderLineEntity?

    @Query("SELECT * FROM reweigh_events ORDER BY orderNo, lineNo, version")
    fun observeAllEvents(): Flow<List<ReweighEventEntity>>

    @Query("SELECT * FROM reweigh_events WHERE orderNo = :orderNo ORDER BY lineNo, version")
    fun observeEvents(orderNo: String): Flow<List<ReweighEventEntity>>

    @Query("SELECT * FROM reweigh_events WHERE orderNo = :orderNo AND lineNo = :lineNo ORDER BY version")
    fun observeEventsForLine(orderNo: String, lineNo: Int): Flow<List<ReweighEventEntity>>

    @Query("SELECT MAX(version) FROM reweigh_events WHERE orderNo = :orderNo AND lineNo = :lineNo")
    suspend fun maxVersion(orderNo: String, lineNo: Int): Int?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertReweigh(event: ReweighEventEntity)

    @Query("SELECT * FROM photos WHERE orderNo = :orderNo ORDER BY createdAt")
    fun observePhotos(orderNo: String): Flow<List<PhotoEntity>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertPhoto(photo: PhotoEntity)

    @Query("SELECT * FROM sync_states")
    fun observeSyncStates(): Flow<List<SyncStateEntity>>

    @Query("SELECT * FROM sync_states")
    suspend fun getSyncStates(): List<SyncStateEntity>

    @Query("SELECT * FROM sync_states WHERE itemKey = :itemKey LIMIT 1")
    suspend fun getSyncState(itemKey: String): SyncStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSyncState(state: SyncStateEntity)

    @Query("SELECT * FROM orders WHERE isDraft = 0")
    suspend fun getFormalOrders(): List<OrderEntity>

    @Query("SELECT * FROM photos")
    suspend fun getAllPhotos(): List<PhotoEntity>

    @Query("SELECT * FROM reweigh_events WHERE orderNo = :orderNo ORDER BY lineNo, version")
    suspend fun getEventsForOrderOnce(orderNo: String): List<ReweighEventEntity>

    @Query("SELECT * FROM photos WHERE orderNo = :orderNo ORDER BY createdAt")
    suspend fun getPhotosForOrderOnce(orderNo: String): List<PhotoEntity>

    // ---------- R2：按账号保存的审核结果 / 有效版本 ----------
    @Query("SELECT * FROM order_review_states WHERE ownerUsername = :owner")
    fun observeReviewStates(owner: String): Flow<List<OrderReviewStateEntity>>

    @Query("SELECT * FROM order_review_states WHERE ownerUsername = :owner")
    suspend fun getReviewStates(owner: String): List<OrderReviewStateEntity>

    @Query("SELECT * FROM order_review_states WHERE orderNo = :orderNo AND ownerUsername = :owner LIMIT 1")
    fun observeReviewState(orderNo: String, owner: String): Flow<OrderReviewStateEntity?>

    @Query("SELECT * FROM order_review_states WHERE orderNo = :orderNo AND ownerUsername = :owner LIMIT 1")
    suspend fun getReviewState(orderNo: String, owner: String): OrderReviewStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReviewState(state: OrderReviewStateEntity)
}