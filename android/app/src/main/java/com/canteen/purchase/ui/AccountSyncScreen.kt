package com.canteen.purchase.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.canteen.purchase.R
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.PurchaseRepository
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStateEntity
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.sync.AccountSession
import com.canteen.purchase.sync.ReviewSnapshot
import com.canteen.purchase.sync.ReviewTask
import com.canteen.purchase.sync.SyncManager
import com.canteen.purchase.sync.SyncPhase
import com.canteen.purchase.sync.QueuePolicy
import com.canteen.purchase.sync.WeeklyPeriod
import com.canteen.purchase.sync.effectiveTimeMap
import com.canteen.purchase.sync.WeeklyStatus
import kotlinx.coroutines.launch

@Composable
fun AccountSyncScreen(
    repository: PurchaseRepository,
    syncManager: SyncManager,
    onOpenOrder: (String) -> Unit = {},
    onOpenRecords: () -> Unit = {},
    onOpenCommonItems: () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    listState: LazyListState = rememberLazyListState()
) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val appCommonStore = (context.applicationContext as com.canteen.purchase.CanteenApp).commonData
    val session by syncManager.session.collectAsState()
    val syncing by syncManager.syncing.collectAsState()
    val syncPhase by syncManager.phase.collectAsState()
    val message by syncManager.message.collectAsState()
    val states by repository.observeSyncStates().collectAsState(initial = emptyList())
    val unowned by repository.observeUnownedFormalOrders().collectAsState(initial = emptyList())
    val orders by repository.observeOrders().collectAsState(initial = emptyList())
    val weekly by syncManager.weekly.collectAsState()
    val queueSplit by syncManager.queueSplit.collectAsState()
    val reviewTasks by syncManager.reviewTasks.collectAsState()
    val respondingOrders by syncManager.respondingOrders.collectAsState()
    val reviewDrafts by syncManager.reviewDrafts.collectAsState()
    val verifiedReviewOrders by syncManager.verifiedReviewOrders.collectAsState()
    val currentReviewStatesFlow = remember { repository.observeCurrentReviewStates() }
    val currentReviewStates by currentReviewStatesFlow.collectAsState(initial = emptyList())
    val reviewSnapshots = remember(currentReviewStates) {
        currentReviewStates.mapNotNull { entity -> ReviewSnapshot.parse(entity) }
    }

    val loginPrefs = remember { syncManager.loginPrefs() }
    var serverUrl by remember { mutableStateOf(loginPrefs.lastServerUrl ?: "http://10.0.2.2:8000") }
    var username by remember { mutableStateOf(loginPrefs.lastUsername ?: "") }
    // R7-B2：记住的密码只作为内部密封材料，绝不进入可显隐文本框；框内只放本次手输内容。
    var password by remember { mutableStateOf("") }
    var rememberedSecret by remember {
        mutableStateOf(if (loginPrefs.rememberPassword) syncManager.rememberedPassword() else null)
    }
    var hasTypedPassword by remember { mutableStateOf(false) }
    // B1：两个独立开关，新装默认关；登录成功后才按选择应用。
    var rememberPassword by remember { mutableStateOf(loginPrefs.rememberPassword) }
    var autoLogin by remember { mutableStateOf(loginPrefs.autoLogin) }
    // B2：密码默认遮蔽；眼睛仅切换本次手输内容的显隐，不改变焦点、光标或提交。
    var passwordVisible by remember { mutableStateOf(false) }

    fun resetPasswordInput() {
        password = ""
        hasTypedPassword = false
        passwordVisible = false
        rememberedSecret = null
    }
    var actionError by remember { mutableStateOf<String?>(null) }
    var weeklyMessage by remember(session?.token) { mutableStateOf<String?>(null) }
    var reviewMessage by remember(session?.token) { mutableStateOf<String?>(null) }
    var showServiceSettings by remember { mutableStateOf(false) }
    var showMoreActions by remember { mutableStateOf(false) }
    var showSyncHelp by remember { mutableStateOf(false) }
    val currentUsername = session?.localOwner
    val commonOwner = session?.takeIf { it.role == "purchaser" }?.localOwner
    var commonData by remember(commonOwner) { mutableStateOf(appCommonStore.load(commonOwner)) }
    var currentDefaultUnit by remember(commonOwner) { mutableStateOf(commonData.defaultUnit) }
    var currentDefaultPayment by remember(commonOwner) { mutableStateOf(commonData.defaultPayment) }
    LaunchedEffect(currentUsername) {
        listState.scrollToItem(0)
    }
    val refreshScopeKey = if (session?.role == "purchaser" && session != null) {
        val ws = weekly?.weekStart?.takeIf { it.isNotBlank() } ?: TimeUtils.currentBeijingWeekStart()
        val snapshot = WeeklyPeriod.scope(orders, states, session!!.localOwner, ws, effectiveTimeMap(reviewSnapshots))
        "${ws}:${snapshot.orders.size}:${snapshot.relevantStates.size}:${snapshot.relevantStates.count { it.status == SyncStatus.CONFIRMED }}:${snapshot.allConfirmed}"
    } else ""
    LaunchedEffect(currentUsername, session?.role, refreshScopeKey) {
        reviewMessage = null
        syncManager.refreshWeeklyStatus()
    }
    // 补件/更正导致所属周原确认失效时，立即撤下旧的成功提示，只保留“需重新确认”提示。
    LaunchedEffect(weekly?.status, weekly?.needsReconfirmation, weekly?.confirmationCount) {
        val w = weekly
        if (w != null && (w.needsReconfirmation || w.status == "needs_reconfirmation")) {
            weeklyMessage = null
        }
    }

    val current = session
    var subpage by androidx.compose.runtime.saveable.rememberSaveable(currentUsername) { mutableStateOf("") }
    if (current?.role == "purchaser" && subpage.isNotEmpty()) {
        val leave = { subpage = "" }
        androidx.activity.compose.BackHandler(onBack = leave)
        val weeklyPage = subpage == "所属周确认"
        fun refresh() {
            scope.launch {
                if (weeklyPage) syncManager.refreshWeeklyStatus() else syncManager.refreshReviewTasks()
            }
        }
        LaunchedEffect(subpage) { refresh() }
        AppScaffold(title = subpage, onBack = leave) { inset ->
            LazyColumn(Modifier.fillMaxSize().padding(inset), contentPadding = PaddingValues(14.dp)) {
                item {
                    if (weeklyPage) {
                        WeeklyConfirmationCard(syncManager, weekly, states, orders, current.localOwner, syncing,
                            weeklyMessage, reviewSnapshots, verifiedReviewOrders,
                            onConfirm = { shown -> scope.launch { weeklyMessage = syncManager.confirmWeek(shown, current.localOwner) } },
                            onOpenOrder = onOpenOrder, onRefresh = { refresh() })
                    } else {
                        ReviewTasksCard(reviewTasks, syncing, respondingOrders, reviewDrafts, reviewMessage,
                            onOpenOrder, syncManager::updateReviewDraft,
                            { task, note -> scope.launch { reviewMessage = syncManager.respondToReview(task.orderNo, note) } },
                            { refresh() })
                    }
                }
            }
        }
        return
    }
    val subtitle = if (current == null) {
        "离线记账 · 登录后按账号同步"
    } else {
        "${current.displayName} · ${SyncManager.roleLabel(current.role)}"
    }

    AppScaffold(
        title = "我的",
        subtitle = null,
        trailing = {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Icon(painterResource(if (current == null) R.drawable.ic_cloud_off else R.drawable.ic_sync),
                    null, modifier = Modifier.size(20.dp), tint = CanteenPalette.InkSecondary)
                Text(if (current == null) "  未登录 · 仅存本机" else if (syncing) "  同步中" else "  已登录",
                    color = CanteenPalette.InkSecondary, style = MaterialTheme.typography.bodySmall)
            }
        },
        bottomBar = bottomBar
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .testTag("account_list"),
            state = listState,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (current == null) {
                if (unowned.isNotEmpty()) item {
                    SectionCard(title = "同步管理") {
                        Text("本机待同步 ${unowned.size} 单，登录后确认归属")
                        var show by remember { mutableStateOf(false) }
                        TextButton(onClick = { show = !show }) { Text(if (show) "收起" else "查看待同步采购单") }
                        if (show) unowned.distinctBy { it.orderNo }.forEach { order ->
                            TextButton(onClick = { onOpenOrder(order.orderNo) }) { Text(order.orderNo) }
                        }
                    }
                }
                item {
                    SectionCard(title = "账号登录") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("账号", color = CanteenPalette.InkSecondary)
                            OutlinedTextField(
                                value = username,
                                onValueChange = { username = it; resetPasswordInput() },
                                shape = RoundedCornerShape(9.dp),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("sync_username")
                            )
                            Text("密码", color = CanteenPalette.InkSecondary)
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it; hasTypedPassword = true; passwordVisible = false },
                                shape = RoundedCornerShape(9.dp),
                                placeholder = {
                                    Text(
                                        if (rememberedSecret != null && password.isBlank()) "已记住密码（如需修改请重新输入）" else "密码"
                                    )
                                },
                                singleLine = true,
                                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(
                                        onClick = { passwordVisible = !passwordVisible },
                                        // R7：眼睛只作用于本次手输内容；记住密码占位态不允许显隐。
                                        enabled = hasTypedPassword && password.isNotEmpty(),
                                        modifier = Modifier.testTag("password_eye")
                                    ) {
                                        Icon(
                                            painter = painterResource(
                                                if (passwordVisible) R.drawable.ic_visibility_off
                                                else R.drawable.ic_visibility
                                            ),
                                            contentDescription = if (passwordVisible) "隐藏密码" else "显示密码",
                                            tint = CanteenPalette.InkSecondary
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().testTag("sync_password")
                            )
                            Row(Modifier.fillMaxWidth()) {
                            Row(
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                modifier = Modifier.weight(1f).testTag("pref_remember_row")
                            ) {
                                Checkbox(
                                    checked = rememberPassword,
                                    onCheckedChange = {
                                        rememberPassword = it
                                        if (!it) {
                                            // 关闭记住：立即清除对应槽位密码材料。
                                            syncManager.clearRememberedPassword()
                                            rememberedSecret = null
                                        }
                                    },
                                    modifier = Modifier.testTag("pref_remember")
                                )
                                Text("记住密码", style = MaterialTheme.typography.bodyMedium)
                            }
                            Row(
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                modifier = Modifier.weight(1f).testTag("pref_autologin_row")
                            ) {
                                Checkbox(
                                    checked = autoLogin,
                                    onCheckedChange = { autoLogin = it },
                                    modifier = Modifier.testTag("pref_autologin")
                                )
                                Text("自动登录", style = MaterialTheme.typography.bodyMedium)
                            }
                            }
                            if (!syncManager.secretStoreAvailable) {
                                Text(
                                    "安全存储不可用：本次仅本机手动登录，不记住密码",
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.testTag("secret_unavailable_hint")
                                )
                            }
                            actionError?.let { error ->
                                Text(
                                    text = error,
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.testTag("sync_error")
                                )
                            }
                            Button(
                                onClick = {
                                    actionError = null
                                    scope.launch {
                                        try {
                                            val effectivePassword = password.ifBlank { rememberedSecret.orEmpty() }
                                            syncManager.login(serverUrl, username, effectivePassword, rememberPassword, autoLogin)
                                            resetPasswordInput()
                                            weeklyMessage = null
                                            showServiceSettings = false
                                            // 登录成功后由自动续传器立即唤醒，无须点击同步。
                                        } catch (e: Exception) {
                                            actionError = e.message ?: "登录失败"
                                        }
                                    }
                                },
                                enabled = !syncing,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp)
                                    .testTag("sync_login_button"),
                                shape = RoundedCornerShape(15.dp)
                            ) {
                                if (syncing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = Color.White
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("登录并同步中…")
                                } else {
                                    Text("登录")
                                }
                            }
                            TextButton(
                                onClick = { showServiceSettings = !showServiceSettings },
                                modifier = Modifier
                                    .align(Alignment.End)
                                    .heightIn(min = 48.dp)
                                    .testTag("sync_service_toggle")
                            ) {
                                Text(
                                    text = if (showServiceSettings) "收起服务设置" else "服务设置",
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                            if (showServiceSettings) {
                                OutlinedTextField(
                                    value = serverUrl,
                                    onValueChange = { serverUrl = it; resetPasswordInput() },
                                    label = { Text("服务地址") },
                                    supportingText = { Text("通常无需修改") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth().testTag("sync_server_url")
                                )
                            }
                        }
                    }
                }
                item {
                    CommonItemsEntryCard(
                        itemCount = commonData.items.size,
                        onClick = onOpenCommonItems,
                        enabled = true,
                        testTag = "mine_common_items_entry"
                    )
                }
            } else {
                item {
                    SectionCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = CircleShape,
                                color = CanteenPalette.PrimarySoft,
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_account),
                                    contentDescription = null,
                                    tint = CanteenPalette.Primary,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${current.displayName}（${SyncManager.roleLabel(current.role)}）",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = CanteenPalette.Ink
                                )
                                Text(
                                    text = if (current.role == "admin") "管理员只读账号" else "采购人账号 · 资料按账号归属",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CanteenPalette.InkSecondary
                                )
                            }
                        }
                    }
                }

                if (current.role == "admin") {
                    item {
                        SectionCard(title = "管理员只读说明") {
                            Text(
                                text = "管理员不能认领、新建或修改本机采购资料，也不能替采购人确认周资料或填报报销；未归属旧资料保留在本机离线使用，仅登录的采购人可明确认领。",
                                style = MaterialTheme.typography.bodySmall,
                                color = CanteenPalette.InkSecondary,
                                modifier = Modifier.testTag("admin_readonly_note")
                            )
                        }
                    }
                }

                if (unowned.isNotEmpty() && current.role == "purchaser") {
                    item {
                        SectionCard(title = "旧离线资料归属确认") {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    text = "发现 ${unowned.size} 张旧离线采购单待确认归属。确认后归到当前账号并自动同步；不确认不会上传。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CanteenPalette.InkSecondary
                                )
                                Button(
                                    onClick = {
                                        actionError = null
                                        scope.launch {
                                            try {
                                                syncManager.claimUnownedOrders()
                                                // 认领成功后自动续传器会被唤醒，无需再点击同步。
                                            } catch (e: Exception) {
                                                actionError = e.message ?: "确认归属失败"
                                            }
                                        }
                                    },
                                    enabled = !syncing,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("sync_claim_button"),
                                    shape = RoundedCornerShape(15.dp)
                                ) {
                                    Text("确认归属当前账号并同步")
                                }
                            }
                        }
                    }
                }

                item {
                    SyncSummaryCard(states = states, owner = current, syncing = syncing, split = queueSplit)
                    if (current.role != "admin") {
                            when (syncPhase) {
                                SyncPhase.RUNNING -> {
                                    OutlinedButton(
                                        onClick = {
                                            actionError = null
                                            syncManager.cancelSync()
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 52.dp)
                                            .testTag("sync_cancel_button"),
                                        shape = RoundedCornerShape(15.dp)
                                    ) { Text("取消同步") }
                                }
                                SyncPhase.CANCELLING -> {
                                    OutlinedButton(
                                        onClick = {},
                                        enabled = false,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 52.dp)
                                            .testTag("sync_cancelling_button"),
                                        shape = RoundedCornerShape(15.dp)
                                    ) { Text("正在取消…") }
                                }
                                else -> {
                                    Button(
                                        onClick = {
                                            actionError = null
                                            scope.launch { syncManager.syncAll() }
                                        },
                                        enabled = !syncing,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 52.dp)
                                            .testTag("sync_now_button"),
                                        shape = RoundedCornerShape(15.dp)
                                    ) {
                                        Text(if (syncPhase == SyncPhase.CANCELLED) "继续同步" else "立即同步 / 重试失败项")
                                    }
                                }
                            }
                    }

                }

                if (current.role == "purchaser") {
                    item {
                        SectionCard(contentPadding = PaddingValues(4.dp)) {
                            listOf("所属周确认", "复核与补件").forEach { label ->
                                TextButton(onClick = { subpage = label }, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
                                    Text(label, modifier = Modifier.weight(1f), color = CanteenPalette.Ink)
                                    Text("›", color = CanteenPalette.InkSecondary)
                                }
                            }
                        }
                    }
                    item {
                        CommonItemsEntryCard(
                            itemCount = commonData.items.size,
                            onClick = onOpenCommonItems,
                            enabled = true,
                            testTag = "mine_common_items_entry"
                        )
                    }
                
                }

                val shownMessage = actionError ?: message?.takeUnless { text ->
                    text == "暂无已归属当前账号的采购资料可同步" &&
                        states.any { it.ownerUsername == current.localOwner }
                }
                if (!shownMessage.isNullOrBlank()) {
                    item {
                        SectionCard(title = "同步提示") {
                            Text(
                                text = shownMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.testTag("sync_message")
                            )
                        }
                    }
                }

                val issueStates = states.filter {
                    it.ownerUsername == current.localOwner && it.status != SyncStatus.CONFIRMED
                }
                val grouped = issueStates.groupBy { it.orderNo }
                items(grouped.keys.toList(), key = { "sync-order-$it" }) { no ->
                    val group = grouped.getValue(no)
                    SectionCard(title = no) {
                        val problems = group.filter { it.status in setOf(SyncStatus.CONFLICT, SyncStatus.FAILED) }
                        val photoCount = group.count { it.itemType == SyncItemTypes.PHOTO }
                        val weighCount = group.count { it.itemType == SyncItemTypes.REWEIGH }
                        Text("待同步 ${group.size} 项 · 照片 $photoCount 张 · 复称 $weighCount 次")
                        problems.forEach { IssueRow(it) }
                        TextButton(onClick = { onOpenOrder(no) }) { Text("查看采购单") }
                    }
                }

                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = { showMoreActions = !showMoreActions },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("account_more_toggle")
                        ) {
                            Text(
                                text = if (showMoreActions) "收起更多操作" else "更多操作",
                                style = MaterialTheme.typography.labelMedium,
                                color = CanteenPalette.Primary
                            )
                        }
                        if (showMoreActions) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        syncManager.logout()
                                        username = ""
                                        resetPasswordInput()
                                        weeklyMessage = null
                                        showMoreActions = false
                                        showServiceSettings = false
                                    }
                                },
                                enabled = !syncing,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("sync_logout_button"),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("退出登录")
                            }
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { showSyncHelp = !showSyncHelp },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sync_help_toggle")
                    ) {
                        Text(
                            text = if (showSyncHelp) "收起同步与确认说明" else "同步与确认说明",
                            style = MaterialTheme.typography.labelMedium,
                            color = CanteenPalette.InkSecondary
                        )
                    }
                    if (showSyncHelp) {
                        SectionCard {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "· 只有服务端确认收到后，状态才显示「已确认」；本地保存不等于已同步。\n" +
                                        "· 登录有效时，新建采购、复称和照片会自动上传；断网恢复或临时失败会自动重试。\n" +
                                        "· 服务端拒绝或冲突的资料保留在本机，可在「更多操作」中重试。\n" +
                                        "· 周确认需由采购人在本周资料全部同步后手动完成；确认后有新增或更正，需要重新确认。\n" +
                                        "· 退出或会话失效后，本机不显示该账号的采购资料；管理员只读。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CanteenPalette.InkSecondary
                                )
                                if (current != null) {
                                    TextButton(
                                        onClick = { showServiceSettings = !showServiceSettings },
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("sync_service_toggle")
                                    ) {
                                        Text(
                                            text = if (showServiceSettings) "收起服务设置" else "服务设置",
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    }
                                    if (showServiceSettings) {
                                        Text(
                                            text = "当前服务：${current.serverUrl}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = CanteenPalette.InkSecondary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncSummaryCard(
    states: List<SyncStateEntity>,
    owner: AccountSession,
    syncing: Boolean,
    split: QueuePolicy.QueueSplit
) {
    val mine = states.filter { it.ownerUsername == owner.localOwner }
    val confirmed = mine.count { it.status == SyncStatus.CONFIRMED }
    val failed = mine.count { it.status == SyncStatus.FAILED }
    val conflict = mine.count { it.status == SyncStatus.CONFLICT }
    val uploading = mine.count { it.status == SyncStatus.UPLOADING }
    val pending = mine.count { it.status == SyncStatus.LOCAL_PENDING }
    val total = mine.size
    val allConfirmed = total > 0 && confirmed == total
    val summary = when {
        syncing -> "同步进行中… 已确认 $confirmed / 共 $total 项"
        total == 0 -> "当前账号暂无同步记录（0 项）"
        allConfirmed -> "已全部同步：服务端已确认 $confirmed 项"
        conflict > 0 -> "存在冲突，未全部同步：已确认 $confirmed / 共 $total 项"
        failed > 0 -> "存在失败项，未全部同步：已确认 $confirmed / 共 $total 项"
        else -> "本地待传：已确认 $confirmed / 共 $total 项"
    }
    val tone = when {
        syncing -> PillTone.Gray
        total == 0 -> PillTone.Gray
        allConfirmed -> PillTone.Green
        conflict > 0 || failed > 0 -> PillTone.Red
        else -> PillTone.Amber
    }
    val waitingOrders = mine.filter { it.status != SyncStatus.CONFIRMED }.distinctBy { it.orderNo }.size
    SectionCard(title = "同步管理") {
        if (waitingOrders > 0) Text("待同步 $waitingOrders 单", fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        listOf("采购单" to split.orders, "照片" to split.photos, "复称与更正" to split.reweighs).forEach { (title, counts) ->
            val count = counts.outstanding + counts.confirmed
            if (count > 0 || title != "复称与更正") {
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(title, modifier = Modifier.weight(1f))
                    Text("${counts.confirmed} / $count", color = if (count > 0 && counts.outstanding == 0) CanteenPalette.Success else CanteenPalette.Ink)
                }
                if (count > 0 && counts.outstanding > 0) {
                    androidx.compose.material3.LinearProgressIndicator(progress = { counts.confirmed.toFloat() / count }, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.titleSmall,
                    color = CanteenPalette.Ink,
                    modifier = Modifier.weight(1f).testTag("sync_summary")
                )
                if (syncing) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    StatusPill(
                        text = when {
                            total == 0 -> "暂无记录"
                            allConfirmed -> "已确认"
                            conflict > 0 -> "有冲突"
                            failed > 0 -> "有失败"
                            else -> "待上传"
                        },
                        tone = tone
                    )
                }
            }
            Text(
                text = "本地待传 $pending · 传输中 $uploading · 失败 $failed · 冲突 $conflict · 已确认 $confirmed（共 $total 项）",
                style = MaterialTheme.typography.bodySmall,
                color = CanteenPalette.InkSecondary
            )
            Text(
                text = "采购单未闭环 ${split.orders.outstanding} · 复称/更正 ${split.reweighs.outstanding} · 照片 ${split.photos.outstanding}",
                style = MaterialTheme.typography.bodySmall,
                color = CanteenPalette.InkSecondary,
                modifier = Modifier.testTag("sync_split_counts")
            )
        }
    }
}

@Composable
internal fun WeeklyConfirmationCard(
    syncManager: SyncManager,
    weekly: WeeklyStatus?,
    states: List<SyncStateEntity>,
    orders: List<OrderEntity>,
    owner: String,
    syncing: Boolean,
    actionMessage: String?,
    reviewSnapshots: List<ReviewSnapshot>,
    verifiedReviewOrders: Set<String>,
    effectivePurchasedAtByOrder: Map<String, String> = emptyMap(),
    onConfirm: (WeeklyStatus) -> Unit,
    onOpenOrder: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val current = weekly?.weekStart?.takeIf { it.isNotBlank() } ?: TimeUtils.currentBeijingWeekStart()
    val effective = effectivePurchasedAtByOrder.ifEmpty { effectiveTimeMap(reviewSnapshots) }
    val weeks = orders.filter { !it.isDraft && it.ownerUsername == owner }.flatMap { order ->
        listOfNotNull(TimeUtils.beijingWeekStartOf(order.purchasedAt),
            effective[order.orderNo]?.let { TimeUtils.beijingWeekStartOf(it) })
    }.filter { it < current }.distinct().sortedDescending()
    var selected by rememberSaveable(owner, current) { mutableStateOf(current) }
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var reload by remember(owner, selected) { mutableStateOf(0) }
    var historical by remember(owner, selected) { mutableStateOf<WeeklyStatus?>(null) }
    var feedback by remember(owner, selected) { mutableStateOf<String?>(null) }
    var sending by remember(owner, selected) { mutableStateOf(false) }
    val past = selected != current
    if (weeks.isNotEmpty() || past) {
        val outstanding = reviewSnapshots.filter { it.needsReconfirmation }.mapNotNull { it.weekStart }.toSet()
        Box {
            OutlinedButton(
                onClick = { expanded = true }, enabled = !sending,
                modifier = Modifier.fillMaxWidth().testTag("week_picker")
            ) {
                val label = if (past) "$selected 至 ${TimeUtils.beijingWeekEnd(selected)}" else "本周"
                Text(label + (if (!past && weeks.any { it in outstanding }) " · 历史周需重新确认" else "") + " · 切换周")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                (listOf(current) + weeks).forEach { date ->
                    val range = if (date == current) "本周" else "$date 至 ${TimeUtils.beijingWeekEnd(date)}"
                    DropdownMenuItem(
                        text = { Text(range + if (date in outstanding) " · 需重新确认" else "") },
                        onClick = { selected = date; expanded = false },
                        modifier = Modifier.testTag("week_option_$date")
                    )
                }
            }
        }
    }
    LaunchedEffect(owner, selected, reload) {
        if (!past) return@LaunchedEffect
        historical = null
        val target = selected
        val data = syncManager.loadHistoricalWeek(target, owner)
        if (selected == target) {
            historical = data
            if (data == null) feedback = "未能获取该周资料，请联网刷新"
        }
    }
    val shown = if (past) historical else weekly
    WeeklyDetails(shown, states, orders, owner, syncing || sending,
        if (past) feedback else actionMessage, reviewSnapshots, verifiedReviewOrders, effective,
        selected, past, onConfirm = {
            if (shown != null && shown.weekStart == selected && !sending) {
                if (!past) onConfirm(shown) else {
                    sending = true
                    scope.launch {
                        try {
                            feedback = syncManager.confirmWeek(shown, owner)
                            historical = null
                            reload++
                        } finally { sending = false }
                    }
                }
            }
        }, onOpenOrder = onOpenOrder, onRefresh = {
            if (past) { feedback = null; historical = null; reload++ } else onRefresh()
        })
}

@Composable
private fun WeeklyDetails(
    weekly: WeeklyStatus?, states: List<SyncStateEntity>, orders: List<OrderEntity>,
    owner: String, syncing: Boolean, actionMessage: String?, reviewSnapshots: List<ReviewSnapshot>,
    verifiedReviewOrders: Set<String>, effectivePurchasedAtByOrder: Map<String, String>,
    weekStartForScope: String, past: Boolean, onConfirm: () -> Unit, onOpenOrder: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val localScope = WeeklyPeriod.scope(
        orders, states, owner, weekStartForScope,
        effectivePurchasedAtByOrder.ifEmpty { effectiveTimeMap(reviewSnapshots) }
    )
    val total = localScope.orders.size
    val allConfirmed = localScope.allConfirmed
    val waiting = total > 0 && !allConfirmed
    val confirmedNow = weekly?.submissionConfirmed == true && weekly.status == "confirmed"
    val needsReconfirmation = weekly?.needsReconfirmation == true || weekly?.status == "needs_reconfirmation"
    val invalidated = weekly?.confirmationInvalidated == true
    // 服务端在“同一周有生效更正/新增”时也会给出 confirmation_invalidated 标记；
    // 只有本周确实无单可确认时才显示“原确认失效、无数据不代表零采购”，有单时走重新确认流程。
    val invalidatedNoData = invalidated && total == 0
    val canConfirm = allConfirmed && weekly != null && weekly.hasData && !confirmedNow && !syncing
    val startLabel = TimeUtils.formatMonthDay(weekly?.weekStart ?: weekStartForScope) ?: weekStartForScope
    val endLabel = TimeUtils.formatMonthDay(weekly?.weekEnd ?: TimeUtils.beijingWeekEnd(weekStartForScope)) ?: "周日"
    val endDate = weekly?.weekEnd ?: TimeUtils.beijingWeekEnd(weekStartForScope) ?: weekStartForScope
    val weekRangeLabel = if (weekStartForScope.take(4) != endDate.take(4))
        "${weekStartForScope.take(4)}年$startLabel 至 ${endDate.take(4)}年$endLabel"
    else "$startLabel 至 $endLabel"
    val confirmedTime = TimeUtils.formatBeijingShort(weekly?.lastConfirmedAt)
    val statusText = when {
        invalidatedNoData -> "原确认后本周采购单已全部调出，原确认已失效；当前无数据，不能确认（无数据不等于零采购）。" +
            (weekly?.invalidatedReason?.let { "原因：$it" } ?: "")
        total == 0 -> "所属周（$weekRangeLabel）尚无已归属本账号的采购单，不能确认；无数据不等于零采购。"
        waiting -> "本周仍有待传、传输中、失败或冲突项尚未全部确认，暂不能确认本周资料；仅本周未确认项阻塞确认，旧周未完成项不阻塞本周。"
        weekly == null -> "本地资料已全部同步，正在从服务端获取本周确认状态…"
        confirmedNow -> if (confirmedTime != null) "$confirmedTime 已确认 · 共 ${weekly.orderCount} 单" else "已确认 · 共 ${weekly.orderCount} 单"
        needsReconfirmation -> "本周资料在确认后有新增或更正，原确认已失效，请重新确认。需重新确认所属周：$weekRangeLabel。"
        weekly.hasData -> "服务端已收到本周 ${weekly.orderCount} 单，但采购人尚未显式确认；收到数据不等于确认。"
        else -> "本周暂无已同步采购数据，不能确认；无数据不等于零采购。"
    }
    val issueStates = localScope.relevantStates.filter { it.status != SyncStatus.CONFIRMED }
    val firstIssue = issueStates.firstOrNull()
    SectionCard(title = if (past) "历史周资料" else "本周资料") {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.testTag("weekly_card")
        ) {
            Text(
                text = "北京时间自然周：$weekRangeLabel",
                style = MaterialTheme.typography.bodySmall,
                color = CanteenPalette.InkSecondary
            )
            Text(
                text = "本地所属周采购单 $total 张 · 同周已确认的同步项 ${localScope.relevantStates.count { s -> s.status == SyncStatus.CONFIRMED }} / ${localScope.relevantStates.size} 项（采购单数与同步项数分开统计；其他周未完成项不阻塞所选周）",
                style = MaterialTheme.typography.bodySmall,
                color = CanteenPalette.InkSecondary,
                modifier = Modifier.testTag("weekly_scope_summary")
            )
            Text(
                text = if (past && waiting) "该周仍有未同步或冲突的资料，请先完成同步"
                    else if (past) statusText.replace("本周", "该周") else statusText,
                style = if (confirmedNow) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                color = CanteenPalette.Ink,
                modifier = Modifier.testTag("weekly_status")
            )
            if (invalidatedNoData) {
                androidx.compose.material3.OutlinedButton(
                    onClick = onRefresh,
                    enabled = !syncing,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("weekly_invalidated"),
                    shape = RoundedCornerShape(12.dp)
                ) { Text("原确认已失效 · 点此刷新所属周状态") }
            }
            if (waiting && firstIssue != null) {
                val issueText = buildString {
                    append("问题单 ${firstIssue.orderNo}：")
                    append(SyncManager.statusLabel(firstIssue.status))
                    val err = firstIssue.lastError?.trim().orEmpty()
                    if (err.isNotEmpty()) append(" · $err")
                }
                Surface(
                    color = CanteenPalette.DangerBg,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = issueText,
                        color = CanteenPalette.Danger,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp).testTag("weekly_issue_summary")
                    )
                }
                OutlinedButton(
                    onClick = { onOpenOrder(firstIssue.orderNo) },
                    enabled = !syncing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("weekly_issue_open_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("查看问题单与处理说明")
                }
            }
            // R2：重新确认前先展示所属周单据的最新生效版本；未取到新版明确阻断，不误报已核对。
            if (!confirmedNow && (needsReconfirmation || weekly?.status == "received_unconfirmed")) {
                val scopeOrderNos = localScope.orders.map { it.orderNo }
                val relevantSnapshots = reviewSnapshots.filter { it.orderNo in scopeOrderNos }
                val missingVersion = scopeOrderNos.filter { it !in verifiedReviewOrders }
                Surface(
                    color = if (needsReconfirmation) CanteenPalette.WarningBg else CanteenPalette.PrimarySoft,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp).testTag("weekly_effective_versions"),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = if (needsReconfirmation) "重新确认前请先核对最新生效版本" else "确认前请核对当前生效版本",
                            style = MaterialTheme.typography.labelLarge,
                            color = CanteenPalette.Ink
                        )
                        val correctedInWeek = relevantSnapshots.filter { past || it.hasEffectiveCorrection || it.needsReconfirmation }
                        if (correctedInWeek.isEmpty() && relevantSnapshots.isEmpty()) {
                            Text(
                                text = "尚未取回本单据审核结果与生效版本，不能确认已核对；请联网刷新后重试。",
                                style = MaterialTheme.typography.bodySmall,
                                color = CanteenPalette.Danger
                            )
                        } else {
                            relevantSnapshots.forEach { snap ->
                                val lineSummary = snap.lines.joinToString("；") {
                                    "${it.name} ${it.effectiveQty} ${it.unit} × ${it.effectivePrice} 元 = ${it.effectiveSubtotal}"
                                }
                                Text(
                                    text = "${snap.orderNo} · ${snap.effectiveVersionLabel} · $lineSummary · 生效应计 ¥ ${snap.effectiveSubtotal}（原单 ¥ ${snap.originalSubtotal}）· ${snap.correctionStatusLabel}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (snap.hasEffectiveCorrection) CanteenPalette.PrimaryDark else CanteenPalette.InkSecondary
                                )
                            }
                        }
                        if (missingVersion.isNotEmpty()) {
                            Text(
                                text = "尚未取回最新生效版本：${missingVersion.joinToString("、")}；不能确认已核对，请联网刷新。",
                                style = MaterialTheme.typography.bodySmall,
                                color = CanteenPalette.Danger,
                                modifier = Modifier.testTag("weekly_effective_unverified")
                            )
                        } else if (correctedInWeek.isNotEmpty()) {
                            OutlinedButton(
                                onClick = { onOpenOrder(correctedInWeek.first().orderNo) },
                                enabled = !syncing,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("weekly_review_effective_button"),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(if (past) "查看该周单据" else "查看更正单最新生效版本（1 步打开）")
                            }
                        }
                    }
                }
            }
            actionMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.Primary,
                    modifier = Modifier.testTag("weekly_message")
                )
            }
            if (confirmedNow) {
                // 已确认后不再渲染确认按钮，也不重复显示北京时间或重复成功文案。
                TextButton(
                    onClick = onRefresh,
                    enabled = !syncing,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("weekly_refresh_button")
                ) {
                    Text("刷新状态")
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onConfirm,
                        enabled = canConfirm,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("weekly_confirm_button"),
                        shape = RoundedCornerShape(15.dp)
                    ) {
                        Text(when {
                            past && needsReconfirmation -> "重新确认该周资料"
                            past -> "确认该周资料"
                            needsReconfirmation -> "重新确认本周资料"
                            else -> "确认本周资料"
                        })
                    }
                    OutlinedButton(
                        onClick = onRefresh,
                        enabled = !syncing,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("weekly_refresh_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(if (syncing) "刷新中…" else "刷新")
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReviewTasksCard(
    tasks: List<ReviewTask>,
    syncing: Boolean,
    respondingOrders: Set<String>,
    drafts: Map<String, String>,
    actionMessage: String?,
    onOpenOrder: (String) -> Unit,
    onDraftChange: (String, String) -> Unit,
    onRespond: (ReviewTask, String) -> Unit,
    onRefresh: () -> Unit
) {
    SectionCard(title = "复核与补件") {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.testTag("review_tasks_card")
        ) {
            if (tasks.isEmpty()) {
                Text(
                    text = "暂无退回补证或待回应复核任务。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = CanteenPalette.Ink,
                    modifier = Modifier.testTag("review_empty")
                )
            } else {
                Text(
                    text = "退回补件与待回应任务优先处理，返回后保留回应草稿。",
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.InkSecondary
                )
            }
            actionMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.Primary,
                    modifier = Modifier.testTag("review_message")
                )
            }
            TextButton(
                onClick = onRefresh,
                enabled = !syncing,
                modifier = Modifier.heightIn(min = 48.dp).testTag("review_refresh_button")
            ) {
                Text(if (syncing) "刷新中…" else "刷新复核任务", style = MaterialTheme.typography.labelMedium)
            }
            if (tasks.isNotEmpty()) {
                tasks.forEach { task ->
                    ReviewTaskRow(
                        task = task,
                        syncing = syncing,
                        submitting = respondingOrders.contains(task.orderNo),
                        draft = drafts[task.orderNo] ?: "",
                        onDraftChange = { onDraftChange(task.orderNo, it) },
                        onOpenOrder = onOpenOrder,
                        onRespond = onRespond
                    )
                }
            }
        }
    }
}

