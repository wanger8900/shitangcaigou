@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.canteen.purchase.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.canteen.purchase.calc.EffectiveValues
import com.canteen.purchase.calc.PendingQuery
import com.canteen.purchase.calc.PendingTaskModel
import com.canteen.purchase.calc.PendingType
import com.canteen.purchase.calc.PurchaseCalculator
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.OrderSummary
import com.canteen.purchase.data.PurchaseRepository
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.sync.AccountSession
import com.canteen.purchase.sync.RecoveryKind
import com.canteen.purchase.sync.ReviewSnapshot
import com.canteen.purchase.sync.ReviewTask
import com.canteen.purchase.sync.SyncManager
import com.canteen.purchase.sync.WeeklyPeriod
import com.canteen.purchase.sync.effectiveTimeMap
import kotlinx.coroutines.launch

private val PendingPageBg = CanteenPalette.Canvas
private val PendingDateBarBg = Color(0xFFFFF7EB)
private val PendingDateText = Color(0xFF784508)
private val PendingRowBg = Color.White
private val PendingLineColor = Color(0xFFEDE1CE)

private data class DayPendingTask(
    val key: String,
    val orderNo: String,
    val lineNo: Int?,
    val title: String,
    val subtitle: String,
    val actionLabel: String,
    val priority: Int,
    val dateKey: String,
    val timeKey: String = "",
    val identityKey: String? = null,
    val priceLabel: String = "",
    val isReweigh: Boolean = false,
    val reviewTask: ReviewTask? = null
)

private fun isWeightUnit(unit: String): Boolean =
    PurchaseCalculator.displayUnit(unit) in setOf("公斤", "千克", "kg", "斤", "克", "g", "两")

private fun reweighVerb(unit: String): String = if (isWeightUnit(unit)) "复称" else "清点"

private fun recoveryKindLabel(kind: RecoveryKind): String = when (kind) {
    RecoveryKind.MISSING_FILE -> "缺文件 · 需补证"
    RecoveryKind.ORPHAN_FILE -> "未登记照片"
    RecoveryKind.CONFIRMED -> "已回执"
    RecoveryKind.REGISTERED -> "待核对"
    RecoveryKind.PENDING -> "待传"
}

private fun pendingMonthDay(dateKey: String): String {
    val parts = dateKey.split("-")
    return if (parts.size == 3) "${parts[1].toIntOrNull() ?: parts[1]}月${parts[2].toIntOrNull() ?: parts[2]}日" else dateKey
}

/**
 * D05：待办按采购日展开，同一采购日只出现一次并旁示未完成任务条数；
 * 商品任务直达该件，整单补件/同步问题一单一条；周确认独立单列、不重复计入每天。
 */
