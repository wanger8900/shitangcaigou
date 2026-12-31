package com.canteen.purchase.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.AppStateStore
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderReviewStateEntity
import com.canteen.purchase.data.PhotoEntity
import com.canteen.purchase.data.PurchaseDatabase
import com.canteen.purchase.data.PurchaseRepository
import com.canteen.purchase.data.ReweighEventEntity
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStateEntity
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.media.PhotoCategories
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

data class WeeklyStatus(
    val weekStart: String,
    val weekEnd: String,
    val hasData: Boolean,
    val orderCount: Int,
    val orderNos: List<String>,
    val status: String,
    val submissionConfirmed: Boolean,
    val needsReconfirmation: Boolean,
    val lastConfirmedAt: String?,
    val confirmationCount: Int,
    /** 采购时间/行更正把原已确认周的单据全部调出后，原确认失效且当前无数据（不等于零采购）。 */
    val confirmationInvalidated: Boolean = false,
    val fingerprint: String = "",
    val invalidatedReason: String? = null
) {
    companion object {
        fun fromJson(obj: JSONObject): WeeklyStatus {
            val nos = mutableListOf<String>()
            val arr: JSONArray? = obj.optJSONArray("order_nos")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val value = arr.optString(i)
                    if (value.isNotBlank()) nos.add(value)
                }
            }
            return WeeklyStatus(
                weekStart = obj.optString("week_start"),
                weekEnd = obj.optString("week_end"),
                hasData = obj.optBoolean("has_data", false),
                orderCount = obj.optInt("order_count", 0),
                orderNos = nos,
                fingerprint = obj.optString("current_data_fingerprint"),
                status = obj.optString("status", "not_received"),
                submissionConfirmed = obj.optBoolean("submission_confirmed", false),
                needsReconfirmation = obj.optBoolean("needs_reconfirmation", false),
                lastConfirmedAt = obj.optString("last_confirmed_at").takeIf { it.isNotBlank() && it != "null" },
                confirmationCount = obj.optInt("confirmation_count", 0),
                confirmationInvalidated = obj.optBoolean("confirmation_invalidated", false),
                invalidatedReason = obj.optString("invalidated_reason").takeIf { it.isNotBlank() && it != "null" }
            )
        }
    }
}

data class SupplementItem(
    val lineNo: Int?,
    val category: String
)

data class ReviewTask(
    val orderNo: String,
    val status: String,
    val statusLabel: String,
    val reviewMethodLabel: String,
    val latestNote: String,
    val latestEventVersion: Int?,
    val canRespond: Boolean,
    val historyCount: Int,
    val voided: Boolean,
    val attentionRequired: Boolean = false,
    /** 服务端结构化补件目标（行号 + 凭证类别）；旧服务端缺字段时为空，由兼容路径按整单显示。 */
    val supplementItems: List<SupplementItem> = emptyList()
) {
    companion object {
        fun fromJson(obj: JSONObject): ReviewTask {
            val history = obj.optJSONArray("review_history")
            val latest = obj.optJSONObject("latest_event")
            val supplementArray = obj.optJSONArray("supplement_items")
            val supplements = buildList {
                if (supplementArray != null) {
                    for (i in 0 until supplementArray.length()) {
                        val item = supplementArray.optJSONObject(i) ?: continue
                        val category = item.optString("category").trim()
                        if (category !in setOf("receipt", "payment", "goods", "scale")) continue
                        val lineNo = if (item.has("line_no") && !item.isNull("line_no") && item.optInt("line_no", 0) > 0) {
                            item.optInt("line_no")
                        } else null
                        if (category in setOf("goods", "scale") && lineNo == null) continue
                        if (category in setOf("receipt", "payment") && lineNo != null) continue
                        add(SupplementItem(lineNo, category))
                    }
                }
            }
            return ReviewTask(
                orderNo = obj.optString("order_no"),
                status = obj.optString("review_status", "pending_review"),
                statusLabel = obj.optString("review_status_label", "未核对（采购人自报）"),
                reviewMethodLabel = obj.optString("review_method_label", "采购人自报"),
                latestNote = obj.optString("latest_note"),
                latestEventVersion = latest?.optInt("version")?.takeIf { it > 0 },
                canRespond = obj.optBoolean("can_respond", false),
                historyCount = history?.length() ?: 0,
                voided = obj.optBoolean("voided", false),
                attentionRequired = obj.optBoolean("attention_required", false),
                supplementItems = supplements
            )
        }
    }
}

data class SyncOutcome(
    val message: String,
    val confirmed: Int,
    val failed: Int,
    val conflict: Int,
    val pending: Int,
    val retryableFailures: Int,
    val nonRetryableFailures: Int,
    val authExpired: Boolean
) {
    val allConfirmed: Boolean
        get() = confirmed > 0 && failed == 0 && conflict == 0 && pending == 0
}

/**
 * 持久同步队列 + 前台自动续传：
 * - 采购单 → 复称版本（升序）→ 照片（复称照等待对应复称版本）依赖顺序；
 * - 登录有效时，本地正式单/复称/照片入队即触发自动上传，无需点击同步；
 * - 网络恢复回调立即唤醒；网络/5xx 等临时错误按指数退避（3s 起，最长 60s）自动重试；
 * - 409 冲突与 403/422 业务拒绝不自动重试，避免冲突死循环；保留手动重试入口；
 * - 只有服务端 2xx 确认才置 CONFIRMED；401 会话失效立即清本地会话并隐藏已归属资料。
 */
/**
 * R6-C1：同步可取消状态机。
 * IDLE 空闲 / RUNNING 上传中 / CANCELLING 已请求取消、等待在途项结束 / CANCELLED 本轮已主动取消。
 * 主动取消不删本地数据与照片、不撤回已收资料、不计为失败；取消后本轮不自动重启，需本人继续。
 */
enum class SyncPhase { IDLE, RUNNING, CANCELLING, CANCELLED }