@Composable
private fun ReviewTaskRow(
    task: ReviewTask,
    syncing: Boolean,
    submitting: Boolean,
    draft: String,
    onDraftChange: (String) -> Unit,
    onOpenOrder: (String) -> Unit,
    onRespond: (ReviewTask, String) -> Unit
) {
    val tone = when (task.status) {
        "returned" -> PillTone.Red
        "responded", "needs_rereview" -> PillTone.Amber
        "reviewed" -> PillTone.Green
        else -> PillTone.Gray
    }
    val statusLabel = when (task.status) {
        "returned" -> "待补件"
        "responded" -> "已回应，待复核"
        "needs_rereview" -> "需重新核对"
        else -> task.statusLabel
    }
    val isReturned = task.status == "returned"
    val problemBg = if (isReturned) CanteenPalette.DangerBg else CanteenPalette.WarningBg
    Card(
        modifier = Modifier.fillMaxWidth().testTag("review_task_${task.orderNo}"),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = CanteenPalette.Canvas),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = task.orderNo,
                    style = MaterialTheme.typography.titleSmall,
                    color = CanteenPalette.Ink,
                    modifier = Modifier.weight(1f)
                )
                StatusPill(text = statusLabel, tone = tone)
            }
            if (task.latestNote.isNotBlank()) {
                Surface(color = problemBg, shape = RoundedCornerShape(12.dp)) {
                    Text(
                        text = (if (isReturned) "需补件：${task.latestNote}" else "说明：${task.latestNote}"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = CanteenPalette.Ink,
                        modifier = Modifier.padding(10.dp).testTag("review_note_${task.orderNo}")
                    )
                }
            }
            Text(
                text = "核对方式：${task.reviewMethodLabel}${if (task.latestEventVersion != null) " · 第 ${task.latestEventVersion} 版" else ""}",
                style = MaterialTheme.typography.bodySmall,
                color = CanteenPalette.InkSecondary
            )
            if (isReturned) {
                // 退回单把“打开单据补件”作为唯一主动作，一步进入对应单据。
                Button(
                    onClick = { onOpenOrder(task.orderNo) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("review_open_order_${task.orderNo}"),
                    shape = RoundedCornerShape(15.dp)
                ) {
                    Text("打开单据补件")
                }
            } else {
                OutlinedButton(
                    onClick = { onOpenOrder(task.orderNo) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("review_open_order_${task.orderNo}"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (task.canRespond) "打开单据补件" else "打开单据查看")
                }
            }
            if (task.canRespond) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    enabled = !submitting,
                    label = { Text("回应/补件说明（返回后草稿保留）") },
                    modifier = Modifier.fillMaxWidth().testTag("review_response_input_${task.orderNo}")
                )
                Button(
                    onClick = { onRespond(task, draft) },
                    enabled = !syncing && !submitting && draft.isNotBlank(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("review_response_button_${task.orderNo}"),
                    shape = RoundedCornerShape(15.dp)
                ) {
                    Text(if (submitting) "提交中，请稍候…" else "提交回应")
                }
            }
        }
    }
}

