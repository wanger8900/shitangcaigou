package com.canteen.purchase.ui

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalFocusManager
import com.canteen.purchase.R
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import com.canteen.purchase.calc.EffectiveValues
import com.canteen.purchase.calc.ApprovedCorrectionVersion
import com.canteen.purchase.calc.PurchaseCalculator
import com.canteen.purchase.calc.ReweighBaseline
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.PhotoEntity
import com.canteen.purchase.data.PurchaseRepository
import com.canteen.purchase.data.ReweighEventEntity
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.PhotoRequest
import com.canteen.purchase.sync.ReviewSnapshot
import com.canteen.purchase.sync.SyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
@OptIn(ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun OrderDetailScreen(
    repository: PurchaseRepository,
    orderNo: String,
    onBack: () -> Unit,
    syncManager: SyncManager? = null,
    initialFocusLineNo: Int? = null,
    focusAction: String = "edit"
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val viewLineRequester = FocusRequester()
    val session = syncManager?.session?.collectAsState()?.value
    val orderFlow = remember(orderNo) { repository.observeOrder(orderNo) }
    val order by orderFlow.collectAsState(initial = null)
    val linesFlow = remember(orderNo) { repository.observeLines(orderNo) }
    val lines by linesFlow.collectAsState(initial = emptyList())
    val eventsFlow = remember(orderNo) { repository.observeEvents(orderNo) }
    val events by eventsFlow.collectAsState(initial = emptyList())
    val photosFlow = remember(orderNo) { repository.observePhotos(orderNo) }
    val photos by photosFlow.collectAsState(initial = emptyList())
    val reviewStateFlow = remember(orderNo) { repository.observeReviewState(orderNo) }
    val reviewEntity by reviewStateFlow.collectAsState(initial = null)
    val reviewSnapshot = remember(reviewEntity) { ReviewSnapshot.parse(reviewEntity) }
    val verifiedReviewOrders = syncManager?.verifiedReviewOrders?.collectAsState()?.value ?: emptySet()
    val failedReviewOrders = syncManager?.reviewRefreshFailedOrders?.collectAsState()?.value ?: emptySet()
    val reviewVerified = orderNo in verifiedReviewOrders && orderNo !in failedReviewOrders
    val syncStates by repository.observeSyncStates().collectAsState(initial = emptyList())
    val syncStatusText = remember(order, orderNo, syncStates) {
        orderSyncDeclaration(order, orderNo, syncStates)
    }
    var reweighLineNo by rememberSaveable(orderNo) { mutableStateOf<Int?>(null) }
    var initialFocusApplied by rememberSaveable(orderNo) { mutableStateOf(false) }
    var correctionLineNo by remember { mutableStateOf<Int?>(null) }
    var exitOnCorrectionCancel by remember(orderNo) { mutableStateOf(false) }
    var correctionMessage by remember { mutableStateOf<String?>(null) }
    var correctionError by remember { mutableStateOf<String?>(null) }
    var correctionSubmitting by remember { mutableStateOf(false) }
    var timeCorrectionOpen by remember { mutableStateOf(false) }
    var timeCorrectionError by remember { mutableStateOf<String?>(null) }
    var reweighNotice by remember { mutableStateOf<String?>(null) }
    var selectedNo by rememberSaveable(orderNo) { mutableStateOf(initialFocusLineNo) }
    var expanded by rememberSaveable(orderNo) { mutableStateOf(false) }
    var notes by rememberSaveable(orderNo) { mutableStateOf(false) }
    var tickets by rememberSaveable(orderNo) { mutableStateOf(true) }
    val chosen = lines.firstOrNull { it.lineNo == selectedNo } ?: lines.firstOrNull()
    val writable = session?.role != "admin" && order?.isDraft == false && !EffectiveValues.isVoided(reviewSnapshot)
    val focus = LocalFocusManager.current
    var input by rememberSaveable(orderNo, selectedNo) { mutableStateOf("") }
    var chosenUnit by rememberSaveable(orderNo, selectedNo) { mutableStateOf<String?>(null) }
    var memo by rememberSaveable(orderNo, selectedNo) { mutableStateOf("") }
    var savingInline by remember(orderNo) { mutableStateOf(false) }
    var inlineError by remember(orderNo) { mutableStateOf<String?>(null) }
    LaunchedEffect(orderNo, initialFocusLineNo, order, lines) {
        if (!initialFocusApplied && initialFocusLineNo != null && order != null && session?.role != "admin") {
            val target = lines.firstOrNull { it.lineNo == initialFocusLineNo }
            if (target != null) {
                initialFocusApplied = true
                if (focusAction == "reweigh" && writable) {
                    reweighLineNo = target.lineNo
                } else if (focusAction == "edit" && writable) {
                    correctionError = null
                    correctionLineNo = target.lineNo
                    // 从记录页点“补充/修改”进入：取消编辑直接回到记录页，保持原展开/滚动位置，不提交任何改动。
                    exitOnCorrectionCancel = true
                } else if (focusAction == "view") {
                    // 点记录主体只定位查看，不自动打开更正或复称表单。
                    initialFocusApplied = true
                    // 所选明细在首卡展示，避免可选提示条改变列表索引。
                    listState.scrollToItem(0)
                }
            }
        }
    }
    LaunchedEffect(orderNo, session?.localOwner) {
        if (session?.role == "purchaser") {
            syncManager?.refreshReviewTasks()
        }
    }
    var photosOpen by rememberSaveable(orderNo) { mutableStateOf(false) }
    val inlineCamera = key(orderNo, selectedNo) { rememberArrivalCamera(repository, orderNo) }
    var discard by remember { mutableStateOf(false) }
    val leave = { if (input.isNotBlank() || memo.isNotBlank() || inlineCamera.file != null) discard = true else onBack() }
    val secondary = order != null && (photosOpen || lines.any { it.lineNo == reweighLineNo || (syncManager != null && it.lineNo == correctionLineNo) })
    androidx.activity.compose.BackHandler(!secondary) { if (!savingInline) leave() }
    if (discard) AlertDialog(onDismissRequest = { discard = false },
        title = { Text("放弃未保存的实收记录？") },
        confirmButton = { TextButton(onClick = { inlineCamera.clear(); onBack() }) { Text("放弃") } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("继续填写") } })
    AppScaffold(
        header = {
            if (!secondary) Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = leave, enabled = !savingInline, modifier = Modifier.size(52.dp), contentPadding = PaddingValues(0.dp)) {
                    Icon(painterResource(R.drawable.ic_back), "返回")
                }
                Text("采购单详情", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                if (writable && chosen != null && syncManager != null)
                    TextButton(onClick = { correctionError = null; correctionLineNo = chosen.lineNo },
                        enabled = !savingInline, contentPadding = PaddingValues(4.dp), modifier = Modifier.width(52.dp)) { Text("修改") }
                else Spacer(Modifier.width(52.dp))
            }
        },
        title = "采购单详情",
        onBack = leave
    ) { padding ->
        val currentOrder = order
        if (currentOrder == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "采购单不存在，或当前账号无权查看；退出/会话失效后已归属单据、详情与照片会隐藏",
                    modifier = Modifier.padding(24.dp).testTag("order_hidden_message"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            return@AppScaffold
        }
        val calc = remember(lines, reviewSnapshot, currentOrder.paid, currentOrder.refund, currentOrder.reimbursed) {
            runCatching {
                PurchaseCalculator.calculate(
                    items = lines.map {
                        PurchaseCalculator.ItemInput(
                            EffectiveValues.name(reviewSnapshot, it),
                            EffectiveValues.qty(reviewSnapshot, it),
                            EffectiveValues.unit(reviewSnapshot, it),
                            EffectiveValues.price(reviewSnapshot, it)
                        )
                    },
                    paidRaw = currentOrder.paid.ifBlank { "0" },
                    refundRaw = currentOrder.refund.ifBlank { "0" },
                    reimbursedRaw = currentOrder.reimbursed.ifBlank { "0" }
                )
            }.getOrNull()
        }
        val originalCalc = remember(lines, reviewSnapshot, currentOrder.paid, currentOrder.refund, currentOrder.reimbursed) {
            runCatching {
                PurchaseCalculator.calculate(
                    items = lines.map { line ->
                        // 批准更正后本地行可能已是生效值；原单数量/单价以审核快照中的 original_* 为准。
                        val snapshotLine = reviewSnapshot?.lines?.firstOrNull { it.lineNo == line.lineNo }
                        PurchaseCalculator.ItemInput(
                            line.name,
                            snapshotLine?.originalQty?.takeIf { it.isNotBlank() } ?: line.qty,
                            line.unit,
                            snapshotLine?.originalPrice?.takeIf { it.isNotBlank() } ?: line.price
                        )
                    },
                    paidRaw = currentOrder.paid.ifBlank { "0" },
                    refundRaw = currentOrder.refund.ifBlank { "0" },
                    reimbursedRaw = currentOrder.reimbursed.ifBlank { "0" }
                )
            }.getOrNull()
        }
        val eventsByLine = events.groupBy { it.lineNo }
        val syncedText = remember(reviewEntity?.syncedAt) {
            reviewEntity?.syncedAt?.let { ms ->
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                    .apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
                    .format(Date(ms))
            } ?: "尚未同步"
        }
        val targetLine = lines.takeIf { writable }?.firstOrNull { it.lineNo == reweighLineNo }
        if (targetLine != null) {
            val latest = eventsByLine[targetLine.lineNo]?.maxByOrNull { it.version }
            key(targetLine.lineNo) {
            ReweighDialog(
                repository = repository,
                line = targetLine,
                lineName = EffectiveValues.name(reviewSnapshot, targetLine),
                baselineQty = EffectiveValues.qty(reviewSnapshot, targetLine),
                baselineUnit = EffectiveValues.unit(reviewSnapshot, targetLine),
                latest = latest,
                onDismiss = {
                    reweighLineNo = null
                    if (focusAction == "reweigh") onBack()
                },
                onSaved = {
                    val pendingLines = lines.filter { line ->
                        eventsByLine[line.lineNo].isNullOrEmpty() && line.lineNo != targetLine.lineNo
                    }
                    val next = pendingLines.minByOrNull { it.lineNo }
                    if (next != null) {
                        reweighLineNo = next.lineNo
                        reweighNotice = "${targetLine.name}已保存；已自动定位下一项：${next.name}"
                    } else {
                        reweighLineNo = null
                        reweighNotice = "${targetLine.name}已保存；本单已全部复称"
                    }
                }
            )
            }
        }
        val correctionSnapshot = reviewSnapshot
        val correctionLine = lines.firstOrNull { it.lineNo == correctionLineNo }
        if (correctionLine != null && syncManager != null) {
            val baselineQty = EffectiveValues.qty(correctionSnapshot, correctionLine)
            val baselinePrice = EffectiveValues.price(correctionSnapshot, correctionLine)
            val baselineName = EffectiveValues.name(correctionSnapshot, correctionLine)
            CorrectionRequestDialog(
                line = correctionLine,
                lineName = baselineName,
                baselineQty = baselineQty,
                baselinePrice = baselinePrice,
                submitting = correctionSubmitting,
                error = correctionError,
                onOpenDetail = {
                    correctionLineNo = null
                    correctionError = null
                    exitOnCorrectionCancel = false
                },
                onDismiss = {
                    if (!correctionSubmitting) {
                        correctionLineNo = null
                        correctionError = null
                        if (exitOnCorrectionCancel) {
                            exitOnCorrectionCancel = false
                            onBack()
                        }
                    }
                },
                onSubmit = { newQty, newPrice, reason, basis ->
                    if (!correctionSubmitting) {
                        correctionSubmitting = true
                        correctionError = null
                        scope.launch {
                            val qtyChange = newQty.trim().takeIf { it.isNotEmpty() && it != baselineQty.trim() }
                            val priceChange = newPrice.trim().takeIf { it.isNotEmpty() && it != baselinePrice.trim() }
                            val result = syncManager.submitCorrectionRequest(
                                orderNo = currentOrder.orderNo,
                                lineNo = correctionLine.lineNo,
                                newQty = qtyChange,
                                newPrice = priceChange,
                                reason = reason,
                                basis = basis
                            )
                            correctionSubmitting = false
                            if (result.startsWith("已提交")) {
                                correctionMessage = result
                                correctionError = null
                                correctionLineNo = null
                            } else {
                                correctionError = result
                            }
                        }
                    }
                }
            )
        }
        if (timeCorrectionOpen && syncManager != null) {
            PurchaseTimeCorrectionDialog(
                initialInput = isoToInputOrNow(
                    reviewSnapshot?.takeIf { it.purchasedAtChanged }?.effectivePurchasedAt
                        ?: currentOrder.purchasedAt
                ),
                submitting = correctionSubmitting,
                error = timeCorrectionError,
                onDismiss = {
                    if (!correctionSubmitting) {
                        timeCorrectionOpen = false
                        timeCorrectionError = null
                    }
                },
                onSubmit = { selectedInput, reason, basis ->
                    if (!correctionSubmitting) {
                        correctionSubmitting = true
                        timeCorrectionError = null
                        correctionError = null
                        scope.launch {
                            val targetIso = TimeUtils.localDateTimeToIso(
                                TimeUtils.parseToLocal(selectedInput, TimeUtils.BEIJING_ZONE)
                                    ?: TimeUtils.nowLocal(TimeUtils.BEIJING_ZONE),
                                TimeUtils.BEIJING_ZONE
                            )
                            val result = syncManager.submitTimeCorrectionRequest(
                                orderNo = currentOrder.orderNo,
                                newPurchasedAtIso = targetIso,
                                reason = reason,
                                basis = basis
                            )
                            correctionSubmitting = false
                            if (result.startsWith("已提交")) {
                                correctionMessage = result
                                timeCorrectionError = null
                                timeCorrectionOpen = false
                            } else {
                                timeCorrectionError = result
                            }
                        }
                    }
                }
            )
        }
        if (targetLine != null || (correctionLine != null && syncManager != null)) return@AppScaffold
        val effectivePurchaseIso = reviewSnapshot?.takeIf { it.purchasedAtChanged }?.effectivePurchasedAt
        if (photosOpen) {
            val closePhotos = { photosOpen = false }
            androidx.activity.compose.BackHandler(onBack = closePhotos)
            Box(Modifier.fillMaxSize()) {
                AppScaffold(title = "照片与票据", onBack = closePhotos, bottomBar = {
                    Button(onClick = closePhotos, modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(14.dp).heightIn(min = 48.dp)) { Text("完成") }
                }) { insets ->
                    LazyColumn(Modifier.fillMaxSize().padding(insets), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val target = chosen
                        if (!tickets && target != null) item {
                            SectionCard(title = "本件照片 · " + EffectiveValues.name(reviewSnapshot, target)) {
                                listOf(PhotoCategories.GOODS, PhotoCategories.SCALE).forEach { category ->
                                    PhotoSlot(repository, PhotoRequest(orderNo, target.lineNo, null, category),
                                        photos.filter { it.lineNo == target.lineNo && it.category == category },
                                        writable, null, "detail_${target.lineNo}_$category")
                                }
                            }
                        }
                        if (tickets) item {
                            SectionCard(title = "整单票据 · " + currentOrder.merchant) {
                                PhotoCategories.orderLevel.forEach { category ->
                                    PhotoSlot(repository, PhotoRequest(orderNo, null, null, category),
                                        photos.filter { it.lineNo == null && it.category == category },
                                        writable, null, "detail_order_$category")
                                }
                            }
                        }
                    }
                }
            }
            return@AppScaffold
        }
        LazyColumn(
            state = listState,
            modifier = Modifier
                .imePadding().fillMaxSize()
                .padding(padding)
                .testTag("order_detail_list"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!currentOrder.isDraft && chosen != null) item(key = "photo_overview") {
                val n = chosen.lineNo
                val qty = EffectiveValues.qty(reviewSnapshot, chosen)
                val unit = EffectiveValues.unit(reviewSnapshot, chosen)
                val actualUnit = chosenUnit ?: unit
                val verb = if (isWeightUnitLabel(unit)) "复称" else "清点"
                val latest = eventsByLine[n]?.maxByOrNull { it.version }
                val pending = lines.filter { eventsByLine[it.lineNo].isNullOrEmpty() }
                val amount = latest?.received ?: input
                val comparison = if (amount.isBlank()) null else runCatching {
                    PurchaseCalculator.evaluateLine(qty, unit, amount, latest?.receivedUnit ?: actualUnit)
                }.getOrNull()
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(EffectiveValues.name(reviewSnapshot, chosen), Modifier.weight(1f), fontSize = 26.sp, fontWeight = FontWeight.Bold)
                        if (latest == null) {
                            Surface(shape = RoundedCornerShape(16.dp), color = CanteenPalette.WarningBg) {
                                Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(painterResource(R.drawable.ic_pending), null, Modifier.size(16.dp), tint = CanteenPalette.Warning)
                                    Text(" 待$verb", color = CanteenPalette.Warning, fontSize = 14.sp)
                                }
                            }
                        } else StatusPill("已$verb", PillTone.Green)
                    }
                    Text(currentOrder.merchant + " · " + TimeUtils.formatLocal(effectivePurchaseIso ?: currentOrder.purchasedAt, zone = TimeUtils.BEIJING_ZONE),
                        fontSize = 13.sp, color = CanteenPalette.InkSecondary)
                    Spacer(Modifier.height(14.dp))
                    var showUnits by remember(n) { mutableStateOf(false) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("采购数量", color = CanteenPalette.InkSecondary, fontSize = 15.sp)
                            Text("$qty $unit", Modifier.heightIn(min = 56.dp).wrapContentHeight(), fontSize = 25.sp, fontWeight = FontWeight.Bold)
                        }
                        if (latest == null && writable) {
                            Column(Modifier.weight(1.65f)) {
                                Text("${verb}数量", color = CanteenPalette.InkSecondary)
                                OutlinedTextField(input, { input = it; inlineError = null },
                                    enabled = !savingInline, singleLine = true, shape = RoundedCornerShape(13.dp),
                                    placeholder = { Text("填写实收", fontSize = 14.sp) },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    trailingIcon = { TextButton(onClick = { showUnits = !showUnits }, enabled = !savingInline,
                                        contentPadding = PaddingValues(4.dp)) { Text("$actualUnit ⌄") } },
                                    modifier = Modifier.fillMaxWidth().testTag("reweigh_received_field"))
                            }
                        } else Text(if (latest == null) "未记录" else "实收 ${latest.received} ${latest.receivedUnit}")
                    }
                    if (comparison != null) Text(statusSummary(comparison, unit), color = if (comparison.status == PurchaseCalculator.STATUS_MATCHED) CanteenPalette.Success else CanteenPalette.Warning)
                    if (latest == null && writable) {
                        if (showUnits) {
                            ChoiceChipRow(options = listOf(unit, "斤", "公斤", "克").distinct(), selected = actualUnit,
                                onSelect = { chosenUnit = it; showUnits = false; inlineError = null })
                        }
                        ArrivalEvidence(inlineCamera, verb, savingInline)
                        inlineError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = {
                            if (savingInline) return@Button
                            val photo = inlineCamera.file ?: return@Button inlineCamera.take()
                            if (input.isBlank()) { inlineError = "请填写${verb}数量"; return@Button }
                            savingInline = true
                            focus.clearFocus()
                            scope.launch {
                                try {
                                    repository.recordReweigh(orderNo, n, input, actualUnit, memo, photo, 0)
                                    inlineCamera.clear()
                                    input = ""; chosenUnit = null; memo = ""; inlineError = null
                                    val next = pending.filter { it.lineNo != n }.minByOrNull { it.lineNo }
                                    if (next != null) selectedNo = next.lineNo
                                    reweighNotice = if (next == null) "已存本机" else "已存本机，已切换到下一件"
                                    listState.scrollToItem(0)
                                } catch (e: Exception) { inlineError = e.message ?: "保存失败，请重试" }
                                finally { savingInline = false }
                            }
                        }, enabled = !savingInline, shape = RoundedCornerShape(15.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("reweigh_confirm_button")) {
                            ArrivalButtonLabel(inlineCamera, savingInline, "保存$verb")
                        }
                        if (input.isNotEmpty() || memo.isNotEmpty()) OutlinedTextField(memo, { memo = it },
                            enabled = !savingInline, label = { Text("备注（选填）") }, modifier = Modifier.fillMaxWidth().testTag("reweigh_reason_field"))
                    } else if (writable) {
                        TextButton(onClick = { reweighLineNo = n }) { Text("更正实收") }
                        pending.firstOrNull()?.let { next ->
                            Button(onClick = { selectedNo = next.lineNo }) { Text("继续 · ${next.name}") }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                SectionCard(contentPadding = PaddingValues(12.dp)) {
                    for (isOrder in listOf(true, false)) {
                        val count = photos.count { if (isOrder) it.lineNo == null else it.lineNo == n && it.category in listOf(PhotoCategories.GOODS, PhotoCategories.SCALE) }
                        val open = { focus.clearFocus(); tickets = isOrder; photosOpen = true }
                        Row(Modifier.fillMaxWidth().heightIn(min = 66.dp).clickable(enabled = !savingInline, onClick = open),
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(painterResource(if (isOrder) R.drawable.ic_orders else R.drawable.ic_photos), null,
                                Modifier.size(24.dp), tint = CanteenPalette.Primary)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(if (isOrder) "整单票据" else "本件照片", fontWeight = FontWeight.Bold)
                                Text(if (isOrder) "小票、付款截图" else "实物、秤面", fontSize = 13.sp, color = CanteenPalette.InkSecondary)
                            }
                            if (isOrder && writable && count == 0) {
                                val bg = if (pending.isEmpty()) CanteenPalette.Primary else CanteenPalette.PrimarySoft
                                Surface(shape = RoundedCornerShape(12.dp), color = bg) {
                                    TextButton(onClick = open, enabled = !savingInline, modifier = Modifier.testTag("detail_photo_overview")) {
                                        Text("＋ 添加票据", color = if (pending.isEmpty()) androidx.compose.ui.graphics.Color.White else CanteenPalette.Primary)
                                    }
                                }
                            } else Text("$count 张  ›", color = CanteenPalette.InkSecondary)
                        }
                        if (isOrder) HorizontalDivider()
                    }
                }
                Spacer(Modifier.height(14.dp))
                SectionCard {
                    AmountRow("实付 · ${currentOrder.paymentMethod}", "¥${currentOrder.paid}", emphasize = true)
                    if (calc != null) {
                        val delta = BigDecimal(calc.paid) - BigDecimal(calc.subtotalTotal)
                        if (delta.signum() != 0) {
                            Text("应计 ¥${calc.subtotalTotal} · " + (if (delta.signum() < 0) "少付" else "多付") + " ¥${delta.abs()}")
                            if (currentOrder.differenceReason.isNotBlank()) Text(currentOrder.differenceReason)
                        }
                    } else Text("金额数据异常，请核实")
                    HorizontalDivider()
                    AmountRow("采购单价", "${EffectiveValues.price(reviewSnapshot, chosen)} 元 / $unit")
                    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
                        Text("采购信息与更正记录", Modifier.weight(1f), color = CanteenPalette.Ink, fontWeight = FontWeight.Normal); Text(if (expanded) "收起" else "›")
                    }
                }
            }
            if (!reweighNotice.isNullOrBlank()) {
                item(key = "reweigh_notice_top") {
                    Surface(
                        modifier = Modifier.fillMaxWidth().testTag("reweigh_next_notice"),
                        shape = RoundedCornerShape(12.dp),
                        color = CanteenPalette.SuccessBg
                    ) {
                        Text(
                            reweighNotice ?: "",
                            modifier = Modifier.padding(10.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = CanteenPalette.Success
                        )
                    }
                }
            }
            if (expanded || currentOrder.isDraft || chosen == null || EffectiveValues.isVoided(reviewSnapshot) || reviewSnapshot?.reviewStatus == "returned") {
            item {
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = currentOrder.merchant.ifBlank { "未指定商家" },
                                style = MaterialTheme.typography.titleLarge
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "单号 ${currentOrder.orderNo}",
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f).testTag("detail_order_no")
                                )
                                TextButton(
                                    onClick = {
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        clipboard?.setPrimaryClip(ClipData.newPlainText("采购单号", currentOrder.orderNo))
                                        Toast.makeText(context, "单号已复制", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("copy_order_no_button")
                                ) { Text("复制单号") }
                            }
                        }
                    }
                    Spacer(Modifier.size(10.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (currentOrder.isDraft) {
                            StatusPill(text = "草稿 · 本地", tone = PillTone.Gray)
                        } else {
                            OfflineBadge()
                            if (reviewSnapshot == null) {
                                StatusPill(text = "尚未取回审核结果 · 不可视为已核对", tone = PillTone.Amber)
                            } else {
                                val tone = when (reviewSnapshot.reviewStatus) {
                                    "reviewed" -> PillTone.Green
                                    "needs_rereview" -> PillTone.Amber
                                    "returned" -> PillTone.Red
                                    else -> PillTone.Amber
                                }
                                StatusPill(
                                    text = if (reviewVerified) reviewSnapshot.reviewStatusLabel else "离线快照 · ${reviewSnapshot.reviewStatusLabel}",
                                    tone = tone
                                )
                                val corrTone = when (reviewSnapshot.correctionStatus) {
                                    "approved" -> PillTone.Green
                                    "pending" -> PillTone.Amber
                                    "rejected" -> PillTone.Red
                                    else -> PillTone.Gray
                                }
                                StatusPill(text = reviewSnapshot.correctionStatusLabel, tone = corrTone)
                            }
                        }
                    }
                    Spacer(Modifier.size(10.dp))
                    InfoRow("采购人", currentOrder.purchaser.ifBlank { "未填" })
                    InfoRow(
                        "_purchase_time_effective",
                        if (effectivePurchaseIso != null) {
                            TimeUtils.formatLocal(effectivePurchaseIso, zone = TimeUtils.BEIJING_ZONE) + "（批准更正后生效）"
                        } else {
                            TimeUtils.formatLocal(currentOrder.purchasedAt, zone = TimeUtils.BEIJING_ZONE)
                        }
                    )
                    if (effectivePurchaseIso != null) {
                        InfoRow(
                            "_purchase_time_original",
                            TimeUtils.formatLocal(currentOrder.purchasedAt, zone = TimeUtils.BEIJING_ZONE)
                        )
                    }
                    InfoRow("付款方式", currentOrder.paymentMethod.ifBlank { "未填" })
                    InfoRow("票据状态", currentOrder.receiptStatus.ifBlank { "未填" })
                    if (effectivePurchaseIso != null) {
                        Text(
                            "生效采购时间：${TimeUtils.formatLocal(effectivePurchaseIso, zone = TimeUtils.BEIJING_ZONE)} · 原值、原图、付款流水与历史版本保留",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("detail_effective_purchased_at")
                        )
                    }
                }
            }
            if (currentOrder.isDraft) {
                item {
                    SectionCard(title = "这是草稿") {
                        Text(
                            text = "草稿尚未正式保存，不能进行复称，也不会出现在待复称列表中。请返回采购记录点开草稿继续编辑并「保存采购单」。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                return@LazyColumn
            }
            item {
                SectionCard(title = "原单与当前生效版本") {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.testTag("effective_version_card")
                    ) {
                        Text(
                            text = "原单（采购时录入，永久保留不改）",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "原单应计 ¥ ${originalCalc?.subtotalTotal ?: "—"} · 实付/实际垫付 ¥ ${currentOrder.paid.ifBlank { "0" }}（垫付、退款、报销流水不随更正改变）",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.testTag("original_order_summary")
                        )
                        HorizontalDivider()
                        if (reviewSnapshot == null) {
                            Text(
                                text = "尚未取回服务端审核结果与生效版本，不可视为已核对。请登录采购人账号并联网刷新；本地原单、草稿、复称和照片不受影响。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.testTag("effective_version_missing")
                            )
                        } else {
                            Text(
                                text = "当前生效版本：${reviewSnapshot.effectiveVersionLabel}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.testTag("effective_version_label")
                            )
                            Text(
                                text = "生效应计 ¥ ${reviewSnapshot.effectiveSubtotal.ifBlank { "—" }}（原单 ¥ ${reviewSnapshot.originalSubtotal.ifBlank { originalCalc?.subtotalTotal ?: "—" }}）· 更正状态：${reviewSnapshot.correctionStatusLabel}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.testTag("effective_subtotal")
                            )
                            reviewSnapshot.latestCorrection?.let { corr ->
                                val changeText = corr.changes.joinToString("；") { change ->
                                    if (change.lineNo > 0) {
                                        val itemName = reviewSnapshot.lines
                                            .firstOrNull { it.lineNo == change.lineNo }?.name
                                            ?.takeIf { it.isNotBlank() } ?: "商品"
                                        "$itemName${change.fieldLabel} ${change.before} → ${change.after}"
                                    } else {
                                        "${change.fieldLabel} ${change.before} → ${change.after}"
                                    }
                                }
                                Text(
                                    text = "生效第 ${corr.version} 版 · 经办 ${corr.actor} · ${TimeUtils.formatLocal(corr.createdAt)}" +
                                        (if (corr.reason.isNotBlank()) "\n原因：${corr.reason}" else "") +
                                        (if (corr.basis.isNotBlank()) "；依据：${corr.basis}" else "") +
                                        (if (changeText.isNotBlank()) "\n变更：$changeText" else ""),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("effective_latest_correction")
                                )
                            }
                            if (!reviewSnapshot.pendingRequestReason.isNullOrBlank()) {
                                Text(
                                    text = "更正申请待管理员复核（当前生效值继续有效，不提前改用申请值）：${reviewSnapshot.pendingRequestReason}" +
                                        (if (!reviewSnapshot.pendingRequestDiff.isNullOrBlank()) "；申请变更：${reviewSnapshot.pendingRequestDiff}" else ""),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.testTag("correction_pending_note")
                                )
                            }
                            if (reviewSnapshot.correctionStatus == "rejected" && !reviewSnapshot.latestRejectedReason.isNullOrBlank()) {
                                Text(
                                    text = "最近一次更正申请已驳回：${reviewSnapshot.latestRejectedReason}；仍按当前生效值核对。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.testTag("correction_rejected_note")
                                )
                            }
                            reviewSnapshot.lines.forEach { line ->
                                val changed = line.correctedQty || line.correctedPrice
                                val rwText = if (line.currentVersion > 0 && line.currentReceived != null) {
                                    "最新复称 ${line.currentReceived} ${line.currentReceivedUnit ?: line.unit} · 差异 ${line.difference ?: "—"} ${line.differenceUnit ?: line.unit} · ${line.statusLabel ?: "已复称"}" +
                                        "（按当前生效采购 ${line.effectiveQty} ${line.unit} 比较）"
                                } else {
                                    "尚未复称"
                                }
                                Text(
                                    text = "${line.name}：生效 ${line.effectiveQty} ${line.unit} × ${line.effectivePrice} 元 = ¥ ${line.effectiveSubtotal}" +
                                        (if (changed) "（原单 ${line.originalQty} ${line.unit} × ${line.originalPrice} 元）" else "（原单值）") +
                                        "\n$rwText",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (changed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.testTag("effective_line_${line.lineNo}")
                                )
                            }
                            val weekText = if (!reviewSnapshot.weekStart.isNullOrBlank()) {
                                "所属周 ${reviewSnapshot.weekStart} 至 ${reviewSnapshot.weekEnd ?: ""}"
                            } else "所属周未知"
                            Text(
                                text = "$weekText · 周确认：${reviewSnapshot.weeklyStatusLabel.ifBlank { "未知" }}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("effective_week_status")
                            )
                            if (reviewSnapshot.needsReconfirmation) {
                                Text(
                                    text = "所属周数据有更正或原单改期，需采购人重新确认：请先核对上方最新生效版本，再到底部「待办」→「所属周确认」重新确认所属周；原周无数据不代表零采购。",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.testTag("effective_reconfirm_required")
                                )
                            }
                            if (!reviewVerified) {
                                Text(
                                    text = "尚未取回最新生效版本（离线或刷新失败）；当前仅显示最后同步快照（北京时间 $syncedText），不可视为已核对最新版。联网后刷新。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.testTag("effective_version_unverified")
                                )
                            } else {
                                Text(
                                    text = "已取回服务端最新审核结果与生效版本（北京时间 $syncedText）；离线时继续按本账号快照显示。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("effective_version_verified")
                                )
                            }
                        }
                    }
                }
            }
            item {
                SectionCard(title = "金额（原采购单）") {
                    if (calc == null) {
                        Text("金额数据异常，无法计算", color = MaterialTheme.colorScheme.error)
                    } else {
                        Spacer(Modifier.size(6.dp))
                        Text(
                            text = "退款 ¥ ${calc.refund} · 已报销 ¥ ${calc.reimbursed} · 未报销余额 ¥ ${calc.unreimbursed}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        calc.warnings.forEach { warning ->
                            Text(warning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        Spacer(Modifier.size(6.dp))
                        StatusPill(text = "复称差异不改变实付金额", tone = PillTone.Green)
                    }
                }
            }
            item {
                SectionCard(title = "编辑数量 / 单价 / 采购时间") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "原单与已同步内容保留不改；仅采购人可提交更正申请，由管理员复核。复核通过后追加更正版本，单价/数量更正重算应计与复称，采购时间更正按北京时间重新归周归月；实际付款金额、原图与历史流水不变。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (session == null) {
                            Text(
                                text = "请先在「我的」登录采购人账号，再提交更正申请。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("correction_login_required")
                            )
                        } else if (session.role != "purchaser") {
                            Text(
                                text = "管理员不能代替采购人提交更正申请。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("correction_admin_readonly")
                            )
                        } else {
                            lines.forEach { line ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(line.name, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            "采购 ${line.qty} ${line.unit} × ${line.price} 元 · 点编辑可改数量或单价",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            correctionError = null
                                            correctionLineNo = line.lineNo
                                        },
                                        modifier = Modifier.testTag("correction_open_line_${line.lineNo}")
                                    ) {
                                        Text("申请更正")
                                    }
                                }
                            }
                            HorizontalDivider()
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("采购时间更正", fontWeight = FontWeight.SemiBold)
                                Text(
                                    "原采购时间：${TimeUtils.formatLocal(currentOrder.purchasedAt, zone = TimeUtils.BEIJING_ZONE)}（北京时间）" +
                                        (effectivePurchaseIso?.let { "；当前生效：${TimeUtils.formatLocal(it, zone = TimeUtils.BEIJING_ZONE)}" } ?: "") +
                                        "\n申请期间与驳回后保持原有效值；批准后追加版本并保留申请人、审核人、时间、原因与依据，按北京时间重新归周并重算受影响周/月汇总。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(
                                    onClick = {
                                        timeCorrectionError = null
                                        timeCorrectionOpen = true
                                    },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("time_correction_open")
                                ) { Text("编辑采购时间") }
                            }
                            correctionMessage?.let { msg ->
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.testTag("correction_request_message")
                                )
                            }
                        }
                    }
                }
            }
            items(lines.size, key = { index -> "line-${lines[index].lineNo}" }) { index ->
                val line = lines[index]
                val lineEvents = eventsByLine[line.lineNo].orEmpty().sortedBy { it.version }
                val latest = lineEvents.maxByOrNull { it.version }
                val lineName = EffectiveValues.name(reviewSnapshot, line)
                val lineQty = EffectiveValues.qty(reviewSnapshot, line)
                val lineUnit = EffectiveValues.unit(reviewSnapshot, line)
                val linePrice = EffectiveValues.price(reviewSnapshot, line)
                val lineSubtotal = EffectiveValues.subtotal(reviewSnapshot, line, isDraft = false)
                val evaluation = runCatching {
                    PurchaseCalculator.evaluateLine(
                        qtyRaw = lineQty,
                        unitRaw = lineUnit,
                        receivedRaw = latest?.received,
                        receivedUnitRaw = latest?.receivedUnit
                    )
                }.getOrNull()
                SectionCard(
                    modifier = if (line.lineNo == initialFocusLineNo) {
                        Modifier
                            .fillMaxWidth()
                            .focusRequester(viewLineRequester)
                            .focusable()
                    } else {
                        Modifier.fillMaxWidth()
                    }
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = lineName,
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.testTag("detail_line_title_${line.lineNo}")
                            )
                            Text(
                                text = "$lineQty $lineUnit × ¥ $linePrice = ¥ $lineSubtotal",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = "¥ $lineSubtotal",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Spacer(Modifier.size(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "复称 / 清点结果",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                StatusPill(
                                    text = evaluation?.displayLabel ?: "未称",
                                    tone = displayStatusTone(evaluation?.displayStatus ?: "not_weighed")
                                )
                            }
                            Spacer(Modifier.size(6.dp))
                            if (latest == null) {
                                Text(
                                    text = "尚未复称或清点。可称重（公斤/斤/克自动换算）或按桶、袋、件整件清点。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                Text(
                                    text = statusSummary(
                                        evaluation,
                                        lineUnit,
                                        baselineQty = lineQty,
                                        baselineLabel = if (reviewSnapshot?.lines?.any {
                                                it.lineNo == line.lineNo && it.correctedQty
                                            } == true) "当前生效采购" else "采购"
                                    ),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(Modifier.size(2.dp))
                                Text(
                                    text = "当前实收 ${latest.received} ${latest.receivedUnit}" +
                                        (evaluation?.receivedInPurchaseUnit?.let { "，折合 $it $lineUnit" } ?: ""),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "实测时间（北京时间） ${TimeUtils.formatLocal(latest.weighedAt, zone = TimeUtils.BEIJING_ZONE, withSeconds = true)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.size(8.dp))
                            if (writable && (latest != null || chosen?.lineNo != line.lineNo)) Button(
                                enabled = !savingInline && input.isBlank() && memo.isBlank(),
                                onClick = { reweighLineNo = line.lineNo },
                                modifier = Modifier.testTag("reweigh_button_${line.lineNo}")
                            ) {
                                Text(
                                    if (latest == null) {
                                        val verb = if (isWeightUnitLabel(lineUnit)) "复称" else "清点"
                                        "$verb$lineName"
                                    } else "更正实收 · $lineName"
                                )
                            }
                        }
                    }
                    Spacer(Modifier.size(12.dp))
                    Text(
                        text = "复称与更正历史",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.size(4.dp))
                    if (lineEvents.isEmpty()) {
                        Text(
                            text = "暂无记录，当前为「未称」。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        lineEvents.forEach { event ->
                            val snapshotLine = reviewSnapshot?.lines?.firstOrNull { it.lineNo == line.lineNo }
                            val historyVersions = reviewSnapshot?.correctionVersions.orEmpty().map { v ->
                                ApprovedCorrectionVersion(
                                    version = v.version,
                                    approvedAt = v.createdAt,
                                    lineQty = v.lines.filter { it.qty != null }
                                        .associate { it.lineNo to it.qty!! }
                                )
                            }
                            // 历史完整信号：仅当存在服务端审核快照时，其 correctionVersions 视为完整；
                            // 本地无快照（reviewSnapshot=null）保守按缺历史处理，不用版本号缺口猜测。
                            val baseline = ReweighBaseline.resolve(
                                lineNo = line.lineNo,
                                originalQty = snapshotLine?.originalQty,
                                currentQty = lineQty,
                                correctedQty = snapshotLine?.correctedQty == true,
                                eventTime = event.weighedAt.ifBlank { event.recordedAt },
                                versions = historyVersions,
                                latestVersion = reviewSnapshot?.effectiveVersion ?: 0,
                                completeHistory = reviewSnapshot != null
                            )
                            val historyBaselineQty = baseline.qty
                            val historyBaselineLabel = baseline.label
                            val eventEval = if (historyBaselineQty.isNullOrBlank()) null else runCatching {
                                PurchaseCalculator.evaluateLine(
                                    historyBaselineQty,
                                    lineUnit,
                                    event.received,
                                    event.receivedUnit
                                )
                            }.getOrNull()
                            val versionPhotos = photos.filter {
                                it.lineNo == line.lineNo &&
                                    it.category == PhotoCategories.REWEIGH &&
                                    it.reweighVersion == event.version
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 5.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = if (event.version == 1) "首次${if (isWeightUnitLabel(lineUnit)) "复称" else "清点"}" else "更正后",
                                        style = MaterialTheme.typography.titleSmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = "${event.received} ${event.receivedUnit}",
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.sp
                                    )
                                }
                                if (baseline.note != null) {
                                    Text(
                                        text = baseline.note,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else if (eventEval != null) {
                                    Text(
                                        text = statusSummary(
                                            eventEval,
                                            lineUnit,
                                            baselineQty = historyBaselineQty,
                                            baselineLabel = historyBaselineLabel
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(
                                    text = "北京时间 ${TimeUtils.formatLocal(event.weighedAt, zone = TimeUtils.BEIJING_ZONE, withSeconds = true)}" +
                                        if (event.reason.isNotBlank()) " · 原因：${event.reason}" else " · 未填原因",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (versionPhotos.isNotEmpty()) {
                                    Text(
                                        text = if (event.version == 1) {
                                            "首次记录照片 ${versionPhotos.size} 张（点缩略图核对原图/水印）"
                                        } else {
                                            "本次更正照片 ${versionPhotos.size} 张（点缩略图核对原图/水印）"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.testTag("reweigh_history_photos_${event.version}")
                                    )
                                    VersionPhotoStrip(
                                        lineName = line.name,
                                        received = event.received,
                                        receivedUnit = event.receivedUnit,
                                        weighedAt = event.weighedAt,
                                        version = event.version,
                                        photos = versionPhotos
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.size(12.dp))
                    Text(
                        text = "明细照片",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.size(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        PhotoCategories.lineLevel.forEach { category ->
                            val isReweighPhoto = category == PhotoCategories.REWEIGH
                            val slug = when (category) {
                                PhotoCategories.GOODS -> "physical"
                                PhotoCategories.SCALE -> "scale"
                                PhotoCategories.REWEIGH -> "reweigh"
                                else -> category
                            }
                            PhotoSlot(
                                repository = repository,
                                request = PhotoRequest(
                                    orderNo = currentOrder.orderNo,
                                    lineNo = line.lineNo,
                                    reweighVersion = if (isReweighPhoto) latest?.version else null,
                                    category = category
                                ),
                                photos = photos.filter {
                                    it.lineNo == line.lineNo && it.category == category &&
                                        (!isReweighPhoto || it.reweighVersion == latest?.version)
                                },
                                enabled = writable && (!isReweighPhoto || latest != null),
                                disabledHint = if (isReweighPhoto && latest == null) "先完成本行复称，再拍摄复称照" else null,
                                slotKey = "line${line.lineNo}_$slug",
                                contextLabel = if (isReweighPhoto && latest != null) {
                                    "${line.name} · ${if (latest.version == 1) "首次复称" else "更正后复称"} " +
                                        "${latest.received} ${latest.receivedUnit} · 北京时间 " +
                                        TimeUtils.formatLocal(latest.weighedAt, zone = TimeUtils.BEIJING_ZONE, withSeconds = true)
                                } else {
                                    line.name
                                }
                            )
                        }
                    }
                }
            }
            }
            item {
                TextButton(onClick = { notes = !notes }, modifier = Modifier.fillMaxWidth()) {
                    Text("同步、核对与复称说明", Modifier.weight(1f), color = CanteenPalette.InkSecondary, fontSize = 14.sp, fontWeight = FontWeight.Normal)
                    Text(if (notes) "收起" else "⌄")
                }
                if (notes)
                SectionCard(title = "本地与核对声明") {
                    Text(
                        text = syncStatusText + "\n" +
                            "· 采购人、复称、更正原因和照片均为采购人自报记录，不是管理员核对或现场验收。\n" +
                            "· 复称差异只影响行的状态和差异显示，不改变上方应计、实付和报销金额。\n" +
                            "· 照片保留来源与时间水印。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("sync_status_text"),
                        lineHeight = 20.sp
                    )
                }
            }
        }
    }
}
@Composable
private fun InfoRow(label: String, value: String) {
    val shownLabel = when (label) {
        "_purchase_time_effective" -> "采购时间"
        "_purchase_time_original" -> "原采购时间（更正前）"
        else -> label
    }
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            text = shownLabel,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(96.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
    }
}
@Composable
private fun AmountRow(label: String, value: String, emphasize: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            fontSize = if (emphasize) 20.sp else 15.sp, fontWeight = if (emphasize) FontWeight.Bold else FontWeight.Normal,
            color = CanteenPalette.Ink
        )
    }
}
private fun isWeightUnitLabel(unit: String): Boolean =
    PurchaseCalculator.displayUnit(unit) in setOf("公斤", "千克", "kg", "斤", "克", "g", "两")
/** 用户界面只写首次复称/更正后，不暴露技术版号。 */
private fun photoVersionLabel(version: Int): String =
    if (version <= 1) "首次复称照片" else "更正后复称照片"
private fun statusSummary(
    evaluation: PurchaseCalculator.LineEvaluation?,
    purchaseUnit: String,
    baselineQty: String? = null,
    baselineLabel: String? = null
): String {
    if (evaluation == null) return "数据异常，无法判断复称结果"
    val summary = when (evaluation.displayStatus) {
        PurchaseCalculator.DISPLAY_NOT_WEIGHED -> "未称"
        PurchaseCalculator.DISPLAY_ZERO -> {
            val diff = evaluation.difference?.let { BigDecimal(it).abs().toPlainString() } ?: "?"
            "实收为零（少 $diff $purchaseUnit）"
        }
        PurchaseCalculator.DISPLAY_SHORT -> {
            val diff = evaluation.difference?.let { BigDecimal(it).abs().toPlainString() } ?: "?"
            "短收 $diff $purchaseUnit"
        }
        PurchaseCalculator.DISPLAY_OVER -> "多收 ${evaluation.difference} $purchaseUnit"
        PurchaseCalculator.DISPLAY_MATCHED -> "相符（差异 0 $purchaseUnit）"
        PurchaseCalculator.DISPLAY_INCOMPARABLE -> "单位不可比，无法换算差异"
        else -> evaluation.displayLabel
    }
    return if (!baselineQty.isNullOrBlank() && !baselineLabel.isNullOrBlank() &&
        evaluation.displayStatus != PurchaseCalculator.DISPLAY_NOT_WEIGHED &&
        evaluation.displayStatus != PurchaseCalculator.DISPLAY_INCOMPARABLE
    ) {
        "$summary（按$baselineLabel $baselineQty $purchaseUnit 比较）"
    } else {
        summary
    }
}
private fun orderSyncDeclaration(
    order: OrderEntity?,
    orderNo: String,
    states: List<com.canteen.purchase.data.SyncStateEntity>
): String {
    if (order == null) {
        return "· 本采购单同步状态暂不可用。"
    }
    if (order.isDraft) {
        return "· 本草稿仅保存在本机，尚未提交为正式采购记录，也没有上传服务器。"
    }
    if (order.ownerUsername.isNullOrBlank()) {
        return "· 本采购单已保存在本机，尚未确认采购人归属；归属确认后才会进入自动同步。"
    }
    val orderKey = SyncItemTypes.orderKey(orderNo)
    val related = states.filter {
        it.itemKey == orderKey ||
            (it.orderNo == orderNo && it.itemType in setOf(SyncItemTypes.REWEIGH, SyncItemTypes.PHOTO))
    }
    val orderState = states.firstOrNull { it.itemKey == orderKey }
    val conflict = related.firstOrNull { it.status == SyncStatus.CONFLICT }
    val failed = related.firstOrNull { it.status == SyncStatus.FAILED }
    val uploading = related.any { it.status == SyncStatus.UPLOADING }
    val pending = related.any { it.status == SyncStatus.LOCAL_PENDING }
    val phrase = when {
        conflict != null -> "本机已保存 · 存在同步冲突，需处理后才能继续"
        failed != null -> {
            val reason = failed.lastError?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: ""
            "本机已保存 · 同步失败$reason"
        }
        uploading -> "本机已保存 · 正在同步"
        pending || orderState == null -> "本地保存 · 待同步 · 未上传"
        related.any { it.status != SyncStatus.CONFIRMED } -> "本机已保存 · 等待同步确认"
        else -> "本机与服务器均已确认 · 采购单及本机附属记录已上传"
    }
    return "· 本采购单当前状态为「$phrase」。\n" +
        "· 同步状态只表示本机到服务器的传送进度，不代表管理员已核账、已报销或已确认本周资料。"
}
@Composable
internal fun PhotoSlot(
    repository: PurchaseRepository,
    request: PhotoRequest,
    photos: List<PhotoEntity>,
    enabled: Boolean,
    disabledHint: String?,
    slotKey: String,
    onBeforeCapture: (suspend () -> Unit)? = null,
    compactCameraOnly: Boolean = false,
    cameraTagOverride: String? = null,
    onCaptureSuccess: (() -> Unit)? = null,
    /** 非空时暂不落库，交给编辑已有草稿的页面在“确认保存”后统一写入；放弃修改时原草稿照片不变。 */
    deferCaptureTo: ((PhotoRequest, File) -> Unit)? = null,
    deferGalleryTo: ((PhotoRequest, Uri) -> Unit)? = null,
    pendingCount: Int = 0,
    contextLabel: String? = null,
    /** 入口样式：非空时以“＋ 标签 + 图标”的并排入口呈现，拍照/相册收为紧凑文字按钮；点击头部可打开二级页。 */
    entryLabel: String? = null,
    entryIcon: Int? = null,
    onEntryClick: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    // 入口样式：点并排按钮后再展开“拍照/相册”选择，首屏不常驻操作行。
    var chooserOpen by remember { mutableStateOf(false) }
    var pendingCapture by remember { mutableStateOf<PhotoRequest?>(null) }
    var pendingTemp by remember { mutableStateOf<File?>(null) }
    var pendingGallery by remember { mutableStateOf<PhotoRequest?>(null) }
    var previewPhoto by remember { mutableStateOf<PhotoEntity?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        val pending = pendingCapture
        val temp = pendingTemp
        pendingCapture = null
        pendingTemp = null
        if (!success) {
            temp?.delete()
            busy = false
            message = "已取消拍照，该凭证仍为待补，可稍后重拍"
        } else if (pending == null || temp == null) {
            busy = false
            message = "相机未返回可用照片，请重试或稍后补拍"
        } else {
            busy = true
            scope.launch {
                try {
                    if (deferCaptureTo != null) {
                        deferCaptureTo(pending, temp)
                        message = "照片已暂存，确认保存后写入；取消或放弃时原草稿照片不变"
                    } else {
                        onBeforeCapture?.invoke()
                        repository.savePhotoFromCapture(pending, temp)
                        message = "照片已保存到本机并加水印"
                    }
                    onCaptureSuccess?.invoke()
                } catch (e: Exception) {
                    message = e.message ?: "保存照片失败，可稍后补拍"
                } finally {
                    busy = false
                }
            }
        }
    }
    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        val pending = pendingGallery
        pendingGallery = null
        if (uri == null) {
            busy = false
            message = "已取消选择图片，该凭证仍为待补，可稍后重试"
        } else if (pending != null) {
            busy = true
            scope.launch {
                try {
                    if (deferGalleryTo != null) {
                        deferGalleryTo(pending, uri)
                        message = "照片已暂存，确认保存后写入；取消或放弃时原草稿照片不变"
                    } else {
                        onBeforeCapture?.invoke()
                        repository.savePhotoFromGallery(pending, uri)
                        message = "已从相册导入并加水印（时间按导入时间）"
                    }
                } catch (e: Exception) {
                    message = e.message ?: "导入图片失败，可稍后重试"
                } finally {
                    busy = false
                }
            }
        }
    }
    Surface(
        shape = RoundedCornerShape(if (entryLabel != null) 14.dp else 12.dp),
        color = if (entryLabel != null) CanteenPalette.Surface else MaterialTheme.colorScheme.surfaceVariant,
        border = if (entryLabel != null) BorderStroke(1.dp, CanteenPalette.Line) else null,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(if (entryLabel != null) PaddingValues(horizontal = 12.dp, vertical = 4.dp) else PaddingValues(12.dp))) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = if (entryLabel != null) {
                    Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable { chooserOpen = !chooserOpen }.testTag("photo_entry_$slotKey")
                } else {
                    Modifier.fillMaxWidth()
                }
            ) {
                if (entryLabel != null) {
                    if (entryIcon != null) {
                        Icon(
                            painter = painterResource(entryIcon),
                            contentDescription = null,
                            tint = CanteenPalette.Ink,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        "＋ $entryLabel",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = CanteenPalette.Ink,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Text(
                        text = if (compactCameraOnly) "秤面照片 · 本行商品旁" else request.category + (request.reweighVersion?.let { " · ${photoVersionLabel(it)}" } ?: ""),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (photos.isEmpty() && pendingCount == 0) {
                    if (entryLabel == null) StatusPill(text = "待补", tone = PillTone.Amber)
                } else if (pendingCount > 0) {
                    StatusPill(text = "已暂存 ${photos.size + pendingCount} 张 · 待确认", tone = PillTone.Amber)
                } else {
                    StatusPill(text = "已保存 ${photos.size} 张", tone = PillTone.Green)
                }
            }
            if (entryLabel == null || chooserOpen) { Spacer(Modifier.size(6.dp)) }
            if (!enabled) {
                Text(
                    text = disabledHint ?: "当前不可添加",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val onCameraClick: () -> Unit = {
                    if (!busy) {
                        busy = true
                        message = null
                        scope.launch {
                            try {
                                val temp = repository.createCaptureFile(request.orderNo)
                                val authority = "${context.packageName}.fileprovider"
                                val uri = FileProvider.getUriForFile(context, authority, temp)
                                pendingCapture = request
                                pendingTemp = temp
                                cameraLauncher.launch(uri)
                            } catch (e: Exception) {
                                busy = false
                                pendingCapture = null
                                pendingTemp = null
                                message = "无法打开相机（未授权、设备无相机或草稿保存失败），该凭证仍为待补"
                            }
                        }
                    }
                }
                val onGalleryClick: () -> Unit = {
                    if (!busy) {
                        busy = true
                        message = null
                        scope.launch {
                            try {
                                pendingGallery = request
                                galleryLauncher.launch("image/*")
                            } catch (e: Exception) {
                                busy = false
                                pendingGallery = null
                                message = "无法打开相册（未授权、不可用或草稿保存失败），该凭证仍为待补"
                            }
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (entryLabel != null) {
                        if (chooserOpen) {
                            TextButton(
                                onClick = onCameraClick,
                                enabled = !busy,
                                modifier = Modifier.heightIn(min = 40.dp).testTag(cameraTagOverride ?: "photo_camera_$slotKey")
                            ) { Text("拍照", fontSize = 13.sp, color = CanteenPalette.Primary) }
                            TextButton(
                                onClick = onGalleryClick,
                                enabled = !busy,
                                modifier = Modifier.heightIn(min = 40.dp).testTag("photo_gallery_$slotKey")
                            ) { Text("相册", fontSize = 13.sp, color = CanteenPalette.Primary) }
                            if (onEntryClick != null) {
                                TextButton(
                                    onClick = onEntryClick,
                                    modifier = Modifier.heightIn(min = 40.dp).testTag("receipt_status_edit_toggle")
                                ) { Text("票据状态", fontSize = 13.sp, color = CanteenPalette.InkSecondary) }
                            }
                        }
                    } else {
                        OutlinedButton(
                            onClick = onCameraClick,
                            enabled = !busy,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag(cameraTagOverride ?: "photo_camera_$slotKey")
                        ) {
                            Text(if (compactCameraOnly) "拍秤面" else "拍照", fontSize = 13.sp)
                        }
                        if (!compactCameraOnly) {
                            OutlinedButton(
                                onClick = onGalleryClick,
                                enabled = !busy,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("photo_gallery_$slotKey")
                            ) {
                                Text("从相册选", fontSize = 13.sp)
                            }
                        }
                    }
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                }
            }
            if (message != null) {
                Spacer(Modifier.size(6.dp))
                Text(
                    text = message!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("photo_message_$slotKey")
                )
            }
            if (photos.isNotEmpty()) {
                Spacer(Modifier.size(8.dp))
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .testTag("photo_thumbs_$slotKey"),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    photos.forEachIndexed { index, photo ->
                        PhotoThumb(
                            photo = photo,
                            onClick = { previewPhoto = photo },
                            modifier = Modifier.testTag("photo_thumb_${slotKey}_$index")
                        )
                    }
                }
            }
        }
    }
    if (previewPhoto != null) {
        WatermarkPreviewDialog(
            photo = previewPhoto!!,
            contextLabel = contextLabel,
            onDismiss = { previewPhoto = null }
        )
    }
}
@Composable
private fun VersionPhotoStrip(
    lineName: String,
    received: String,
    receivedUnit: String,
    weighedAt: String,
    version: Int,
    photos: List<PhotoEntity>
) {
    var previewPhoto by remember { mutableStateOf<PhotoEntity?>(null) }
    val contextLabel = "$lineName · ${if (version == 1) "首次复称" else "更正后复称"} " +
        "$received $receivedUnit · 北京时间 " +
        TimeUtils.formatLocal(weighedAt, zone = TimeUtils.BEIJING_ZONE, withSeconds = true)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .testTag("history_photo_strip_$version"),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        photos.forEachIndexed { index, photo ->
            PhotoThumb(
                photo = photo,
                onClick = { previewPhoto = photo },
                modifier = Modifier.testTag("history_photo_${version}_$index")
            )
        }
    }
    previewPhoto?.let { photo ->
        WatermarkPreviewDialog(
            photo = photo,
            contextLabel = contextLabel,
            onDismiss = { previewPhoto = null }
        )
    }
}
@Composable
internal fun PhotoThumb(
    photo: PhotoEntity,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val image by produceState<ImageBitmap?>(initialValue = null, key1 = photo.watermarkedPath) {
        value = withContext(Dispatchers.IO) { loadThumbnail(photo.watermarkedPath) }
    }
    Column(modifier = Modifier.width(112.dp)) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.outlineVariant,
            modifier = modifier
                .width(112.dp)
                .height(112.dp)
                .clickable(onClick = onClick)
        ) {
            val bitmap = image
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "水印照片 ${photo.category}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("读取中", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.size(4.dp))
        Text(
            text = photo.source,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (photo.reweighVersion != null) {
            Text(
                text = photoVersionLabel(photo.reweighVersion),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Text(
            text = TimeUtils.formatLocal(photo.eventTime, withSeconds = true),
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = "原图+水印已存",
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.primary
        )
    }
}
@Composable
private fun CorrectionRequestDialog(
    line: OrderLineEntity,
    lineName: String = line.name,
    baselineQty: String = line.qty,
    baselinePrice: String = line.price,
    submitting: Boolean,
    error: String?,
    onOpenDetail: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    onSubmit: (String, String, String, String) -> Unit
) {
    var qty by remember(line.lineNo, baselineQty) { mutableStateOf(baselineQty) }
    var price by remember(line.lineNo, baselinePrice) { mutableStateOf(baselinePrice) }
    var reason by remember(line.lineNo) { mutableStateOf("") }
    var basis by remember(line.lineNo) { mutableStateOf("") }
    val qtyChanged = qty.trim() != baselineQty.trim() && qty.isNotBlank()
    val priceChanged = price.trim() != baselinePrice.trim() && price.isNotBlank()
    val canSubmit = (qtyChanged || priceChanged) && reason.isNotBlank() && !submitting
    PurchaseFormPage(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text("修改采购 · $lineName") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "当前生效值：$baselineQty ${line.unit} × $baselinePrice 元。只修改有误的一项；提交申请不直接生效，批准前保持当前生效值，原单、复称历史与照片均保留。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("correction_before_value")
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = qty,
                    onValueChange = { qty = it },
                    label = { Text("数量（${line.unit}）") },
                    singleLine = true,
                    enabled = !submitting,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f).testTag("correction_qty_input")
                )
                OutlinedTextField(
                    value = price,
                    onValueChange = { price = it },
                    label = { Text("单价（元）") },
                    singleLine = true,
                    enabled = !submitting,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f).testTag("correction_price_input")
                )
                }
                Text("变更预览", style = MaterialTheme.typography.titleMedium)
                if (qtyChanged || priceChanged) {
                    val newQty = if (qtyChanged) qty.trim() else baselineQty.trim()
                    val newPrice = if (priceChanged) price.trim() else baselinePrice.trim()
                    val oldValue = "$baselineQty ${line.unit} × $baselinePrice 元"
                    val newAmount = runCatching {
                        val q = java.math.BigDecimal(newQty)
                        val p = java.math.BigDecimal(newPrice)
                        PurchaseCalculator.formatMoney(PurchaseCalculator.roundMoney(q.multiply(p)))
                    }.getOrNull()
                    Text(
                        text = "改动前：$oldValue\n改动后：${newQty} ${line.unit} × ${newPrice} 元" + (newAmount?.let { " = ¥ $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = CanteenPalette.PrimaryDark,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("correction_after_value")
                    )
                    Text(
                        text = "影响范围：批准后重算本单应计合计与复称差异状态，并按北京时间重新归周、归月；实际付款、退款、报销、原图与历史流水不变。提交后待管理员复核，不直接生效。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("correction_impact_scope")
                    )
                } else {
                    Text(
                        text = "请至少修改采购数量或单价中的一项。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("更正原因（必填，如单价误录）") },
                    enabled = !submitting,
                    modifier = Modifier.fillMaxWidth().testTag("correction_reason_input")
                )
                OutlinedTextField(
                    value = basis,
                    onValueChange = { basis = it },
                    label = { Text("依据（可选，如原账单价、小票）") },
                    singleLine = true,
                    enabled = !submitting,
                    modifier = Modifier.fillMaxWidth().testTag("correction_basis_input")
                )
                error?.let {
                    Text(
                        text = it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("correction_error")
                    )
                }
                TextButton(
                    onClick = { onOpenDetail?.invoke() },
                    enabled = !submitting && onOpenDetail != null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("correction_open_detail")
                ) { Text("查看凭证、复称历史与原单详情") }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(qty, price, reason, basis) },
                enabled = canSubmit,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("correction_submit_button")
            ) {
                Text(if (submitting) "提交中…" else "确认提交更正")
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss, enabled = !submitting, modifier = Modifier.heightIn(min = 48.dp).testTag("correction_cancel")) {
                Text("取消")
            }
        }
    )
}
@Composable
private fun WatermarkPreviewDialog(photo: PhotoEntity, contextLabel: String? = null, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("水印照片预览", style = MaterialTheme.typography.titleMedium)
                var showOriginal by remember(photo.photoId) { mutableStateOf(false) }
                // R9 v1 单图协议只存一份成品；历史双图记录才保留原图/水印只读切换。
                val isSingleFinal = !photo.protocol.isNullOrBlank()
                if (!isSingleFinal) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { showOriginal = false },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("preview_show_watermark")
                        ) { Text(if (!showOriginal) "水印 ✓" else "水印") }
                        OutlinedButton(
                            onClick = { showOriginal = true },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("preview_show_original")
                        ) { Text(if (showOriginal) "原图 ✓" else "原图") }
                    }
                }
                val displayPath = if (!isSingleFinal && showOriginal) photo.originalPath else photo.watermarkedPath
                val image by produceState<ImageBitmap?>(initialValue = null, key1 = displayPath) {
                    value = withContext(Dispatchers.IO) {
                        try {
                            BitmapFactory.decodeFile(displayPath)?.asImageBitmap()
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
                val bitmap = image
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = if (showOriginal) "未加水印原图 ${photo.category}" else "水印副本大图 ${photo.category}",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(420.dp)
                            .testTag(if (showOriginal) "original_preview_image" else "watermark_preview_image")
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(if (showOriginal) "正在读取原图…" else "正在读取水印副本…")
                    }
                }
                Text(if (showOriginal) "当前查看：未加水印原图" else "当前查看：强制水印副本")
                if (!contextLabel.isNullOrBlank()) {
                    Text(
                        text = contextLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("photo_context_label")
                    )
                }
                Text("类别：${photo.category} · 来源：${photo.source}")
                if (photo.reweighVersion != null) {
                    Text(photoVersionLabel(photo.reweighVersion))
                }
                Text("时间：${TimeUtils.formatLocal(photo.eventTime, withSeconds = true)}")
                Text(
                    text = if (isSingleFinal) "本张为加水印后的成品凭证（单份归档）。"
                    else "应用内已同时保存未加水印原图与本张强制水印副本。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = onDismiss,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("watermark_preview_close")
                ) {
                    Text("关闭")
                }
            }
        }
    }
}
private fun loadThumbnail(path: String): ImageBitmap? {
    val file = File(path)
    if (!file.exists()) return null
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 420) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeFile(path, options)?.asImageBitmap()
    } catch (_: Exception) {
        null
    }
}
private fun isoToInputOrNow(iso: String): String {
    return runCatching {
        val local = TimeUtils.parseToLocal(iso, TimeUtils.BEIJING_ZONE) ?: TimeUtils.parseToLocal(iso)
        local?.let { TimeUtils.localDateTimeToInput(it) }
    }.getOrNull() ?: TimeUtils.todayInput(TimeUtils.BEIJING_ZONE)
}
@Composable
private fun PurchaseTimeCorrectionDialog(
    initialInput: String,
    submitting: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSubmit: (selectedInput: String, reason: String, basis: String) -> Unit
) {
    var selectedInput by remember(initialInput) { mutableStateOf(initialInput) }
    var reason by remember { mutableStateOf("") }
    var basis by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }
    var showPicker by remember { mutableStateOf(false) }
    val shownError = localError ?: error
    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        containerColor = CanteenPalette.Surface,
        shape = RoundedCornerShape(24.dp),
        title = { Text("编辑采购时间") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Text(
                    "申请与驳回期间原采购时间保持不变；管理员批准后才追加版本并按北京时间重新归周、归月。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !submitting) { showPicker = true },
                    shape = RoundedCornerShape(12.dp),
                    color = CanteenPalette.PrimarySoft
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("更正后的采购时间（点按选择）", style = MaterialTheme.typography.labelMedium, color = CanteenPalette.InkSecondary)
                        Text(
                            TimeUtils.relativeDisplay(selectedInput, zone = TimeUtils.BEIJING_ZONE) +
                                "（${selectedInput.replace("T", " ")} 北京时间）",
                            style = MaterialTheme.typography.titleSmall,
                            color = CanteenPalette.PrimaryDark,
                            modifier = Modifier.testTag("time_correction_selected")
                        )
                        Text(
                            "当前原时间：${initialInput.replace("T", " ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = CanteenPalette.InkSecondary
                        )
                    }
                }
                OutlinedButton(
                    onClick = { showPicker = true },
                    enabled = !submitting,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("time_correction_pick")
                ) { Text("使用时间选择器重新选择") }
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it; localError = null },
                    label = { Text("更正原因（必填）") },
                    placeholder = { Text("例如：补录时把日期记错了") },
                    modifier = Modifier.fillMaxWidth().testTag("time_correction_reason")
                )
                OutlinedTextField(
                    value = basis,
                    onValueChange = { basis = it },
                    label = { Text("依据（选填）") },
                    placeholder = { Text("例如：小票日期 / 付款记录") },
                    modifier = Modifier.fillMaxWidth().testTag("time_correction_basis")
                )
                shownError?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = CanteenPalette.Danger,
                        modifier = Modifier.testTag("time_correction_error")
                    )
                }
                Text(
                    "批准后保留申请人、审核人、时间、原因与依据；原值、原图、稳定单号、付款与历史流水均保留。原周如因全部调出而无数据，不得自动确认零采购。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    localError = null
                    when {
                        selectedInput == initialInput -> localError = "请选择与当前不同的采购时间"
                        TimeUtils.isFuture(selectedInput, TimeUtils.nowLocal(TimeUtils.BEIJING_ZONE)) ->
                            localError = "采购时间不能晚于当前北京时间"
                        reason.trim().isEmpty() -> localError = "请填写更正原因"
                        else -> onSubmit(selectedInput, reason.trim(), basis.trim())
                    }
                },
                enabled = !submitting,
                modifier = Modifier.testTag("time_correction_submit")
            ) { Text(if (submitting) "提交中…" else "提交采购时间更正申请") }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !submitting,
                modifier = Modifier.heightIn(min = 48.dp).testTag("time_correction_cancel")
            ) { Text("取消") }
        }
    )
    if (showPicker) {
        PurchaseTimePickerDialog(
            initialInput = selectedInput,
            title = "选择更正后的采购时间",
            testTagPrefix = "correction_time_picker",
            onApply = { chosen ->
                selectedInput = chosen
                localError = null
            },
            onDismiss = { showPicker = false }
        )
    }
}
private class ArrivalCamera(val file: File?, val error: String?, val take: () -> Unit, val clear: () -> Unit)

