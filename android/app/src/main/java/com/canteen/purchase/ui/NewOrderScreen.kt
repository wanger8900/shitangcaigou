@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.canteen.purchase.ui

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.canteen.purchase.CanteenApp
import com.canteen.purchase.R
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.calc.ItemCategories
import com.canteen.purchase.calc.OrderValidation
import com.canteen.purchase.calc.PriceHistory
import com.canteen.purchase.calc.PriceHistoryRecord
import com.canteen.purchase.calc.PriceSuggestion
import com.canteen.purchase.calc.PurchaseCalculator
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.CommonData
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.PurchaseRepository
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.PhotoRequest
import com.canteen.purchase.sync.AccountSession
import com.canteen.purchase.sync.ReviewSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.random.Random

private val PAYMENT_METHODS = listOf("微信", "支付宝", "现金", "银行卡")
private val RECEIPT_STATUSES = listOf("有票据", "无票据", "待补")

internal fun newOrderNo(): String {
    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    return "PO-$stamp-${Random.nextInt(1000, 9999)}"
}

private data class PendingPhoto(val request: PhotoRequest, val temp: File?, val uri: Uri?)

private data class LineCalculation(
    val valid: Boolean,
    val subtotal: String?,
    val errors: List<String>,
    val qtyError: String?,
    val priceError: String?,
    val nameError: String?,
    val unitError: String?
)

private fun calculateLine(line: LineForm, legacyAllowed: Set<Int>): LineCalculation {
    val errors = ArrayList<String>()
    var qtyError: String? = null
    var priceError: String? = null
    var nameError: String? = null
    var unitError: String? = null

    val name = line.name.trim()
    if (name.isEmpty()) {
        nameError = "请填写品名"
        errors.add(nameError)
    }
    val unit = line.unit.trim()
    if (unit.isEmpty()) {
        unitError = "请选择单位"
        errors.add(unitError)
    } else if (PurchaseCalculator.isLegacyOnlyUnit(unit) && line.lineNo !in legacyAllowed) {
        unitError = "新采购不再使用“公斤/千克/克”等旧单位，请重选"
        errors.add(unitError)
    }

    var qtyValue: BigDecimal? = null
    try {
        val qty = PurchaseCalculator.parseDecimal(line.qty, "数量")
        if (qty <= BigDecimal.ZERO) {
            qtyError = "数量必须大于 0"
        } else {
            qtyValue = qty
        }
    } catch (e: Exception) {
        qtyError = if (line.qty.isBlank()) "请填写数量" else "数量格式不正确"
    }
    qtyError?.let { errors.add(it) }

    var priceValue: BigDecimal? = null
    try {
        val price = PurchaseCalculator.parseNonNegative(line.price, "单价")
        priceValue = price
    } catch (_: Exception) {
        priceError = if (line.price.isBlank()) "请填写单价" else "单价格式不正确"
    }
    priceError?.let { errors.add(it) }

    val subtotal = if (qtyValue != null && priceValue != null) {
        PurchaseCalculator.formatMoney(qtyValue.multiply(priceValue))
    } else null
    return LineCalculation(
        valid = errors.isEmpty() && subtotal != null,
        subtotal = subtotal,
        errors = errors,
        qtyError = qtyError,
        priceError = priceError,
        nameError = nameError,
        unitError = unitError
    )
}

private fun draftTimeToInput(raw: String): String {
    return try {
        val local = TimeUtils.parseToLocal(raw, TimeUtils.BEIJING_ZONE)
            ?: TimeUtils.parseToLocal(raw)
        local?.let { TimeUtils.localDateTimeToInput(it) } ?: raw
    } catch (_: Exception) {
        raw
    }
}

private fun parsePaid(raw: String): BigDecimal? {
    if (raw.isBlank()) return null
    return runCatching { PurchaseCalculator.roundMoney(PurchaseCalculator.parseNonNegative(raw, "实付")) }.getOrNull()
}


private data class PreSaveIssue(val kind: String, val lineNo: Int?, val field: String, val message: String)

/** 保存前集中校验，放在 Composable 之外以控制字节码体积。 */
private fun findPreSaveIssue(
    form: OrderForm,
    legacyAllowedLines: Set<Int>,
    customUnitErrors: Map<Int, String>
): PreSaveIssue? {
    val nonBlank = form.lines.filterNot { OrderValidation.isBlankLine(it) }
    if (nonBlank.isEmpty()) {
        val firstNo = form.lines.firstOrNull()?.lineNo ?: 1
        return PreSaveIssue("line", firstNo, "name", "请填写品名")
    }
    for (line in nonBlank) {
        val calc = calculateLine(line, legacyAllowedLines)
        val unitErr = customUnitErrors[line.lineNo] ?: calc.unitError
        val field = when {
            calc.nameError != null -> "name"
            calc.qtyError != null -> "qty"
            unitErr != null -> "unit"
            calc.priceError != null -> "price"
            else -> null
        }
        if (field != null) return PreSaveIssue("line", line.lineNo, field, "请补全红框标注的必填项")
    }
    if (form.merchant.isBlank()) return PreSaveIssue("merchant", null, "merchant", "请填写商家")
    if (form.paid.isBlank()) return PreSaveIssue("paid", null, "paid", "请填写实付金额")
    val paidParsed = parsePaid(form.paid) ?: return PreSaveIssue("paid", null, "paid", "实付金额格式不正确")
    val lineSubtotal = nonBlank.fold(BigDecimal("0.00")) { acc, line ->
        acc.add(BigDecimal(calculateLine(line, legacyAllowedLines).subtotal ?: "0.00"))
    }.setScale(2, RoundingMode.HALF_UP)
    val diffNow = paidParsed.subtract(lineSubtotal).setScale(2, RoundingMode.HALF_UP)
    if (diffNow.compareTo(BigDecimal.ZERO) != 0 && form.differenceReason.isBlank()) {
        return PreSaveIssue("diff", null, "diff", "实付与应计不一致，请填写差额原因")
    }
    return null
}

private fun autoUnitForExactName(commonData: CommonData, rawName: String): String? {
    val trimmed = rawName.trim()
    if (trimmed.isEmpty()) return null
    val exactActive = commonData.items.filter { it.enabled && it.name.trim() == trimmed }
    val candidateUnits = exactActive.map {
        PurchaseCalculator.displayUnit(PurchaseCalculator.normalizeNewUnitInput(it.unit))
    }.filter { it.isNotBlank() && !PurchaseCalculator.isLegacyOnlyUnit(it) }.distinct()
    return if (exactActive.size == 1 && candidateUnits.size == 1) candidateUnits.single() else null
}

/** 品名精确命中启用的常用物品时，取其唯一已保存分类；歧义/停用不猜。 */
private fun autoCategoryForCommonItem(commonData: CommonData, rawName: String): String? {
    val trimmed = rawName.trim()
    if (trimmed.isEmpty()) return null
    val exactActive = commonData.items.filter { it.enabled && it.name.trim() == trimmed }
    val cats = exactActive.map { ItemCategories.normalizeCategory(it.category) }.distinct()
    return if (exactActive.size == 1 && cats.size == 1) cats.single() else null
}

