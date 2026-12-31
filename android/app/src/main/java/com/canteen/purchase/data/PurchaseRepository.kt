package com.canteen.purchase.data

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.calc.ItemCategories
import com.canteen.purchase.calc.OrderValidation
import com.canteen.purchase.calc.PurchaseCalculator
import com.canteen.purchase.calc.PurchaseValidationException
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.media.PhotoRequest
import com.canteen.purchase.media.PhotoStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

data class OrderSummary(
    val order: OrderEntity,
    val lines: List<OrderLineEntity>,
    val latestByLineNo: Map<Int, ReweighEventEntity>,
    val reweighedCount: Int,
    val totalLines: Int
)

private data class ActiveAccess(val username: String? = null, val role: String? = null)

class PurchaseRepository(
    private val database: PurchaseDatabase,
    context: Context
) {
    private val dao = database.purchaseDao()
    private val photoStorage = PhotoStorage(context)
    private val activeAccess = MutableStateFlow(ActiveAccess())
    /** 正式采购单/复称/照片已入本地队列时通知自动续传器（由 SyncManager 注入）。 */
    @Volatile
    var onSyncNeeded: (() -> Unit)? = null

    /** 测试进程内让下一次草稿保存失败一次，用于验证失败提示与重试；默认关闭。 */
    @Volatile
    var failNextDraftSaveForTest: Boolean = false

    fun setActiveSession(username: String?, role: String?) {
        activeAccess.value = ActiveAccess(username, role)
    }

    fun setActiveOwner(username: String?) {
        activeAccess.value = ActiveAccess(username, if (username == null) null else activeAccess.value.role ?: "purchaser")
    }

    fun currentOwner(): String? = activeAccess.value.username
    fun currentRole(): String? = activeAccess.value.role
    fun currentSessionActive(): Boolean = activeAccess.value.username != null

    private fun isPrivilegedWriter(access: ActiveAccess): Boolean =
        access.username == null || access.role == "purchaser"

    private fun requireWritable() {
        if (!isPrivilegedWriter(activeAccess.value)) {
            throw PurchaseValidationException("管理员为只读角色，不能在本机新增或修改采购资料")
        }
    }

    /** 未登录只显示未归属旧资料；采购人显示本人归属 + 未归属；管理员不显示任何本机采购资料。 */
    private fun isVisible(order: OrderEntity, access: ActiveAccess): Boolean {
        if (access.username == null) return order.ownerUsername == null
        if (access.role == "admin") return false
        return order.ownerUsername == null || order.ownerUsername == access.username
    }

    private fun createOwnerForNewRecord(): String? {
        val access = activeAccess.value
        return if (access.role == "purchaser") access.username else null
    }

    private fun notifySyncNeeded() {
        onSyncNeeded?.invoke()
    }

    fun observeSyncStates(): Flow<List<SyncStateEntity>> = dao.observeSyncStates()

    fun observeUnownedFormalOrders(): Flow<List<OrderEntity>> = dao.observeOrders().let { ordersFlow ->
        ordersFlow.combine(activeAccess) { orders, access ->
            orders.filter { order ->
                !order.isDraft && order.ownerUsername == null && isVisible(order, access)
            }
        }
    }

    fun observeOrders(): Flow<List<OrderEntity>> = dao.observeOrders()
    fun observeOrder(orderNo: String): Flow<OrderEntity?> =
        combine(dao.observeOrder(orderNo), activeAccess) { order, access ->
            order?.takeIf { isVisible(it, access) }
        }

    fun observeLines(orderNo: String): Flow<List<OrderLineEntity>> =
        combine(dao.observeLines(orderNo), dao.observeOrder(orderNo), activeAccess) { lines, order, access ->
            if (order != null && isVisible(order, access)) lines else emptyList()
        }

    fun observeEvents(orderNo: String): Flow<List<ReweighEventEntity>> =
        combine(dao.observeEvents(orderNo), dao.observeOrder(orderNo), activeAccess) { events, order, access ->
            if (order != null && isVisible(order, access)) events else emptyList()
        }

    fun observeEventsForLine(orderNo: String, lineNo: Int): Flow<List<ReweighEventEntity>> =
        combine(
            dao.observeEventsForLine(orderNo, lineNo),
            dao.observeOrder(orderNo),
            activeAccess
        ) { events, order, access ->
            if (order != null && isVisible(order, access)) events else emptyList()
        }

    fun observePhotos(orderNo: String): Flow<List<PhotoEntity>> =
        combine(dao.observePhotos(orderNo), dao.observeOrder(orderNo), activeAccess) { photos, order, access ->
            if (order != null && isVisible(order, access)) photos else emptyList()
        }

    /** R2：仅当当前登录采购人本人且单据可见时，才返回该账号离线保存的审核结果/有效版本。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeReviewState(orderNo: String): Flow<OrderReviewStateEntity?> =
        combine(dao.observeOrder(orderNo), activeAccess) { order, access -> order to access }
            .flatMapLatest { (order, access) ->
                val owner = access.username
                if (order == null || !isVisible(order, access) || (access.username != null && access.role != "purchaser")) {
                    kotlinx.coroutines.flow.flowOf(null)
                } else {
                    dao.observeReviewState(orderNo, owner ?: "")
                }
            }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeCurrentReviewStates(): Flow<List<OrderReviewStateEntity>> =
        activeAccess.flatMapLatest { access ->
            val owner = access.username
            if (access.username != null && access.role != "purchaser") {
                kotlinx.coroutines.flow.flowOf(emptyList())
            } else {
                dao.observeReviewStates(owner ?: "")
            }
        }

    fun observeSummaries(): Flow<List<OrderSummary>> = combine(
        dao.observeOrders(),
        dao.observeAllLines(),
        dao.observeAllEvents(),
        activeAccess
    ) { orders, allLines, allEvents, access ->
        val linesByOrder = allLines.groupBy { it.orderNo }
        val latestByOrder = allEvents.groupBy { it.orderNo }.mapValues { (_, events) ->
            events.groupBy { it.lineNo }.mapValues { (_, lineEvents) ->
                lineEvents.maxByOrNull { it.version }!!
            }
        }
        val visibleOrders = orders.filter { isVisible(it, access) }
        visibleOrders.map { order ->
            val lines = linesByOrder[order.orderNo].orEmpty()
            val latest = latestByOrder[order.orderNo].orEmpty()
            OrderSummary(
                order = order,
                lines = lines,
                latestByLineNo = latest,
                reweighedCount = lines.count { latest[it.lineNo] != null },
                totalLines = lines.size
            )
        }
    }

    suspend fun getOrder(orderNo: String): OrderEntity? =
        dao.getOrder(orderNo)?.takeIf { isVisible(it, activeAccess.value) }

    suspend fun getLines(orderNo: String): List<OrderLineEntity> {
        val order = dao.getOrder(orderNo) ?: return emptyList()
        return if (isVisible(order, activeAccess.value)) dao.getLines(orderNo) else emptyList()
    }

    /** 空表或删空时清理尚未正式提交的草稿；已有照片或已正式保存的单据永不在此处删除。 */
    suspend fun deleteDraftIfEmpty(orderNo: String) {
        requireWritable()
        database.withTransaction {
            val existing = dao.getOrder(orderNo) ?: return@withTransaction
            if (!existing.isDraft || !isVisible(existing, activeAccess.value)) return@withTransaction
            if (dao.getPhotosForOrderOnce(orderNo).isNotEmpty()) return@withTransaction
            dao.deleteOrder(orderNo)
        }
    }

    /** 保存草稿：允许字段未填完，同一单号重复保存只更新同一条草稿；登录期间新建草稿归属当前账号。 */
    suspend fun saveDraft(form: OrderForm, pendingLines: Set<Int> = emptySet()): String {
        requireWritable()
        // 仅仪器测试用来复现“草稿写入失败→可见可重试”的短暂存储故障；正常使用恒为 false。
        if (failNextDraftSaveForTest) {
            failNextDraftSaveForTest = false
            throw IOException("模拟本机存储暂不可用")
        }
        if (form.orderNo.isBlank()) throw PurchaseValidationException("缺少固定单号")
        val now = System.currentTimeMillis()
        val draftTime = runCatching { TimeUtils.normalizePurchasedAt(form.purchasedAtText, TimeUtils.BEIJING_ZONE) }
            .getOrElse { form.purchasedAtText.trim() }
        val inputLines = form.lines.map { line ->
            val subtotal = try {
                val qty = PurchaseCalculator.parseDecimal(line.qty, "数量")
                val price = PurchaseCalculator.parseNonNegative(line.price, "单价")
                PurchaseCalculator.formatMoney(PurchaseCalculator.roundMoney(qty.multiply(price)))
            } catch (_: Exception) {
                // 空价、半填或非法值不折算为 0.00；只有用户明确填 0 才是 0.00。
                ""
            }
            OrderLineEntity(
                orderNo = form.orderNo,
                lineNo = line.lineNo,
                name = line.name.trim(),
                qty = line.qty.trim(),
                unit = line.unit.trim(),
                price = line.price.trim(),
                subtotal = subtotal,
                category = ItemCategories.normalizeCategory(line.category)
            )
        }
        database.withTransaction {
            val active = activeAccess.value
            val existing = dao.getOrder(form.orderNo)
            if (existing != null) {
                if (!isVisible(existing, active)) {
                    throw PurchaseValidationException("当前账号无权查看或修改该采购单")
                }
                if (!existing.isDraft) {
                    return@withTransaction
                }
            }
            val owner = existing?.ownerUsername ?: createOwnerForNewRecord()
            val reserved = dao.getPhotosForOrderOnce(form.orderNo).mapNotNull { it.lineNo }.toSet() + pendingLines
            // 草稿的空白带图行也占用原行号，重新打开时不可将其分配给新商品。
            val lineEntities = inputLines.filter {
                it.lineNo in reserved || it.name.isNotBlank() || it.qty.isNotBlank() || it.price.isNotBlank()
            }
            if (!lineEntities.map { it.lineNo }.containsAll(reserved)) {
                throw PurchaseValidationException("已有照片的物品不能直接删除，请保留原商品")
            }
            val draftEntity = OrderEntity(
                orderNo = form.orderNo,
                purchaser = form.purchaser.trim(),
                merchant = form.merchant.trim(),
                purchasedAt = draftTime,
                paymentMethod = form.paymentMethod.trim(),
                receiptStatus = form.receiptStatus.trim(),
                paid = form.paid.trim(),
                refund = form.refund.trim(),
                reimbursed = form.reimbursed.trim(),
                differenceReason = form.differenceReason.trim(),
                isDraft = true,
                createdAt = existing?.createdAt ?: now,
                savedAt = null,
                ownerUsername = owner
            )
            // 不用 REPLACE：它先删父行，会触发外键级联把草稿已拍的照片一并删掉。
            if (existing != null) dao.updateOrder(draftEntity) else dao.insertOrder(draftEntity)
            dao.deleteLines(form.orderNo)
            if (lineEntities.isNotEmpty()) dao.insertLines(lineEntities)
        }
        return form.orderNo
    }

    /** 照片失败时仍是可编辑草稿，不产生正式单或订单上传任务。 */
    suspend fun finalizeDraft(form: OrderForm, pendingLines: Set<Int>, savePhotos: suspend () -> Unit): String {
        saveDraft(form, pendingLines)
        savePhotos()
        return saveOrder(form)
    }

    /**
     * 正式保存采购单。已正式保存的同一单号直接返回原单，重复点击不会新增第二单。
     * 登录采购人新建的单归属当前账号并进入自动同步队列；未登录创建的单保持未归属，等待显式认领。
     */
    suspend fun saveOrder(form: OrderForm): String {
        requireWritable()
        if (form.orderNo.isBlank()) throw PurchaseValidationException("缺少固定单号")
        val errors = OrderValidation.validateForSave(form)
        if (errors.isNotEmpty()) throw PurchaseValidationException(errors.joinToString("；"))
        val purchasedAt = TimeUtils.normalizePurchasedAt(form.purchasedAtText, TimeUtils.BEIJING_ZONE)
        val computed = OrderValidation.computeOrder(form)
        val lineEntities = computed.lines.map { item ->
            OrderLineEntity(
                orderNo = form.orderNo,
                lineNo = item.lineNo,
                name = item.name,
                qty = item.qty,
                unit = item.unit,
                price = item.price,
                subtotal = item.subtotal,
                category = ItemCategories.normalizeCategory(item.category)
            )
        }
        var ownerForQueue: String? = null
        var newlyQueued = false
        val result = database.withTransaction {
            val active = activeAccess.value
            val existing = dao.getOrder(form.orderNo)
            if (existing != null && !existing.isDraft) {
                if (!isVisible(existing, active)) {
                    throw PurchaseValidationException("当前账号无权查看或修改该采购单")
                }
                // 双击复用同一单。内容变化时不把旧单当作本次保存成功。
                if (existing.paid.toBigDecimalOrNull()?.let { PurchaseCalculator.roundMoney(it) } != computed.paid.toBigDecimal() ||
                    existing.merchant != form.merchant.trim() || dao.getLines(form.orderNo) != lineEntities) {
                    throw PurchaseValidationException("该单已正式保存，本次修改未写入，请核对原单")
                }
                ownerForQueue = existing.ownerUsername
                return@withTransaction existing.orderNo
            }
            if (existing != null && !isVisible(existing, active)) {
                throw PurchaseValidationException("当前账号无权查看或修改该采购单")
            }
            val now = System.currentTimeMillis()
            val owner = existing?.ownerUsername ?: createOwnerForNewRecord()
            ownerForQueue = owner
            newlyQueued = CommitPlan.shouldQueue(owner)
            val validLines = lineEntities.map { it.lineNo }.toSet()
            if (dao.getPhotosForOrderOnce(form.orderNo).any { it.lineNo != null && it.lineNo !in validLines }) {
                throw PurchaseValidationException("已有照片的物品不能留空，请补全原商品")
            }
            val formalEntity = OrderEntity(
                orderNo = form.orderNo,
                purchaser = form.purchaser.trim(),
                merchant = form.merchant.trim(),
                purchasedAt = purchasedAt,
                paymentMethod = form.paymentMethod.trim(),
                receiptStatus = form.receiptStatus.trim(),
                paid = computed.paid,
                refund = form.refund.trim().ifBlank { "0" },
                reimbursed = form.reimbursed.trim().ifBlank { "0" },
                differenceReason = form.differenceReason.trim(),
                isDraft = false,
                createdAt = existing?.createdAt ?: now,
                savedAt = now,
                ownerUsername = owner
            )
            // 草稿转正式单同样原地 UPDATE，保留草稿阶段已拍的票据/秤面照片与所属同步状态。
            if (existing != null) dao.updateOrder(formalEntity) else dao.insertOrder(formalEntity)
            dao.deleteLines(form.orderNo)
            dao.insertLines(lineEntities)
            // 待传队列与订单/明细同事务写入；提交失败整体回滚，不留半条队列。
            if (CommitPlan.shouldQueue(owner)) {
                upsertOwnedStateInTx(
                    owner = owner!!,
                    itemType = SyncItemTypes.ORDER,
                    itemKey = SyncItemTypes.orderKey(form.orderNo),
                    orderNo = form.orderNo
                )
            }
            form.orderNo
        }
        // 事务提交成功后通知/调度失败不得回滚已保存订单；此处仅触发续传，失败由同步层处理。
        if (newlyQueued) notifySyncNeeded()
        return result
    }

    /**
     * 追加一版复称或更正。只追加事件，不改采购单、原明细、历史或付款金额。
     */
    suspend fun recordReweigh(
        orderNo: String,
        lineNo: Int,
        receivedRaw: String,
        receivedUnitRaw: String,
        reasonRaw: String,
        capture: File? = null,
        expectedVersion: Int? = null
    ): ReweighEventEntity {
        val photoFile = requireNotNull(capture) { "请先拍摄本次到货照片" }
        requireWritable()
        val receivedUnit = receivedUnitRaw.trim()
        val reason = reasonRaw.trim()
        // 先单独校验数值和单位非空，避免用占位行掩盖原始错误信息。
        val receivedValue = PurchaseCalculator.parseNonNegative(receivedRaw, "复称数量")
        if (receivedUnit.isEmpty()) throw PurchaseValidationException("请选择或填写复称单位")

        var ownerForQueue: String? = null
        var staged: PhotoEntity? = null
        val created = try {
            database.withTransaction {
                val active = activeAccess.value
                val order = dao.getOrder(orderNo) ?: throw PurchaseValidationException("采购单不存在")
                if (!isVisible(order, active)) throw PurchaseValidationException("当前账号无权查看或修改该采购单")
                if (order.isDraft) throw PurchaseValidationException("草稿尚未正式保存，不能复称")
                val line = dao.getLine(orderNo, lineNo) ?: throw PurchaseValidationException("明细行不存在")
                val evaluation = PurchaseCalculator.evaluateLine(line.qty, line.unit, receivedRaw, receivedUnit)
                if (evaluation.status == PurchaseCalculator.STATUS_INCOMPARABLE_UNIT) {
                    throw PurchaseValidationException(
                        "单位不可比：采购单位为「${line.unit}」，复称单位为「$receivedUnit」，不能换算差异。请使用公斤、斤、克或与采购单位相同的单位。"
                    )
                }
                val latestVersion = dao.maxVersion(orderNo, lineNo) ?: 0
                if (expectedVersion != null && latestVersion != expectedVersion) {
                    throw PurchaseValidationException("实收记录已更新，请重新核对")
                }
                if (latestVersion > 0 && reason.isEmpty()) {
                    throw PurchaseValidationException("更正复称必须填写非空原因")
                }
                ownerForQueue = order.ownerUsername
                val now = TimeUtils.nowIso()
                val event = ReweighEventEntity(
                    eventId = "RW-${UUID.randomUUID()}",
                    orderNo = orderNo,
                    lineNo = lineNo,
                    version = latestVersion + 1,
                    received = PurchaseCalculator.formatQuantity(receivedValue),
                    receivedUnit = receivedUnit,
                    weighedAt = now,
                    recordedAt = now,
                    reason = reason
                )
                val request = PhotoRequest(orderNo, lineNo, event.version, com.canteen.purchase.media.PhotoCategories.REWEIGH)
                val photo = withContext(Dispatchers.IO) {
                    val copy = File.createTempFile("rw_", ".jpg", photoFile.parentFile)
                    try {
                        photoFile.copyTo(copy, overwrite = true)
                        photoStorage.persistFromCapture(request, copy).also { staged = it }
                    } finally { copy.delete() }
                }
                dao.insertReweigh(event)
                dao.insertPhoto(photo)
                // 复称事件与待传队列同事务写入；提交成功后通知失败不回滚已保存事件。
                val ownerTx = order.ownerUsername
                if (CommitPlan.shouldQueue(ownerTx)) {
                    upsertOwnedStateInTx(
                        owner = ownerTx!!,
                        itemType = SyncItemTypes.REWEIGH,
                        itemKey = SyncItemTypes.reweighKey(event.eventId),
                        orderNo = orderNo
                    )
                }
                if (ownerTx != null && CommitPlan.shouldQueue(ownerTx)) {
                    upsertOwnedStateInTx(ownerTx, SyncItemTypes.PHOTO, SyncItemTypes.photoKey(photo.photoId), orderNo)
                }
                event
            }
        } catch (e: Exception) {
            staged?.let { photo ->
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    if (dao.getAllPhotos().none { it.photoId == photo.photoId }) {
                        listOfNotNull(photo.originalPath, photo.watermarkedPath).distinct().forEach { File(it).delete() }
                    }
                }
            }
            throw e
        }
        photoFile.delete()
        if (ownerForQueue != null) notifySyncNeeded()
        return created
    }

    private suspend fun ensureOwnedState(
        owner: String?,
        itemType: String,
        itemKey: String,
        orderNo: String
    ) {
        if (owner == null) return
        upsertOwnedStateInTx(owner, itemType, itemKey, orderNo)
    }

    /**
     * 待传队列写入（事务内复用，不另起事务）。已存在状态时保留其状态/尝试次数/上次错误与回执时间，
     * 仅在无归属记录时新建 LOCAL_PENDING；不得把已确认/冲突结果重置为待传。
     */
    private suspend fun upsertOwnedStateInTx(
        owner: String,
        itemType: String,
        itemKey: String,
        orderNo: String
    ) {
        val existing = dao.getSyncState(itemKey)
        val now = System.currentTimeMillis()
        dao.upsertSyncState(
            SyncStateEntity(
                itemKey = itemKey,
                itemType = itemType,
                orderNo = orderNo,
                ownerUsername = owner,
                status = existing?.status ?: SyncStatus.LOCAL_PENDING,
                attempts = existing?.attempts ?: 0,
                lastError = existing?.lastError,
                serverReceivedAt = existing?.serverReceivedAt,
                updatedAt = now,
                retryable = existing?.retryable ?: true
            )
        )
    }

    /**
     * 登录采购人显式确认归属：把尚无归属的旧离线采购单、复称、照片归到当前账号并进入待同步队列。
     * 管理员不能认领，未登录/其他账号不可调用；已归属资料不会被改写。
     */
    suspend fun claimUnownedOrders(username: String): Int {
        val active = activeAccess.value
        if (active.username != username || active.role != "purchaser") {
            throw IllegalStateException("仅当前登录的采购人可确认旧离线资料归属；管理员为只读角色")
        }
        val count = database.withTransaction {
            val now = System.currentTimeMillis()
            val formalOrders = dao.getFormalOrders()
            val unownedOrderNos = formalOrders
                .filter { it.ownerUsername == null }
                .map { it.orderNo }
            if (unownedOrderNos.isEmpty()) return@withTransaction 0
            val unownedSet = unownedOrderNos.toSet()
            val states = dao.getSyncStates().associateBy { it.itemKey }
            for (orderNo in unownedOrderNos) {
                dao.updateOrderOwner(orderNo, username)
                val key = SyncItemTypes.orderKey(orderNo)
                val existing = states[key]
                dao.upsertSyncState(
                    SyncStateEntity(
                        itemKey = key,
                        itemType = SyncItemTypes.ORDER,
                        orderNo = orderNo,
                        ownerUsername = username,
                        status = SyncStatus.LOCAL_PENDING,
                        attempts = 0,
                        lastError = null,
                        serverReceivedAt = null,
                        updatedAt = now,
                        retryable = true
                    )
                )
            }
            for (orderNo in unownedSet) {
                for (event in dao.getEventsForOrderOnce(orderNo)) {
                    val key = SyncItemTypes.reweighKey(event.eventId)
                    val existing = states[key]
                    if (existing == null || existing.ownerUsername == null) {
                        dao.upsertSyncState(
                            SyncStateEntity(
                                itemKey = key,
                                itemType = SyncItemTypes.REWEIGH,
                                orderNo = orderNo,
                                ownerUsername = username,
                                status = SyncStatus.LOCAL_PENDING,
                                attempts = 0,
                                lastError = null,
                                serverReceivedAt = null,
                                updatedAt = now,
                                retryable = true
                            )
                        )
                    }
                }
            }
            for (photo in dao.getAllPhotos().filter { it.orderNo in unownedSet }) {
                val key = SyncItemTypes.photoKey(photo.photoId)
                val existing = states[key]
                if (existing == null || existing.ownerUsername == null) {
                    dao.upsertSyncState(
                        SyncStateEntity(
                            itemKey = key,
                            itemType = SyncItemTypes.PHOTO,
                            orderNo = photo.orderNo,
                            ownerUsername = username,
                            status = SyncStatus.LOCAL_PENDING,
                            attempts = 0,
                            lastError = null,
                            serverReceivedAt = null,
                            updatedAt = now,
                            retryable = true
                        )
                    )
                }
            }
            unownedOrderNos.size
        }
        if (count > 0) notifySyncNeeded()
        return count
    }

    fun createCaptureFile(orderNo: String): File = photoStorage.createCaptureFile(orderNo)

    private suspend fun orderForPhoto(request: PhotoRequest): OrderEntity {
        val active = activeAccess.value
        val order = dao.getOrder(request.orderNo)
            ?: throw PurchaseValidationException("采购单不存在")
        if (!isVisible(order, active)) {
            throw PurchaseValidationException("当前账号无权为该采购单保存照片")
        }
        return order
    }

    suspend fun savePhotoFromCapture(request: PhotoRequest, tempFile: File): PhotoEntity =
        withContext(Dispatchers.IO) {
            requireWritable()
            val order = orderForPhoto(request)
            val entity = try {
                photoStorage.persistFromCapture(request, tempFile)
            } catch (e: Exception) {
                tempFile.delete()
                throw IOException(e.message ?: "保存相机照片失败", e)
            }
            persistPhotoEntity(entity, order.ownerUsername)
        }

    /**
     * 照片元数据与待传队列同事务写入。事务提交失败时清理本轮新成品（历史既有文件不删）；
     * 提交成功后的通知/调度失败不回滚已保存照片。
     */
    private suspend fun persistPhotoEntity(entity: PhotoEntity, owner: String?): PhotoEntity {
        val ownerTx = owner
        val queued = CommitPlan.shouldQueue(ownerTx)
        try {
            database.withTransaction {
                dao.insertPhoto(entity)
                if (queued) {
                    upsertOwnedStateInTx(
                        owner = ownerTx!!,
                        itemType = SyncItemTypes.PHOTO,
                        itemKey = SyncItemTypes.photoKey(entity.photoId),
                        orderNo = entity.orderNo
                    )
                }
            }
        } catch (e: Exception) {
            val cleanup = CommitPlan.filesToCleanupOnFailure(
                listOf(
                    CommitPlan.StagedFile(entity.originalPath, isNew = true),
                    CommitPlan.StagedFile(entity.watermarkedPath, isNew = true)
                )
            )
            cleanup.forEach { runCatching { File(it).delete() } }
            throw IOException("保存照片记录失败：${e.message}", e)
        }
        if (queued) notifySyncNeeded()
        return entity
    }

    suspend fun savePhotoFromGallery(request: PhotoRequest, uri: Uri): PhotoEntity =
        withContext(Dispatchers.IO) {
            requireWritable()
            val order = orderForPhoto(request)
            val entity = photoStorage.persistFromGallery(request, uri)
            persistPhotoEntity(entity, order.ownerUsername)
        }

    fun photoFile(path: String): File = File(path)

    /**
     * R9-A02 启动恢复扫描：比对已登记照片与本地成品文件，产出待核对/补证项（只读提示，
     * 不自动删除凭证、不改金额）。结果不明（UPLOADING）项保留，由同步层稳定标识查对/安全重试。
     */
    suspend fun recoveryItems(): List<RecoveryItem> = withContext(Dispatchers.IO) {
        val states = dao.getSyncStates().associateBy { it.itemKey }
        val records = dao.getAllPhotos().map { photo ->
            val state = states[SyncItemTypes.photoKey(photo.photoId)]
            val path = photo.watermarkedPath?.takeIf { it.isNotBlank() } ?: photo.originalPath
            RecoveryRecord(
                key = photo.photoId,
                orderNo = photo.orderNo,
                filePath = path,
                status = state?.status
            )
        }
        val diskFiles = photoStorage.listArchiveFiles().toSet()
        RecoveryScanner.scan(records, diskFiles) { path -> File(path).exists() }
    }

    /** R9-A02 启动恢复/补证可见状态流；只读提示，不自动删凭证、不改金额。 */
    private val _recovery = MutableStateFlow<List<RecoveryItem>>(emptyList())
    val recovery: StateFlow<List<RecoveryItem>> = _recovery

    /** 启动或同步后刷新恢复/补证清单；扫描失败不阻断进入应用，错误留空由下次再扫。 */
    suspend fun refreshRecovery() {
        runCatching { recoveryItems() }.onSuccess { _recovery.value = it }
    }
}