@Composable
private fun rememberArrivalCamera(repository: PurchaseRepository, orderNo: String): ArrivalCamera {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var path by rememberSaveable { mutableStateOf<String?>(null) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val candidate = pending?.let { File(it) }
        pending = null
        if (ok && candidate != null && loadThumbnail(candidate.path) != null) {
            path?.let { File(it).delete() }
            path = candidate.path
            error = null
        } else {
            candidate?.delete()
            error = if (ok) "照片无法读取，请重拍" else null
        }
    }
    val file = path?.let { File(it) }?.takeIf { it.length() > 0 }
    return ArrivalCamera(file, error, take = {
        focus.clearFocus()
        if (pending == null) try {
            val temp = repository.createCaptureFile(orderNo)
            pending = temp.path
            launcher.launch(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", temp))
        } catch (e: Exception) {
            pending?.let { File(it).delete() }
            pending = null
            error = "无法打开相机，请检查相机权限后重试"
        }
    }, clear = {
        path?.let { File(it).delete() }
        path = null
        error = null
    })
}

@Composable
private fun ArrivalButtonLabel(camera: ArrivalCamera, saving: Boolean, label: String) {
    if (camera.file == null && !saving) {
        Icon(painterResource(R.drawable.ic_camera), null, Modifier.size(20.dp))
        Text(" 拍照")
    } else Text(if (saving) "保存中…" else label)
}

@Composable
private fun ArrivalEvidence(camera: ArrivalCamera, verb: String, busy: Boolean) {
    val file = camera.file
    var preview by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (file == null) {
            Icon(painterResource(R.drawable.ic_camera), null, Modifier.size(28.dp), tint = CanteenPalette.Primary)
            Column(Modifier.padding(start = 12.dp)) {
                Text("本次${verb}照片 · 必拍", fontWeight = FontWeight.SemiBold)
                Text(if (verb == "复称") "请拍清秤面读数" else "请拍清本次到货的实物", fontSize = 14.sp, color = CanteenPalette.InkSecondary)
            }
        } else {
            val image = remember(file) { loadThumbnail(file.path) }
            if (image != null) {
                Image(image, "预览本次照片", Modifier.size(58.dp).clickable { preview = true })
                if (preview) Dialog(onDismissRequest = { preview = false }) {
                    Image(image, "本次照片", Modifier.fillMaxWidth().clickable { preview = false })
                }
            }
            Text(" 本次已拍 1 张", Modifier.weight(1f), color = CanteenPalette.Success)
            TextButton(onClick = camera.take, enabled = !busy) { Text("重拍") }
        }
    }
    camera.error?.let { Text(it, color = CanteenPalette.Danger) }
}

