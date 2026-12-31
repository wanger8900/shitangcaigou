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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.canteen.purchase.R
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.OrderSummary
import com.canteen.purchase.data.PurchaseRepository
import com.canteen.purchase.sync.ReviewSnapshot
import com.canteen.purchase.sync.ReviewTask
import com.canteen.purchase.sync.SyncManager
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun HomeScreen(
    repository: PurchaseRepository,
    onNewOrder: () -> Unit,
    onPending: () -> Unit,
    onRecords: () -> Unit,
    onAccount: (() -> Unit)? = null,
    accountBadge: String = "未登录 · 联网同步",
    readOnlyAdmin: Boolean = false,
    bottomBar: @Composable () -> Unit = {},
    onOpenOrder: (String, Boolean) -> Unit = { _, _ -> },
    syncManager: SyncManager? = null
) {
    val summariesFlow = remember { repository.observeSummaries() }
    val summaries by summariesFlow.collectAsState(initial = emptyList())
    val session by (syncManager?.session?.collectAsState() ?: remember { androidx.compose.runtime.mutableStateOf<com.canteen.purchase.sync.AccountSession?>(null) })
    val weekly = syncManager?.weekly?.collectAsState()?.value
    val reviewTasks = syncManager?.reviewTasks?.collectAsState()?.value ?: emptyList()
    val verifiedReviewOrders = syncManager?.verifiedReviewOrders?.collectAsState()?.value ?: emptySet()
    val currentReviewStatesFlow = remember { repository.observeCurrentReviewStates() }
    val currentReviewStates by currentReviewStatesFlow.collectAsState(initial = emptyList())
    val reviewSnapshots = remember(currentReviewStates) {
        currentReviewStates.mapNotNull { entity ->
            ReviewSnapshot.parse(entity)?.let { entity.orderNo to it }
        }.toMap()
    }
    val purchaserLoggedIn = session?.role == "purchaser"
    LaunchedEffect(session?.localOwner, session?.role) {
        if (session?.role == "purchaser") {
            syncManager?.refreshWeeklyStatus()
        }
    }
    val attentionTasks = reviewTasks.filter { it.attentionRequired || it.status in setOf("returned", "responded", "needs_rereview") }
    val pendingConfirmWeek = purchaserLoggedIn && weekly != null && weekly.hasData && (
        weekly.needsReconfirmation || weekly.status == "needs_reconfirmation" || weekly.status == "received_unconfirmed" || !weekly.submissionConfirmed
    )
    val needReconfirmation = weekly?.needsReconfirmation == true || weekly?.status == "needs_reconfirmation"
    val correctedOrders = reviewSnapshots.values.filter { it.needsReconfirmation || it.hasEffectiveCorrection }
    val savedOrders = summaries.filter { !it.order.isDraft && reviewSnapshots[it.order.orderNo]?.voided != true }
    val drafts = summaries.filter { it.order.isDraft }
    val pendingOrders = savedOrders.count { summary ->
        summary.lines.any { summary.latestByLineNo[it.lineNo] == null }
    }
    val today = remember { LocalDate.now(TimeUtils.BEIJING_ZONE) }
    val todayKey = today.toString()
    val todayOrders = savedOrders.filter { TimeUtils.dateKey(it.order.purchasedAt, TimeUtils.BEIJING_ZONE) == todayKey }
    val todayPaid = todayOrders.fold(BigDecimal.ZERO) { acc, summary ->
        val paid = summary.order.paid.trim().parseMoney() ?: BigDecimal.ZERO
        val refund = summary.order.refund.trim().parseMoney() ?: BigDecimal.ZERO
        acc + paid - refund
    }.setScale(2, RoundingMode.HALF_UP).toPlainString()
    val dateText = remember {
        today.format(DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.CHINA))
    }
    val accountTone = when {
        readOnlyAdmin -> PillTone.Gray
        accountBadge.endsWith("已登录") -> PillTone.Purple
        else -> PillTone.Gray
    }

    AppScaffold(
        title = "今日采购",
        subtitle = dateText,
        trailing = if (onAccount != null) {
            {
                IconButton(onClick = onAccount, modifier = Modifier.size(48.dp)) {
                    Surface(shape = CircleShape, color = CanteenPalette.PrimarySoft) {
                        Icon(
                            painter = painterResource(R.drawable.ic_account),
                            contentDescription = "打开账号与同步",
                            tint = CanteenPalette.Primary,
                            modifier = Modifier
                                .padding(9.dp)
                                .size(24.dp)
                        )
                    }
                }
            }
        } else null,
        bottomBar = bottomBar
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("home_list"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${summaries.size} 条本地记录",
                        style = MaterialTheme.typography.labelMedium,
                        color = CanteenPalette.InkSecondary
                    )
                    StatusPill(text = accountBadge, tone = accountTone)
                }
            }

            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    color = CanteenPalette.Primary
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text(
                            text = if (readOnlyAdmin) "管理员只读" else "今日已付",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White.copy(alpha = 0.86f)
                        )
                        Spacer(Modifier.size(4.dp))
                        if (readOnlyAdmin) {
                            Text(
                                text = "只能查看与核对\n不能新增或修改采购",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                lineHeight = 28.sp
                            )
                        } else {
                            Text(
                                text = "¥ $todayPaid",
                                color = Color.White,
                                fontSize = 34.sp,
                                lineHeight = 42.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.size(4.dp))
                            Text(
                                text = "今日 ${todayOrders.size} 单 · 待复称 $pendingOrders 单",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White.copy(alpha = 0.86f)
                            )
                        }
                        if (!readOnlyAdmin) {
                            Spacer(Modifier.size(16.dp))
                            Button(
                                onClick = onNewOrder,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp),
                                shape = RoundedCornerShape(15.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color.White,
                                    contentColor = CanteenPalette.Primary
                                )
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_purchase),
                                    contentDescription = null,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "新增采购",
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                }
            }

            if (attentionTasks.isNotEmpty() || pendingConfirmWeek || pendingOrders > 0 || drafts.isNotEmpty()) {
                item {
                    Text(
                        text = "待办事项",
                        style = MaterialTheme.typography.titleMedium,
                        color = CanteenPalette.Ink,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                if (attentionTasks.isNotEmpty()) {
                    item {
                        val first = attentionTasks.first()
                        TodoCard(
                            icon = R.drawable.ic_review,
                            title = if (first.status == "returned") "退回补件待回应" else "补件/复核待核对",
                            subtitle = "${attentionTasks.size} 单 · ${first.orderNo} · ${first.statusLabel}（点开单据 1 步）",
                            onClick = { onOpenOrder(first.orderNo, false) },
                            modifier = Modifier.testTag("home_review_task")
                        )
                    }
                }
                if (pendingConfirmWeek && weekly != null) {
                    item {
                        val changedSummary = if (correctedOrders.isNotEmpty()) {
                            val firstChanged = correctedOrders.first()
                            "；最新生效版本：${firstChanged.effectiveVersionLabel}，应计 ¥ ${firstChanged.effectiveSubtotal}"
                        } else ""
                        val uncheckedInfo = if (weekly?.orderNos?.any { it !in verifiedReviewOrders } == true) {
                            "；仍需联网取回最新生效版本"
                        } else ""
                        TodoCard(
                            icon = if (needReconfirmation) R.drawable.ic_warning else R.drawable.ic_calendar,
                            title = if (needReconfirmation) "所属周需重新确认" else "本周资料待本人确认",
                            subtitle = "所属周 ${weekly?.weekStart ?: ""} 至 ${weekly?.weekEnd ?: ""} · 共 ${weekly?.orderCount ?: 0} 单$changedSummary$uncheckedInfo（点此去确认，共 2 步）",
                            onClick = { onAccount?.invoke() },
                            modifier = Modifier.testTag("home_weekly_todo")
                        )
                    }
                }
                if (pendingOrders > 0) {
                    item {
                        TodoCard(
                            icon = R.drawable.ic_scale,
                            title = "待复称",
                            subtitle = "$pendingOrders 单待复称",
                            onClick = onPending
                        )
                    }
                }
                if (drafts.isNotEmpty()) {
                    item {
                        TodoCard(
                            icon = R.drawable.ic_edit,
                            title = "继续草稿",
                            subtitle = "${drafts.size} 条草稿未完成",
                            onClick = {
                                val first = drafts.firstOrNull()
                                if (first != null) onOpenOrder(first.order.orderNo, true) else onRecords()
                            }
                        )
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "最近采购",
                        style = MaterialTheme.typography.titleMedium,
                        color = CanteenPalette.Ink,
                        modifier = Modifier.weight(1f)
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = CanteenPalette.PrimarySoft,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("home_all_records")
                            .clickable(onClick = onRecords)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "全部记录",
                                style = MaterialTheme.typography.labelMedium,
                                color = CanteenPalette.PrimaryDark
                            )
                            Icon(
                                painter = painterResource(R.drawable.ic_chevron),
                                contentDescription = null,
                                tint = CanteenPalette.PrimaryDark,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            val recent = summaries.sortedByDescending { it.order.createdAt }.take(4)
            if (recent.isEmpty()) {
                item {
                    SectionCard {
                        Text(
                            text = "还没有本地采购记录",
                            style = MaterialTheme.typography.titleSmall,
                            color = CanteenPalette.Ink
                        )
                        Spacer(Modifier.size(4.dp))
                        Text(
                            text = if (readOnlyAdmin) "当前账号只能查看与核对。" else "出门买菜时点「新增采购」，没网也能先保存。",
                            style = MaterialTheme.typography.bodySmall,
                            color = CanteenPalette.InkSecondary
                        )
                    }
                }
            } else {
                items(recent, key = { it.order.orderNo }) { summary ->
                    RecentOrderCard(summary = summary) {
                        onOpenOrder(summary.order.orderNo, summary.order.isDraft)
                    }
                }
            }
        }
    }
}

@Composable
private fun TodoCard(
    icon: Int,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        color = CanteenPalette.Surface,
        shadowElevation = 1.dp
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = CanteenPalette.PrimarySoft,
                modifier = Modifier.size(44.dp)
            ) {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    tint = CanteenPalette.Primary,
                    modifier = Modifier.padding(10.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = CanteenPalette.Ink
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.InkSecondary
                )
            }
            Icon(
                painter = painterResource(R.drawable.ic_chevron),
                contentDescription = null,
                tint = CanteenPalette.InkSecondary,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@Composable
private fun RecentOrderCard(
    summary: OrderSummary,
    onClick: () -> Unit
) {
    val order = summary.order
    val (pillText, pillTone) = when {
        order.isDraft -> "草稿" to PillTone.Gray
        summary.reweighedCount >= summary.totalLines && summary.totalLines > 0 -> "已复称" to PillTone.Green
        else -> "待复称" to PillTone.Amber
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = CanteenPalette.Surface,
        shadowElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = order.merchant.ifBlank { if (order.isDraft) "未完成草稿" else "未填写商家" },
                        style = MaterialTheme.typography.titleSmall,
                        color = CanteenPalette.Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${TimeUtils.formatBeijingShort(order.purchasedAt) ?: order.purchasedAt.take(16)} · ${summary.totalLines} 项",
                        style = MaterialTheme.typography.bodySmall,
                        color = CanteenPalette.InkSecondary
                    )
                }
                StatusPill(text = pillText, tone = pillTone)
            }
            Spacer(Modifier.size(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "实付",
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.InkSecondary
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "¥ ${order.paid.ifBlank { "0.00" }}",
                    style = MaterialTheme.typography.titleSmall,
                    color = CanteenPalette.Ink,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = if (order.isDraft) "继续填写 ›" else "查看详情 ›",
                    style = MaterialTheme.typography.labelMedium,
                    color = CanteenPalette.Primary
                )
            }
        }
    }
}

private fun String.parseMoney(): BigDecimal? =
    try {
        if (isBlank()) null else BigDecimal(this).setScale(2, RoundingMode.HALF_UP)
    } catch (_: Exception) {
        null
    }