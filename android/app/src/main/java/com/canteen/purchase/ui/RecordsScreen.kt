@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.canteen.purchase.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.*
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.canteen.purchase.calc.EffectiveValues
import com.canteen.purchase.calc.PurchaseCalculator
import com.canteen.purchase.calc.RecordEntryLine
import com.canteen.purchase.calc.RecordLine
import com.canteen.purchase.calc.RecordLevel
import com.canteen.purchase.calc.RecordNav
import com.canteen.purchase.calc.RecordOrder
import com.canteen.purchase.calc.RecordQuery
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.CommonDataStore
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.OrderSummary
import com.canteen.purchase.data.PurchaseRepository
import com.canteen.purchase.data.SyncStateEntity
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.sync.AccountSession
import com.canteen.purchase.sync.ReviewSnapshot
import com.canteen.purchase.sync.SyncManager
import com.canteen.purchase.sync.effectivePurchasedAt
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

private val RecordsPageBg = CanteenPalette.Canvas
private val RecordsDateBarBg = Color(0xFFDBE8FF)
private val RecordsRowBg = Color(0xFFFAFCFF)
private val RecordsLineColor = Color(0xFFDFE7F4)

data class RecordsFilters(
    val query: String = "",
    val startDate: String = "",
    val endDate: String = "",
    /** 商家来源：ALL 或某个具体商家名称（空商家不当作全部来源）。 */
    val merchant: String = "ALL",
    val draft: String = "ALL",
    val reweigh: String = "ALL",
    val sync: String = "ALL"
) {
    /** 日期在独立日期按钮展示；这里只统计来源、草稿、复称、同步等筛选。 */
    val activeFilterCount: Int
        get() = listOf(merchant != "ALL", draft != "ALL", reweigh != "ALL", sync != "ALL").count { it }

    val hasDateFilter: Boolean
        get() = startDate.isNotBlank() || endDate.isNotBlank()
}

internal data class RecordsScrollPosition(val index: Int, val offset: Int)

class RecordsUiState internal constructor(val listState: LazyListState) {
    var filters by mutableStateOf(RecordsFilters())
    var expandedDays by mutableStateOf<Set<String>?>(null)
    var filterCollapsedDays by mutableStateOf<Set<String>>(emptySet())
    var filterActive by mutableStateOf(false)
        private set
    /** R8：年/月/周/日/条目五段切换；默认日视图（沿用既有按日分组与展开位置）。 */
    var level by mutableStateOf(com.canteen.purchase.calc.RecordLevel.DAY)

    /** R8 回炉：目录导航光标（年/月/周/日/条目逐级下钻锚点），纯状态可由 RecordQuery reducer 推进。 */
    var nav by mutableStateOf(RecordNav())

    private var savedExpandedDays: Set<String>? = null
    private var savedScrollPosition: RecordsScrollPosition? = null
    private var savedNavigationScroll: RecordsScrollPosition? = null

    fun beginFilter(currentExpandedDays: Set<String>) {
        if (filterActive) return
        filterActive = true
        savedExpandedDays = currentExpandedDays
        filterCollapsedDays = emptySet()
        savedScrollPosition = RecordsScrollPosition(
            index = listState.firstVisibleItemIndex,
            offset = listState.firstVisibleItemScrollOffset
        )
    }

    fun toggleFilterDay(day: String) {
        filterCollapsedDays = if (day in filterCollapsedDays) {
            filterCollapsedDays - day
        } else {
            filterCollapsedDays + day
        }
    }

    internal fun endFilter(): RecordsScrollPosition? {
        if (!filterActive) return null
        val position = savedScrollPosition
        expandedDays = savedExpandedDays ?: expandedDays
        savedExpandedDays = null
        savedScrollPosition = null
        filterCollapsedDays = emptySet()
        filterActive = false
        return position
    }

    fun saveNavigationPosition() {
        savedNavigationScroll = RecordsScrollPosition(
            index = listState.firstVisibleItemIndex,
            offset = listState.firstVisibleItemScrollOffset
        )
    }

    internal fun consumeNavigationPosition(): RecordsScrollPosition? {
        val position = savedNavigationScroll
        savedNavigationScroll = null
        return position
    }

    /** 换账号/退出登录时清空仅属于当前界面会话的筛选与展开状态，避免跨账号残留。 */
    fun resetForSession() {
        filters = RecordsFilters()
        expandedDays = null
        filterCollapsedDays = emptySet()
        filterActive = false
        level = com.canteen.purchase.calc.RecordLevel.DAY
        nav = RecordNav()
        savedExpandedDays = null
        savedScrollPosition = null
        savedNavigationScroll = null
    }
}

@Composable
fun rememberRecordsUiState(): RecordsUiState {
    val listState = rememberLazyListState()
    return remember { RecordsUiState(listState) }
}

private fun parseAmount(text: String): BigDecimal? = runCatching { BigDecimal(text.trim()) }.getOrNull()

private fun syncBucket(summary: OrderSummary, states: List<SyncStateEntity>): String {
    val order = summary.order
    if (order.isDraft) return "DRAFT"
    if (order.ownerUsername == null) return "UNOWNED"
    val orderStates = states.filter { it.orderNo == order.orderNo }
    if (orderStates.isEmpty()) return "PENDING"
    if (orderStates.any { it.status == SyncStatus.CONFLICT }) return "CONFLICT"
    if (orderStates.any { it.status == SyncStatus.FAILED }) return "FAILED"
    if (orderStates.any { it.status == SyncStatus.LOCAL_PENDING || it.status == SyncStatus.UPLOADING }) return "PENDING"
    if (orderStates.all { it.status == SyncStatus.CONFIRMED }) return "SYNCED"
    return "PENDING"
}

private fun monthDayLabel(dateKey: String): String {
    val parts = dateKey.split("-")
    return if (parts.size == 3) "${parts[1].toIntOrNull() ?: parts[1]}月${parts[2].toIntOrNull() ?: parts[2]}日" else dateKey
}

private fun fullDateLabel(dateKey: String): String {
    val parts = dateKey.split("-")
    return if (parts.size == 3) "${parts[0]}年${parts[1].toIntOrNull() ?: parts[1]}月${parts[2].toIntOrNull() ?: parts[2]}日" else dateKey
}