class SyncManager(
    private val database: PurchaseDatabase,
    private val repository: PurchaseRepository,
    private val sessionStore: SessionStore,
    private val appContext: Context,
    private val api: SyncApi = SyncApi()
) {
    private val dao = database.purchaseDao()
    private val appState = AppStateStore(SharedPrefsKeyValueStore(appContext, "canteen_app_state"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var autoJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var networkCallbackRegistered = false

    private val _session = MutableStateFlow<AccountSession?>(null)
    val session: StateFlow<AccountSession?> = _session
    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing
    private val _phase = MutableStateFlow(SyncPhase.IDLE)
    val phase: StateFlow<SyncPhase> = _phase
    @Volatile
    private var cancelRequested = false
    /** 主动取消闭锁：取消后本轮自动续传不得自动重启，直到本人手动继续或自然同步完成。 */
    @Volatile
    private var cancelLatched = false
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message
    private val _weekly = MutableStateFlow<WeeklyStatus?>(null)
    val weekly: StateFlow<WeeklyStatus?> = _weekly
    private val _reviewTasks = MutableStateFlow<List<ReviewTask>>(emptyList())
    val reviewTasks: StateFlow<List<ReviewTask>> = _reviewTasks
    private val _respondingOrders = MutableStateFlow<Set<String>>(emptySet())
    val respondingOrders: StateFlow<Set<String>> = _respondingOrders
    private val _reviewDrafts = MutableStateFlow<Map<String, String>>(emptyMap())
    val reviewDrafts: StateFlow<Map<String, String>> = _reviewDrafts
    /** R2：本次登录后已真正取回服务端最新审核结果/有效版本的单号；未取到前不得显示“已核对最新版”。 */
    private val _verifiedReviewOrders = MutableStateFlow<Set<String>>(emptySet())
    val verifiedReviewOrders: StateFlow<Set<String>> = _verifiedReviewOrders
    private val _reviewRefreshFailedOrders = MutableStateFlow<Set<String>>(emptySet())
    val reviewRefreshFailedOrders: StateFlow<Set<String>> = _reviewRefreshFailedOrders
    private val respondingGuard = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** R9-A04：采购单/复称/照片分列计数，互不顶替；供同步页展示。 */
    private val _queueSplit = MutableStateFlow(QueuePolicy.split(emptyList()))
    val queueSplit: StateFlow<QueuePolicy.QueueSplit> = _queueSplit

    /** 刷新分列计数，只统计当前登录账号归属的待办；未登录时为空。 */
    suspend fun refreshQueueSplit() {
        val owner = _session.value?.localOwner
        val states = dao.getSyncStates().filter { it.ownerUsername == owner }
        _queueSplit.value = QueuePolicy.split(states)
    }

    fun updateReviewDraft(orderNo: String, text: String) {
        _reviewDrafts.value = _reviewDrafts.value + (orderNo to text)
    }

    private fun clearReviewDraft(orderNo: String) {
        _reviewDrafts.value = _reviewDrafts.value - orderNo
    }

    // 切换账号与网络响应发布共用临界区，不能在令牌检查通过后切号再回写。
    @Synchronized
    private fun switchSession(next: AccountSession?) {
        clearReviewState()
        _message.value = null
        repository.setActiveSession(next?.localOwner, next?.role)
        _session.value = next
    }

    @Synchronized
    private fun publish(session: AccountSession, update: () -> Unit) {
        if (_session.value === session) update()
    }

    private fun clearReviewState() {
        _weekly.value = null
        _reviewTasks.value = emptyList()
        _reviewDrafts.value = emptyMap()
        _respondingOrders.value = emptySet()
        _verifiedReviewOrders.value = emptySet()
        _reviewRefreshFailedOrders.value = emptySet()
    }

    init {
        repository.onSyncNeeded = { requestAutoSync(immediate = true) }
    }

    /** 在应用前台启动自动续传器（幂等）；旧无 Activity 的控制台用例不会启动它，可继续手动驱动。 */
    fun startAutoSync() {
        if (autoJob?.isActive == true) {
            requestAutoSync(immediate = true)
            return
        }
        autoJob = scope.launch { autoLoop() }
        registerNetworkCallback()
        requestAutoSync(immediate = true)
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    requestAutoSync(immediate = true)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        requestAutoSync(immediate = true)
                    }
                }
            }
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
            networkCallbackRegistered = true
        } catch (_: Exception) {
            // 没有 ACCESS_NETWORK_STATE 或模拟器网络服务异常时，仍由入队/恢复触发和退避重试兜底。
        }
    }

    fun requestAutoSync(immediate: Boolean = false) {
        if (autoJob?.isActive != true) return
        if (immediate) {
            // CONFLATED channel 会把等待中的退避唤醒并立即重试。
        }
        wake.trySend(Unit)
    }

    private suspend fun autoLoop() {
        while (scope.isActive) {
            wake.receive()
            var backoffMs = 3_000L
            while (scope.isActive) {
                val current = _session.value
                if (current == null || current.role != "purchaser") break
                // R6-C2：主动取消闭锁后，本轮自动续传不得自动重启，需本人点继续同步。
                if (cancelLatched) break
                val outcome = performSync(current, manual = false)
                if (outcome == null) {
                    delay(300)
                    continue
                }
                val shouldRetry = !outcome.authExpired &&
                    (outcome.retryableFailures > 0 || outcome.pending > 0)
                if (!shouldRetry) break
                val woke = withTimeoutOrNull(backoffMs) { wake.receive() } != null
                if (woke) {
                    backoffMs = 3_000L
                } else {
                    backoffMs = minOf(backoffMs * 2, 60_000L)
                }
            }
        }
    }

    suspend fun restore() {
        // 启动即确立升级截止时间（已有则不回写），保证自动登录路径下旧记录判定一致。
        withContext(Dispatchers.IO) { appState.ensureLegacyCutoff() }
        // B1：仅“自动登录”偏好开启且会话有效才冷启动恢复；只记住密码不自动回登。
        val stored = withContext(Dispatchers.IO) { sessionStore.load(autoLoginOnly = true)?.let(sessionStore::scoped) }
        switchSession(stored)
        // R7：按账号+服务恢复“主动暂停”闭锁；重启/网络恢复不得自动重传，需本人继续。
        cancelLatched = stored != null &&
            appState.isSyncPaused(stored.serverUrl, stored.username)
        cancelRequested = false
        _phase.value = if (cancelLatched) SyncPhase.CANCELLED else SyncPhase.IDLE
        refreshQueueSplit()
    }

    /** 登录偏好与上次服务/账号（非敏感），供登录页回填。 */
    fun loginPrefs(): LoginPrefs = sessionStore.loginPrefs()

    /** 上次记住的密码材料（仅“记住密码”手动回填，不用于自动登录）。 */
    fun rememberedPassword(): String? = sessionStore.rememberedPassword()

    /** 关闭“记住密码”：清除当前账号+服务槽位的密码材料，不进入可显隐文本。 */
    fun clearRememberedPassword() {
        val s = _session.value ?: run {
            // 未登录时按登录页已填的服务/账号槽位清除。
            val prefs = loginPrefs()
            sessionStore.clearPassword(prefs.lastServerUrl, prefs.lastUsername)
            return
        }
        sessionStore.clearPassword(s.serverUrl, s.username)
    }

    /** 系统安全凭据存储是否可用；不可用时界面降级为仅手动登录并提示。 */
    val secretStoreAvailable: Boolean get() = sessionStore.secretStoreAvailable

    suspend fun login(
        rawServerUrl: String,
        username: String,
        password: String,
        rememberPassword: Boolean = false,
        autoLogin: Boolean = false
    ) {
        val serverUrl = sessionStore.validateServerUrl(rawServerUrl)
        val name = username.trim()
        if (name.isEmpty()) throw IllegalArgumentException("请输入账号")
        if (password.isEmpty()) throw IllegalArgumentException("请输入密码")
        val response = withContext(Dispatchers.IO) { api.login(serverUrl, name, password) }
        val token = response.optString("token").trim()
        val expiresAt = response.optString("expires_at").trim()
        val user = response.optJSONObject("user")
        if (token.isEmpty() || expiresAt.isEmpty() || user == null) {
            throw SyncApiException("登录响应缺少会话信息")
        }
        val session = sessionStore.scoped(AccountSession(
            serverUrl = serverUrl,
            username = user.optString("username"),
            displayName = user.optString("display_name", user.optString("username")),
            role = user.optString("role", "purchaser"),
            token = token,
            expiresAt = expiresAt
        ))
        withContext(Dispatchers.IO) {
            synchronized(this@SyncManager) {
                sessionStore.save(session, rememberPassword = rememberPassword, autoLogin = autoLogin, password = password)
                switchSession(session)
            }
            appState.ensureLegacyCutoff()
            appState.setSyncPaused(session.serverUrl, session.username, paused = false)
        }
        refreshQueueSplit()
        cancelLatched = false
        cancelRequested = false
        _message.value = "登录成功：${session.displayName}（${roleLabel(session.role)}）"
        requestAutoSync(immediate = true)
    }

    suspend fun logout() {
        val current = _session.value
        // 先使本地会话失效，立即隐藏已归属资料，并阻止自动续传继续用旧令牌上传。
        switchSession(null)
        refreshQueueSplit()
        cancelRequested = false
        cancelLatched = false
        _phase.value = SyncPhase.IDLE
        // 退出撤销会话与自动登录；保留“记住密码”材料供下次手动登录（若开启）。
        withContext(Dispatchers.IO) {
            sessionStore.clearSession()
            if (current != null) appState.clearAccount(current.serverUrl, current.username)
        }
        if (current != null) {
            withContext(Dispatchers.IO) { api.logout(current.serverUrl, current.token) }
        }
        _message.value = "已退出登录；已归属当前账号的本机资料已隐藏，未归属旧资料仍可离线使用"
    }

    /** 切换账号：清掉上一账号全部秘密与会话，避免旧账号凭据/队列残留。 */
    suspend fun clearForAccountSwitch() {
        withContext(Dispatchers.IO) { sessionStore.clear() }
    }

    private suspend fun clearLocalSession(expected: AccountSession, message: String) {
        withContext(Dispatchers.IO) {
            publish(expected) {
                sessionStore.clearSession()
                switchSession(null)
                _message.value = message
            }
        }
    }

    private fun isExpired(session: AccountSession): Boolean = try {
        !OffsetDateTime.parse(session.expiresAt).toInstant().isAfter(Instant.now())
    } catch (_: Exception) {
        true
    }

    suspend fun claimUnownedOrders(): Int {
        val current = _session.value ?: throw IllegalStateException("请先登录")
        if (current.role != "purchaser") {
            throw IllegalStateException("管理员为只读角色，不能认领采购资料")
        }
        val count = repository.claimUnownedOrders(current.localOwner)
        _message.value = if (count > 0) {
            "已将 $count 张旧离线采购单及其复称、照片确认归属当前账号，等待自动同步"
        } else {
            "没有需要确认归属的旧离线采购单"
        }
        if (count > 0) requestAutoSync(immediate = true)
        return count
    }

    suspend fun clearMessage() {
        _message.value = null
    }

    /** R6-C1/R7：请求取消本轮同步。仅在同步进行中生效；不删数据、不撤回已收项、不计失败。 */
    fun cancelSync() {
        if (_syncing.value) {
            cancelRequested = true
            _phase.value = SyncPhase.CANCELLING
            // R7：按账号+服务持久化主动暂停闭锁；重启/网络恢复不自动重传。
            _session.value?.let { appState.setSyncPaused(it.serverUrl, it.username, paused = true) }
        }
    }

    /** R6-C1：是否处于“已请求取消、等待在途项结束”。 */
    val isCancelling: Boolean
        get() = _phase.value == SyncPhase.CANCELLING

    /** 仅仪器测试注入相位：不发起真实网络同步，用于校验同步按钮状态分支。 */
    internal fun setPhaseForTest(phase: SyncPhase) {
        _phase.value = phase
    }

    /** 仅仪器测试注入会话：不落盘，用于校验账号已登录后的界面分支。 */
    internal fun setSessionForTest(session: AccountSession?) {
        switchSession(session)
    }

    /** 手动同步/重试（含冲突项）；与自动续传共用互斥锁，绝不并发重复上传。 */
    suspend fun syncAll(): String = withContext(Dispatchers.IO) {
        val current = _session.value
        if (current == null) {
            _message.value = "请先登录后同步；离线记账不受影响"
            return@withContext "请先登录后同步"
        }
        if (current.role != "purchaser") {
            val msg = "暂无已归属当前账号的采购资料可同步（管理员只读，不执行同步）"
            _message.value = msg
            return@withContext msg
        }
        if (isExpired(current)) {
            clearLocalSession(current, "登录已过期，请重新登录；本地资料未丢失")
            return@withContext "登录已过期，请重新登录；本地资料未丢失"
        }
        val outcome = performSync(current, manual = true)
        if (outcome == null) return@withContext "正在同步中"
        if (_session.value?.localOwner == current.localOwner) {
            _message.value = outcome.message
        }
        outcome.message
    }

    private suspend fun performSync(session: AccountSession, manual: Boolean): SyncOutcome? {
        if (!syncMutex.tryLock()) return null
        // 手动继续同步：解除上一轮主动取消闭锁（含持久化闭锁），允许只传剩余项。
        if (manual) {
            cancelLatched = false
            cancelRequested = false
            appState.setSyncPaused(session.serverUrl, session.username, paused = false)
        }
        _syncing.value = true
        _phase.value = SyncPhase.RUNNING
        try {
            return runSync(session, manual)
        } catch (e: Exception) {
            val failedMessage = "同步中断：${e.message ?: "未知错误"}；本地资料未丢失，可重试"
            if (_session.value?.localOwner == session.localOwner) _message.value = failedMessage
            return SyncOutcome(
                message = failedMessage,
                confirmed = 0,
                failed = 1,
                conflict = 0,
                pending = 0,
                retryableFailures = 1,
                nonRetryableFailures = 0,
                authExpired = false
            )
        } finally {
            _syncing.value = false
            _phase.value = if (cancelRequested) SyncPhase.CANCELLED else SyncPhase.IDLE
            cancelRequested = false
            refreshQueueSplit()
            syncMutex.unlock()
        }
    }

    private suspend fun runSync(session: AccountSession, manual: Boolean): SyncOutcome {
        val owner = session.localOwner
        val states = dao.getSyncStates().associateBy { it.itemKey }.toMutableMap()

        suspend fun save(state: SyncStateEntity) {
            dao.upsertSyncState(state)
            states[state.itemKey] = state
        }

        suspend fun stateFor(itemType: String, itemKey: String, orderNo: String): SyncStateEntity {
            val existing = states[itemKey]
            if (existing != null) return existing
            val created = SyncStateEntity(
                itemKey = itemKey,
                itemType = itemType,
                orderNo = orderNo,
                ownerUsername = owner,
                status = SyncStatus.LOCAL_PENDING,
                attempts = 0,
                lastError = null,
                serverReceivedAt = null,
                updatedAt = System.currentTimeMillis(),
                retryable = true
            )
            save(created)
            return created
        }

        suspend fun setState(
            state: SyncStateEntity,
            status: String,
            error: String?,
            retryable: Boolean = true,
            attempts: Int = state.attempts,
            serverAt: String? = state.serverReceivedAt
        ): SyncStateEntity {
            val updated = state.copy(
                status = status,
                lastError = error,
                attempts = attempts,
                serverReceivedAt = serverAt,
                updatedAt = System.currentTimeMillis(),
                retryable = retryable
            )
            save(updated)
            return updated
        }

        fun shouldAttempt(state: SyncStateEntity): Boolean {
            if (state.status == SyncStatus.CONFIRMED) return false
            if (manual) return true
            // 自动续传只处理可重试失败/待传/传输中；冲突与 4xx 业务拒绝必须等人工处理或手动重试。
            return when (state.status) {
                SyncStatus.LOCAL_PENDING, SyncStatus.UPLOADING -> true
                SyncStatus.FAILED -> state.retryable
                SyncStatus.CONFLICT -> false
                else -> false
            }
        }

        fun classifyFailure(state: SyncStateEntity, code: Int, detail: String): SyncStateEntity {
            return when {
                code == 401 -> state // 调用方统一处理 401
                code == 409 -> state.copy(status = SyncStatus.CONFLICT, lastError = detail, retryable = false, updatedAt = System.currentTimeMillis())
                code == 408 || code == 429 || code >= 500 -> state.copy(status = SyncStatus.FAILED, lastError = detail, retryable = true, updatedAt = System.currentTimeMillis())
                code in 400..499 -> state.copy(status = SyncStatus.FAILED, lastError = detail, retryable = false, updatedAt = System.currentTimeMillis())
                else -> state.copy(status = SyncStatus.FAILED, lastError = detail, retryable = true, updatedAt = System.currentTimeMillis())
            }
        }

        val formalOrders = dao.getFormalOrders()
            .filter { it.ownerUsername == owner }
            .sortedBy { it.savedAt ?: it.createdAt }
        var authExpired = false
        var currentSession = true

        fun sessionStillCurrent(): Boolean =
            _session.value?.localOwner == owner && _session.value?.token == session.token

        for (order in formalOrders) {
            if (authExpired || !sessionStillCurrent() || cancelRequested) break
            val orderKey = SyncItemTypes.orderKey(order.orderNo)
            var orderState = states[orderKey] ?: stateFor(SyncItemTypes.ORDER, orderKey, order.orderNo)
            if (orderState.ownerUsername != owner) continue
            val lines = dao.getLines(order.orderNo)
            if (shouldAttempt(orderState)) {
                orderState = setState(
                    orderState, SyncStatus.UPLOADING, null, true, orderState.attempts + 1
                )
                val payload = SyncPayloads.buildOrderPayload(
                    order = order,
                    lines = lines,
                    // 队列仅含正式单；按正式保存时间（savedAt，草稿转正式才写入）判定旧记录，
                    // 不按 createdAt，避免升级后才转正式的旧草稿被误标 legacy_record。
                    legacyRecord = !order.isDraft &&
                        appState.isLegacyFormalOrder(order.savedAt ?: order.createdAt)
                )
                try {
                    val result = api.postJson(session.serverUrl, session.token, "/api/v1/orders", payload)
                    if (result.code == 200) {
                        val serverAt = result.json()?.optString("server_received_at")?.takeIf { it.isNotBlank() }
                        orderState = setState(orderState, SyncStatus.CONFIRMED, null, true, serverAt = serverAt)
                    } else if (result.code == 401) {
                        orderState = setState(orderState, SyncStatus.FAILED, "登录已失效，请重新登录", true)
                        authExpired = true
                    } else {
                        orderState = classifyFailure(orderState, result.code, result.errorDetail())
                        save(orderState)
                    }
                } catch (e: SyncApiException) {
                    setState(orderState, SyncStatus.FAILED, e.message ?: "网络异常，可重试", true)
                }
                if (authExpired) break
            }
            if (orderState.status != SyncStatus.CONFIRMED) continue

            val events = dao.getEventsForOrderOnce(order.orderNo).sortedWith(
                compareBy<ReweighEventEntity> { it.lineNo }.thenBy { it.version }
            )
            val photos = dao.getPhotosForOrderOnce(order.orderNo).sortedBy { it.createdAt }
            val pendingChildren = events.any { event ->
                val st = states[SyncItemTypes.reweighKey(event.eventId)]
                st == null || shouldAttempt(st)
            } || photos.any { photo ->
                val st = states[SyncItemTypes.photoKey(photo.photoId)]
                st == null || shouldAttempt(st)
            }
            if (pendingChildren) {
                // R1：旧版订单可能未带行号，上传时被服务端重排；复称/照片上传前必须核对服务端真实行号与商品，
                // 对不上时先拦截并保留本地图片、历史和草稿，交给采购人复核，绝不猜配。
                try {
                    val detail = api.getJson(
                        session.serverUrl,
                        session.token,
                        "/api/v1/orders/${order.orderNo}"
                    )
                    when {
                        detail.code == 200 -> {
                            val serverOrder = detail.json()
                            val mismatch = if (serverOrder == null) {
                                "服务器订单详情为空，无法核对商品行号"
                            } else {
                                SyncPayloads.legacyLineMismatch(lines, serverOrder)
                            }
                            if (mismatch != null) {
                                val blockedAt = System.currentTimeMillis()
                                for (event in events) {
                                    val key = SyncItemTypes.reweighKey(event.eventId)
                                    val st = stateFor(SyncItemTypes.REWEIGH, key, order.orderNo)
                                    if (st.ownerUsername == owner && shouldAttempt(st)) {
                                        save(
                                            st.copy(
                                                status = SyncStatus.FAILED,
                                                lastError = mismatch,
                                                retryable = false,
                                                updatedAt = blockedAt
                                            )
                                        )
                                    }
                                }
                                for (photo in photos) {
                                    val key = SyncItemTypes.photoKey(photo.photoId)
                                    val st = stateFor(SyncItemTypes.PHOTO, key, order.orderNo)
                                    if (st.ownerUsername == owner && shouldAttempt(st)) {
                                        save(
                                            st.copy(
                                                status = SyncStatus.FAILED,
                                                lastError = mismatch,
                                                retryable = false,
                                                updatedAt = blockedAt
                                            )
                                        )
                                    }
                                }
                                continue
                            }
                        }
                        detail.code == 401 -> {
                            authExpired = true
                            break
                        }
                        else -> {
                            val why = "无法核验服务器商品行号：${detail.errorDetail()}；已暂停上传复称/照片，本地内容保留，请联网后重试"
                            val blockedAt = System.currentTimeMillis()
                            for (event in events) {
                                val key = SyncItemTypes.reweighKey(event.eventId)
                                val st = stateFor(SyncItemTypes.REWEIGH, key, order.orderNo)
                                if (st.ownerUsername == owner && shouldAttempt(st)) {
                                    save(st.copy(status = SyncStatus.FAILED, lastError = why, retryable = true, updatedAt = blockedAt))
                                }
                            }
                            for (photo in photos) {
                                val key = SyncItemTypes.photoKey(photo.photoId)
                                val st = stateFor(SyncItemTypes.PHOTO, key, order.orderNo)
                                if (st.ownerUsername == owner && shouldAttempt(st)) {
                                    save(st.copy(status = SyncStatus.FAILED, lastError = why, retryable = true, updatedAt = blockedAt))
                                }
                            }
                            continue
                        }
                    }
                } catch (e: SyncApiException) {
                    val why = "无法核验服务器商品行号：${e.message ?: "网络异常"}；已暂停上传复称/照片，本地内容保留，联网后重试"
                    val blockedAt = System.currentTimeMillis()
                    for (event in events) {
                        val key = SyncItemTypes.reweighKey(event.eventId)
                        val st = stateFor(SyncItemTypes.REWEIGH, key, order.orderNo)
                        if (st.ownerUsername == owner && shouldAttempt(st)) {
                            save(st.copy(status = SyncStatus.FAILED, lastError = why, retryable = true, updatedAt = blockedAt))
                        }
                    }
                    for (photo in photos) {
                        val key = SyncItemTypes.photoKey(photo.photoId)
                        val st = stateFor(SyncItemTypes.PHOTO, key, order.orderNo)
                        if (st.ownerUsername == owner && shouldAttempt(st)) {
                            save(st.copy(status = SyncStatus.FAILED, lastError = why, retryable = true, updatedAt = blockedAt))
                        }
                    }
                    continue
                }
            }

            // 2) 复称事件按 行号 + 版本升序，expected_version = version - 1
            val byVersion = events.associateBy { it.lineNo to it.version }
            for (event in events) {
                if (authExpired || !sessionStillCurrent() || cancelRequested) break
                val key = SyncItemTypes.reweighKey(event.eventId)
                var state = stateFor(SyncItemTypes.REWEIGH, key, order.orderNo)
                if (state.ownerUsername != owner || !shouldAttempt(state)) continue
                // 版本号相等不能证明服务器上的上一版就是本机那次复称。
                if (event.version > 1) {
                    val previous = byVersion[event.lineNo to (event.version - 1)]
                    val prior = previous?.let { states[SyncItemTypes.reweighKey(it.eventId)] }
                    if (prior?.status != SyncStatus.CONFIRMED || prior.ownerUsername != owner) {
                        val conflict = prior == null || prior.status == SyncStatus.CONFLICT
                        setState(state, if (conflict) SyncStatus.CONFLICT else SyncStatus.FAILED,
                            "上一版复称尚未确认，请先核对上一版", retryable = !conflict && prior?.retryable == true)
                        continue
                    }
                }
                state = setState(state, SyncStatus.UPLOADING, null, true, state.attempts + 1)
                val payload = SyncPayloads.buildReweighPayload(event)
                try {
                    val result = api.postJson(
                        session.serverUrl,
                        session.token,
                        "/api/v1/orders/${order.orderNo}/reweighs",
                        payload
                    )
                    if (result.code == 200) {
                        val serverAt = result.json()?.optString("server_received_at")?.takeIf { it.isNotBlank() }
                        state = setState(state, SyncStatus.CONFIRMED, null, true, serverAt = serverAt)
                    } else if (result.code == 401) {
                        state = setState(state, SyncStatus.FAILED, "登录已失效，请重新登录", true)
                        authExpired = true
                    } else {
                        state = classifyFailure(state, result.code, result.errorDetail())
                        save(state)
                    }
                } catch (e: SyncApiException) {
                    setState(state, SyncStatus.FAILED, e.message ?: "网络异常，可重试", true)
                }
            }

            // 3) 照片：复称照必须等对应复称版本 CONFIRMED；其余依赖订单 CONFIRMED
            for (photo in photos) {
                if (authExpired || !sessionStillCurrent() || cancelRequested) break
                val key = SyncItemTypes.photoKey(photo.photoId)
                var state = stateFor(SyncItemTypes.PHOTO, key, order.orderNo)
                if (state.ownerUsername != owner || !shouldAttempt(state)) continue
                if (photo.category == PhotoCategories.REWEIGH) {
                    val version = photo.reweighVersion
                    val lineNo = photo.lineNo
                    val event = events.firstOrNull { it.lineNo == lineNo && it.version == version }
                    if (event == null) {
                        setState(
                            state,
                            SyncStatus.FAILED,
                            "关联的复称版本不存在，无法上传复称照",
                            retryable = false
                        )
                        continue
                    }
                    val depState = states[SyncItemTypes.reweighKey(event.eventId)]
                    if (depState == null || depState.status != SyncStatus.CONFIRMED) {
                        setState(
                            state,
                            SyncStatus.FAILED,
                            "等待第 ${version ?: "?"} 版复称确认后再上传复称照",
                            retryable = true
                        )
                        continue
                    }
                }
                val original = File(photo.originalPath)
                val watermarked = File(photo.watermarkedPath)
                val lineName = photo.lineNo?.let { ln ->
                    lines.firstOrNull { it.lineNo == ln }?.name?.trim()
                }
                val roleLabel = SyncPayloads.photoRoleToApi(photo.category)
                val locator = buildString {
                    append(order.orderNo)
                    if (!lineName.isNullOrBlank()) append(" · ").append(lineName)
                    append(" · ").append(roleLabel)
                }
                val useV1 = photo.protocol == "r9-single-v1"
                if (useV1) {
                    if (!watermarked.isFile) {
                        setState(state, SyncStatus.FAILED, "成品照片缺失（$locator），可补拍后重试", retryable = false)
                        continue
                    }
                    state = setState(state, SyncStatus.UPLOADING, null, true, state.attempts + 1)
                    try {
                        val result = api.uploadPhotoV1(
                            session.serverUrl,
                            session.token,
                            order.orderNo,
                            SyncPayloads.buildPhotoFieldsV1(photo, itemName = lineName),
                            watermarked
                        )
                        if (result.code == 200 || result.code == 201) {
                            val serverAt = result.json()?.optString("server_received_at")?.takeIf { it.isNotBlank() }
                            state = setState(state, SyncStatus.CONFIRMED, null, true, serverAt = serverAt)
                        } else if (result.code == 401) {
                            state = setState(state, SyncStatus.FAILED, "登录已失效，请重新登录", true)
                            authExpired = true
                        } else {
                            state = classifyFailure(state, result.code, "${result.errorDetail()}（$locator）")
                            save(state)
                        }
                    } catch (e: SyncApiException) {
                        setState(state, SyncStatus.FAILED, "${e.message ?: "上传中断，可重试"}（$locator）", true)
                    }
                } else {
                    if (!original.isFile || !watermarked.isFile) {
                        setState(state, SyncStatus.FAILED, "本地照片原图或水印图缺失（$locator），可补拍后重试", retryable = false)
                        continue
                    }
                    state = setState(state, SyncStatus.UPLOADING, null, true, state.attempts + 1)
                    try {
                        val result = api.uploadPhoto(
                            session.serverUrl,
                            session.token,
                            order.orderNo,
                            SyncPayloads.buildPhotoFields(photo),
                            original,
                            watermarked
                        )
                        if (result.code == 200 || result.code == 201) {
                            val serverAt = result.json()?.optString("server_received_at")?.takeIf { it.isNotBlank() }
                            state = setState(state, SyncStatus.CONFIRMED, null, true, serverAt = serverAt)
                        } else if (result.code == 401) {
                            state = setState(state, SyncStatus.FAILED, "登录已失效，请重新登录", true)
                            authExpired = true
                        } else {
                            state = classifyFailure(state, result.code, "${result.errorDetail()}（$locator）")
                            save(state)
                        }
                    } catch (e: SyncApiException) {
                        setState(state, SyncStatus.FAILED, "${e.message ?: "上传中断，可重试"}（$locator）", true)
                    }
                }
            }
        }

        val ownedOrderNos = formalOrders.map { it.orderNo }.toSet()
        val relevant = states.values.filter {
            it.ownerUsername == owner && it.orderNo in ownedOrderNos
        }
        val confirmed = relevant.count { it.status == SyncStatus.CONFIRMED }
        val failed = relevant.count { it.status == SyncStatus.FAILED }
        val conflict = relevant.count { it.status == SyncStatus.CONFLICT }
        val pending = relevant.count {
            it.status == SyncStatus.LOCAL_PENDING || it.status == SyncStatus.UPLOADING
        }
        val retryableFailures = relevant.count { it.status == SyncStatus.FAILED && it.retryable }
        val nonRetryableFailures = relevant.count { it.status == SyncStatus.FAILED && !it.retryable }

        // R6-C1：主动取消：把留在 UPLOADING 的项退回待传，不删除/不撤回/不计失败；闭锁自动重启。
        val cancelled = cancelRequested
        if (cancelled) {
            relevant.filter { it.status == SyncStatus.UPLOADING }.forEach {
                save(it.copy(status = SyncCancelPolicy.rollbackOnCancel(it.status), updatedAt = System.currentTimeMillis()))
            }
            cancelLatched = true
        }

        val message: String
        if (cancelled) {
            message = "已取消 · 还有 $pending 项待传；可点继续同步"
        } else if (authExpired) {
            clearLocalSession(session, "登录已失效，请重新登录；未确认资料仍保留在本机")
            message = "登录已失效，请重新登录；未确认资料仍保留在本机"
        } else if (!sessionStillCurrent()) {
            message = "已退出登录"
        } else {
            when {
                relevant.isEmpty() -> message = "暂无已归属当前账号的采购资料可同步"
                conflict > 0 -> message =
                    "未全部同步：已确认 $confirmed 项，冲突 $conflict 项，失败 $failed 项，待传 $pending 项；冲突资料已保留，未覆盖"
                failed > 0 -> {
                    val firstError = relevant.firstOrNull { it.status == SyncStatus.FAILED }?.lastError
                        ?.takeIf { it.isNotBlank() } ?: "请查看失败项后重试"
                    message = "未全部同步：已确认 $confirmed 项，失败 $failed 项，待传 $pending 项；$firstError"
                }
                pending > 0 -> message = "尚有 $pending 项待传：已确认 $confirmed 项"
                else -> message = "已全部同步：服务端已确认接收 $confirmed 项"
            }
            _message.value = message
        }
        val outcome = SyncOutcome(
            message = message,
            confirmed = confirmed,
            failed = failed,
            conflict = conflict,
            pending = pending,
            retryableFailures = retryableFailures,
            nonRetryableFailures = nonRetryableFailures,
            authExpired = authExpired
        )
        if (!authExpired && sessionStillCurrent() && relevant.isNotEmpty() &&
            failed == 0 && pending == 0 && conflict == 0
        ) {
            refreshWeeklyStatusInternal(session)
            refreshReviewStatesInternal(session)
            refreshReviewTasksInternal(session)
        }
        return outcome
    }

    // ---------- 采购人周确认 / 复核任务 ----------
    suspend fun refreshWeeklyStatus() {
        val current = _session.value ?: run {
            _weekly.value = null
            return
        }
        if (current.role != "purchaser") {
            _weekly.value = null
            return
        }
        withContext(Dispatchers.IO) {
            refreshWeeklyStatusInternal(current)
            refreshReviewStatesInternal(current)
            refreshReviewTasksInternal(current)
        }
    }

    suspend fun refreshReviewTasks() {
        val current = _session.value ?: run {
            _reviewTasks.value = emptyList()
            return
        }
        if (current.role != "purchaser") {
            _reviewTasks.value = emptyList()
            return
        }
        withContext(Dispatchers.IO) {
            refreshReviewTasksInternal(current)
            refreshReviewStatesInternal(current)
        }
    }

    private suspend fun refreshReviewTasksInternal(session: AccountSession) {
        if (_session.value?.token != session.token) return
        try {
            val result = api.getJson(
                session.serverUrl,
                session.token,
                "/api/v1/purchaser/review-tasks"
            )
            if (_session.value?.token != session.token) return
            when {
                result.code == 200 -> {
                    val tasks = mutableListOf<ReviewTask>()
                    val arr = result.json()?.optJSONArray("tasks")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val task = arr.optJSONObject(i)?.let { ReviewTask.fromJson(it) }
                            // 仅保留需要采购人行动的任务：待补件、需重新核对。已回应、待管理员复核的任务不算采购人待办。
                            if (task != null && !task.voided &&
                                task.status in setOf("returned", "needs_rereview")
                            ) {
                                tasks.add(task)
                            }
                        }
                    }
                    tasks.sortWith(
                        compareBy<ReviewTask>(
                            { if (it.status == "returned") 0 else if (it.canRespond) 1 else 2 },
                            { it.orderNo }
                        )
                    )
                    publish(session) { _reviewTasks.value = tasks }
                }
                result.code == 401 -> clearLocalSession(session, "登录已失效，请重新登录；未确认资料仍保留在本机")
            }
        } catch (_: Exception) {
            // 复核任务刷新失败不清空本地同步状态；界面可点刷新重试。
        }
    }

    /** 采购人查看/回应退回补证任务；补件（追加复称/照片）仍走既有离线记录与同步队列。 */
    suspend fun respondToReview(orderNo: String, note: String): String = withContext(Dispatchers.IO) {
        val current = _session.value ?: return@withContext "请先登录"
        if (current.role != "purchaser") return@withContext "管理员不能代替采购人回应复核任务"
        if (isExpired(current)) {
            clearLocalSession(current, "登录已过期，请重新登录；本地资料未丢失")
            return@withContext "登录已过期，请重新登录"
        }
        val text = note.trim()
        if (text.isEmpty()) return@withContext "请填写回应/补件说明"
        if (!respondingGuard.add(orderNo)) return@withContext "该单据正在提交，请勿重复点击"
        _respondingOrders.value = _respondingOrders.value + orderNo
        try {
            val payload = JSONObject()
                .put("event_id", "AND-REVIEW-${UUID.randomUUID()}")
                .put("action", "purchaser_response")
                .put("note", text)
            val result = api.postJson(
                current.serverUrl,
                current.token,
                "/api/v1/orders/$orderNo/review-events",
                payload
            )
            when (result.code) {
                200 -> {
                    clearReviewDraft(orderNo)
                    refreshWeeklyStatusInternal(current)
                    refreshReviewStatesInternal(current)
                    refreshReviewTasksInternal(current)
                    val msg = "已回应，待复核：$orderNo"
                    msg
                }
                401 -> {
                    clearLocalSession(current, "登录已失效，请重新登录；未确认资料仍保留在本机")
                    "登录已失效，请重新登录"
                }
                else -> "回应失败：${result.errorDetail()}"
            }
        } catch (e: SyncApiException) {
            "回应失败：${e.message ?: "网络异常，请重试"}"
        } finally {
            respondingGuard.remove(orderNo)
            _respondingOrders.value = _respondingOrders.value - orderNo
        }
    }

    /** 采购人申请更正单价/数量：只追加申请事件，不改本地原账；管理员复核通过后由服务端追加更正版本。 */
    suspend fun submitCorrectionRequest(
        orderNo: String,
        lineNo: Int,
        newQty: String?,
        newPrice: String?,
        reason: String,
        basis: String
    ): String = withContext(Dispatchers.IO) {
        val current = _session.value ?: return@withContext "请先登录采购人账号后再提交更正申请"
        if (current.role != "purchaser") return@withContext "管理员不能代替采购人提交更正申请"
        if (isExpired(current)) {
            clearLocalSession(current, "登录已过期，请重新登录；本地资料未丢失")
            return@withContext "登录已过期，请重新登录"
        }
        val cleanReason = reason.trim()
        val cleanBasis = basis.trim().ifEmpty { "采购人更正申请" }
        if (cleanReason.isEmpty()) return@withContext "请填写更正原因"
        val line = JSONObject().put("line_no", lineNo)
        var changed = false
        if (!newQty.isNullOrBlank()) {
            val qty = newQty.trim().toBigDecimalOrNull()
            if (qty == null || qty <= java.math.BigDecimal.ZERO) return@withContext "更正数量必须大于 0"
            line.put("qty", newQty.trim()); changed = true
        }
        if (!newPrice.isNullOrBlank()) {
            val price = newPrice.trim().toBigDecimalOrNull()
            if (price == null || price <= java.math.BigDecimal.ZERO) return@withContext "更正单价必须大于 0"
            line.put("price", newPrice.trim()); changed = true
        }
        if (!changed) return@withContext "请至少修改采购数量或单价中的一项"
        val changes = JSONObject().put("lines", JSONArray().put(line))
        val payload = JSONObject()
            .put("event_id", "AND-CORR-${UUID.randomUUID()}")
            .put("action", "purchaser_correction_request")
            .put("reason", cleanReason)
            .put("basis", cleanBasis)
            .put("changes", changes)
        try {
            val result = api.postJson(
                current.serverUrl,
                current.token,
                "/api/v1/orders/$orderNo/review-events",
                payload
            )
            when (result.code) {
                200 -> {
                    refreshWeeklyStatusInternal(current)
                    refreshReviewStatesInternal(current)
                    refreshReviewTasksInternal(current)
                    "已提交更正申请，等待管理员复核"
                }
                401 -> {
                    clearLocalSession(current, "登录已失效，请重新登录；未确认资料仍保留在本机")
                    "登录已失效，请重新登录"
                }
                else -> "更正申请未提交：${result.errorDetail()}"
            }
        } catch (e: SyncApiException) {
            "更正申请未提交：${e.message ?: "网络异常，请重试"}"
        }
    }

    /**
     * 采购时间更正申请：只申请改采购时间，不改本地原单；管理员批准前原时间保持不变。
     * 批准后由服务端按北京时间重新归周/归月，并返回需重新确认的周。
     */
    suspend fun submitTimeCorrectionRequest(
        orderNo: String,
        newPurchasedAtIso: String,
        reason: String,
        basis: String
    ): String = withContext(Dispatchers.IO) {
        val current = _session.value ?: return@withContext "请先登录采购人账号后再提交采购时间更正申请"
        if (current.role != "purchaser") return@withContext "管理员不能代替采购人提交更正申请"
        if (isExpired(current)) {
            clearLocalSession(current, "登录已过期，请重新登录；本地资料未丢失")
            return@withContext "登录已过期，请重新登录"
        }
        val cleanReason = reason.trim()
        val cleanBasis = basis.trim().ifEmpty { "采购人采购时间更正申请" }
        if (cleanReason.isEmpty()) return@withContext "请填写采购时间更正原因"
        val target = newPurchasedAtIso.trim()
        if (target.isEmpty()) return@withContext "请选择更正后的采购时间"
        if (runCatching { TimeUtils.normalizePurchasedAt(target) }.isFailure) {
            return@withContext "采购时间格式不正确，请重新选择"
        }
        if (runCatching { TimeUtils.isFutureIso(target) }.getOrElse { true }) {
            return@withContext "采购时间不能晚于当前时间"
        }
        val payload = JSONObject()
            .put("event_id", "AND-TIME-${UUID.randomUUID()}")
            .put("action", "purchaser_correction_request")
            .put("reason", cleanReason)
            .put("basis", cleanBasis)
            .put("changes", JSONObject().put("purchased_at", target))
        try {
            val result = api.postJson(
                current.serverUrl,
                current.token,
                "/api/v1/orders/$orderNo/review-events",
                payload
            )
            when (result.code) {
                200 -> {
                    refreshWeeklyStatusInternal(current)
                    refreshReviewStatesInternal(current)
                    refreshReviewTasksInternal(current)
                    "已提交采购时间更正申请，等待管理员复核；批准前原采购时间保持不变"
                }
                401 -> {
                    clearLocalSession(current, "登录已失效，请重新登录；未确认资料仍保留在本机")
                    "登录已失效，请重新登录"
                }
                else -> "采购时间更正申请未提交：${result.errorDetail()}"
            }
        } catch (e: SyncApiException) {
            "采购时间更正申请未提交：${e.message ?: "网络异常，请重试"}"
        }
    }

    /**
     * R2：逐单按权限取回服务端审核结果、有效版本、复称差异与所属周确认，按登录账号写入 Room。
     * - 仅保存到 order_review_states，不改写本地原单/草稿/复称/照片/待传队列；
     * - 服务端旧版本快照或乱序响应不会覆盖本地已保存的更高版本；
     * - 离线或失败时保留上次快照，并将该单标记为“未取到最新版”，不得显示为已核对。
     */
    private suspend fun refreshReviewStatesInternal(session: AccountSession) {
        if (_session.value?.token != session.token || session.role != "purchaser") return
        val owner = session.localOwner
        val orderNos = dao.getFormalOrders()
            .filter { it.ownerUsername == owner }
            .map { it.orderNo }
        if (orderNos.isEmpty()) {
            _verifiedReviewOrders.value = emptySet()
            _reviewRefreshFailedOrders.value = emptySet()
            return
        }
        val verified = _verifiedReviewOrders.value.toMutableSet()
        val failed = _reviewRefreshFailedOrders.value.toMutableSet()

        // R6-C4：先批量游标拉取轻量状态；批量不可用时才整体回退逐单详情。
        val batchResult = fetchReviewBatch(session, orderNos)
        if (batchResult.unauthorized) return // 401 已在 fetch 内清除会话
        val batchMap = batchResult.items

        for (orderNo in orderNos) {
            if (_session.value?.token != session.token) return
            val local = dao.getReviewState(orderNo, owner)
            val snapshot = local?.let {
                ReviewBatchMatcher.LocalSnapshot(
                    effectiveVersion = it.effectiveVersion,
                    latestEventVersion = it.latestEventVersion,
                    weeklyStatus = it.weeklyStatus,
                    voided = ReviewSnapshot.parse(it)?.voided == true
                )
            }
            val itemObj = batchMap[orderNo]
            val item = itemObj?.let {
                ReviewBatchMatcher.BatchItem(
                    effectiveVersion = it.optInt("effective_version", 0),
                    latestEventVersion = it.optInt("latest_event_version",
                        it.optJSONObject("latest_event")?.optInt("version", 0) ?: 0),
                    weeklyStatus = it.optString("weekly_confirmation_status")
                        .takeIf { w -> w.isNotBlank() && w != "null" },
                    ownerUsername = it.optString("owner_username").takeIf { o -> o.isNotBlank() },
                    voided = it.optBoolean("voided", false)
                )
            }
            val needDetail = ReviewBatchMatcher.needsDetail(snapshot, item, session.username)
            when {
                !needDetail -> {
                    // 版本/事件/周确认状态无变更：仅刷新同步时间，不逐单拉详情。
                    if (local != null) dao.upsertReviewState(local.copy(syncedAt = System.currentTimeMillis()))
                    verified.add(orderNo)
                    failed.remove(orderNo)
                }
                else -> {
                    if (!applyReviewDetail(session, owner, orderNo, verified, failed)) return
                }
            }
        }
        publish(session) {
            _verifiedReviewOrders.value = verified
            _reviewRefreshFailedOrders.value = failed
        }
    }

    private data class ReviewBatchBundle(val items: Map<String, JSONObject>, val unauthorized: Boolean)

    private suspend fun fetchReviewBatch(session: AccountSession, orderNos: List<String>): ReviewBatchBundle {
        val items = mutableMapOf<String, JSONObject>()
        var cursor: String? = null
        var unauthorized = false
        try {
            do {
                val result = api.reviewStatesBatch(
                    session.serverUrl,
                    session.token,
                    orderNos = orderNos,
                    cursor = cursor,
                    limit = 50
                )
                when {
                    result.code == 200 -> {
                        val obj = result.json()
                        val arr = obj?.optJSONArray("items")
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val it = arr.optJSONObject(i) ?: continue
                                val no = it.optString("order_no")
                                if (no.isNotBlank()) items[no] = it
                            }
                        }
                        cursor = obj?.optString("next_cursor")?.takeIf { c -> c.isNotBlank() && c != "null" }
                        val hasMore = obj?.optBoolean("has_more", false) ?: false
                        if (!hasMore) cursor = null
                    }
                    result.code == 401 -> {
                        clearLocalSession(session, "登录已失效，请重新登录；未确认资料仍保留在本机")
                        unauthorized = true
                        return ReviewBatchBundle(emptyMap(), unauthorized = true)
                    }
                    else -> return ReviewBatchBundle(emptyMap(), unauthorized = false) // 批量失败：回退逐单
                }
            } while (cursor != null && _session.value?.token == session.token)
        } catch (_: Exception) {
            // 离线/异常：批量不可用，整体回退逐单详情补查。
            return ReviewBatchBundle(emptyMap(), unauthorized = false)
        }
        return ReviewBatchBundle(items, unauthorized = false)
    }

    /** 单详情补查；返回 false 表示 401 已清除会话、应中止整轮同步。 */
    private suspend fun applyReviewDetail(
        session: AccountSession,
        owner: String,
        orderNo: String,
        verified: MutableSet<String>,
        failed: MutableSet<String>
    ): Boolean {
        try {
            val result = api.getJson(
                session.serverUrl,
                session.token,
                "/api/v1/orders/$orderNo/review"
            )
            when {
                result.code == 200 -> {
                    val obj = result.json()
                    if (obj == null) {
                        failed.add(orderNo)
                        verified.remove(orderNo)
                        return true
                    }
                    val effective = obj.optJSONObject("effective_order")
                    val incomingEffectiveVersion = obj.optInt(
                        "effective_version",
                        effective?.optInt("effective_version", 0) ?: 0
                    )
                    val history = obj.optJSONArray("review_history")
                    var latestEventVersion = 0
                    if (history != null) {
                        for (i in 0 until history.length()) {
                            val ev = history.optJSONObject(i) ?: continue
                            latestEventVersion = maxOf(latestEventVersion, ev.optInt("version", 0))
                        }
                    }
                    val existing = dao.getReviewState(orderNo, owner)
                    // 禁止旧数据覆盖新版本：后到的旧快照（版本更低）直接忽略，保留本地较高版本。
                    if (existing != null &&
                        (latestEventVersion < existing.latestEventVersion ||
                            incomingEffectiveVersion < existing.effectiveVersion)
                    ) {
                        verified.add(orderNo)
                        failed.remove(orderNo)
                        return true
                    }
                    if (existing != null &&
                        latestEventVersion == existing.latestEventVersion &&
                        incomingEffectiveVersion == existing.effectiveVersion &&
                        ReviewSnapshot.parse(existing)?.voided == obj.optBoolean("voided", false) &&
                        existing.weeklyStatus == obj.optString("weekly_confirmation_status").takeIf { it.isNotBlank() && it != "null" }
                    ) {
                        // 内容版本无变化：仅刷新同步时间，确认已取到最新版。
                        dao.upsertReviewState(
                            existing.copy(syncedAt = System.currentTimeMillis())
                        )
                    } else {
                        val weekStart = obj.optString("week_start").takeIf { it.isNotBlank() && it != "null" }
                        val weekEnd = obj.optString("week_end").takeIf { it.isNotBlank() && it != "null" }
                        val weeklyStatus = obj.optString("weekly_confirmation_status")
                            .takeIf { it.isNotBlank() && it != "null" }
                        dao.upsertReviewState(
                            OrderReviewStateEntity(
                                orderNo = orderNo,
                                ownerUsername = owner,
                                payloadJson = obj.toString(),
                                effectiveVersion = incomingEffectiveVersion,
                                latestEventVersion = latestEventVersion,
                                reviewStatus = obj.optString("status", ""),
                                correctionStatus = obj.optString("correction_status", "none"),
                                weekStart = weekStart,
                                weekEnd = weekEnd,
                                weeklyStatus = weeklyStatus,
                                syncedAt = System.currentTimeMillis()
                            )
                        )
                    }
                    verified.add(orderNo)
                    failed.remove(orderNo)
                }
                result.code == 401 -> {
                    clearLocalSession(session, "登录已失效，请重新登录；未确认资料仍保留在本机")
                    return false
                }
                else -> {
                    failed.add(orderNo)
                    verified.remove(orderNo)
                }
            }
        } catch (_: Exception) {
            // 离线或网络异常：保留该账号上次离线快照，但标记为未取回最新版。
            failed.add(orderNo)
            verified.remove(orderNo)
        }
        return true
    }

    private suspend fun refreshWeeklyStatusInternal(session: AccountSession) {
        if (_session.value?.token != session.token) return
        try {
            val result = api.getJson(
                session.serverUrl,
                session.token,
                "/api/v1/weekly-confirmations/status"
            )
            if (_session.value?.token != session.token) return
            when {
                result.code == 200 -> {
                    val obj = result.json()
                    if (obj != null) publish(session) { _weekly.value = WeeklyStatus.fromJson(obj) }
                }
                result.code == 401 -> clearLocalSession(session, "登录已失效，请重新登录；未确认资料仍保留在本机")
            }
        } catch (_: Exception) {
            // 周确认状态刷新失败不改变同步状态；保留上次已确认展示，界面会提示联网后重试。
        }
    }

    /** 历史周状态只返回给请求它的页面，绝不覆盖首页的本周状态。 */
    suspend fun loadHistoricalWeek(weekStart: String, owner: String): WeeklyStatus? = withContext(Dispatchers.IO) {
        val current = _session.value ?: return@withContext null
        if (current.localOwner != owner || current.role != "purchaser" ||
            !weekStart.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) return@withContext null
        try {
            val result = api.getJson(current.serverUrl, current.token,
                "/api/v1/weekly-confirmations/status?week_start=$weekStart")
            if (result.code == 401) clearLocalSession(current, "登录已失效，请重新登录")
            if (result.code != 200 || _session.value !== current) return@withContext null
            val status = result.json()?.let { WeeklyStatus.fromJson(it) } ?: return@withContext null
            refreshReviewStatesInternal(current)
            status.takeIf { it.weekStart == weekStart && _session.value === current }
        } catch (_: SyncApiException) {
            null
        }
    }

    suspend fun confirmCurrentWeek(): String = confirmWeek(_weekly.value, _session.value?.localOwner)

    suspend fun confirmWeek(shown: WeeklyStatus?, owner: String?): String = withContext(Dispatchers.IO) {
        val current = _session.value ?: return@withContext "请先登录"
        if (current.role != "purchaser") return@withContext "管理员为只读角色，不能确认采购人周资料"
        if (isExpired(current)) {
            clearLocalSession(current, "登录已过期，请重新登录；本地资料未丢失")
            return@withContext "登录已过期，请重新登录"
        }
        if (current.localOwner != owner) return@withContext "账号已切换，请重新核对"
        var status = shown
        if (status == null) {
            refreshWeeklyStatusInternal(current)
            if (_session.value !== current) return@withContext "账号已切换，请重新核对"
            status = _weekly.value
        }
        val weekStart = status?.weekStart
        if (status == null || weekStart.isNullOrBlank()) {
            return@withContext "暂时无法获取本周确认状态，请检查网络后重试"
        }
        // 第三阶段修复：只按“单据所属北京时间自然周”判断本地同步状态；
        // 旧周的待传/失败/冲突不再阻塞新周，同一周内未确认项仍阻止确认。
        val effectiveTimes = dao.getReviewStates(current.localOwner)
            .mapNotNull { ReviewSnapshot.parse(it) }
            .let { effectiveTimeMap(it) }
        val localScope = WeeklyPeriod.scope(
            orders = dao.getFormalOrders(),
            states = dao.getSyncStates(),
            owner = current.localOwner,
            weekStart = weekStart,
            effectivePurchasedAtByOrder = effectiveTimes
        )
        if (localScope.orders.isEmpty()) {
            return@withContext "所属周暂无已归属本账号的采购单，不能确认；无数据不等于零采购"
        }
        if (!localScope.allConfirmed) {
            return@withContext "所属周仍有待传、失败或冲突项，不能确认；请先完成该周同步"
        }
        if (!status.hasData) {
            return@withContext "本周尚无已同步采购数据，不能确认；无数据不等于零采购"
        }
        // R2：重新确认前必须先取回并展示最新生效版本；未取到新版的单据不得被误报为已核对。
        val localOrderNos = localScope.orders.map { it.orderNo }
        if (localOrderNos.any { it !in _verifiedReviewOrders.value }) {
            refreshReviewStatesInternal(current)
        }
        val missingLatest = localOrderNos.filter { it !in _verifiedReviewOrders.value }
        if (missingLatest.isNotEmpty()) {
            return@withContext "尚未取回最新生效版本（${missingLatest.joinToString("、")}），不能确认已核对；请联网刷新后重试"
        }
        val wasReconfirm = status.needsReconfirmation || status.confirmationInvalidated
        try {
            if (status.fingerprint.isBlank() || status.orderNos.toSet() != localOrderNos.toSet() ||
                _session.value?.token != current.token) {
                val msg = "本机与服务器周资料不一致，请刷新并核对全部单据后确认"
                publish(current) { _message.value = msg }
                return@withContext msg
            }
            val payload = JSONObject().put("week_start", weekStart)
                .put("expected_fingerprint", status.fingerprint)
            val result = api.postJson(
                current.serverUrl,
                current.token,
                "/api/v1/weekly-confirmations",
                payload
            )
            if (_session.value !== current) return@withContext "账号已切换，请重新核对"
            when {
                result.code == 200 -> {
                    val obj = result.json()
                    if (obj != null) {
                        val updated = WeeklyStatus.fromJson(obj)
                        if (updated.weekStart != weekStart) return@withContext "确认周不一致，请刷新"
                        publish(current) {
                            if (_weekly.value?.weekStart == weekStart) _weekly.value = updated
                        }
                        val created = obj.optBoolean("created", true)
                        val confirmationType = obj.optString("confirmation_type", "current_week")
                        val confirmedTime = TimeUtils.formatBeijingShort(updated.lastConfirmedAt)
                        val msg = when {
                            !created -> "本周资料此前已确认，无需重复确认"
                            confirmationType == "cross_week_reconfirmation" ->
                                if (!confirmedTime.isNullOrBlank()) "已按所属周（$weekStart 起）重新确认（北京时间 $confirmedTime）并留痕"
                                else "已按所属周（$weekStart 起）重新确认并留痕"
                            wasReconfirm ->
                                if (!confirmedTime.isNullOrBlank()) "已重新确认本周资料（北京时间 $confirmedTime）并留痕"
                                else "已重新确认本周资料并留痕"
                            else ->
                                if (!confirmedTime.isNullOrBlank()) "已确认本周资料（北京时间 $confirmedTime），已留痕"
                                else "已确认本周资料，已留痕"
                        }
                        publish(current) { _message.value = msg }
                        msg
                    } else {
                        "确认响应格式不正确"
                    }
                }
                result.code == 401 -> {
                    clearLocalSession(current, "登录已失效，请重新登录；未确认资料仍保留在本机")
                    "登录已失效，请重新登录"
                }
                else -> result.errorDetail().also { error -> publish(current) { _message.value = error } }
            }
        } catch (e: SyncApiException) {
            "确认失败：${e.message ?: "网络异常，请重试"}"
        }
    }

    suspend fun shutdownAutoSync() {
        networkCallback?.let { cb ->
            try {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
        networkCallbackRegistered = false
        autoJob?.cancelAndJoin()
        autoJob = null
    }

    companion object {
        fun roleLabel(role: String): String = if (role == "admin") "管理员（只读）" else "采购人"
        fun statusLabel(status: String): String = when (status) {
            SyncStatus.LOCAL_PENDING -> "本地待传"
            SyncStatus.UPLOADING -> "传输中"
            SyncStatus.FAILED -> "失败"
            SyncStatus.CONFLICT -> "冲突"
            SyncStatus.CONFIRMED -> "已确认"
            else -> status
        }
    }
}