@Composable
internal fun IssueRow(state: SyncStateEntity) {
    val typeLabel = when (state.itemType) {
        SyncItemTypes.ORDER -> "采购单"
        SyncItemTypes.REWEIGH -> "复称"
        SyncItemTypes.PHOTO -> "照片"
        else -> state.itemType
    }
    val tone = when (state.status) {
        SyncStatus.CONFLICT -> PillTone.Red
        SyncStatus.FAILED -> PillTone.Red
        SyncStatus.UPLOADING -> PillTone.Amber
        else -> PillTone.Gray
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = CanteenPalette.Surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "${state.orderNo} · $typeLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = CanteenPalette.Ink,
                    modifier = Modifier.weight(1f)
                )
                StatusPill(text = SyncManager.statusLabel(state.status), tone = tone)
            }
            if (!state.lastError.isNullOrBlank()) {
                Text(
                    text = state.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.Danger
                )
            }
            if (state.attempts > 0) {
                Text(
                    text = "已尝试 ${state.attempts} 次",
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.InkSecondary
                )
            }
        }
    }
}
@Composable
internal fun CommonItemsEntryCard(
    itemCount: Int,
    onClick: () -> Unit,
    enabled: Boolean,
    testTag: String
) {
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = enabled, onClick = onClick).testTag(testTag),
        shape = RoundedCornerShape(16.dp),
        color = CanteenPalette.Surface
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("常用物品", style = MaterialTheme.typography.titleMedium, color = CanteenPalette.Ink, modifier = Modifier.weight(1f))
            if (itemCount > 0) {
                Text("$itemCount 项 · ", style = MaterialTheme.typography.bodySmall, color = CanteenPalette.InkSecondary)
            }
            Text("›", style = MaterialTheme.typography.titleLarge, color = CanteenPalette.Primary)
        }
    }
}