private fun bucketRangeLabel(weekStart: String): String {
    val start = runCatching { java.time.LocalDate.parse(weekStart) }.getOrNull() ?: return weekStart
    val end = start.with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY))
    return if (start.year == end.year) {
        "${monthDayLabel(start.toString())}–${monthDayLabel(end.toString())}"
    } else {
        "${start.toString().replace('-', '.')}–${end.toString().replace('-', '.')}"
    }
}

private fun compactDateLabel(dateKey: String, currentYear: String): String {
    val parts = dateKey.split("-")
    return when {
        parts.size != 3 -> dateKey
        parts[0] == currentYear -> "${parts[1].toIntOrNull() ?: parts[1]}月${parts[2].toIntOrNull() ?: parts[2]}日"
        else -> fullDateLabel(dateKey)
    }
}

private fun dateButtonLabel(start: String, end: String): String {
    if (start.isBlank() && end.isBlank()) return "日期 · 不限"
    val currentYear = TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE)
        .substringBefore('-')
    return when {
        start == end -> "日期 · ${compactDateLabel(start, currentYear)}"
        start.substringBefore('-') == end.substringBefore('-') ->
            "日期 · ${compactDateLabel(start, currentYear)} 至 ${compactDateLabel(end, currentYear)}"
        else -> "日期 · ${fullDateLabel(start)} 至 ${fullDateLabel(end)}"
    }
}

private fun amountText(raw: String): String {
    val value = parseAmount(raw) ?: return ""
    return PurchaseCalculator.formatMoney(value.setScale(2, RoundingMode.HALF_UP))
}

/** 记录页的一件可见物品（含空草稿单头；无品名时保留“未填品名”）。 */
private data class VisibleRecordItem(
    val orderNo: String,
    val lineNo: Int?,
    val name: String,
    val amount: String,
    val detail: String,
    val isDraft: Boolean,
    val showDraftBadge: Boolean,
    val isVoided: Boolean = false,
    val copyLabel: String? = null
) {
    /** 只有真实物品行计入日期条数；纯草稿单头只是续填入口。 */
    val countsAsItem: Boolean = lineNo != null
}