@Composable
fun NewOrderScreen(
    repository: PurchaseRepository,
    existingOrderNo: String?,
    session: AccountSession?,
    onBack: () -> Unit,
    onSaved: (String) -> Unit,
    onDraftSaved: () -> Unit,
    onContinueDraft: (String) -> Unit,
    initialFocusLineNo: Int? = null,
    bottomBar: @Composable () -> Unit = {}
) {
    val context = LocalContext.current
    val app = context.applicationContext as CanteenApp
    val commonStore = app.commonData
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val ownerUsername: String? = session?.localOwner?.takeIf { session.role == "purchaser" }
    var commonData by remember(ownerUsername) { mutableStateOf(commonStore.load(ownerUsername)) }
    var fixedOrderNo by rememberSaveable(existingOrderNo) { mutableStateOf(existingOrderNo ?: newOrderNo()) }
    // 重建后按已恢复的草稿号回读。连续记下一单时不再次加载旧草稿。
    val initialLoadNo = remember(existingOrderNo) { fixedOrderNo }
    var editingExisting by remember(existingOrderNo) { mutableStateOf(existingOrderNo) }
    var showItemShortcuts by remember { mutableStateOf(false) }

    fun preferredUnit(data: CommonData): String {
        val unit = data.defaultUnit.trim()
        return if (unit.isNotEmpty() && !PurchaseCalculator.isLegacyOnlyUnit(unit)) unit else "斤"
    }

    fun preferredPayment(data: CommonData): String {
        val payment = data.defaultPayment.trim()
        return if (payment in PAYMENT_METHODS) payment else "微信"
    }

    // 登录身份只读展示当前账号；未登录新单仅以本机名义保存，不询问/不改写离线称呼。
    fun purchaserForData(data: CommonData): String = when {
        session?.role == "purchaser" -> session.displayName.ifBlank { session.username }
        else -> "本机采购员"
    }

    fun defaultPurchaser(): String = purchaserForData(commonData)

    var merchant by rememberSaveable(existingOrderNo) { mutableStateOf("") }
    var purchaser by rememberSaveable(existingOrderNo) { mutableStateOf(defaultPurchaser()) }
    var purchasedAtText by rememberSaveable(existingOrderNo) {
        mutableStateOf(TimeUtils.todayInput(TimeUtils.BEIJING_ZONE))
    }
    var paymentMethod by rememberSaveable(existingOrderNo) { mutableStateOf(preferredPayment(commonData)) }
    var receiptStatus by rememberSaveable(existingOrderNo) { mutableStateOf("待补") }
    var lines by remember { mutableStateOf(listOf(LineForm(lineNo = 1, unit = preferredUnit(commonData)))) }
    var paid by rememberSaveable(existingOrderNo) { mutableStateOf("") }
    var differenceReason by rememberSaveable(existingOrderNo) { mutableStateOf("") }
    var refund by rememberSaveable(existingOrderNo) { mutableStateOf("0") }
    var reimbursed by rememberSaveable(existingOrderNo) { mutableStateOf("0") }
    var saving by remember { mutableStateOf(false) }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }
    var saveAttempted by remember { mutableStateOf(false) }
    var focusFieldLineNo by remember { mutableStateOf<Int?>(null) }
    var focusFieldName by remember { mutableStateOf<String?>(null) }
    var paidError by remember { mutableStateOf<String?>(null) }
    var diffReasonError by remember { mutableStateOf<String?>(null) }
    var merchantError by remember { mutableStateOf<String?>(null) }
    var showReceiptStatusEdit by rememberSaveable(existingOrderNo) { mutableStateOf(false) }
    // R10 首页重构：分类二级弹层、当前明细商品照片弹层、票据状态二级弹层的开关。
    var categoryDialogLineNo by remember { mutableStateOf<Int?>(null) }
    var linePhotoDialogLineNo by remember { mutableStateOf<Int?>(null) }
    var receiptStatusDialogOpen by remember { mutableStateOf(false) }
    var showSaveConfirm by remember { mutableStateOf(false) }
    // 编辑已有草稿时，新拍/新选的凭证先放内存；只有点“确认保存”成功后才写入本机。
    val pendingPhotos = remember(existingOrderNo) { mutableStateListOf<PendingPhoto>() }
    DisposableEffect(existingOrderNo) {
        onDispose {
            pendingPhotos.forEach { runCatching { it.temp?.delete() } }
            pendingPhotos.clear()
        }
    }
    var autoUnitAppliedLines by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var autoUnitBaseByLine by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var autoCategoryByLine by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var loaded by remember { mutableStateOf(false) }
    var timeFrozen by rememberSaveable(existingOrderNo) { mutableStateOf(existingOrderNo != null) }
    var expandedLineNo by rememberSaveable(existingOrderNo) { mutableStateOf<Int?>(1) }
    var autoFocusLineNo by remember { mutableStateOf<Int?>(null) }
    var showTimePicker by remember { mutableStateOf(false) }
    var customUnitErrors by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var unitReminderText by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var moreUnitsForLine by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var customUnitText by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var photoLinesOpen by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var legacyAllowedLines by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var legacyOriginalUnits by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var draftStatus by remember { mutableStateOf<String?>(null) }
    var draftFailed by remember { mutableStateOf(false) }
    var lastSavedOrderNo by rememberSaveable(existingOrderNo) { mutableStateOf<String?>(null) }
    var savedHint by remember { mutableStateOf<String?>(null) }
    var lastSavedSummary by remember { mutableStateOf<String?>(null) }
    var merchantSearch by remember { mutableStateOf("") }
    var itemSearch by remember { mutableStateOf("") }
    var localNameDraft by remember(ownerUsername) { mutableStateOf(commonStore.load(ownerUsername).localDisplayName) }
    var editingLocalName by remember { mutableStateOf(false) }
    var localNameSavedMessage by remember { mutableStateOf<String?>(null) }
    var autoAppliedByLine by remember { mutableStateOf<Map<Int, PriceSuggestion>>(emptyMap()) }
    var manualUnitLines by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var priceReminderLineNo by remember { mutableStateOf<Int?>(null) }
    var contextReviewLineNo by remember { mutableStateOf<Int?>(null) }
    var photoDeleteBlockedLineNo by remember { mutableStateOf<Int?>(null) }
    var autoFocusQtyLineNo by remember { mutableStateOf<Int?>(null) }
    var summaryRefreshTick by remember { mutableStateOf(0) }

    // 首次加载已有草稿或旋转后恢复同一单号时从 Room 回读，不覆盖正式保存后的新单。
    LaunchedEffect(initialLoadNo) {
        val order: OrderEntity? = repository.getOrder(initialLoadNo)
        if (order != null && order.isDraft) {
            val dbLines = repository.getLines(initialLoadNo)
            merchant = order.merchant
            purchaser = order.purchaser.ifBlank { purchaserForData(commonData) }
            purchasedAtText = draftTimeToInput(order.purchasedAt)
            paymentMethod = order.paymentMethod.ifBlank { preferredPayment(commonData) }
            receiptStatus = order.receiptStatus.ifBlank { "待补" }
            paid = order.paid
            differenceReason = order.differenceReason
            refund = order.refund
            reimbursed = order.reimbursed
            timeFrozen = true
            lines = if (dbLines.isEmpty()) {
                listOf(LineForm(lineNo = 1, unit = preferredUnit(commonData)))
            } else {
                dbLines.map { entity ->
                    val shownUnit = PurchaseCalculator.displayUnit(entity.unit)
                    val savedCategory = ItemCategories.normalizeCategory(entity.category)
                    LineForm(
                        entity.lineNo, entity.name, entity.qty, shownUnit, entity.price,
                        category = savedCategory,
                        categoryTouched = entity.category != null,
                        rememberCategory = false
                    )
                }
            }
            // 兼容旧草稿中明细已经被过滤、照片仍在的行。
            val occupied = repository.observePhotos(initialLoadNo).first().mapNotNull { it.lineNo }.toSet()
            val missing = occupied - lines.map { it.lineNo }.toSet()
            lines = (lines + missing.map { LineForm(lineNo = it, unit = preferredUnit(commonData)) }).sortedBy { it.lineNo }
            legacyOriginalUnits = lines.mapNotNull { line ->
                val unit = line.unit.trim()
                if (PurchaseCalculator.isLegacyOnlyUnit(unit)) line.lineNo to unit else null
            }.toMap()
            legacyAllowedLines = legacyOriginalUnits.keys
            val focusTarget = lines.firstOrNull { it.lineNo == initialFocusLineNo }
            expandedLineNo = focusTarget?.lineNo ?: lines.firstOrNull { line ->
                OrderValidation.isBlankLine(line) || !calculateLine(line, legacyAllowedLines).valid
            }?.lineNo ?: lines.first().lineNo
            if (focusTarget != null) {
                // 多件草稿点第二件直达该件；已有草稿不自动改写，取消后原值和照片不变。
                autoFocusLineNo = focusTarget.lineNo
                scope.launch {
                    delay(120)
                    runCatching { listState.scrollToItem(1) }
                }
            }
        }
        loaded = true
    }

    // 切换账号或离线/登录入口时，仅新建单改用当前身份署名；已保存草稿/正式单保留原 purchaser。
    LaunchedEffect(ownerUsername, session?.displayName, session?.role) {
        val fresh = commonStore.load(ownerUsername)
        commonData = fresh
        if (existingOrderNo == null && editingExisting == null) {
            val resolved = when {
                session?.role == "purchaser" -> session.displayName.ifBlank { session.username }
                else -> "本机采购员"
            }
            purchaser = resolved
            if (!loaded) paymentMethod = preferredPayment(fresh)
        }
    }

    val photosFlow = remember(fixedOrderNo) { repository.observePhotos(fixedOrderNo) }
    val photos by photosFlow.collectAsState(initial = emptyList())
    val summaries by remember {
        repository.observeSummaries()
    }.collectAsState(initial = emptyList())
    val syncStates by remember { repository.observeSyncStates() }.collectAsState(initial = emptyList())
    val reviewStates by remember { repository.observeCurrentReviewStates() }.collectAsState(initial = emptyList())
    val reviewSnapshotsByOrder = remember(reviewStates) {
        reviewStates.mapNotNull { ReviewSnapshot.parse(it) }.associateBy { it.orderNo }
    }
    val priceRecords = remember(summaries, syncStates, reviewSnapshotsByOrder, summaryRefreshTick) {
        summaries.filterNot { it.order.isDraft }.flatMap { summary ->
            val order = summary.order
            val snapshot = reviewSnapshotsByOrder[order.orderNo]
            val effectiveLines = snapshot?.lines.orEmpty().associateBy { it.lineNo }
            val state = syncStates.firstOrNull { it.itemKey == "ORDER:${order.orderNo}" }
            val effectiveTimeRaw = snapshot?.effectivePurchasedAt?.takeIf { it.isNotBlank() } ?: order.purchasedAt
            val effectiveTimeInput = draftTimeToInput(effectiveTimeRaw)
            summary.lines.map { line ->
                val eff = effectiveLines[line.lineNo]
                PriceHistoryRecord(
                    orderNo = order.orderNo,
                    ownerUsername = order.ownerUsername,
                    merchant = order.merchant,
                    itemName = eff?.name ?: line.name,
                    unit = PurchaseCalculator.displayUnit(eff?.unit ?: line.unit),
                    price = eff?.effectivePrice ?: line.price,
                    purchasedAtText = effectiveTimeInput,
                    isConflict = state?.status == SyncStatus.CONFLICT,
                    isVoided = snapshot?.voided == true
                )
            }
        }
    }
    val suggestionsByLine = lines.associate { line ->
        line.lineNo to PriceHistory.suggestions(
            records = priceRecords,
            currentOwner = ownerUsername,
            currentMerchant = merchant,
            itemName = line.name,
            currentUnit = line.unit,
            purchasedAtText = purchasedAtText
        )
    }
    val exactSuggestionByLine = lines.associate { line ->
        line.lineNo to PriceHistory.exactSameMerchant(suggestionsByLine[line.lineNo].orEmpty())
    }
    val latestDraft = remember(summaries, fixedOrderNo, existingOrderNo) {
        if (existingOrderNo != null) null else summaries
            .filter { it.order.isDraft && it.order.orderNo != fixedOrderNo }
            .maxByOrNull { it.order.createdAt }
    }
    // 回到记采购时若还有未完成草稿，先把顶部“继续草稿”卡片滚到可见，避免沿用上次滚动位置把它藏在上方。
    LaunchedEffect(existingOrderNo, latestDraft?.order?.orderNo) {
        if (existingOrderNo == null && latestDraft != null) {
            runCatching { listState.scrollToItem(0) }
        }
    }

    fun freezeTime() {
        timeFrozen = true
    }

    fun buildForm(orderNoForForm: String = fixedOrderNo): OrderForm = OrderForm(
        orderNo = orderNoForForm,
        merchant = merchant,
        purchaser = purchaser,
        purchasedAtText = purchasedAtText,
        paymentMethod = paymentMethod,
        receiptStatus = receiptStatus,
        lines = lines,
        paid = paid,
        differenceReason = differenceReason,
        refund = refund,
        reimbursed = reimbursed
    )

    fun formHasInput(): Boolean {
        if (merchant.isNotBlank() || paid.isNotBlank() || differenceReason.isNotBlank()) return true
        return lines.any { !OrderValidation.isBlankLine(it) } || photos.isNotEmpty()
    }

    /** 半填行也允许暂存草稿：只要有一项非空输入即可保存，绝不猜填或覆盖正式记录。 */
    fun draftReadyToPersist(form: OrderForm): Boolean {
        return form.merchant.isNotBlank() || form.paid.isNotBlank() || form.differenceReason.isNotBlank() ||
            form.lines.any { !OrderValidation.isBlankLine(it) }
    }

    val currentForm = buildForm()
    val formNonEmpty = formHasInput()
    val latestForm by rememberUpdatedState(currentForm)

    fun snapshotHasInput(form: OrderForm): Boolean {
        if (form.merchant.isNotBlank() || form.paid.isNotBlank() || form.differenceReason.isNotBlank()) return true
        return form.lines.any { !OrderValidation.isBlankLine(it) }
    }

    // 空表跟随当前北京时间；首次填单、添照、手动选时完成后冻结，新单保存后恢复跟随。
    LaunchedEffect(timeFrozen) {
        if (!timeFrozen) {
            purchasedAtText = TimeUtils.todayInput(TimeUtils.BEIJING_ZONE)
            while (isActive) {
                delay(10_000)
                purchasedAtText = TimeUtils.todayInput(TimeUtils.BEIJING_ZONE)
            }
        }
    }

    // 非空且当前行输入合法时自动保存；空表不落草稿，删到空清理草稿；半填行不覆盖上一份已存草稿。
    // 已保存的既有草稿绝不自动写回（含 450ms 定时、切页、清空、拍照前）：只有用户在确认弹窗点“确认保存”才写回。
    LaunchedEffect(currentForm, loaded, saving, formNonEmpty, photos.size, editingExisting) {
        if (!loaded || saving) return@LaunchedEffect
        if (editingExisting != null) return@LaunchedEffect
        if (!formNonEmpty) {
            if (photos.isEmpty()) {
                runCatching { repository.deleteDraftIfEmpty(fixedOrderNo) }
                draftStatus = null
            }
            return@LaunchedEffect
        }
        if (!draftReadyToPersist(currentForm)) {
            draftStatus = null
            return@LaunchedEffect
        }
        delay(450)
        runCatching { repository.saveDraft(currentForm) }
            .onSuccess {
                draftFailed = false
                draftStatus = "草稿已自动保存"
            }
            .onFailure { error ->
                draftFailed = true
                draftStatus = "草稿暂未保存：${error.message ?: "本机存储暂时不可用"}。当前输入仍在页面中，可点“重试保存草稿”。"
            }
    }
    val canPersistOnDispose by rememberUpdatedState(loaded && editingExisting == null && draftReadyToPersist(currentForm))
    val isEmptyOnDispose by rememberUpdatedState(loaded && editingExisting == null && !formNonEmpty && photos.isEmpty())

    // 保存成功后回到表单顶部，确保“已保存，可继续记下一家”和“查看这一单”始终可见。
    LaunchedEffect(savedHint, fixedOrderNo) {
        if (savedHint != null) listState.scrollToItem(0)
    }

    // 切页/返回时尽量落盘当前非空草稿（协程不随组合销毁而取消）。
    DisposableEffect(fixedOrderNo) {
        onDispose {
            // 直接检查将要落盘的快照，避免正式保存重置单号时把刚清空的新单误存为空白草稿。
            val snapshot = latestForm
            val orderNoToUse = fixedOrderNo
            val canSave = canPersistOnDispose
            val isEmpty = isEmptyOnDispose
            CoroutineScope(Dispatchers.IO).launch {
                if (snapshotHasInput(snapshot) && canSave) {
                    runCatching { repository.saveDraft(snapshot) }
                } else if (isEmpty) {
                    runCatching { repository.deleteDraftIfEmpty(orderNoToUse) }
                }
            }
        }
    }

    val baseLineCalcs = lines.associate { it.lineNo to calculateLine(it, legacyAllowedLines) }
    val lineCalcs = baseLineCalcs.mapValues { (lineNo, calc) ->
        val customError = customUnitErrors[lineNo]
        if (customError != null) {
            calc.copy(valid = false, errors = calc.errors + customError, unitError = customError)
        } else calc
    }
    val nonBlankLines = lines.filterNot { OrderValidation.isBlankLine(it) }
    val allLinesValid = nonBlankLines.isNotEmpty() && nonBlankLines.all { lineCalcs[it.lineNo]?.valid == true }
    val subtotal: BigDecimal? = if (allLinesValid) {
        nonBlankLines.fold(BigDecimal("0.00")) { acc, line ->
            acc.add(BigDecimal(lineCalcs[line.lineNo]!!.subtotal ?: "0.00"))
        }.setScale(2, RoundingMode.HALF_UP)
    } else null
    val subtotalDisplay = subtotal?.let { PurchaseCalculator.formatMoney(it) } ?: "—"
    val paidValue = parsePaid(paid)
    val paidInvalid = paid.isNotBlank() && paidValue == null
    val diff: BigDecimal? = if (subtotal != null && paidValue != null) {
        paidValue.subtract(subtotal).setScale(2, RoundingMode.HALF_UP)
    } else null
    val hasDifference = diff != null && diff.compareTo(BigDecimal.ZERO) != 0

    fun updateLine(lineNo: Int, transform: (LineForm) -> LineForm) {
        val old = lines.firstOrNull { it.lineNo == lineNo } ?: return
        var updated = transform(old)
        if (updated.name != old.name && lineNo !in manualUnitLines) {
            // 品名输入时只在“本人启用的常用物品精确命中且有效默认单位唯一”时零点击带单位；歧义/停用/旧单位不猜。
            val autoUnit = autoUnitForExactName(commonData, updated.name)
            if (autoUnit != null) {
                if (lineNo !in autoUnitAppliedLines) {
                    autoUnitBaseByLine = autoUnitBaseByLine + (lineNo to old.unit)
                }
                updated = updated.copy(unit = autoUnit)
                autoUnitAppliedLines = autoUnitAppliedLines + (lineNo to autoUnit)
                unitReminderText = unitReminderText - lineNo
            } else if (lineNo in autoUnitAppliedLines) {
                // 改品名撤回旧匹配的单位，不残留上一次自动匹配影响。
                val baseUnit = autoUnitBaseByLine[lineNo]
                if (baseUnit != null && updated.unit == autoUnitAppliedLines[lineNo]) {
                    updated = updated.copy(unit = baseUnit)
                }
                autoUnitAppliedLines = autoUnitAppliedLines - lineNo
                autoUnitBaseByLine = autoUnitBaseByLine - lineNo
            }
        }
        if (updated.name != old.name && !old.categoryTouched) {
            // 分类联动优先级：已保存常用物品分类 > 工作簿默认字典 > 其他；未手动改过才联动。
            val savedCat = autoCategoryForCommonItem(commonData, updated.name)
            val autoCat = savedCat ?: commonStore.dictionaryCategory(updated.name)
            if (autoCat != null) {
                updated = updated.copy(category = autoCat)
                autoCategoryByLine = autoCategoryByLine + (lineNo to autoCat)
            } else {
                val applied = autoCategoryByLine[lineNo]
                if (applied != null) {
                    updated = updated.copy(category = ItemCategories.OTHER)
                    autoCategoryByLine = autoCategoryByLine - lineNo
                }
            }
        }
        lines = lines.map { if (it.lineNo == lineNo) updated else it }
        if (old.price != updated.price) {
            autoAppliedByLine = autoAppliedByLine - lineNo
            if (priceReminderLineNo == lineNo) priceReminderLineNo = null
        }
        if (old.name != updated.name || old.unit != updated.unit) {
            if (priceReminderLineNo == lineNo) priceReminderLineNo = null
        }
        if (old.unit != updated.unit || old.name != updated.name) {
            paidError = null
        }
        if (old.qty != updated.qty || old.name != updated.name || old.unit != updated.unit || old.price != updated.price) {
            diffReasonError = null
        }
        // 用户输入后错误实时按当前值重算；已修正字段的红框与短文字立即消失。
        if (saveAttempted) {
            errors = emptyList()
        }
    }

    fun applyLastPrice(lineNo: Int, suggestion: PriceSuggestion) {
        val current = lines.firstOrNull { it.lineNo == lineNo } ?: return
        if (!suggestion.sameMerchant) return
        if (current.price.isNotBlank() || lineNo in manualUnitLines) return
        lines = lines.map {
            if (it.lineNo == lineNo) it.copy(unit = suggestion.unit, price = suggestion.priceDisplay) else it
        }
        autoAppliedByLine = autoAppliedByLine + (lineNo to suggestion)
        priceReminderLineNo = null
        contextReviewLineNo = null
        unitReminderText = unitReminderText - lineNo
        savedHint = null
        freezeTime()
        autoFocusQtyLineNo = lineNo
    }

    fun chooseUnit(lineNo: Int, rawUnit: String) {
        val unit = PurchaseCalculator.displayUnit(PurchaseCalculator.normalizeNewUnitInput(rawUnit))
        val oldLine = lines.firstOrNull { it.lineNo == lineNo } ?: return
        if (unit.isBlank()) return
        if (PurchaseCalculator.isLegacyOnlyUnit(unit)) {
            customUnitErrors = customUnitErrors + (lineNo to "新采购不再使用“公斤/千克/克”等旧单位，请改选斤、个、箱、桶、袋、件、瓶、升或自定义单位")
            return
        }
        if (unit.length > 8) {
            customUnitErrors = customUnitErrors + (lineNo to "单位名称不能超过 8 个字")
            return
        }
        customUnitErrors = customUnitErrors - lineNo
        if (unit == oldLine.unit) return
        val autoApplied = autoAppliedByLine[lineNo]
        val hadAutoPrice = autoApplied != null
        val hadManualPrice = oldLine.price.isNotBlank() && !hadAutoPrice
        lines = lines.map {
            if (it.lineNo == lineNo) it.copy(unit = unit, price = if (hadAutoPrice) "" else it.price) else it
        }
        autoAppliedByLine = autoAppliedByLine - lineNo
        manualUnitLines = manualUnitLines + lineNo
        autoUnitAppliedLines = autoUnitAppliedLines - lineNo
        autoUnitBaseByLine = autoUnitBaseByLine - lineNo
        paidError = null
        priceReminderLineNo = if (priceReminderLineNo == lineNo) null else priceReminderLineNo
        contextReviewLineNo = null
        if (hadAutoPrice || hadManualPrice || oldLine.qty.isNotBlank()) {
            val unitDisplay = PurchaseCalculator.displayUnit(unit)
            unitReminderText = unitReminderText + (lineNo to if (hadAutoPrice && !hadManualPrice) {
                "已改为${unitDisplay}，已清除上次价，请核对每${unitDisplay}单价"
            } else if (hadManualPrice) {
                "已改为${unitDisplay}，已保留手填价，请核对每${unitDisplay}单价"
            } else {
                "已改为${unitDisplay}，请核对每${unitDisplay}单价"
            })
        }
    }

    /** 手动选择分类：标记已触碰，不被品名联动覆盖；已有物品默认不记住，新物品默认勾选记住。 */
    fun chooseCategory(lineNo: Int, rawCategory: String) {
        val cat = ItemCategories.normalizeCategory(rawCategory)
        val oldLine = lines.firstOrNull { it.lineNo == lineNo } ?: return
        val existing = commonData.items.any { it.name.trim() == oldLine.name.trim() }
        val remember = !existing
        lines = lines.map {
            if (it.lineNo == lineNo) it.copy(category = cat, categoryTouched = true, rememberCategory = remember) else it
        }
        autoCategoryByLine = autoCategoryByLine - lineNo
    }

    fun toggleRememberCategory(lineNo: Int, checked: Boolean) {
        lines = lines.map { if (it.lineNo == lineNo) it.copy(rememberCategory = checked) else it }
    }

    /** 新增自定义分类：先持久化到本机分类选项，再应用到本行。 */
    fun addCustomCategory(lineNo: Int, rawName: String) {
        val cat = ItemCategories.normalizeCategory(rawName)
        if (cat == ItemCategories.OTHER) return
        commonStore.addCustomCategory(ownerUsername, cat)
        commonData = commonStore.load(ownerUsername)
        chooseCategory(lineNo, cat)
    }

    // 商家、日期或品名变化后，重新核对不再匹配的“上次价”：清除纯自动带入价，手填价保留并标待核。
    LaunchedEffect(merchant, purchasedAtText, lines.map { it.lineNo to it.name.trim() }) {
        val applied = autoAppliedByLine
        if (applied.isEmpty()) return@LaunchedEffect
        var next = applied
        val toClear = mutableSetOf<Int>()
        applied.forEach { (lineNo, hint) ->
            val current = lines.firstOrNull { it.lineNo == lineNo } ?: run {
                next = next - lineNo
                return@forEach
            }
            val matchesNow = PriceHistory.suggestions(
                records = priceRecords,
                currentOwner = ownerUsername,
                currentMerchant = merchant,
                itemName = current.name,
                currentUnit = current.unit,
                purchasedAtText = purchasedAtText
            ).any { it.signature == hint.signature && it.sameMerchant }
            if (!matchesNow) {
                next = next - lineNo
                if (current.unit == hint.unit && PriceHistory.sameMoney(current.price, hint.price)) {
                    toClear += lineNo
                }
                contextReviewLineNo = lineNo
                if (priceReminderLineNo == lineNo) priceReminderLineNo = null
            }
        }
        if (toClear.isNotEmpty()) {
            lines = lines.map { if (it.lineNo in toClear) it.copy(price = "") else it }
        }
        autoAppliedByLine = next
    }

    fun occupiedLines() = (photos.mapNotNull { it.lineNo } + pendingPhotos.mapNotNull { it.request.lineNo }).toSet()

    fun addLine() {
        val nextNo = ((lines.map { it.lineNo } + occupiedLines()).maxOrNull() ?: 0) + 1
        val normalUnit = preferredUnit(commonData).let { if (PurchaseCalculator.isLegacyOnlyUnit(it)) "斤" else it }
        savedHint = null
        errors = emptyList()
        lines = lines + LineForm(lineNo = nextNo, unit = normalUnit)
        expandedLineNo = nextNo
        autoFocusLineNo = nextNo
        customUnitErrors = customUnitErrors - nextNo
        unitReminderText = unitReminderText - nextNo
        autoAppliedByLine = autoAppliedByLine - nextNo
        manualUnitLines = manualUnitLines - nextNo
        autoUnitAppliedLines = autoUnitAppliedLines - nextNo
        autoUnitBaseByLine = autoUnitBaseByLine - nextNo
        autoCategoryByLine = autoCategoryByLine - nextNo
        priceReminderLineNo = if (priceReminderLineNo == nextNo) null else priceReminderLineNo
        contextReviewLineNo = if (contextReviewLineNo == nextNo) null else contextReviewLineNo
        photoDeleteBlockedLineNo = null
        // 若用户已滚到付款/照片区，先把物品卡滚回可见区，新行品名输入框才能拿到焦点并保持键盘弹出。
        val itemsCardIndex = (if (latestDraft != null && existingOrderNo == null) 1 else 0) + 1
        scope.launch {
            delay(40)
            runCatching { listState.scrollToItem(itemsCardIndex) }
        }
    }

    fun removeLine(lineNo: Int) {
        val linePhotos = photos.filter { it.lineNo == lineNo }
        val hasPendingPhotos = pendingPhotos.any { it.request.lineNo == lineNo }
        if (linePhotos.isNotEmpty() || hasPendingPhotos) {
            photoDeleteBlockedLineNo = lineNo
            return
        }
        lines = lines.filterNot { it.lineNo == lineNo }
        legacyAllowedLines = legacyAllowedLines - lineNo
        legacyOriginalUnits = legacyOriginalUnits - lineNo
        customUnitErrors = customUnitErrors - lineNo
        customUnitText = customUnitText - lineNo
        moreUnitsForLine = moreUnitsForLine - lineNo
        photoLinesOpen = photoLinesOpen - lineNo
        unitReminderText = unitReminderText - lineNo
        autoAppliedByLine = autoAppliedByLine - lineNo
        manualUnitLines = manualUnitLines - lineNo
        autoUnitAppliedLines = autoUnitAppliedLines - lineNo
        autoUnitBaseByLine = autoUnitBaseByLine - lineNo
        autoCategoryByLine = autoCategoryByLine - lineNo
        if (priceReminderLineNo == lineNo) priceReminderLineNo = null
        if (contextReviewLineNo == lineNo) contextReviewLineNo = null
        if (photoDeleteBlockedLineNo == lineNo) photoDeleteBlockedLineNo = null
        if (expandedLineNo == lineNo) {
            expandedLineNo = lines.firstOrNull()?.lineNo
        }
    }

    suspend fun persistDraftNow() {
        val snapshot = buildForm()
        runCatching { repository.saveDraft(snapshot) }
            .onSuccess {
                draftFailed = false
                draftStatus = "草稿已自动保存"
            }
            .onFailure { error ->
                draftFailed = true
                draftStatus = "草稿暂未保存：${error.message ?: "本机存储暂时不可用"}。当前输入仍在页面中，可点“重试保存草稿”。"
            }
    }

    fun retryDraftSave() {
        if (saving) return
        scope.launch {
            if (!formHasInput()) {
                draftFailed = true
                draftStatus = "还没有可暂存的内容"
                return@launch
            }
            runCatching { repository.saveDraft(buildForm()) }
                .onSuccess {
                    draftFailed = false
                    draftStatus = "草稿已保存"
                }
                .onFailure { error ->
                    draftFailed = true
                    draftStatus = "草稿暂未保存：${error.message ?: "本机存储暂时不可用"}。当前输入仍在页面中，可重试。"
                }
        }
    }

    fun resetToNextOrder(savedOrderNo: String) {
        lastSavedOrderNo = savedOrderNo
        savedHint = "已保存，可继续记下一家"
        errors = emptyList()
        draftStatus = null
        draftFailed = false
        commonData = commonStore.load(ownerUsername)
        fixedOrderNo = newOrderNo()
        merchant = ""
        merchantError = null
        purchaser = purchaserForData(commonData)
        purchasedAtText = TimeUtils.todayInput(TimeUtils.BEIJING_ZONE)
        paymentMethod = preferredPayment(commonData)
        receiptStatus = "待补"
        paid = ""
        differenceReason = ""
        refund = "0"
        reimbursed = "0"
        val unit = preferredUnit(commonData)
        lines = listOf(LineForm(lineNo = 1, unit = if (PurchaseCalculator.isLegacyOnlyUnit(unit)) "斤" else unit))
        timeFrozen = false
        expandedLineNo = 1
        autoFocusLineNo = null
        legacyAllowedLines = emptySet()
        legacyOriginalUnits = emptyMap()
        customUnitErrors = emptyMap()
        customUnitText = emptyMap()
        moreUnitsForLine = emptySet()
        unitReminderText = emptyMap()
        autoAppliedByLine = emptyMap()
        manualUnitLines = emptySet()
        autoUnitAppliedLines = emptyMap()
        autoUnitBaseByLine = emptyMap()
        autoCategoryByLine = emptyMap()
        saveAttempted = false
        paidError = null
        diffReasonError = null
        focusFieldLineNo = null
        focusFieldName = null
        showSaveConfirm = false
        priceReminderLineNo = null
        contextReviewLineNo = null
        photoDeleteBlockedLineNo = null
        autoFocusQtyLineNo = null
        photoLinesOpen = emptySet()
        merchantSearch = ""
        itemSearch = ""
        editingExisting = null
        listState.requestScrollToItem(0)
    }

    // 仅在用户确认保存已有草稿且表单保存成功后调用；逐张写入，失败时保留未写入项以便重试。
    suspend fun flushPendingPhotos() {
        for (item in pendingPhotos.toList()) {
            val temp = item.temp
            val uri = item.uri
            when {
                temp != null -> {
                    // 成品生成会消耗源文件，只有写入成功才丢弃待重试的原始临时文件。
                    val copy = File.createTempFile("pending_", ".jpg", temp.parentFile)
                    try {
                        temp.copyTo(copy, overwrite = true)
                        repository.savePhotoFromCapture(item.request, copy)
                        temp.delete()
                    } finally {
                        copy.delete()
                    }
                }
                uri != null -> repository.savePhotoFromGallery(item.request, uri)
            }
            pendingPhotos.remove(item)
        }
    }

    val paidFocus = remember { FocusRequester() }
    val diffFocus = remember { FocusRequester() }
    val merchantFocus = remember { FocusRequester() }
    var confirmSaveDraft by remember { mutableStateOf(false) }

    fun save(draft: Boolean, confirmed: Boolean = false) {
        if (saving) return
        if (draft && !formHasInput()) {
            draftStatus = "还没有可暂存的内容"
            return
        }
        // 草稿再次编辑后，不论存草稿还是正式保存都先确认，取消不提交且保留输入。
        if (editingExisting != null && !confirmed) {
            confirmSaveDraft = draft
            showSaveConfirm = true
            return
        }
        if (draft) {
            saving = true
            val currentForm = buildForm()
            val targetOrderNo = fixedOrderNo
            scope.launch {
                try {
                    repository.saveDraft(currentForm, occupiedLines())
                    flushPendingPhotos()
                    saving = false
                    draftStatus = "草稿已保存"
                    onDraftSaved()
                } catch (e: Exception) {
                    saving = false
                    fixedOrderNo = targetOrderNo
                    draftFailed = true
                    draftStatus = "草稿暂未保存：${e.message ?: "本机存储暂时不可用"}。当前输入仍在页面中，可重试。"
                }
            }
            return
        }
        saveAttempted = true
        errors = emptyList()
        paidError = null
        diffReasonError = null
        merchantError = null
        val bannerCount = (if (latestDraft != null && existingOrderNo == null) 1 else 0) +
            (if (savedHint != null) 1 else 0)
        // 时间已并入物品卡、付款已并入商家卡：按实际显示的提示条数计算卡片索引。
        // 无提示时 物品=0、商家付款=1、实付与商家同卡=1。
        val itemsIndex = bannerCount
        val merchantIndex = itemsIndex + 1
        val paymentIndex = merchantIndex
        val form = buildForm()
        val blankWithPhoto = lines.firstOrNull { it.lineNo in occupiedLines() && OrderValidation.isBlankLine(it) }
        val issue = if (blankWithPhoto != null) {
            PreSaveIssue("line", blankWithPhoto.lineNo, "name", "第 ${blankWithPhoto.lineNo} 件已有照片，请补全原商品。新增商品请点“添加一件”。")
        } else findPreSaveIssue(form, legacyAllowedLines, customUnitErrors)
        if (issue != null) {
            errors = listOf(issue.message)
            when (issue.kind) {
                "line" -> {
                    val badLineNo = issue.lineNo ?: 1
                    expandedLineNo = badLineNo
                    focusFieldLineNo = badLineNo
                    focusFieldName = issue.field
                    scope.launch { runCatching { listState.animateScrollToItem(itemsIndex) } }
                }
                "merchant" -> {
                    focusFieldLineNo = null
                    focusFieldName = "merchant"
                    merchantError = issue.message
                    scope.launch {
                        runCatching { listState.animateScrollToItem(merchantIndex) }
                        runCatching { merchantFocus.requestFocus() }
                    }
                }
                "paid" -> {
                    focusFieldLineNo = null
                    focusFieldName = "paid"
                    paidError = issue.message
                    scope.launch {
                        runCatching { listState.animateScrollToItem(merchantIndex) }
                        runCatching { paidFocus.requestFocus() }
                    }
                }
                else -> {
                    focusFieldLineNo = null
                    focusFieldName = "diff"
                    diffReasonError = issue.message
                    scope.launch {
                        runCatching { listState.animateScrollToItem(merchantIndex) }
                        runCatching { diffFocus.requestFocus() }
                    }
                }
            }
            return
        }
        saving = true
        val targetOrderNo = fixedOrderNo
        scope.launch {
            try {
                val orderNo = if (pendingPhotos.isEmpty()) repository.saveOrder(form)
                    else repository.finalizeDraft(form, occupiedLines()) { flushPendingPhotos() }
                val paidForSummary = OrderValidation.computeOrder(form).paid
                lastSavedSummary = "${form.merchant.trim().ifBlank { "未指定商家" }} · $paidForSummary 元 · 已存本机 · 待同步"
                summaryRefreshTick += 1
                runCatching {
                    commonStore.recordOrder(ownerUsername, form.merchant, form.paymentMethod, form.lines)
                }
                saving = false
                resetToNextOrder(orderNo)
            } catch (e: Exception) {
                saving = false
                // 防御性保护：保存失败绝不更换当前单号或清空作者输入。
                fixedOrderNo = targetOrderNo
                errors = (e.message ?: "保存失败，请检查输入").split("；").filter { it.isNotBlank() }
                listState.requestScrollToItem(0)
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    AppScaffold(
        title = if (editingExisting != null) "编辑草稿" else "记采购",
        onBack = if (editingExisting != null) onBack else null,
        header = {
            NewOrderHeader(
                editing = editingExisting != null,
                session = session,
                onBack = onBack
            )
        },
        bottomBar = {
            // 底栏固定在屏幕底部，不随输入法上推；键盘弹起时只保留一个 56dp 的“添加一件”在键盘上方。
            Column(modifier = if (editingExisting != null) Modifier.navigationBarsPadding() else Modifier) {
                Surface(shadowElevation = 10.dp, color = MaterialTheme.colorScheme.surface) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { save(true) },
                            enabled = !saving,
                            modifier = Modifier
                                .weight(0.8f)
                                .height(42.dp)
                                .testTag("save_draft_button")
                        ) { Text("存草稿") }
                        Button(
                            onClick = { save(false) },
                            enabled = !saving,
                            modifier = Modifier
                                .weight(1.4f)
                                .height(42.dp)
                                .testTag("save_order_button")
                        ) { Text(if (saving) "正在保存…" else "保存采购单") }
                    }
                }
                if (editingExisting == null) bottomBar()
            }
        }
    ) { padding ->
        if (!loaded) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) { CircularProgressIndicator() }
            return@AppScaffold
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("order_form_list"),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (latestDraft != null && existingOrderNo == null) {
                item(key = "form_continue_draft") {
                    Surface(
                        modifier = Modifier.fillMaxWidth().testTag("continue_draft_banner"),
                        shape = RoundedCornerShape(16.dp),
                        color = CanteenPalette.PrimarySoft
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "未完成草稿：${latestDraft.lines.firstOrNull()?.name?.takeIf { it.isNotBlank() } ?: "待续草稿"}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = CanteenPalette.PrimaryDark
                                )
                                Text(
                                    TimeUtils.relativeDisplayIso(latestDraft.order.purchasedAt),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CanteenPalette.InkSecondary
                                )
                            }
                            TextButton(
                                onClick = { onContinueDraft(latestDraft.order.orderNo) },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("continue_draft_button")
                            ) { Text("继续草稿") }
                        }
                    }
                }
            }

            savedHint?.let { hint ->
                item(key = "form_saved_hint") {
                    Surface(
                        modifier = Modifier.fillMaxWidth().testTag("save_success_hint"),
                        shape = RoundedCornerShape(14.dp),
                        color = CanteenPalette.SuccessBg
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    hint,
                                    color = CanteenPalette.Success,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp
                                )
                                lastSavedSummary?.let { summary ->
                                    Text(
                                        summary,
                                        color = CanteenPalette.Success,
                                        fontSize = 13.sp,
                                        modifier = Modifier.testTag("save_success_summary")
                                    )
                                }
                            }
                            lastSavedOrderNo?.let { savedNo ->
                                TextButton(
                                    onClick = { onSaved(savedNo) },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("view_last_saved_order")
                                ) { Text("查看这一单") }
                            }
                        }
                    }
                }
            }

            item(key = "form_items_card") {
                SectionCard(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 11.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        // 采购时间与品名同卡：整行点选打开时间选择器，不再单独成卡、不再带“改”。
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 36.dp)
                                    .clickable { showTimePicker = true }
                                    .testTag("purchased_at_field"),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_calendar),
                                    contentDescription = null,
                                    tint = CanteenPalette.InkSecondary,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(Modifier.width(10.dp))
                                Text("采购时间", fontSize = 16.sp, color = CanteenPalette.Ink)
                                Spacer(Modifier.weight(1f))
                                Text(
                                    TimeUtils.relativeDisplay(purchasedAtText, zone = TimeUtils.BEIJING_ZONE),
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = CanteenPalette.Ink,
                                    modifier = Modifier.testTag("purchased_at_display")
                                )
                                Spacer(Modifier.width(4.dp))
                                Icon(
                                    painter = painterResource(R.drawable.ic_chevron),
                                    contentDescription = null,
                                    tint = CanteenPalette.InkSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            androidx.compose.material3.HorizontalDivider(color = CanteenPalette.Line)
                            TimeUtils.weekAssignmentHint(purchasedAtText, TimeUtils.nowLocal(TimeUtils.BEIJING_ZONE))?.let { hint ->
                                Text(
                                    hint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CanteenPalette.Warning,
                                    modifier = Modifier.testTag("purchase_week_hint")
                                )
                            }
                        }
                        lines.forEach { line ->
                            val calc = lineCalcs[line.lineNo] ?: calculateLine(line, legacyAllowedLines)
                            val blank = OrderValidation.isBlankLine(line)
                            val isComplete = !blank && calc.valid
                            val showSummary = isComplete && expandedLineNo != line.lineNo
                            if (showSummary) {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { expandedLineNo = line.lineNo }
                                        .testTag("line_summary_${line.lineNo}"),
                                    shape = RoundedCornerShape(12.dp),
                                    color = CanteenPalette.PrimarySoft
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                "${line.lineNo}. ${line.name.trim()}",
                                                fontWeight = FontWeight.SemiBold,
                                                color = CanteenPalette.PrimaryDark
                                            )
                                            Text(
                                                "${line.qty.trim()} ${PurchaseCalculator.displayUnit(line.unit)} × ${line.price.trim()} 元/" +
                                                    PurchaseCalculator.displayUnit(line.unit) + " = ${calc.subtotal} 元",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = CanteenPalette.InkSecondary
                                            )
                                        }
                                        TextButton(
                                            onClick = { expandedLineNo = line.lineNo },
                                            modifier = Modifier.heightIn(min = 48.dp).testTag("line_edit_${line.lineNo}")
                                        ) { Text("修改") }
                                    }
                                }
                            } else {
                                LineEditorCard(
                                    line = line,
                                    calc = calc,
                                    showErrors = saveAttempted && !blank && !calc.valid,
                                    canRemove = lines.size > 1 || lines.any { !OrderValidation.isBlankLine(it) },
                                    showMoreUnits = line.lineNo in moreUnitsForLine,
                                    customUnitText = customUnitText[line.lineNo] ?: "",
                                    customUnitError = customUnitErrors[line.lineNo],
                                    unitReminder = unitReminderText[line.lineNo],
                                    autoFocus = autoFocusLineNo == line.lineNo,
                                    autoFocusQty = autoFocusQtyLineNo == line.lineNo,
                                    autoFocusField = if (focusFieldLineNo == line.lineNo) focusFieldName else null,
                                    onFocusConsumed = { if (autoFocusLineNo == line.lineNo) autoFocusLineNo = null },
                                    onQtyFocusConsumed = { if (autoFocusQtyLineNo == line.lineNo) autoFocusQtyLineNo = null },
                                    onFocusFieldConsumed = {
                                        if (focusFieldLineNo == line.lineNo) {
                                            focusFieldLineNo = null
                                            focusFieldName = null
                                        }
                                    },
                                    suggestions = suggestionsByLine[line.lineNo].orEmpty(),
                                    manualUnitChosen = line.lineNo in manualUnitLines,
                                    priceReminderText = if (priceReminderLineNo == line.lineNo) {
                                        PriceHistory.priceChangeReminder(exactSuggestionByLine[line.lineNo], line.price, line.unit)
                                    } else null,
                                    contextReview = contextReviewLineNo == line.lineNo,
                                    removeBlockedHint = photoDeleteBlockedLineNo == line.lineNo ||
                                        (OrderValidation.isBlankLine(line) && line.lineNo in occupiedLines()),
                                    changed = { freezeTime(); savedHint = null },
                                    onUpdate = { updated -> updateLine(line.lineNo) { updated } },
                                    onApplyLastPrice = { suggestion -> applyLastPrice(line.lineNo, suggestion) },
                                    onPriceFocusLost = {
                                        val matched = exactSuggestionByLine[line.lineNo]
                                        priceReminderLineNo = if (matched != null && PriceHistory.priceChangeReminder(matched, line.price, line.unit) != null) line.lineNo else null
                                    },
                                    onChooseUnit = { unit -> chooseUnit(line.lineNo, unit) },
                                    onToggleMoreUnits = {
                                        moreUnitsForLine = if (line.lineNo in moreUnitsForLine) {
                                            moreUnitsForLine - line.lineNo
                                        } else moreUnitsForLine + line.lineNo
                                    },
                                    onCustomUnitText = { text ->
                                        customUnitText = customUnitText + (line.lineNo to text)
                                        val normalized = PurchaseCalculator.normalizeNewUnitInput(text)
                                        if (normalized.isBlank()) {
                                            customUnitErrors = customUnitErrors - line.lineNo
                                        } else if (PurchaseCalculator.isLegacyOnlyUnit(normalized)) {
                                            customUnitErrors = customUnitErrors + (line.lineNo to "新采购不再使用“公斤/千克/克”等旧单位")
                                        } else if (normalized.length > 8) {
                                            customUnitErrors = customUnitErrors + (line.lineNo to "单位名称不能超过 8 个字")
                                        } else {
                                            chooseUnit(line.lineNo, normalized)
                                            if (customUnitText[line.lineNo] == null) customUnitText = customUnitText + (line.lineNo to normalized)
                                        }
                                    },
                                    onOpenCategory = { categoryDialogLineNo = line.lineNo },
                                    onRemove = { removeLine(line.lineNo) }
                                )
                            }
                            if (line.lineNo != lines.last().lineNo) {
                                HorizontalDivider(color = CanteenPalette.Line)
                            }
                        }
                        // “添加一件”与“商品照片”同排并带图标，随内容滚动；商品照片绑定当前展开明细，多品同名不串图。
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = { addLine() },
                                modifier = Modifier.heightIn(min = 40.dp).testTag("add_line_button")
                            ) {
                                Icon(painterResource(R.drawable.ic_add), null, tint = CanteenPalette.Primary, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("添加一件", color = CanteenPalette.Primary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.weight(1f))
                            Surface(modifier = Modifier.width(1.dp).height(24.dp), color = CanteenPalette.Line) {}
                            TextButton(
                                onClick = { linePhotoDialogLineNo = expandedLineNo ?: lines.firstOrNull()?.lineNo ?: 1 },
                                modifier = Modifier.heightIn(min = 40.dp).testTag("goods_photo_entry")
                            ) {
                                Icon(painterResource(R.drawable.ic_camera), null, tint = CanteenPalette.Primary, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("商品照片", color = CanteenPalette.Primary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            item(key = "form_merchant_card") {
                SectionCard(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 11.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        // 商家必填：标签在框外，与付款同卡。
                        Column {
                            Text(requiredLabel("商家"), fontSize = 14.sp, color = CanteenPalette.InkSecondary)
                            Spacer(Modifier.height(2.dp))
                            HomeField(
                                value = merchant,
                                onValueChange = {
                                    freezeTime()
                                    merchant = it
                                    savedHint = null
                                    merchantError = null
                                },
                                placeholder = "填写商家名称",
                                isError = merchantError != null,
                                modifier = Modifier.fillMaxWidth().focusRequester(merchantFocus).testTag("merchant_field")
                            )
                            if (merchantError != null) {
                                Text(merchantError!!, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.testTag("merchant_error"))
                            }
                            val recentMerchants = commonData.recentMerchants.map { it.name }.filter { it.isNotBlank() }.take(5)
                            if (recentMerchants.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                ChoiceChipRow(
                                    options = recentMerchants,
                                    selected = merchant,
                                    onSelect = {
                                        freezeTime()
                                        merchant = it
                                        merchantError = null
                                    },
                                    modifier = Modifier.testTag("merchant_recent_chips")
                                )
                            }
                        }
                        // 付款方式：四段选择。
                        Column {
                            Text("付款方式", fontSize = 14.sp, color = CanteenPalette.InkSecondary)
                            Spacer(Modifier.height(4.dp))
                            PaymentSegmented(
                                selected = paymentMethod,
                                onSelect = { freezeTime(); paymentMethod = it }
                            )
                        }
                        // 浅蓝金额区：左应计（只读）、右实付（可编辑）并排。
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = CanteenPalette.PrimarySoft,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("应计", fontSize = 13.sp, color = CanteenPalette.InkSecondary)
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = "¥ $subtotalDisplay",
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = CanteenPalette.Primary,
                                        modifier = Modifier.testTag("subtotal_total")
                                    )
                                }
                                Surface(modifier = Modifier.width(1.dp).height(44.dp), color = CanteenPalette.Line) {}
                                Spacer(Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1.2f)) {
                                    Text(requiredLabel("实付"), fontSize = 13.sp, color = CanteenPalette.InkSecondary)
                                    Spacer(Modifier.height(2.dp))
                                    HomeField(
                                        value = paid, currency = true,
                                        onValueChange = { freezeTime(); paid = it; paidError = null },
                                        isError = paidInvalid || paidError != null,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                                        trailingIcon = {
                                            IconButton(
                                                onClick = { if (paid.isBlank()) subtotal?.let { paid = PurchaseCalculator.formatMoney(it) } },
                                                enabled = subtotal != null,
                                                modifier = Modifier.size(32.dp).testTag("fill_subtotal_button")
                                            ) {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_edit),
                                                    contentDescription = "按应计填入实付",
                                                    tint = CanteenPalette.InkSecondary,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth().focusRequester(paidFocus).testTag("paid_field")
                                    )
                                    if (paidError != null) {
                                        Text(paidError!!, color = CanteenPalette.Danger, fontSize = 13.sp, modifier = Modifier.testTag("paid_error"))
                                    }
                                }
                            }
                        }
                        if (subtotal != null && paidValue != null && hasDifference) {
                            val diffText = if (diff!! < BigDecimal.ZERO) "少付 ¥ ${diff.abs().toPlainString()}" else "多付 ¥ ${diff.toPlainString()}"
                            StatusPill("差额：$diffText，请填写原因", PillTone.Amber)
                        }
                        if (hasDifference) {
                            Column {
                                Text(requiredLabel("差额原因"), fontSize = 14.sp, color = CanteenPalette.InkSecondary)
                                if (diffReasonError != null) {
                                    Text(diffReasonError!!, color = CanteenPalette.Danger, fontSize = 13.sp, modifier = Modifier.testTag("diff_reason_error"))
                                }
                                Spacer(Modifier.height(2.dp))
                                HomeField(
                                    value = differenceReason,
                                    onValueChange = { freezeTime(); differenceReason = it; diffReasonError = null },
                                    isError = diffReasonError != null,
                                    modifier = Modifier.fillMaxWidth().focusRequester(diffFocus).testTag("diff_reason_field")
                                )
                            }
                        }
                    }
                }
            }

            item(key = "form_receipt_card") {
                SectionCard(contentPadding = PaddingValues(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            PhotoSlot(
                                repository = repository,
                                request = PhotoRequest(fixedOrderNo, null, null, PhotoCategories.RECEIPT),
                                photos = photos.filter { it.lineNo == null && it.category == PhotoCategories.RECEIPT },
                                enabled = !saving,
                                disabledHint = "正在保存，请稍候",
                                slotKey = "order_receipt",
                                onBeforeCapture = {
                                    timeFrozen = true
                                    if (editingExisting == null) persistDraftNow()
                                },
                                deferCaptureTo = if (editingExisting != null) { { req, file -> pendingPhotos.add(PendingPhoto(req, file, null)) } } else null,
                                deferGalleryTo = if (editingExisting != null) { { req, uri -> pendingPhotos.add(PendingPhoto(req, null, uri)) } } else null,
                                pendingCount = pendingPhotos.count { it.request.lineNo == null && it.request.category == PhotoCategories.RECEIPT },
                                entryLabel = "小票",
                                entryIcon = R.drawable.ic_orders,
                                onEntryClick = { receiptStatusDialogOpen = true }
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            PhotoSlot(
                                repository = repository,
                                request = PhotoRequest(fixedOrderNo, null, null, PhotoCategories.PAYMENT),
                                photos = photos.filter { it.lineNo == null && it.category == PhotoCategories.PAYMENT },
                                enabled = !saving,
                                disabledHint = "正在保存，请稍候",
                                slotKey = "order_payment",
                                onBeforeCapture = {
                                    timeFrozen = true
                                    if (editingExisting == null) persistDraftNow()
                                },
                                deferCaptureTo = if (editingExisting != null) { { req, file -> pendingPhotos.add(PendingPhoto(req, file, null)) } } else null,
                                deferGalleryTo = if (editingExisting != null) { { req, uri -> pendingPhotos.add(PendingPhoto(req, null, uri)) } } else null,
                                pendingCount = pendingPhotos.count { it.request.lineNo == null && it.request.category == PhotoCategories.PAYMENT },
                                entryLabel = "付款截图",
                                entryIcon = R.drawable.ic_photos,
                                onEntryClick = { receiptStatusDialogOpen = true }
                            )
                        }
                    }
                }
            }

            if (draftFailed) {
                item(key = "form_draft_status") {
                    Column(modifier = Modifier.padding(horizontal = 4.dp)) {
                        Text(
                            text = draftStatus ?: "草稿暂未保存，可重试",
                            style = MaterialTheme.typography.bodySmall,
                            color = CanteenPalette.Danger,
                            modifier = Modifier.testTag("draft_status_text")
                        )
                        TextButton(
                            onClick = { retryDraftSave() },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("draft_retry_button")
                        ) { Text("重试保存草稿") }
                    }
                }
            }
        }
    }
    }

    if (showSaveConfirm) {
        SaveConfirmDialog(
            isDraft = confirmSaveDraft,
            onDismiss = { showSaveConfirm = false },
            onConfirm = {
                showSaveConfirm = false
                save(confirmSaveDraft, confirmed = true)
            }
        )
    }
    if (showTimePicker) {
        PurchaseTimePickerDialog(
            initialInput = purchasedAtText,
            onApply = { selected ->
                freezeTime()
                purchasedAtText = selected
                savedHint = null
            },
            onDismiss = { showTimePicker = false }
        )
    }

    // 分类二级弹层：默认大行已隐藏，这里保留分类数据与修改/新增/记住能力。
    categoryDialogLineNo?.let { dlgLineNo ->
        val dlgLine = lines.firstOrNull { it.lineNo == dlgLineNo }
        if (dlgLine != null) {
            val categoryOptions = (ItemCategories.BUILTIN_CATEGORIES + commonData.customCategories)
                .filter { it.isNotBlank() }.distinct()
            var newCategoryText by remember(dlgLineNo) { mutableStateOf("") }
            var showNewCategoryInput by remember(dlgLineNo) { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { categoryDialogLineNo = null },
                containerColor = CanteenPalette.Surface,
                title = { Text("分类 · 第 ${dlgLine.lineNo} 件") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("当前：${dlgLine.category}", color = CanteenPalette.InkSecondary, fontSize = 13.sp)
                        categoryOptions.forEach { cat ->
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        freezeTime()
                                        chooseCategory(dlgLineNo, cat)
                                    }
                                    .testTag("line_category_option_${dlgLineNo}_$cat"),
                                shape = RoundedCornerShape(10.dp),
                                color = if (dlgLine.category == cat) CanteenPalette.PrimarySoft else CanteenPalette.Canvas
                            ) {
                                Text(
                                    cat,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    color = if (dlgLine.category == cat) CanteenPalette.PrimaryDark else CanteenPalette.Ink
                                )
                            }
                        }
                        TextButton(
                            onClick = { showNewCategoryInput = !showNewCategoryInput },
                            modifier = Modifier.testTag("line_category_add_$dlgLineNo")
                        ) { Text("＋ 新增分类", color = CanteenPalette.Primary) }
                        if (showNewCategoryInput) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = newCategoryText,
                                    onValueChange = { newCategoryText = it },
                                    placeholder = { Text("新分类名称") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f).testTag("line_category_new_$dlgLineNo")
                                )
                                OutlinedButton(onClick = {
                                    val cat = ItemCategories.normalizeCategory(newCategoryText)
                                    if (cat != ItemCategories.OTHER) {
                                        freezeTime()
                                        addCustomCategory(dlgLineNo, cat)
                                        showNewCategoryInput = false
                                        newCategoryText = ""
                                    }
                                }) { Text("添加") }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = dlgLine.rememberCategory,
                                onCheckedChange = { checked -> freezeTime(); toggleRememberCategory(dlgLineNo, checked) },
                                modifier = Modifier.testTag("line_category_remember_$dlgLineNo")
                            )
                            Text("记住为该物品默认分类", style = MaterialTheme.typography.bodySmall, color = CanteenPalette.InkSecondary)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { categoryDialogLineNo = null }) { Text("完成") }
                }
            )
        }
    }

    // 商品照片二级弹层：绑定当前明细行，实物 + 秤面，多品同名按行号隔离不串图。
    linePhotoDialogLineNo?.let { dlgLineNo ->
        val dlgLine = lines.firstOrNull { it.lineNo == dlgLineNo }
        if (dlgLine != null) {
            val existingLinePhotos = photos.filter { it.lineNo == dlgLineNo }
            AlertDialog(
                onDismissRequest = { linePhotoDialogLineNo = null },
                containerColor = CanteenPalette.Surface,
                title = { Text("商品照片 · 第 ${dlgLine.lineNo} 件 ${dlgLine.name.ifBlank { "未填品名" }}", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PhotoSlot(
                            repository = repository,
                            request = PhotoRequest(fixedOrderNo, dlgLineNo, null, PhotoCategories.GOODS),
                            photos = existingLinePhotos.filter { it.category == PhotoCategories.GOODS },
                            enabled = !saving,
                            disabledHint = "正在保存，请稍候",
                            slotKey = "line_${dlgLineNo}_goods",
                            onBeforeCapture = { timeFrozen = true; if (editingExisting == null) persistDraftNow() },
                            deferCaptureTo = if (editingExisting != null) { { req, file -> pendingPhotos.add(PendingPhoto(req, file, null)) } } else null,
                            deferGalleryTo = if (editingExisting != null) { { req, uri -> pendingPhotos.add(PendingPhoto(req, null, uri)) } } else null,
                            pendingCount = pendingPhotos.count { it.request.lineNo == dlgLineNo && it.request.reweighVersion == null && it.request.category == PhotoCategories.GOODS }
                        )
                        PhotoSlot(
                            repository = repository,
                            request = PhotoRequest(fixedOrderNo, dlgLineNo, null, PhotoCategories.SCALE),
                            photos = existingLinePhotos.filter { it.category == PhotoCategories.SCALE },
                            enabled = !saving,
                            disabledHint = "正在保存，请稍候",
                            slotKey = "line_${dlgLineNo}_scale",
                            onBeforeCapture = { timeFrozen = true; if (editingExisting == null) persistDraftNow() },
                            deferCaptureTo = if (editingExisting != null) { { req, file -> pendingPhotos.add(PendingPhoto(req, file, null)) } } else null,
                            deferGalleryTo = if (editingExisting != null) { { req, uri -> pendingPhotos.add(PendingPhoto(req, null, uri)) } } else null,
                            pendingCount = pendingPhotos.count { it.request.lineNo == dlgLineNo && it.request.reweighVersion == null && it.request.category == PhotoCategories.SCALE }
                        )
                    }
                },
                confirmButton = { TextButton(onClick = { linePhotoDialogLineNo = null }) { Text("完成") } }
            )
        }
    }

    // 票据状态二级弹层：从主卡移入，保留补图后的状态修改。
    if (receiptStatusDialogOpen) {
        AlertDialog(
            onDismissRequest = { receiptStatusDialogOpen = false },
            containerColor = CanteenPalette.Surface,
            title = { Text("票据状态") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("当前：$receiptStatus", color = CanteenPalette.InkSecondary, fontSize = 13.sp)
                    ChoiceChipRow(
                        options = listOf("有票", "无票", "待补"),
                        selected = when (receiptStatus) {
                            "有票", "有票据" -> "有票"
                            "无票", "无发票", "无票据" -> "无票"
                            else -> "待补"
                        },
                        onSelect = {
                            freezeTime()
                            receiptStatus = when (it) {
                                "无票" -> "无发票"
                                "有票" -> "有票据"
                                else -> "待补"
                            }
                        },
                        modifier = Modifier.testTag("receipt_status_edit_toggle")
                    )
                }
            },
            confirmButton = { TextButton(onClick = { receiptStatusDialogOpen = false }) { Text("完成") } }
        )
    }
}