@Composable
fun PendingScreen(
    repository: PurchaseRepository,
    syncManager: SyncManager,
    session: AccountSession?,
    onOpenOrder: (String, Int?, String) -> Unit,
    onOpenMine: () -> Unit,
    bottomBar: @Composable () -> Unit = {},
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState()
) {
    val scope = rememberCoroutineScope()
    val summaries by remember { repository.observeSummaries() }.collectAsState(initial = emptyList())
    val states by remember { repository.observeSyncStates() }.collectAsState(initial = emptyList())
    val recovery by repository.recovery.collectAsState(initial = emptyList())
    val orders by remember { repository.observeOrders() }.collectAsState(initial = emptyList())
    val currentReviewStates by remember { repository.observeCurrentReviewStates() }.collectAsState(initial = emptyList())
    val reviewSnapshots = remember(currentReviewStates) {
        currentReviewStates.mapNotNull { entity -> ReviewSnapshot.parse(entity) }
    }
    val effectiveTimes = remember(reviewSnapshots) { effectiveTimeMap(reviewSnapshots) }
    val reviewVersionKey = remember(reviewSnapshots) {
        reviewSnapshots.joinToString("|") {
            listOf(
                it.orderNo,
                it.effectiveVersion,
                it.latestEventVersion,
                it.correctionStatus,
                it.weeklyStatus,
                it.needsReconfirmation
            ).joinToString(":")
        }
    }
    val weekly by syncManager.weekly.collectAsState()
    val reviewTasks by syncManager.reviewTasks.collectAsState()
    val respondingOrders by syncManager.respondingOrders.collectAsState()
    val reviewDrafts by syncManager.reviewDrafts.collectAsState()
    val verifiedReviewOrders by syncManager.verifiedReviewOrders.collectAsState()
    val syncing by syncManager.syncing.collectAsState()
    val syncMessage by syncManager.message.collectAsState()
    var actionError by remember { mutableStateOf<String?>(null) }
    var responseFeedback by remember { mutableStateOf<String?>(null) }
    var collapsedDays by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingQuery by remember { mutableStateOf("") }
    var pendingType by remember { mutableStateOf(PendingType.ALL) }
    var todayOnly by remember { mutableStateOf(false) }

    val isPurchaser = session?.role == "purchaser"
    val isAdmin = session?.role == "admin"
    val currentUsername = session?.localOwner
    val refreshScopeKey = if (isPurchaser && session != null) {
        val ws = weekly?.weekStart?.takeIf { it.isNotBlank() } ?: TimeUtils.currentBeijingWeekStart()
        val snapshot = WeeklyPeriod.scope(orders, states, session.localOwner, ws, effectiveTimes)
        "${ws}:${snapshot.orders.size}:${snapshot.relevantStates.size}:${snapshot.relevantStates.count { it.status == SyncStatus.CONFIRMED }}:${snapshot.allConfirmed}"
    } else ""
    LaunchedEffect(currentUsername, session?.role) {
        syncManager.clearMessage()
        if (isPurchaser) {
            syncManager.refreshWeeklyStatus()
            syncManager.refreshReviewTasks()
        }
    }
    LaunchedEffect(refreshScopeKey, reviewVersionKey) {
        if (isPurchaser) syncManager.refreshWeeklyStatus()
    }
    LaunchedEffect(weekly?.status, weekly?.needsReconfirmation, weekly?.confirmationInvalidated, weekly?.confirmationCount) {
        val w = weekly
        if (w != null && (w.needsReconfirmation || w.confirmationInvalidated || w.status == "needs_reconfirmation")) {
            syncManager.clearMessage()
        }
    }

    val reviewByOrder = reviewSnapshots.associateBy { it.orderNo }
    val formalSummaries = summaries.filter { !it.order.isDraft }
    val summaryByOrder = formalSummaries.associateBy { it.order.orderNo }
    val dateByOrder = formalSummaries.associate { summary ->
        val iso = effectiveTimes[summary.order.orderNo] ?: summary.order.purchasedAt
        summary.order.orderNo to TimeUtils.dateKey(iso, TimeUtils.BEIJING_ZONE)
    }
    val tasks = ArrayList<DayPendingTask>()
    // 作废单仍保留在记录与历史，但不再生成复称、补件或同步待办。
    val ownerVisibleOrders = formalSummaries.filter { summary ->
        if (EffectiveValues.isVoided(reviewByOrder[summary.order.orderNo])) return@filter false
        val owner = summary.order.ownerUsername
        when {
            isPurchaser && currentUsername != null -> owner == currentUsername
            isAdmin -> true
            else -> owner == null
        }
    }.sortedBy { it.order.orderNo }
    val visibleOrderNos = ownerVisibleOrders.map { it.order.orderNo }.toSet()

    // 1) 复称/清点：每件未称商品一条；同名同量同分钟用单价、份序辅助识别，固定按原单行序编号，不随排序换绑。
    ownerVisibleOrders.forEach { summary ->
        val orderNo = summary.order.orderNo
        val snapshot = reviewByOrder[orderNo]
        val dateKey = dateByOrder[orderNo] ?: return@forEach
        val effectiveIso = effectiveTimes[orderNo] ?: summary.order.purchasedAt
        val timePart = TimeUtils.relativeDisplayIso(effectiveIso)
        val stableMinute = TimeUtils.formatLocal(effectiveIso, zone = TimeUtils.BEIJING_ZONE, withSeconds = false)
        val merchantPart = summary.order.merchant.trim().takeIf { it.isNotEmpty() }?.let { "$it · " } ?: ""
        summary.lines.sortedBy { it.lineNo }.forEach { line ->
            // 以服务器当前生效复称记录为准：生效版本列已排除被删除的旧行。
            if (summary.latestByLineNo[line.lineNo] == null) {
                val name = EffectiveValues.name(snapshot, line).trim().ifBlank { "未填品名" }
                val qty = EffectiveValues.qty(snapshot, line)
                val unit = EffectiveValues.unit(snapshot, line)
                val price = EffectiveValues.price(snapshot, line)
                val verb = reweighVerb(unit)
                tasks += DayPendingTask(
                    key = "reweigh_${orderNo}_${line.lineNo}",
                    orderNo = orderNo,
                    lineNo = line.lineNo,
                    title = name,
                    subtitle = "${merchantPart}${qty}${PurchaseCalculator.displayUnit(unit)} · ¥$price/${PurchaseCalculator.displayUnit(unit)} · $timePart",
                    actionLabel = verb,
                    priority = 1,
                    dateKey = dateKey,
                    timeKey = stableMinute,
                    identityKey = "$dateKey|$name|$qty|${PurchaseCalculator.displayUnit(unit)}|$stableMinute",
                    priceLabel = PurchaseCalculator.formatMoney(price.toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO),
                    isReweigh = true
                )
            }
        }
    }
    val reweighGroups = tasks.filter { it.identityKey != null }.groupBy { it.identityKey!! }
    val reweighOrdinal = mutableMapOf<String, Int>()
    for (index in tasks.indices) {
        val task = tasks[index]
        val identity = task.identityKey ?: continue
        val ordinal = (reweighOrdinal[identity] ?: 0) + 1
        reweighOrdinal[identity] = ordinal
        val groupSize = reweighGroups[identity]?.size ?: 1
        tasks[index] = task.copy(
            title = if (groupSize > 1) {
                "${task.title} · ¥${task.priceLabel} · 待${task.actionLabel}（第${ordinal}份）"
            } else "${task.title} · 待${task.actionLabel}"
        )
    }

    // 2) 补件/补票：有服务端结构化目标时逐项一条（目标行 + 凭证类别）；旧服务端缺字段才整单兼容一条，绝不再猜文字。
    reviewTasks.forEach { task ->
        if (task.orderNo !in visibleOrderNos) return@forEach
        val summary = summaryByOrder[task.orderNo] ?: return@forEach
        val dateKey = dateByOrder[task.orderNo] ?: return@forEach
        val iso = effectiveTimes[task.orderNo] ?: summary.order.purchasedAt
        val merchant = summary.order.merchant.trim().ifBlank { "未指定商家" }
        val timePart = TimeUtils.relativeDisplayIso(iso)
        val timeKey = TimeUtils.formatLocal(iso, zone = TimeUtils.BEIJING_ZONE, withSeconds = false)
        val snapshot = reviewByOrder[task.orderNo]
        if (task.supplementItems.isNotEmpty()) {
            task.supplementItems.forEach { item ->
                val targetLine = item.lineNo?.let { no -> summary.lines.firstOrNull { it.lineNo == no } }
                // 失效或找不到的目标行不生成凭猜测的任务，避免绑错物品。
                if (item.lineNo != null && targetLine == null) return@forEach
                val lineName = targetLine?.let { EffectiveValues.name(snapshot, it).trim().ifBlank { "未填品名" } } ?: ""
                val (title, targetLineNo, action) = when (item.category) {
                    "receipt" -> Triple("整单 · 补票", null, "补票")
                    "payment" -> Triple("整单 · 补付款凭证", null, "补凭证")
                    "goods" -> Triple("$lineName · 补实物照片", targetLine?.lineNo, "补照片")
                    else -> Triple("$lineName · 补秤面照片", targetLine?.lineNo, "补照片")
                }
                val categoryLabel = when (item.category) {
                    "receipt" -> "票据"
                    "payment" -> "付款凭证"
                    "goods" -> "实物照片"
                    else -> "秤面照片"
                }
                tasks += DayPendingTask(
                    key = "supplement_${task.orderNo}_${targetLineNo ?: 0}_${item.category}",
                    orderNo = task.orderNo,
                    lineNo = targetLineNo,
                    title = title,
                    subtitle = "$merchant · $categoryLabel · $timePart",
                    actionLabel = action,
                    priority = 0,
                    dateKey = dateKey,
                    timeKey = timeKey,
                    reviewTask = task
                )
            }
        } else {
            tasks += DayPendingTask(
                key = "supplement_${task.orderNo}",
                orderNo = task.orderNo,
                lineNo = null,
                title = "整单 · 待补件",
                subtitle = listOf("$merchant · $timePart", task.latestNote).filter { it.isNotBlank() }.joinToString(" · "),
                actionLabel = "补件",
                priority = 0,
                dateKey = dateKey,
                timeKey = timeKey,
                reviewTask = task
            )
        }
    }

    // 3) 同步问题：按订单去重，整单一条。
    val issueStates = if ((isPurchaser || isAdmin) && (currentUsername != null || isAdmin)) {
        states.filter { state ->
            state.status in setOf(SyncStatus.CONFLICT, SyncStatus.FAILED) && state.orderNo in visibleOrderNos &&
                (isAdmin || state.ownerUsername == currentUsername)
        }
    } else emptyList()
    issueStates.groupBy { it.orderNo }.forEach { (orderNo, orderStates) ->
        val summary = summaryByOrder[orderNo] ?: return@forEach
        val dateKey = dateByOrder[orderNo] ?: return@forEach
        val iso = effectiveTimes[orderNo] ?: summary.order.purchasedAt
        tasks += DayPendingTask(
            key = "sync_$orderNo",
            orderNo = orderNo,
            lineNo = null,
            title = "整单 · 同步问题",
            subtitle = summary.order.merchant.trim().ifBlank { "未指定商家" } + " · 待处理 ${orderStates.size} 项",
            actionLabel = "查看",
            priority = 0,
            dateKey = dateKey,
            timeKey = TimeUtils.formatLocal(iso, zone = TimeUtils.BEIJING_ZONE, withSeconds = false)
        )
    }

    val todayKey = TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE)
    val taskByKey = tasks.associateBy { it.key }
    val taskModels = tasks.map { t ->
        val kind = when {
            t.isReweigh -> "REWEIGH"
            t.reviewTask != null -> "SUPPLEMENT"
            else -> "SYNC"
        }
        PendingTaskModel(
            key = t.key, orderNo = t.orderNo, lineNo = t.lineNo, title = t.title,
            subtitle = t.subtitle, actionLabel = t.actionLabel, priority = t.priority,
            dateKey = t.dateKey, timeKey = t.timeKey, kind = kind
        )
    }
    val filteredModels = PendingQuery.filter(taskModels, pendingQuery, pendingType, todayOnly, todayKey)
    var level by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(4) }
    var period by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    fun groupKey(key: String, depth: Int): String {
        if (key.length != 10) return key
        return when (depth) {
            0 -> key.take(4)
            1 -> key.take(7)
            2 -> {
                val day = java.time.LocalDate.parse(key)
                val first = day.minusDays(day.dayOfWeek.value.toLong() - 1)
                val last = first.plusDays(6)
                "${maxOf(first,day.withDayOfMonth(1))} 至 ${minOf(last,day.withDayOfMonth(day.lengthOfMonth()))}"
            }
            else -> key
        }
    }
    var filtersOpen by remember { mutableStateOf(false) }
    val scoped = filteredModels.filter { period.isEmpty() || groupKey(it.dateKey, level - 1) == period }
    val monthGroups = PendingQuery.groupByMonth(scoped)
    val directory = scoped.groupBy { groupKey(it.dateKey, level) }.toSortedMap()

    val weeklyValue = weekly
    val weeklyLabel = when {
        weeklyValue == null -> "待刷新"
        weeklyValue.status == "confirmed" && !weeklyValue.needsReconfirmation -> "已确认"
        weeklyValue.needsReconfirmation || weeklyValue.status == "needs_reconfirmation" -> "需重新确认"
        weeklyValue.status == "received_unconfirmed" -> "待确认"
        else -> "待确认"
    }
    val hasPreviousWeek = orders.any { order ->
        !order.isDraft && order.ownerUsername == currentUsername &&
            listOfNotNull(order.purchasedAt, effectiveTimes[order.orderNo]).any { at ->
                TimeUtils.beijingWeekStartOf(at)?.let { it < TimeUtils.currentBeijingWeekStart() } == true
            }
    }
    val weeklyAttention = isPurchaser && (weeklyLabel != "已确认" || hasPreviousWeek)

    AppScaffold(title = "待办", trailing = { if (!isAdmin) Text("${taskModels.size} 项待处理", color = CanteenPalette.InkSecondary, modifier = Modifier.testTag("pending_total_count")) }, bottomBar = bottomBar) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .background(PendingPageBg)
                .padding(padding)
                .testTag("pending_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (session == null) {
                item(key = "pending_login") {
                    TextButton(onClick = onOpenMine, modifier = Modifier.fillMaxWidth().testTag("pending_go_login")) {
                        Text("登录后查看补件与周确认  ›")
                    }
                }
            } else if (isAdmin) {
                item(key = "pending_admin") {
                    SectionCard(title = "只读提示") {
                        Text("管理员只能查看，不能代替采购人复称、补件或确认周资料。", style = MaterialTheme.typography.bodySmall, color = CanteenPalette.InkSecondary, modifier = Modifier.testTag("pending_admin_readonly"))
                    }
                }
            }

            // R9-A02 本机恢复/补证核对：只读提示，不自动删历史、不改金额；查看直达对应单据。
            val recoveryVisible = recovery.filter {
                it.kind == RecoveryKind.ORPHAN_FILE ||
                    (it.kind == RecoveryKind.MISSING_FILE && formalSummaries.any { summary -> summary.order.orderNo == it.orderNo })
            }
            val recoveryGroups = recoveryVisible.groupBy { it.orderNo }
            if (recoveryGroups.isNotEmpty()) {
                item(key = "pending_recovery") {
                    SectionCard(title = "本机待核对（${recoveryGroups.size}）") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "请检查缺失或未登记的照片。",
                                style = MaterialTheme.typography.bodySmall,
                                color = CanteenPalette.InkSecondary
                            )
                            recoveryGroups.values.forEach { group ->
                                val item = group.first()
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            recoveryKindLabel(item.kind),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = CanteenPalette.Ink
                                        )
                                        Text(if (item.orderNo.isBlank()) "未登记照片 ${group.size} 张" else "${item.orderNo} · 缺少 ${group.size} 张", style = MaterialTheme.typography.bodySmall, color = CanteenPalette.InkSecondary)
                                    }
                                    if (item.orderNo.isNotBlank()) TextButton(
                                        onClick = { onOpenOrder(item.orderNo, null, "view") },
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("recovery_open_${item.key}")
                                    ) { Text("查看") }
                                }
                            }
                        }
                    }
                }
            }

            if (!isAdmin) {
                item(key = "pending_filters") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = pendingQuery,
                            onValueChange = { pendingQuery = it; period = ""; level = 4 },
                            placeholder = { Text("搜索品名、商家或单号", fontSize = 14.sp) },
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = Color.White, unfocusedContainerColor = Color.White,
                            unfocusedBorderColor = CanteenPalette.Line),
                        leadingIcon = { androidx.compose.material3.Icon(androidx.compose.ui.res.painterResource(com.canteen.purchase.R.drawable.ic_search), null) },
                        shape = RoundedCornerShape(12.dp),
                        trailingIcon = {
                            androidx.compose.material3.IconButton(onClick = { filtersOpen = !filtersOpen }) {
                                androidx.compose.material3.Icon(androidx.compose.ui.res.painterResource(com.canteen.purchase.R.drawable.ic_filter), "筛选")
                            }
                        },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("pending_search_field")
                        )
                        Surface(shape = RoundedCornerShape(12.dp), color = CanteenPalette.Line) {
                            Row(Modifier.fillMaxWidth().padding(3.dp)) {
                                listOf("年","月","周","日","条目").forEachIndexed { index, label ->
                                    Surface(
                                        modifier = Modifier.weight(1f).clickable { level = index; period = "" },
                                        shape = RoundedCornerShape(9.dp),
                                        color = if (level == index) CanteenPalette.Surface else CanteenPalette.Line
                                    ) {
                                        Text(label, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                            modifier = Modifier.padding(vertical = 10.dp),
                                            color = if (level == index) CanteenPalette.Primary else CanteenPalette.Ink)
                                    }
                                }
                            }
                        }
                        if (period.isNotBlank()) TextButton(onClick = { period = ""; level-- }) { Text("‹ $period") }
                        if (filtersOpen) androidx.compose.foundation.layout.FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            PendingType.entries.forEach { type ->
                                FilterChip(
                                    selected = pendingType == type,
                                    onClick = { pendingType = type },
                                    label = { Text(type.label, fontSize = 13.sp, maxLines = 1) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        containerColor = if (pendingType == type) CanteenPalette.PrimarySoft else CanteenPalette.Line,
                                        labelColor = if (pendingType == type) CanteenPalette.Primary else CanteenPalette.InkSecondary
                                    ),
                                    border = null
                                )
                            }
                            FilterChip(
                                selected = !todayOnly,
                                onClick = { todayOnly = false; period = ""; level = 4 },
                                label = { Text("全部时间", fontSize = 13.sp, maxLines = 1) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = if (!todayOnly) CanteenPalette.PrimarySoft else CanteenPalette.Line,
                                    labelColor = if (!todayOnly) CanteenPalette.Primary else CanteenPalette.InkSecondary
                                ),
                                border = null
                            )
                            FilterChip(
                                selected = todayOnly,
                                onClick = { todayOnly = true; period = ""; level = 4 },
                                label = { Text("今天", fontSize = 13.sp, maxLines = 1) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = if (todayOnly) CanteenPalette.PrimarySoft else CanteenPalette.Line,
                                    labelColor = if (todayOnly) CanteenPalette.Primary else CanteenPalette.InkSecondary
                                ),
                                border = null
                            )
                        }
                    }
                }
            }

            val shownMessage = actionError ?: syncMessage
            if (!shownMessage.isNullOrBlank()) {
                item(key = "pending_sync_message") {
                    Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = CanteenPalette.PrimarySoft) {
                        Text(shownMessage, modifier = Modifier.padding(10.dp).testTag("pending_sync_message"), style = MaterialTheme.typography.bodySmall, color = CanteenPalette.PrimaryDark)
                    }
                }
            }

            // 回应/补件反馈独立于任务行：任务移出待办后，一次性结果提示仍保留在列表顶部。
            val reviewFeedback = responseFeedback
            if (!reviewFeedback.isNullOrBlank()) {
                item(key = "review_response_feedback") {
                    Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = CanteenPalette.PrimarySoft) {
                        Text(reviewFeedback, modifier = Modifier.padding(10.dp).testTag("review_message"), style = MaterialTheme.typography.bodySmall, color = CanteenPalette.Primary)
                    }
                }
            }

            if (monthGroups.isEmpty() && !weeklyAttention && session != null) {
                item(key = "pending_empty") {
                    Surface(shape = RoundedCornerShape(16.dp), color = CanteenPalette.Surface) {
                        Text(
                            if (isAdmin) "当前账号只读，无采购人待办" else "暂时没有待处理事项",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (isAdmin) CanteenPalette.InkSecondary else CanteenPalette.Success,
                            modifier = Modifier.padding(16.dp).testTag("pending_all_clear")
                        )
                    }
                }
            }

            if (level < 4) {
                directory.forEach { (label, entries) ->
                    item(key = "period_$label") {
                        Surface(shape = RoundedCornerShape(14.dp), color = CanteenPalette.Surface,
                            modifier = Modifier.fillMaxWidth().clickable { period = label; level++ }) {
                            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(label.ifBlank { "日期待核对" }, color = CanteenPalette.Ink)
                                Text("${entries.size} 项  ›", color = CanteenPalette.Warning)
                            }
                        }
                    }
                }
            } else items(monthGroups, key = { "pending_month_${it.first}" }) { (monthKey, monthTasks) ->
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(shape = RoundedCornerShape(16.dp), color = CanteenPalette.Surface) {
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${PendingQuery.monthLabel(monthKey)} · ${monthTasks.size} 项待办",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = CanteenPalette.Ink,
                                modifier = Modifier.weight(1f).testTag("pending_month_count_$monthKey")
                            )
                        }
                    }
                    val dayGroups = monthTasks.groupBy { it.dateKey }.toList().sortedBy { it.first }
                    dayGroups.forEach { (dateKey, dayModels) ->
                val collapsed = dateKey in collapsedDays
                // 稳定按有效采购时间排序；同一时间固定按优先级、原单号、原行号、任务键，新数据加载不会让按钮/卡片换位。
                val sortedTasks = PendingQuery.sorted(dayModels).mapNotNull { taskByKey[it.key] }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .testTag("pending_day_$dateKey"),
                    verticalArrangement = Arrangement.spacedBy(0.dp)
                ) {
                    Surface(
                        modifier = Modifier.fillMaxWidth().clickable {
                            collapsedDays = if (collapsed) collapsedDays - dateKey else collapsedDays + dateKey
                        }.testTag("pending_day_header_$dateKey"),
                        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                        color = PendingDateBarBg
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${pendingMonthDay(dateKey)} · ${sortedTasks.size} 项待办",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = PendingDateText,
                                modifier = Modifier.weight(1f).testTag("pending_day_count_$dateKey")
                            )
                            Text(if (collapsed) "展开" else "收起", style = MaterialTheme.typography.labelMedium, color = CanteenPalette.Primary)
                        }
                    }
                    if (!collapsed) {
                        sortedTasks.forEach { task ->
                            Surface(
                                modifier = Modifier.fillMaxWidth()
                                    .clickable(enabled = !isAdmin) { onOpenOrder(task.orderNo, task.lineNo, if (task.isReweigh) "reweigh" else "view") }
                                    .testTag("pending_task_${task.key}"),
                                color = PendingRowBg
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(task.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = CanteenPalette.Ink)
                                            Text(task.subtitle, style = MaterialTheme.typography.bodySmall, color = CanteenPalette.InkSecondary, fontSize = 13.sp)
                                        }
                                        if (isAdmin) {
                                            Text("只读", style = MaterialTheme.typography.labelMedium, color = CanteenPalette.InkSecondary)
                                        } else {
                                            TextButton(
                                                onClick = { onOpenOrder(task.orderNo, task.lineNo, if (task.isReweigh) "reweigh" else "view") },
                                                modifier = Modifier.heightIn(min = 48.dp).testTag("pending_task_open_${task.key}")
                                            ) { Text(task.actionLabel) }
                                        }
                                    }
                                    val reviewTask = task.reviewTask
                                    if (reviewTask != null && reviewTask.canRespond && !isAdmin) {
                                        val draft = reviewDrafts[task.orderNo] ?: ""
                                        val submitting = respondingOrders.contains(task.orderNo)
                                        Column(
                                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            OutlinedTextField(
                                                value = draft,
                                                onValueChange = {
                                                    responseFeedback = null
                                                    syncManager.updateReviewDraft(task.orderNo, it)
                                                },
                                                enabled = !submitting,
                                                label = { Text("回应/补件说明（返回后草稿保留）") },
                                                modifier = Modifier.fillMaxWidth().testTag("review_response_input_${task.orderNo}")
                                            )
                                            Button(
                                                onClick = {
                                                    scope.launch {
                                                        responseFeedback = syncManager.respondToReview(task.orderNo, draft)
                                                    }
                                                },
                                                enabled = !syncing && !submitting && draft.isNotBlank(),
                                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("review_response_button_${task.orderNo}"),
                                                shape = RoundedCornerShape(15.dp)
                                            ) {
                                                Text(if (submitting) "提交中，请稍候…" else "提交回应")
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
            }

            // 周确认独立单列，显示所属周与阻塞原因，不重复计入每天待办条数。
            if (weeklyAttention) {
                item(key = "pending_weekly") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (hasPreviousWeek) "所属周确认" else "本周确认",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = CanteenPalette.Ink,
                            modifier = Modifier.testTag("pending_weekly_header")
                        )
                        WeeklyConfirmationCard(
                            syncManager = syncManager,
                            weekly = weekly,
                            states = states,
                            orders = orders,
                            owner = session?.localOwner ?: "",
                            syncing = syncing,
                            actionMessage = null,
                            reviewSnapshots = reviewSnapshots,
                            effectivePurchasedAtByOrder = effectiveTimes,
                            verifiedReviewOrders = verifiedReviewOrders,
                            onConfirm = { shown ->
                                actionError = null
                                scope.launch {
                                    // 成功/失败反馈统一由 pending_sync_message 展示一次；
                                    // 不向周确认卡片再传同一条消息，避免卡片滚出视口后重复或丢失。
                                    syncManager.confirmWeek(shown, currentUsername)
                                }
                            },
                            onOpenOrder = { orderNo -> onOpenOrder(orderNo, null, "view") },
                            onRefresh = {
                                scope.launch {
                                    syncManager.refreshWeeklyStatus()
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}