private data class RecordDayGroup(
    val dateKey: String,
    val items: List<VisibleRecordItem>,
    val paid: BigDecimal,
    val hasHeaderOnlyDraft: Boolean
) {
    val itemCount: Int = items.count { it.countsAsItem }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RecordsScreen(
    repository: PurchaseRepository,
    session: AccountSession?,
    commonDataStore: CommonDataStore,
    syncManager: SyncManager?,
    onOpenOrder: (String, Boolean) -> Unit,
    onReorder: (String) -> Unit,
    onEditDraft: (String) -> Unit,
    bottomBar: @Composable () -> Unit = {},
    uiState: RecordsUiState = rememberRecordsUiState(),
    onEditItem: (String, Int, Boolean) -> Unit = { orderNo, lineNo, isDraft ->
        if (isDraft) onEditDraft(orderNo) else onOpenOrder(orderNo, false)
    },
    onViewItem: (String, Int?, Boolean) -> Unit = { orderNo, _, isDraft ->
        onOpenOrder(orderNo, isDraft)
    }
) {
    val summaries by remember { repository.observeSummaries() }.collectAsState(initial = emptyList())
    val syncStates by remember { repository.observeSyncStates() }.collectAsState(initial = emptyList())
    val reviewStates by remember { repository.observeCurrentReviewStates() }.collectAsState(initial = emptyList())
    val reviews = remember(reviewStates) { reviewStates.associate { it.orderNo to ReviewSnapshot.parse(it) } }
    val filters = uiState.filters
    var showFilterDialog by remember { mutableStateOf(false) }
    var showDateDialog by remember { mutableStateOf(false) }
    var showJumpDialog by remember { mutableStateOf(false) }
    val todayKey = TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE)
    val monthKey = todayKey.take(7)

    // 作废单保留在历史列表，但日/今日/本月实付均不计入，且只扣一次。
    val formalSummaries = summaries.filter { !it.order.isDraft && !EffectiveValues.isVoided(reviews[it.order.orderNo]) }
    val merchantOptions = summaries.map { it.order.merchant.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
    val todayPaid = formalSummaries.filter {
        TimeUtils.dateKey(effectivePurchasedAt(it.order, reviews[it.order.orderNo]), TimeUtils.BEIJING_ZONE) == todayKey
    }.mapNotNull { parseAmount(it.order.paid)?.let(PurchaseCalculator::roundMoney) }.fold(BigDecimal.ZERO) { a, b -> a.add(b) }
    val monthPaid = formalSummaries.filter {
        TimeUtils.dateKey(effectivePurchasedAt(it.order, reviews[it.order.orderNo]), TimeUtils.BEIJING_ZONE).startsWith(monthKey)
    }.mapNotNull { parseAmount(it.order.paid)?.let(PurchaseCalculator::roundMoney) }.fold(BigDecimal.ZERO) { a, b -> a.add(b) }

    val validDate = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    val filtered = summaries.filter { summary ->
        val order = summary.order
        val snapshot = reviews[order.orderNo]
        val date = TimeUtils.dateKey(effectivePurchasedAt(order, snapshot), TimeUtils.BEIJING_ZONE)
        val bucket = syncBucket(summary, syncStates)
        val allDone = summary.lines.isNotEmpty() && summary.lines.all { summary.latestByLineNo[it.lineNo] != null }
        val q = filters.query.trim()
        val queryOk = q.isEmpty() || order.orderNo.contains(q, ignoreCase = true) ||
            order.merchant.contains(q, ignoreCase = true) ||
            summary.lines.any { EffectiveValues.name(snapshot, it).contains(q, ignoreCase = true) }
        val startOk = filters.startDate.isBlank() || !validDate.matches(filters.startDate.trim()) || date >= filters.startDate.trim()
        val endOk = filters.endDate.isBlank() || !validDate.matches(filters.endDate.trim()) || date <= filters.endDate.trim()
        val merchantOk = when (filters.merchant) {
            "ALL" -> true
            "__UNSPECIFIED__" -> order.merchant.isBlank()
            else -> order.merchant.trim() == filters.merchant
        }
        val draftOk = when (filters.draft) { "DRAFT" -> order.isDraft; "FORMAL" -> !order.isDraft; else -> true }
        val reweighOk = when (filters.reweigh) { "PENDING" -> !order.isDraft && !allDone; "DONE" -> !order.isDraft && allDone; else -> true }
        val syncOk = filters.sync == "ALL" || bucket == filters.sync
        queryOk && startOk && endOk && merchantOk && draftOk && reweighOk && syncOk
    }

    // R8：把已过滤的单/行映射给纯查询层，用于年/月/周/条目聚合；草稿、作废不计实付与条数。
    val recordOrders = filtered.map { summary ->
        val order = summary.order
        val snapshot = reviews[order.orderNo]
        RecordOrder(
            orderNo = order.orderNo,
            merchant = order.merchant.trim(),
            effectivePurchasedAt = effectivePurchasedAt(order, snapshot),
            paid = order.paid,
            isDraft = order.isDraft,
            voided = EffectiveValues.isVoided(snapshot),
            lines = summary.lines.sortedBy { it.lineNo }.map { line ->
                RecordLine(
                    lineNo = line.lineNo,
                    name = EffectiveValues.name(snapshot, line),
                    qty = EffectiveValues.qty(snapshot, line),
                    unit = PurchaseCalculator.displayUnit(EffectiveValues.unit(snapshot, line)),
                    price = EffectiveValues.price(snapshot, line),
                    subtotal = EffectiveValues.subtotal(snapshot, line, order.isDraft)
                )
            }
        )
    }
    val q = filters.query.trim()
    // 搜索/筛选激活时绕过目录父区间，直接展示跨年命中单/命中行；清空后恢复原层级与光标。
    val filtering = q.isNotBlank() || filters.activeFilterCount > 0 || filters.hasDateFilter
    val recordBuckets = if (filtering) {
        RecordQuery.group(recordOrders, uiState.level)
    } else {
        RecordQuery.children(recordOrders, uiState.nav)
    }

    val dayGroups = filtered.groupBy {
        TimeUtils.dateKey(effectivePurchasedAt(it.order, reviews[it.order.orderNo]), TimeUtils.BEIJING_ZONE)
    }.toList().sortedWith(compareByDescending<Pair<String, List<OrderSummary>>> { it.first }).map { (dateKey, daySummaries) ->
        val visibleItems = daySummaries.flatMap { summary ->
            val order = summary.order
            val snapshot = reviews[order.orderNo]
            val voided = EffectiveValues.isVoided(snapshot)
            val effectiveIso = effectivePurchasedAt(order, snapshot)
            val allMatch = q.isEmpty() ||
                order.orderNo.contains(q, ignoreCase = true) ||
                order.merchant.contains(q, ignoreCase = true)
            val sortedLines = summary.lines.sortedBy { it.lineNo }
            if (sortedLines.isEmpty()) {
                if (!allMatch) {
                    emptyList()
                } else {
                    listOf(
                        VisibleRecordItem(
                            orderNo = order.orderNo,
                            lineNo = null,
                            name = if (order.isDraft) "待续草稿" else "未填品名",
                            amount = "—",
                            detail = if (order.isDraft) "草稿单头 · 补充物品后保存" else order.merchant.trim().ifBlank { "未指定来源" },
                            isDraft = order.isDraft,
                            showDraftBadge = order.isDraft,
                            isVoided = voided
                        )
                    )
                }
            } else {
                // 品名只返回命中行；商家或隐藏单号命中时保留该店/该单全部明细。
                val matchedLines = if (allMatch) sortedLines else sortedLines.filter { line ->
                    EffectiveValues.name(snapshot, line).contains(q, ignoreCase = true)
                }
                fun duplicateKey(line: com.canteen.purchase.data.OrderLineEntity): String {
                    return listOf(
                        EffectiveValues.name(snapshot, line).trim(),
                        EffectiveValues.qty(snapshot, line),
                        EffectiveValues.unit(snapshot, line),
                        EffectiveValues.price(snapshot, line),
                        effectiveIso
                    ).joinToString("|")
                }
                val duplicateCounts = matchedLines.groupingBy { line -> duplicateKey(line) }.eachCount()
                val duplicateSeen = mutableMapOf<String, Int>()
                matchedLines.mapIndexed { index, line ->
                    val lineName = EffectiveValues.name(snapshot, line).trim().ifBlank { "未填品名" }
                    val merchant = order.merchant.trim().ifBlank { "未指定来源" }
                    val qty = EffectiveValues.qty(snapshot, line)
                    val unit = PurchaseCalculator.displayUnit(EffectiveValues.unit(snapshot, line))
                    val price = EffectiveValues.price(snapshot, line)
                    val timeLabel = TimeUtils.formatLocal(effectiveIso, zone = TimeUtils.BEIJING_ZONE, withSeconds = false)
                    val key = duplicateKey(line)
                    val copyOrdinal = if ((duplicateCounts[key] ?: 0) > 1) {
                        (duplicateSeen[key] ?: 0) + 1
                    } else {
                        null
                    }
                    duplicateSeen[key] = copyOrdinal ?: 1
                    VisibleRecordItem(
                        orderNo = order.orderNo,
                        lineNo = line.lineNo,
                        name = lineName,
                        amount = EffectiveValues.subtotal(snapshot, line, order.isDraft).ifBlank { "—" },
                        detail = "$merchant · $qty$unit × ¥$price · $timeLabel",
                        isDraft = order.isDraft,
                        showDraftBadge = order.isDraft && index == 0,
                        isVoided = voided,
                        copyLabel = copyOrdinal?.let { "同品第${it}份" }
                    )
                }
            }
        }
        val paid = daySummaries.filter {
            !it.order.isDraft && !EffectiveValues.isVoided(reviews[it.order.orderNo])
        }.mapNotNull { parseAmount(it.order.paid)?.let(PurchaseCalculator::roundMoney) }.fold(BigDecimal.ZERO) { acc, value -> acc.add(value) }
        RecordDayGroup(
            dateKey = dateKey,
            items = visibleItems,
            paid = paid,
            hasHeaderOnlyDraft = visibleItems.any { it.lineNo == null && it.isDraft }
        )
    }.filter { it.items.isNotEmpty() }

    val nav = uiState.nav
    // 首次进入：光标落到今天所在的本周/本月，默认日视图并展开今天。
    LaunchedEffect(todayKey) {
        if (nav.selectedDate.isBlank()) {
            uiState.nav = RecordQuery.backToToday(todayKey)
        }
    }

    /** 日期键是否落在当前父区间内：日视图按完整自然周，不用选中日把整周缩成一天。 */
    fun navInScope(dateKey: String): Boolean = when (nav.level) {
        RecordLevel.YEAR -> nav.year.isBlank() || dateKey.startsWith(nav.year)
        RecordLevel.MONTH -> nav.year.isBlank() || dateKey.startsWith(nav.year)
        RecordLevel.WEEK -> nav.monthKey.isBlank() || dateKey.take(7) == nav.monthKey
        RecordLevel.DAY -> {
            nav.weekStart.isBlank() || runCatching {
                val d = java.time.LocalDate.parse(dateKey)
                d.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)).toString()
            }.getOrDefault("") == nav.weekStart
        }
        RecordLevel.ENTRY -> nav.selectedDate.isBlank() || dateKey == nav.selectedDate
    }

    val dayGroupsScoped = if (filtering) dayGroups else dayGroups.filter { navInScope(it.dateKey) }

    // 条目层：按物品行拍平；非筛选时只取选中一天，筛选时展示全部命中。
    val entrySource = if (filtering) recordOrders else RecordQuery.entryOrders(recordOrders, nav)
    val entryGroups = RecordQuery.flattenEntries(entrySource)
        .filter { q.isBlank() || it.name.contains(q, true) || it.merchant.contains(q, true) || it.orderNo.contains(q, true) }
        .filter { filtering || nav.selectedDate.isBlank() || it.dateKey == nav.selectedDate }
        .groupBy { it.dateKey }
        .toList()
        .sortedByDescending { it.first }

    val defaultDay = dayGroupsScoped.firstOrNull()?.dateKey?.let { first ->
        when {
            dayGroupsScoped.any { it.dateKey == todayKey } -> todayKey
            else -> first
        }
    }
    val expandedDays = uiState.expandedDays
        ?: defaultDay?.let { setOf(it) }
        ?: emptySet()
    if (uiState.expandedDays == null && defaultDay != null) {
        // 首次数据到达时才落默认展开日（今天优先，否则最近一天），避免空列表先写成空集。
        uiState.expandedDays = setOf(defaultDay)
    }

    fun toggleDay(day: String) {
        uiState.expandedDays = if (day in expandedDays) expandedDays - day else expandedDays + day
    }

    fun drillTo(target: RecordLevel, key: String) {
        uiState.nav = RecordQuery.drill(uiState.nav, target, key)
        uiState.level = target
    }

    fun switchLevel(level: RecordLevel) {
        uiState.nav = RecordQuery.switchLevel(uiState.nav, level)
        uiState.level = level
    }

    fun shiftPeriod(delta: Int) {
        uiState.nav = RecordQuery.shift(uiState.nav, delta, todayKey)
    }

    fun backToToday() {
        uiState.nav = RecordQuery.backToToday(todayKey)
        uiState.level = RecordLevel.DAY
        uiState.expandedDays = setOf(todayKey)
    }

    LaunchedEffect(filtering) {
        if (filtering) {
            uiState.beginFilter(expandedDays)
        } else {
            val savedPosition = uiState.endFilter()
            if (savedPosition != null) {
                // 等恢复的展开集合完成组合后再回到原列表位置。
                withFrameNanos { }
                withFrameNanos { }
                uiState.listState.scrollToItem(savedPosition.index, savedPosition.offset)
            }
        }
    }
    LaunchedEffect(dayGroups.isNotEmpty()) {
        if (dayGroups.isNotEmpty()) {
            val navigationPosition = uiState.consumeNavigationPosition()
            if (navigationPosition != null) {
                withFrameNanos { }
                withFrameNanos { }
                uiState.listState.scrollToItem(navigationPosition.index, navigationPosition.offset)
            }
        }
    }
    val canEdit = session?.role != "admin"

    AppScaffold(title = "记录", onBack = if (filtering) ({ uiState.filters = RecordsFilters() }) else null, trailing = {
                        TextButton(
                            onClick = { backToToday() },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("records_nav_today")
                        ) { Text("回到今天") }
        }, bottomBar = bottomBar) { padding ->
        LazyColumn(
            state = uiState.listState,
            modifier = Modifier
                .fillMaxSize()
                .background(RecordsPageBg)
                .padding(padding)
                .testTag("records_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "records_tools") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = filters.query,
                        onValueChange = { query -> uiState.filters = uiState.filters.copy(query = query) },
                        placeholder = { Text("搜索品名、商家或单号", fontSize = 14.sp) },
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = Color.White, unfocusedContainerColor = Color.White,
                            unfocusedBorderColor = CanteenPalette.Line),
                        leadingIcon = { androidx.compose.material3.Icon(androidx.compose.ui.res.painterResource(com.canteen.purchase.R.drawable.ic_search), null) },
                        shape = RoundedCornerShape(12.dp),
                        trailingIcon = {
                            Row {
                                if (filters != RecordsFilters()) IconButton(onClick = { uiState.filters = RecordsFilters() },modifier = Modifier.testTag("records_filter_clear")) { Icon(androidx.compose.ui.res.painterResource(com.canteen.purchase.R.drawable.ic_close), "清空") }
                                IconButton(onClick = { showFilterDialog = true }, modifier = Modifier.testTag("records_filter_toggle")) {
                                    Icon(androidx.compose.ui.res.painterResource(com.canteen.purchase.R.drawable.ic_filter), "筛选")
                                }
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("records_search_field")
                    )
                    if (!filtering) Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = CanteenPalette.Line,
                        modifier = Modifier.fillMaxWidth().testTag("records_level_tabs")
                    ) {
                        Row(modifier = Modifier.fillMaxWidth().padding(3.dp)) {
                            RecordLevel.entries.forEach { level ->
                                val selected = uiState.level == level
                                Surface(
                                    onClick = { switchLevel(level) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(9.dp),
                                    color = if (selected) CanteenPalette.Surface else Color.Transparent,
                                    shadowElevation = if (selected) 1.dp else 0.dp
                                ) {
                                    Box(Modifier.heightIn(min = 36.dp), contentAlignment = Alignment.Center) {
                                        Text(level.label, fontSize = 15.sp, color = if (selected) CanteenPalette.Primary else CanteenPalette.Ink)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 目录导航条：上一段 / 下一段、当前区间标题、回到今天。
            if (filtering) {
                item(key = "matches") {
                    Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                        Text("全部时间 · 找到 ${entryGroups.sumOf { it.second.size }} 条",modifier = Modifier.weight(1f).testTag("matches_count"))
                        TextButton(onClick = { uiState.filters = RecordsFilters() }) { Text("取消搜索") }
                    }
                }
            } else item(key = "records_nav_header") {
                val drillTarget: RecordLevel? = when (uiState.level) {
                    RecordLevel.YEAR -> RecordLevel.MONTH
                    RecordLevel.MONTH -> RecordLevel.WEEK
                    RecordLevel.WEEK -> RecordLevel.DAY
                    RecordLevel.DAY -> RecordLevel.ENTRY
                    RecordLevel.ENTRY -> null
                }
                val title = when (uiState.level) {
                    RecordLevel.YEAR -> "全部年份"
                    RecordLevel.MONTH -> if (nav.year.isBlank()) "全部月份" else "${nav.year}年各月"
                    RecordLevel.WEEK -> if (nav.monthKey.isBlank()) "全部周" else runCatching {
                        val d = java.time.LocalDate.parse("${nav.monthKey}-01")
                        "${d.year}年${d.monthValue}月各周"
                    }.getOrDefault(nav.monthKey)
                    RecordLevel.DAY -> if (nav.weekStart.isBlank()) "全部日期" else bucketRangeLabel(nav.weekStart)
                    RecordLevel.ENTRY -> if (nav.selectedDate.isBlank()) "全部日期" else fullDateLabel(nav.selectedDate)
                }
                val canPage = uiState.level != RecordLevel.YEAR && uiState.level != RecordLevel.ENTRY
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(modifier = Modifier.weight(1f).testTag("records_date_button"),
                        onClick = { if (uiState.level == RecordLevel.MONTH || uiState.level == RecordLevel.WEEK) showJumpDialog = true else showDateDialog = true }) {
                        Icon(androidx.compose.ui.res.painterResource(com.canteen.purchase.R.drawable.ic_calendar), null, Modifier.size(20.dp))
                        BoxWithConstraints(Modifier.weight(1f)) {
                            val width = maxWidth.value / androidx.compose.ui.platform.LocalDensity.current.fontScale
                            val size = minOf(16f, width / (title.length + 2).toFloat() * (if (title.contains(".")) 1.65f else 1.08f))
                            Text(" $title ⌄", modifier = Modifier.testTag("records_date_label"),
                                fontSize = size.sp, maxLines = 1, softWrap = false)
                        }
                    }
                    if (canPage) {
                        IconButton(onClick = { shiftPeriod(-1) }, modifier = Modifier.testTag("records_nav_prev")) {
                            Icon(androidx.compose.ui.res.painterResource(com.canteen.purchase.R.drawable.ic_back), "上一期", tint = CanteenPalette.Primary)
                        }
                        IconButton(onClick = { shiftPeriod(1) }, modifier = Modifier.testTag("records_nav_next")) {
                            Icon(androidx.compose.ui.res.painterResource(com.canteen.purchase.R.drawable.ic_chevron), "下一期", tint = CanteenPalette.Primary)
                        }
                    }
                }
            }

            if (filters == RecordsFilters() && uiState.level == RecordLevel.DAY && nav.weekStart.isNotBlank() && nav.weekStart == RecordQuery.backToToday(todayKey).weekStart) {
                item(key = "records_totals") {
                    val weekPaid = formalSummaries.filter {
                        val day = TimeUtils.dateKey(effectivePurchasedAt(it.order, reviews[it.order.orderNo]), TimeUtils.BEIJING_ZONE)
                        day >= nav.weekStart && day <= java.time.LocalDate.parse(nav.weekStart).plusDays(6).toString()
                    }.mapNotNull { parseAmount(it.order.paid)?.let(PurchaseCalculator::roundMoney) }.fold(BigDecimal.ZERO, BigDecimal::add)
                    Surface(shape = RoundedCornerShape(16.dp), color = CanteenPalette.PrimarySoft) {
                        Row(Modifier.fillMaxWidth().padding(16.dp)) {
                            listOf("本周实付" to weekPaid, "本月实付" to monthPaid).forEach { (caption, amount) ->
                                Column(Modifier.weight(1f)) {
                                    Text(caption, color = CanteenPalette.InkSecondary)
                                    Text("¥" + PurchaseCalculator.formatMoney(amount.setScale(2, RoundingMode.HALF_UP)), fontSize = 21.sp, fontWeight = FontWeight.Bold, color = CanteenPalette.Primary)
                                }
                            }
                        }
                    }
                }
            }

            if (!filtering && uiState.level in listOf(RecordLevel.YEAR, RecordLevel.MONTH, RecordLevel.WEEK)) {
                item(key = "period_total") {
                    val sum = recordBuckets.fold(BigDecimal.ZERO) { amount, bucket -> amount + bucket.paid }
                    val caption = when (uiState.level) {
                        RecordLevel.YEAR -> "历年实付"
                        RecordLevel.MONTH -> "全年实付"
                        else -> "本月实付"
                    }
                    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = CanteenPalette.PrimarySoft) {
                        Row(Modifier.padding(16.dp)) {
                            Column(Modifier.weight(1.15f)) {
                                Text(caption, color = CanteenPalette.InkSecondary)
                                Text("¥" + String.format(java.util.Locale.US, "%,.2f", sum), color = CanteenPalette.Primary,
                                    fontSize = 21.sp, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("period_paid"))
                            }
                            Column(Modifier.weight(1f)) {
                                Text("采购条目", color = CanteenPalette.InkSecondary)
                                Text("${recordBuckets.sumOf { it.lineCount }} 条", color = CanteenPalette.Primary, fontSize = 21.sp,
                                    fontWeight = FontWeight.Bold, modifier = Modifier.testTag("period_lines"))
                            }
                        }
                    }
                }
                item(key = "records_buckets_${uiState.level.name}") {
                    val drillTarget = when (uiState.level) {
                        RecordLevel.YEAR -> RecordLevel.MONTH
                        RecordLevel.MONTH -> RecordLevel.WEEK
                        else -> RecordLevel.DAY
                    }
                    if (recordBuckets.isEmpty()) {
                        Surface(shape = RoundedCornerShape(16.dp), color = CanteenPalette.Surface) {
                            Column(modifier = Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("没有符合条件的分组", color = CanteenPalette.InkSecondary, modifier = Modifier.testTag("records_buckets_empty"))
                            }
                        }
                    } else {
                        Column(Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(16.dp)).padding(6.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            recordBuckets.forEach { bucket ->
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = if (bucket.key == nav.year || bucket.key == nav.monthKey || bucket.key == nav.weekStart) CanteenPalette.PrimarySoft else CanteenPalette.Surface,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("record_bucket_${bucket.key}")
                                        .clickable { drillTo(drillTarget, bucket.key) }
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(bucket.label, fontWeight = FontWeight.SemiBold, color = CanteenPalette.Ink)
                                            Text(
                                                "${bucket.lineCount} 条",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = CanteenPalette.InkSecondary
                                            )
                                        }
                                        Text(
                                            "¥" + String.format(java.util.Locale.US, "%,.2f", bucket.paid),
                                            fontWeight = FontWeight.SemiBold,
                                            color = CanteenPalette.Primary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (filtering || uiState.level == RecordLevel.ENTRY) {
                item(key = "records_entries") {
                    if (entryGroups.isEmpty()) {
                        Surface(shape = RoundedCornerShape(16.dp), color = CanteenPalette.Surface) {
                            Column(modifier = Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("没有符合条件的物品条目", color = CanteenPalette.InkSecondary, modifier = Modifier.testTag("records_entries_empty"))
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
                            entryGroups.forEach { (dateKey, entries) ->
                                Surface(shape = RoundedCornerShape(16.dp), color = CanteenPalette.Surface) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        Surface(
                                            modifier = Modifier.fillMaxWidth(),
                                            color = RecordsDateBarBg
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    "${fullDateLabel(dateKey)}　${entries.size} 条",
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = CanteenPalette.Ink,
                                                    modifier = Modifier.weight(1f)
                                                )
                                            }
                                        }
                                        entries.forEachIndexed { index, entry ->
                                            if (index > 0) HorizontalDivider(color = RecordsLineColor, thickness = 1.dp)
                                            val item = VisibleRecordItem(
                                                orderNo = entry.orderNo,
                                                lineNo = entry.lineNo,
                                                name = entry.name,
                                                amount = entry.subtotal,
                                                detail = "${entry.merchant} · ${entry.qty}${entry.unit} × ¥${entry.price}",
                                                isDraft = entry.isDraft,
                                                showDraftBadge = entry.isDraft && index == 0,
                                                isVoided = entry.voided
                                            )
                                            RecordItemRow(
                                                item = item,
                                                canEdit = canEdit,
                                                onView = {
                                                    uiState.saveNavigationPosition()
                                                    onViewItem(entry.orderNo, entry.lineNo, entry.isDraft)
                                                },
                                                onEdit = {
                                                    if (!canEdit) return@RecordItemRow
                                                    uiState.saveNavigationPosition()
                                                    if (entry.isDraft) onEditDraft(entry.orderNo)
                                                    else if (entry.lineNo != null) onEditItem(entry.orderNo, entry.lineNo, false)
                                                    else onOpenOrder(entry.orderNo, false)
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (dayGroupsScoped.isEmpty()) {
                item(key = "records_empty") {
                    Surface(shape = RoundedCornerShape(16.dp), color = CanteenPalette.Surface) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                if (summaries.isEmpty()) "还没有采购记录" else "没有符合条件的物品",
                                style = MaterialTheme.typography.titleMedium,
                                color = CanteenPalette.Ink,
                                modifier = Modifier.testTag("records_empty")
                            )
                            if (summaries.isNotEmpty()) {
                                TextButton(onClick = { uiState.filters = RecordsFilters() }, modifier = Modifier.testTag("records_empty_clear")) {
                                    Text("清空筛选")
                                }
                            }
                        }
                    }
                }
            } else {
                dayGroupsScoped.forEach { group ->
                    val dateKey = group.dateKey
                    // 筛选时默认展开命中分组，但允许本次筛选内手动收起；清空后恢复筛选前展开集合。
                    val expanded = if (filtering) {
                        dateKey !in uiState.filterCollapsedDays
                    } else {
                        dateKey in expandedDays
                    }
                    val headerLabel = buildString {
                        append(monthDayLabel(dateKey))
                        append("　${group.itemCount}")
                        append(if (filtering) "条匹配" else "条")
                        if (group.hasHeaderOnlyDraft) append("（含待续草稿）")
                        if (!filtering) {
                            append("　实付 ¥${PurchaseCalculator.formatMoney(group.paid.setScale(2, RoundingMode.HALF_UP))}")
                        }
                    }
                    stickyHeader(key = "date_header_$dateKey") {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                                .clickable {
                                    if (filtering) uiState.toggleFilterDay(dateKey) else toggleDay(dateKey)
                                }
                                .testTag("date_group_$dateKey"),
                            color = RecordsDateBarBg
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    headerLabel,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = CanteenPalette.Ink,
                                    modifier = Modifier.weight(1f).testTag("date_header_text_$dateKey")
                                )
                                if (!filtering) {
                                    TextButton(
                                        onClick = { drillTo(RecordLevel.ENTRY, dateKey) },
                                        modifier = Modifier.heightIn(min = 40.dp).testTag("date_view_entries_$dateKey")
                                    ) { Text("看条目", style = MaterialTheme.typography.labelMedium, color = CanteenPalette.Primary) }
                                }
                                Text(if (expanded) "收起" else "展开", style = MaterialTheme.typography.labelMedium, color = CanteenPalette.Primary)
                            }
                        }
                    }
                    if (expanded) {
                        item(key = "date_items_$dateKey") {
                            Surface(
                                modifier = Modifier.fillMaxWidth().testTag("record_items_$dateKey"),
                                shape = RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp),
                                color = CanteenPalette.Surface
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    group.items.forEachIndexed { index, item ->
                                        if (index > 0) HorizontalDivider(color = RecordsLineColor, thickness = 1.dp)
                                        RecordItemRow(
                                            item = item,
                                            canEdit = canEdit,
                                            onView = {
                                                uiState.saveNavigationPosition()
                                                if (item.isDraft && item.lineNo != null) onViewItem(item.orderNo, item.lineNo, true)
                                                else if (item.isDraft) onViewItem(item.orderNo, null, true)
                                                else onViewItem(item.orderNo, item.lineNo, false)
                                            },
                                            onEdit = {
                                                if (!canEdit) return@RecordItemRow
                                                uiState.saveNavigationPosition()
                                                if (item.isDraft && item.lineNo != null) onEditItem(item.orderNo, item.lineNo, true)
                                                else if (item.isDraft) onEditDraft(item.orderNo)
                                                else if (item.lineNo != null) onEditItem(item.orderNo, item.lineNo, false)
                                                else onOpenOrder(item.orderNo, false)
                                            }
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

    if (showFilterDialog) {
        RecordFilterDialog(
            initial = filters,
            merchantOptions = merchantOptions,
            matchCount = dayGroups.sumOf { it.itemCount },
            onDismiss = { showFilterDialog = false },
            onApply = { next ->
                uiState.filters = next
                showFilterDialog = false
            }
        )
    }

    if (showDateDialog) {
        RecordDateRangeDialog(
            initialStart = filters.startDate,
            initialEnd = filters.endDate,
            onDismiss = { showDateDialog = false },
            onApply = { start, end ->
                uiState.filters = filters.copy(startDate = start, endDate = end)
                showDateDialog = false
            },
            onClear = {
                uiState.filters = filters.copy(startDate = "", endDate = "")
                showDateDialog = false
            }
        )
    }

    if (showJumpDialog) {
        var jumpYear by remember { mutableStateOf(nav.year.ifBlank { todayKey.take(4) }) }
        var jumpMonth by remember { mutableStateOf(nav.monthKey.takeLast(2).ifBlank { todayKey.substring(5, 7) }) }
        Dialog(onDismissRequest = { showJumpDialog = false }) {
            Surface(shape = RoundedCornerShape(22.dp), color = CanteenPalette.Surface) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("跳转到年月", style = MaterialTheme.typography.titleMedium, color = CanteenPalette.Ink)
                    OutlinedTextField(
                        value = jumpYear,
                        onValueChange = { jumpYear = it.filter { c -> c.isDigit() } },
                        label = { Text("年份（如 2026）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = jumpMonth,
                        onValueChange = { jumpMonth = it.filter { c -> c.isDigit() } },
                        label = { Text("月份（1–12）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = { showJumpDialog = false }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("取消") }
                        Button(
                            onClick = {
                                val y = jumpYear.toIntOrNull()
                                val m = jumpMonth.toIntOrNull()
                                if (y != null && m != null && m in 1..12) {
                                    val monthKey = "%04d-%02d".format(y, m)
                                    uiState.nav = RecordQuery.jumpToMonth(nav, y.toString(), monthKey)
                                    uiState.level = RecordLevel.WEEK
                                    showJumpDialog = false
                                }
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 50.dp).testTag("jump_confirm")
                        ) { Text("确认") }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordItemRow(
    item: VisibleRecordItem,
    canEdit: Boolean,
    onView: () -> Unit,
    onEdit: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(RecordsRowBg)
            .clickable(onClickLabel = "查看${item.name}", onClick = onView)
            .testTag("record_item_${item.orderNo}_${item.lineNo ?: 0}"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 8.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Text(
                    item.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (item.isVoided) CanteenPalette.InkSecondary else CanteenPalette.Ink,
                    modifier = Modifier.weight(1f)
                )

            }
            Text(
                item.detail,
                style = MaterialTheme.typography.bodySmall,
                color = CanteenPalette.InkSecondary,
                modifier = Modifier.padding(top = 3.dp)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 5.dp)) {
                if (item.showDraftBadge) {
                    StatusPill("草稿", PillTone.Amber, modifier = Modifier.testTag("record_draft_badge_${item.orderNo}"))
                }
                if (item.isVoided) {
                    StatusPill("已作废", PillTone.Red, modifier = Modifier.testTag("record_voided_badge_${item.orderNo}"))
                }
                if (!item.copyLabel.isNullOrBlank()) {
                    StatusPill(
                        item.copyLabel,
                        PillTone.Purple,
                        modifier = Modifier.testTag("record_copy_label_${item.orderNo}_${item.lineNo ?: 0}")
                    )
                }
            }
        }
        Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(end = 10.dp)) {
                Text(
                    "¥${item.amount}",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = CanteenPalette.Ink,
                    modifier = Modifier.testTag("record_amount_${item.orderNo}_${item.lineNo ?: 0}")
                )
        if (canEdit) {
            TextButton(
                onClick = onEdit,
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    
                    .testTag("record_edit_${item.orderNo}_${item.lineNo ?: 0}")
            ) { Text(if (item.isDraft) "续填" else "补充 / 修改", maxLines = 1) }
        }
        }
    }
}

@Composable
private fun RecordFilterDialog(
    initial: RecordsFilters,
    merchantOptions: List<String>,
    matchCount: Int,
    onDismiss: () -> Unit,
    onApply: (RecordsFilters) -> Unit
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    var showSyncHelp by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(22.dp), color = CanteenPalette.Surface) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("筛选", style = MaterialTheme.typography.titleMedium, color = CanteenPalette.Ink)
                Text("当前命中 $matchCount 件物品", style = MaterialTheme.typography.bodySmall, color = CanteenPalette.InkSecondary)
                FilterChoiceRow(
                    label = "来源",
                    options = listOf("ALL" to "全部来源") + merchantOptions.map { it to it } + listOf("__UNSPECIFIED__" to "未指定来源"),
                    selected = draft.merchant,
                    prefix = "filter_merchant",
                    onSelect = { value -> draft = draft.copy(merchant = value) }
                )
                FilterChoiceRow(
                    label = "草稿",
                    options = listOf("ALL" to "全部", "DRAFT" to "仅草稿", "FORMAL" to "仅正式"),
                    selected = draft.draft,
                    prefix = "filter_draft",
                    onSelect = { value -> draft = draft.copy(draft = value) }
                )
                FilterChoiceRow(
                    label = "复称",
                    options = listOf("ALL" to "全部", "PENDING" to "待复称", "DONE" to "已复称"),
                    selected = draft.reweigh,
                    prefix = "filter_reweigh",
                    onSelect = { value -> draft = draft.copy(reweigh = value) }
                )
                FilterChoiceRow(
                    label = "同步状态",
                    options = listOf("ALL" to "全部", "PENDING" to "待同步", "FAILED" to "失败", "CONFLICT" to "冲突", "SYNCED" to "已同步", "UNOWNED" to "待认领"),
                    selected = draft.sync,
                    prefix = "filter_sync",
                    onSelect = { value -> draft = draft.copy(sync = value) }
                )
                TextButton(onClick = { showSyncHelp = true }, modifier = Modifier.testTag("sync_help_button")) {
                    Text("同步状态是什么意思？")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { draft = RecordsFilters(query = draft.query) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text("重置")
                    }
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text("取消")
                    }
                    Button(
                        onClick = { onApply(draft) },
                        modifier = Modifier.weight(1f).heightIn(min = 50.dp).testTag("filter_apply")
                    ) { Text("应用") }
                }
            }
        }
    }
    if (showSyncHelp) {
        Dialog(onDismissRequest = { showSyncHelp = false }) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = CanteenPalette.Surface,
                modifier = Modifier.testTag("sync_help_dialog")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("同步状态说明", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "看这张单和照片有没有传到后台。已同步不代表已核账、已报销或本人已确认本周资料。",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "待认领：离线单还没有归属账号。\n待同步：等待上传、上传中或等待后台回执。\n失败：上传未成功，原图仍保留。\n冲突：本机与后台资料不一致，需要核对。\n已同步：后台已确认收到全部资料。\n草稿仅存本机，可按草稿条件查询。",
                        style = MaterialTheme.typography.bodySmall,
                        color = CanteenPalette.InkSecondary
                    )
                    Button(
                        onClick = { showSyncHelp = false },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sync_help_ok")
                    ) {
                        Text("知道了")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterChoiceRow(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    prefix: String,
    onSelect: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = CanteenPalette.InkSecondary)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            options.forEach { (value, text) ->
                FilterChip(
                    selected = selected == value,
                    onClick = { onSelect(value) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("${prefix}_$value"),
                    label = { Text(text, fontSize = 13.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = CanteenPalette.PrimarySoft,
                        selectedLabelColor = CanteenPalette.PrimaryDark
                    )
                )
            }
        }
    }
}

private data class CalendarCell(val date: String, val inMonth: Boolean)

private fun parseDateParts(date: String): Triple<Int, Int, Int>? {
    val parts = date.split("-")
    if (parts.size != 3) return null
    val y = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    val d = parts[2].toIntOrNull() ?: return null
    if (y !in 2000..2100 || m !in 1..12 || d !in 1..31) return null
    return Triple(y, m, d)
}

private fun dateKey(y: Int, m: Int, d: Int): String =
    String.format(Locale.US, "%04d-%02d-%02d", y, m, d)

private fun calendarCells(year: Int, month: Int): List<CalendarCell> {
    val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        clear()
        set(year, month - 1, 1)
    }
    val leading = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7
    calendar.add(Calendar.DAY_OF_MONTH, -leading)
    return List(42) {
        val y = calendar.get(Calendar.YEAR)
        val m = calendar.get(Calendar.MONTH) + 1
        val d = calendar.get(Calendar.DAY_OF_MONTH)
        CalendarCell(dateKey(y, m, d), m == month)
            .also { calendar.add(Calendar.DAY_OF_MONTH, 1) }
    }
}

@Composable
private fun RecordDateRangeDialog(
    initialStart: String,
    initialEnd: String,
    onDismiss: () -> Unit,
    onApply: (String, String) -> Unit,
    onClear: () -> Unit
) {
    val initial = parseDateParts(initialStart) ?: parseDateParts(TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE))!!
    var rangeMode by remember { mutableStateOf(initialStart.isNotBlank() && initialStart != initialEnd) }
    var left by remember { mutableStateOf(initialStart) }
    var right by remember { mutableStateOf(if (rangeMode) initialEnd else initialStart) }
    var year by remember { mutableStateOf(initial.first) }
    var month by remember { mutableStateOf(initial.second) }

    fun pick(date: String) {
        if (!rangeMode) {
            left = date
            right = date
            return
        }
        when {
            left.isBlank() || right.isNotBlank() -> {
                left = date
                right = ""
            }
            date < left -> {
                right = left
                left = date
            }
            date == left -> right = date
            else -> right = date
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(22.dp), color = CanteenPalette.Surface) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("按采购日期查看", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(
                        selected = !rangeMode,
                        onClick = {
                            rangeMode = false
                            if (left.isNotBlank()) right = left
                        },
                        label = { Text("单日") },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("date_mode_single")
                    )
                    FilterChip(
                        selected = rangeMode,
                        onClick = { rangeMode = true },
                        label = { Text("范围") },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("date_mode_range")
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = {
                            if (month == 1) { year -= 1; month = 12 } else month -= 1
                        },
                        modifier = Modifier.testTag("date_prev_month")
                    ) { Text("上月") }
                    Text("$year 年 $month 月", modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    TextButton(
                        onClick = {
                            if (month == 12) { year += 1; month = 1 } else month += 1
                        },
                        modifier = Modifier.testTag("date_next_month")
                    ) { Text("下月") }
                }
                val cells = calendarCells(year, month)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        listOf("一", "二", "三", "四", "五", "六", "日").forEach { weekday ->
                            Text(weekday, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center, color = CanteenPalette.InkSecondary, fontSize = 13.sp)
                        }
                    }
                    cells.chunked(7).forEach { week ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            week.forEach { cell ->
                                val selected = cell.date == left || cell.date == right
                                val between = left.isNotBlank() && right.isNotBlank() && cell.date > left && cell.date < right
                                val bg = when {
                                    selected -> CanteenPalette.Primary
                                    between -> CanteenPalette.PrimarySoft
                                    else -> CanteenPalette.Surface
                                }
                                val fg = when {
                                    selected -> CanteenPalette.Surface
                                    cell.inMonth -> CanteenPalette.Ink
                                    else -> CanteenPalette.Disabled
                                }
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(2.dp)
                                        .heightIn(min = 44.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(bg)
                                        .clickable(enabled = cell.inMonth) { pick(cell.date) }
                                        .testTag("calendar_day_${cell.date}"),
                                    color = bg
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(cell.date.takeLast(2).trimStart('0').ifBlank { "0" }, color = fg, fontSize = 15.sp)
                                    }
                                }
                            }
                        }
                    }
                }
                Text(
                    when {
                        left.isBlank() -> if (rangeMode) "点开始日期，再点结束日期" else "请选择一天"
                        rangeMode && right.isBlank() -> "$left 至 请选择结束日"
                        rangeMode -> "$left 至 $right"
                        else -> fullDateLabel(left)
                    },
                    color = CanteenPalette.Ink,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text("北京时间 · 包含开始和结束当天", color = CanteenPalette.InkSecondary, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = onClear, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("date_clear")) {
                        Text("不限日期")
                    }
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("date_cancel")) {
                        Text("取消")
                    }
                    Button(
                        onClick = { onApply(left, if (rangeMode) right else left) },
                        enabled = left.isNotBlank() && (!rangeMode || right.isNotBlank()),
                        modifier = Modifier.weight(1f).heightIn(min = 50.dp).testTag("date_apply")
                    ) { Text("应用") }
                }
            }
        }
    }
}