@Composable
private fun SaveConfirmDialog(
    isDraft: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CanteenPalette.Surface,
        title = { Text(if (isDraft) "确认保存草稿修改？" else "确认保存采购单？") },
        text = { Text(if (isDraft) "将保存当前草稿修改，输入与照片保持不变。" else "将保存当前修改；已保存的内容不会丢失。") },
        confirmButton = {
            Button(onClick = onConfirm, modifier = Modifier.testTag("confirm_save_button")) { Text("确认保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("cancel_save_button")) { Text("取消") }
        }
    )
}

/** 首屏紧凑输入框：视觉高度约 40dp、触控区 48dp，字号不缩；语义与 OutlinedTextField 一致供仪器测试定位。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    currency: Boolean = false,
    isError: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    trailingIcon: (@Composable () -> Unit)? = null,
    onFocusChanged: (Boolean) -> Unit = {}
) {
    val interaction = remember { MutableInteractionSource() }
    val colors = OutlinedTextFieldDefaults.colors(
        unfocusedContainerColor = CanteenPalette.Surface,
        focusedContainerColor = CanteenPalette.Surface
    )
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .onFocusChanged { onFocusChanged(it.isFocused) },
        singleLine = true,
        textStyle = TextStyle(fontSize = 16.sp, color = CanteenPalette.Ink, lineHeight = 20.sp),
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        interactionSource = interaction,
        cursorBrush = SolidColor(CanteenPalette.Primary),
        decorationBox = { inner ->
            OutlinedTextFieldDefaults.DecorationBox(
                value = value,
                innerTextField = { Row(verticalAlignment = Alignment.CenterVertically) { if (currency && value.isNotBlank()) Text("¥", fontSize = 16.sp); Box(Modifier.weight(1f)) { inner() }; trailingIcon?.invoke() } },
                enabled = true,
                singleLine = true,
                visualTransformation = VisualTransformation.None,
                interactionSource = interaction,
                isError = isError,
                placeholder = placeholder?.let { { Text(it, color = CanteenPalette.Disabled, fontSize = 16.sp) } },
                trailingIcon = null,
                colors = colors,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = if (currency) 1.dp else 6.dp),
                container = { OutlinedTextFieldDefaults.ContainerBox(true, isError, interaction, colors) }
            )
        }
    )
}

/** 记采购首页专用标题槽：左侧 22sp 标题，右侧云状态同排；取消副标题，登录后不再误写“只读”。 */
@Composable
private fun NewOrderHeader(
    editing: Boolean,
    session: AccountSession?,
    onBack: () -> Unit
) {
    Surface(color = CanteenPalette.Canvas) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .heightIn(min = 36.dp)
                .padding(horizontal = 16.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (editing) {
                IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_back),
                        contentDescription = "返回",
                        tint = CanteenPalette.Primary,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            Text(
                text = if (editing) "编辑草稿" else "记采购",
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = CanteenPalette.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            val loggedIn = session?.role == "purchaser"
            Icon(
                painter = painterResource(if (loggedIn) R.drawable.ic_sync else R.drawable.ic_cloud_off),
                contentDescription = null,
                tint = CanteenPalette.InkSecondary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (loggedIn) {
                    "当前账号 ${session.displayName.ifBlank { session.username }}"
                } else {
                    "未登录 · 仅存本机"
                },
                fontSize = 13.sp,
                color = CanteenPalette.InkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 付款方式四段选择：选中段白底蓝字，其余灰底深灰字。 */
@Composable
private fun PaymentSegmented(
    selected: String,
    onSelect: (String) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Color(0xFFECEEF3),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(2.dp)) {
            PAYMENT_METHODS.forEach { method ->
                val active = method == selected
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 30.dp)
                        .clickable { onSelect(method) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (active) CanteenPalette.Surface else Color.Transparent,
                    shadowElevation = if (active) 1.dp else 0.dp
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(
                            method,
                            fontSize = 15.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) CanteenPalette.Primary else CanteenPalette.InkSecondary
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LineEditorCard(
    line: LineForm,
    calc: LineCalculation,
    showErrors: Boolean,
    canRemove: Boolean,
    showMoreUnits: Boolean,
    customUnitText: String,
    customUnitError: String?,
    unitReminder: String?,
    autoFocus: Boolean,
    autoFocusQty: Boolean,
    autoFocusField: String?,
    onFocusConsumed: () -> Unit,
    onQtyFocusConsumed: () -> Unit,
    onFocusFieldConsumed: () -> Unit,
    suggestions: List<PriceSuggestion>,
    manualUnitChosen: Boolean,
    priceReminderText: String?,
    contextReview: Boolean,
    removeBlockedHint: Boolean,
    changed: () -> Unit,
    onUpdate: (LineForm) -> Unit,
    onApplyLastPrice: (PriceSuggestion) -> Unit,
    onPriceFocusLost: () -> Unit,
    onChooseUnit: (String) -> Unit,
    onToggleMoreUnits: () -> Unit,
    onCustomUnitText: (String) -> Unit,
    onOpenCategory: () -> Unit,
    onRemove: () -> Unit
) {
    val nameFocus = remember { FocusRequester() }
    val qtyFocus = remember { FocusRequester() }
    val priceFocus = remember { FocusRequester() }
    val bringIntoView = remember { BringIntoViewRequester() }
    val displayUnit = PurchaseCalculator.displayUnit(line.unit).ifBlank { "—" }
    val legacyUnit = PurchaseCalculator.isLegacyOnlyUnit(line.unit)
    var lastFocusedField by remember { mutableStateOf("name") }
    var captureReturnCount by remember { mutableStateOf(0) }
    var priceWasFocused by remember { mutableStateOf(false) }
    var pendingPriceBlur by remember { mutableStateOf(false) }
    var lineMenuOpen by remember { mutableStateOf(false) }

    LaunchedEffect(autoFocus) {
        if (autoFocus) {
            lastFocusedField = "name"
            runCatching { nameFocus.requestFocus() }
            onFocusConsumed()
            delay(30)
            runCatching { bringIntoView.bringIntoView() }
        }
    }
    LaunchedEffect(autoFocusQty) {
        if (autoFocusQty) {
            lastFocusedField = "qty"
            delay(40)
            runCatching { qtyFocus.requestFocus() }
            runCatching { bringIntoView.bringIntoView() }
            onQtyFocusConsumed()
        }
    }
    LaunchedEffect(autoFocusField) {
        if (autoFocusField != null) {
            delay(30)
            when (autoFocusField) {
                "name" -> { lastFocusedField = "name"; runCatching { nameFocus.requestFocus() } }
                "qty" -> { lastFocusedField = "qty"; runCatching { qtyFocus.requestFocus() } }
                "price" -> { lastFocusedField = "price"; runCatching { priceFocus.requestFocus() } }
                else -> { lastFocusedField = "name"; runCatching { bringIntoView.bringIntoView() } }
            }
            runCatching { bringIntoView.bringIntoView() }
            onFocusFieldConsumed()
        }
    }
    LaunchedEffect(captureReturnCount) {
        if (captureReturnCount > 0) {
            delay(80)
            runCatching {
                when (lastFocusedField) {
                    "qty" -> qtyFocus.requestFocus()
                    "price" -> priceFocus.requestFocus()
                    else -> nameFocus.requestFocus()
                }
            }
            runCatching { bringIntoView.bringIntoView() }
        }
    }
    LaunchedEffect(pendingPriceBlur) {
        if (pendingPriceBlur) {
            pendingPriceBlur = false
            onPriceFocusLost()
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .bringIntoViewRequester(bringIntoView)
            .testTag("line_editor_${line.lineNo}"),
        shape = RoundedCornerShape(4.dp),
        color = CanteenPalette.Surface
    ) {
        Column(modifier = Modifier.padding(vertical = 0.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // 品名独占一行：标签在框外；分类修改与删除收进右侧“⋯”次级菜单，首屏不再常驻文字按钮。
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(requiredLabel("品名"), fontSize = 14.sp, color = CanteenPalette.InkSecondary, modifier = Modifier.weight(1f))
                if (canRemove) {
                    Box {
                        IconButton(
                            onClick = { lineMenuOpen = true },
                            modifier = Modifier.size(28.dp).testTag("line_more_${line.lineNo}")
                        ) { Text("⋯", fontSize = 18.sp, color = CanteenPalette.InkSecondary) }
                        DropdownMenu(expanded = lineMenuOpen, onDismissRequest = { lineMenuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("分类：${line.category}") },
                                onClick = { lineMenuOpen = false; onOpenCategory() },
                                modifier = Modifier.testTag("line_category_${line.lineNo}")
                            )
                            DropdownMenuItem(
                                text = { Text("删除本件", color = CanteenPalette.Danger) },
                                onClick = { lineMenuOpen = false; onRemove() },
                                modifier = Modifier.testTag("remove_line_${line.lineNo}")
                            )
                        }
                    }
                }
            }
            HomeField(
                value = line.name,
                onValueChange = { value -> changed(); onUpdate(line.copy(name = value)) },
                placeholder = "填写品名",
                isError = showErrors && calc.nameError != null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { qtyFocus.requestFocus() }),
                onFocusChanged = { if (it) lastFocusedField = "name" },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(nameFocus)
                    .testTag("line_name_${line.lineNo}")
            )
            if (showErrors && calc.nameError != null) {
                Text(calc.nameError, color = CanteenPalette.Danger, fontSize = 13.sp, modifier = Modifier.testTag("line_name_error_${line.lineNo}"))
            }
            val sameShopSuggestions = suggestions.filter { it.sameMerchant }
            if (sameShopSuggestions.isNotEmpty()) {
                Column(
                    modifier = Modifier.fillMaxWidth().testTag("price_suggestions_${line.lineNo}"),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    sameShopSuggestions.forEachIndexed { index, suggestion ->
                        Surface(
                            modifier = Modifier.fillMaxWidth().testTag("price_suggestion_${line.lineNo}_$index"),
                            shape = RoundedCornerShape(10.dp),
                            color = CanteenPalette.PrimarySoft.copy(alpha = 0.55f)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "上次 ${suggestion.dateLabel} · ${suggestion.priceDisplay} 元/${PurchaseCalculator.displayUnit(suggestion.unit)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = CanteenPalette.Ink,
                                    modifier = Modifier.weight(1f)
                                )
                                val canApply = line.price.isBlank() && !manualUnitChosen
                                OutlinedButton(
                                    onClick = { onApplyLastPrice(suggestion) },
                                    enabled = canApply,
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("apply_last_price_${line.lineNo}_$index")
                                ) {
                                    Text(
                                        when {
                                            line.price.isNotBlank() -> "已填单价"
                                            manualUnitChosen -> "已手选单位"
                                            else -> "用上次价"
                                        },
                                        fontSize = 13.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // 数量、单位、单价三列同高，标签在框外。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(requiredLabel("数量"), fontSize = 13.sp, color = CanteenPalette.InkSecondary)
                    Spacer(Modifier.height(2.dp))
                    HomeField(
                        value = line.qty,
                        onValueChange = { value -> changed(); onUpdate(line.copy(qty = value)) },
                        isError = showErrors && calc.qtyError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next),
                        keyboardActions = KeyboardActions(onNext = { priceFocus.requestFocus() }),
                        onFocusChanged = { if (it) lastFocusedField = "qty" },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(qtyFocus)
                            .testTag("line_qty_${line.lineNo}")
                    )
                }
                Column(modifier = Modifier.weight(0.9f)) {
                    Text("单位", fontSize = 13.sp, color = CanteenPalette.InkSecondary)
                    Spacer(Modifier.height(2.dp))
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .clickable { onToggleMoreUnits() }
                            .testTag("line_unit_display_${line.lineNo}"),
                        shape = RoundedCornerShape(5.dp),
                        color = if (legacyUnit) CanteenPalette.WarningBg else CanteenPalette.Surface,
                        border = BorderStroke(1.dp, if (legacyUnit) CanteenPalette.Warning else CanteenPalette.Line)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                displayUnit,
                                fontWeight = FontWeight.Normal,
                                fontSize = 16.sp,
                                color = if (legacyUnit) CanteenPalette.Warning else CanteenPalette.Ink,
                                modifier = Modifier.weight(1f)
                            )
                            Text("▾", fontSize = 12.sp, color = CanteenPalette.InkSecondary)
                        }
                    }
                }
                Column(modifier = Modifier.weight(1.1f)) {
                    Text(requiredLabel("单价（元）"), fontSize = 13.sp, color = CanteenPalette.InkSecondary)
                    Spacer(Modifier.height(2.dp))
                    HomeField(
                        value = line.price,
                        onValueChange = { value -> changed(); onUpdate(line.copy(price = value)) },
                        isError = showErrors && calc.priceError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            pendingPriceBlur = true
                            priceFocus.freeFocus()
                        }),
                        onFocusChanged = { focused ->
                            if (focused) {
                                lastFocusedField = "price"
                                priceWasFocused = true
                            } else if (priceWasFocused) {
                                priceWasFocused = false
                                pendingPriceBlur = true
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(priceFocus)
                            .testTag("line_price_${line.lineNo}")
                    )
                }
            }
            if (contextReview) {
                Text(
                    "商家/日期/品名已变化，不再匹配的上次价已撤销；手填价保留请核对。",
                    color = CanteenPalette.Warning,
                    fontSize = 13.sp,
                    modifier = Modifier.testTag("price_context_review_${line.lineNo}")
                )
            }
            priceReminderText?.let { reminder ->
                Text(
                    reminder,
                    color = CanteenPalette.Warning,
                    fontSize = 13.sp,
                    modifier = Modifier.testTag("price_change_reminder_${line.lineNo}")
                )
            }
            if (showErrors && (calc.qtyError != null || calc.priceError != null || calc.unitError != null)) {
                Column {
                    if (calc.qtyError != null) {
                        Text(calc.qtyError, color = CanteenPalette.Danger, fontSize = 13.sp, modifier = Modifier.testTag("line_qty_error_${line.lineNo}"))
                    }
                    if (calc.unitError != null) {
                        Text(calc.unitError, color = CanteenPalette.Danger, fontSize = 13.sp, modifier = Modifier.testTag("line_unit_error_${line.lineNo}"))
                    }
                    if (calc.priceError != null) {
                        Text(calc.priceError, color = CanteenPalette.Danger, fontSize = 13.sp, modifier = Modifier.testTag("line_price_error_${line.lineNo}"))
                    }
                }
            }
            if (legacyUnit) {
                Text(
                    "旧单旧草稿单位“$displayUnit”仅保留可读可复称；新采购请改用斤、个、箱、桶、袋、件、瓶或升。",
                    color = CanteenPalette.Warning,
                    fontSize = 13.sp,
                    modifier = Modifier.testTag("legacy_unit_hint_${line.lineNo}")
                )
            }
            // 单位只保留数量右侧一个可点位置；点开后在同一面板里原生选择常用或更多，不再把两排单位常驻在每张行卡上。
            if (showMoreUnits) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PurchaseCalculator.QUICK_UNITS.forEach { unit ->
                        FilterChip(
                            selected = line.unit == unit,
                            onClick = { changed(); onChooseUnit(unit) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("unit_chip_${line.lineNo}_$unit"),
                            label = { Text(unit, fontSize = 13.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = CanteenPalette.PrimarySoft,
                                selectedLabelColor = CanteenPalette.PrimaryDark
                            )
                        )
                    }
                    PurchaseCalculator.MORE_UNITS.forEach { unit ->
                        FilterChip(
                            selected = line.unit == unit,
                            onClick = { changed(); onChooseUnit(unit) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("unit_more_chip_${line.lineNo}_$unit"),
                            label = { Text(unit, fontSize = 13.sp) }
                        )
                    }
                }
                OutlinedTextField(
                    value = customUnitText,
                    onValueChange = { value -> changed(); onCustomUnitText(value) },
                    label = { Text("自定义单位") },
                    singleLine = true,
                    isError = customUnitError != null,
                    modifier = Modifier.width(150.dp).testTag("line_unit_${line.lineNo}")
                )
                customUnitError?.let {
                    Text(it, color = CanteenPalette.Danger, fontSize = 13.sp, modifier = Modifier.testTag("line_unit_error_${line.lineNo}"))
                }
            }
            if (unitReminder != null) {
                Text(
                    unitReminder,
                    color = CanteenPalette.Warning,
                    fontSize = 13.sp,
                    modifier = Modifier.testTag("unit_change_reminder_${line.lineNo}")
                )
            }
            if (removeBlockedHint) {
                Text(
                    if (OrderValidation.isBlankLine(line)) "第 ${line.lineNo} 件已有照片，请补全原商品。新增商品请点“添加一件”。"
                    else "物品 ${line.lineNo}：该物品已有已保存或待确认照片，为避免丢图或错挂不能直接删除；请先确认保存、放弃修改，或保留该物品并修改。",
                    color = CanteenPalette.Warning,
                    fontSize = 13.sp,
                    modifier = Modifier.testTag("remove_line_blocked_${line.lineNo}")
                )
            }
            // 单品小计与行内秤面块已按复验单移除：小计看金额区“应计”，拍秤面在“商品照片”弹层内。
        }
    }
}
private fun requiredLabel(label: String) = androidx.compose.ui.text.buildAnnotatedString {
    append(label)
    append(" *")
    addStyle(androidx.compose.ui.text.SpanStyle(color = CanteenPalette.Danger), length - 1, length)
}