@Composable
private fun ReweighDialog(
    repository: PurchaseRepository,
    line: OrderLineEntity,
    lineName: String = line.name,
    baselineQty: String = line.qty,
    baselineUnit: String = line.unit,
    latest: ReweighEventEntity?,
    onDismiss: () -> Unit,
    onSaved: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val verb = if (isWeightUnitLabel(baselineUnit)) "复称" else "清点"
    var received by rememberSaveable { mutableStateOf(latest?.received ?: "") }
    var unit by rememberSaveable { mutableStateOf(latest?.receivedUnit ?: baselineUnit) }
    var reason by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val preview = if (received.isNotBlank()) {
        runCatching { PurchaseCalculator.evaluateLine(baselineQty, baselineUnit, received, unit) }.getOrNull()
    } else {
        null
    }
    val unitOptions = listOf("公斤", "斤", "克", "桶", "袋", "件", "kg", "g").plus(baselineUnit).distinct()
    val camera = rememberArrivalCamera(repository, line.orderNo)
    val cancel = { camera.clear(); onDismiss() }
    PurchaseFormPage(
        onDismissRequest = { if (!saving) cancel() },
        grouped = true,
        title = {
            Text(if (latest == null) "到货$verb · $lineName" else "更正实收 · $lineName")
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionCard {
                    Text("本次实收", style = MaterialTheme.typography.titleMedium)
                    if (latest != null) Text("上次实收 ${latest.received} ${latest.receivedUnit}", color = CanteenPalette.InkSecondary)
                    var unitsOpen by rememberSaveable { mutableStateOf(false) }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("原采购", fontSize = 14.sp, color = CanteenPalette.InkSecondary)
                            Text("$baselineQty $baselineUnit", fontSize = 23.sp, fontWeight = FontWeight.Bold)
                        }
                        OutlinedTextField(
                            value = received,
                            onValueChange = { received = it; error = null },
                            enabled = !saving,
                            label = { Text("${verb}数量 *") },
                            trailingIcon = {
                                TextButton(onClick = { unitsOpen = !unitsOpen }, modifier = Modifier.testTag("reweigh_unit_field")) {
                                    Text("$unit ⌄")
                                }
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1.65f).testTag("reweigh_received_field")
                        )
                    }
                    if (unitsOpen) ChoiceChipRow(options = unitOptions, selected = unit, onSelect = { unit = it; unitsOpen = false; error = null })
                    if (preview != null && preview.status != PurchaseCalculator.STATUS_MATCHED)
                        Text(statusSummary(preview, baselineUnit), color = CanteenPalette.Warning)
                    androidx.compose.material3.TextField(
                        value = reason, enabled = !saving,
                        onValueChange = { reason = it; error = null },
                        placeholder = { Text(if (latest == null) "备注（选填）" else "更正原因（必填）") },
                        colors = androidx.compose.material3.TextFieldDefaults.colors(
                            focusedContainerColor = CanteenPalette.Surface, unfocusedContainerColor = CanteenPalette.Surface),
                        modifier = Modifier.fillMaxWidth().testTag("reweigh_reason_field")
                    )
                }
                if (error != null) {
                    Text(
                        text = error!!,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                SectionCard { ArrivalEvidence(camera, verb, saving) }
                var details by remember { mutableStateOf(false) }
                TextButton(onClick = { details = !details }) { Text("保存说明 ⌄") }
                if (details) Text("照片随本次记录保存。更正保留历史，采购金额不变。", fontSize = 13.sp)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (saving) return@Button
                    val photo = camera.file ?: return@Button camera.take()
                    if (received.isBlank()) {
                        error = "请填写复称数量；未称请直接取消"
                        return@Button
                    }
                    if (latest != null && reason.isBlank()) {
                        error = "更正复称必须填写非空原因"
                        return@Button
                    }
                    saving = true
                    error = null
                    scope.launch {
                        try {
                            repository.recordReweigh(
                                orderNo = line.orderNo,
                                lineNo = line.lineNo,
                                receivedRaw = received,
                                receivedUnitRaw = unit,
                                reasonRaw = reason, capture = photo, expectedVersion = latest?.version ?: 0
                            )
                            saving = false
                            camera.clear()
                            if (onSaved != null) onSaved() else onDismiss()
                        } catch (e: Exception) {
                            saving = false
                            error = e.message ?: "保存复称失败"
                        }
                    }
                },
                enabled = !saving,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("reweigh_confirm_button")
            ) {
                ArrivalButtonLabel(camera, saving, if (latest == null) "保存$verb" else "保存更正")
            }
        },
        dismissButton = {
            OutlinedButton(onClick = cancel, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp).testTag("reweigh_cancel_button")) {
                Text("取消")
            }
        }
    )
}

