package com.canteen.purchase.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.canteen.purchase.calc.ItemCategories
import com.canteen.purchase.calc.PurchaseCalculator
import com.canteen.purchase.data.CommonData
import com.canteen.purchase.data.CommonDataStore
import com.canteen.purchase.data.CommonItem
import com.canteen.purchase.data.CommonMerchant

private val PROFILE_UNITS = listOf("斤", "个", "箱", "桶", "袋", "件", "瓶", "升")
private val PROFILE_PAYMENTS = listOf("微信", "支付宝", "现金", "银行卡")

@Composable
fun CommonProfilesCard(
    ownerUsername: String?,
    commonData: CommonData,
    store: CommonDataStore,
    onChanged: (CommonData) -> Unit,
    onOpenRecords: (() -> Unit)? = null
) {
    var showItemForm by remember(ownerUsername) { mutableStateOf(false) }
    var editingItemName by remember(ownerUsername) { mutableStateOf<String?>(null) }
    var itemName by remember(ownerUsername) { mutableStateOf("") }
    var itemCategory by remember(ownerUsername) { mutableStateOf(ItemCategories.OTHER) }
    var showNewCategory by remember(ownerUsername) { mutableStateOf(false) }
    var newCategoryName by remember(ownerUsername) { mutableStateOf("") }
    var itemUnit by remember(ownerUsername) { mutableStateOf(commonData.defaultUnit) }
    var itemFormError by remember(ownerUsername) { mutableStateOf<String?>(null) }

    var showMerchantForm by remember(ownerUsername) { mutableStateOf(false) }
    var editingMerchantName by remember(ownerUsername) { mutableStateOf<String?>(null) }
    var merchantName by remember(ownerUsername) { mutableStateOf("") }
    var merchantContact by remember(ownerUsername) { mutableStateOf("") }
    var merchantNote by remember(ownerUsername) { mutableStateOf("") }
    var merchantFormError by remember(ownerUsername) { mutableStateOf<String?>(null) }

    fun resetItemForm() {
        showItemForm = false
        editingItemName = null
        itemName = ""
        itemCategory = ItemCategories.OTHER
        showNewCategory = false
        newCategoryName = ""
        itemUnit = commonData.defaultUnit
        itemFormError = null
    }

    fun resetMerchantForm() {
        showMerchantForm = false
        editingMerchantName = null
        merchantName = ""
        merchantContact = ""
        merchantNote = ""
        merchantFormError = null
    }

    var localNameValue by remember(ownerUsername) { mutableStateOf(commonData.localDisplayName) }
    var localNameSaved by remember(ownerUsername) { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionCard(title = "本机称呼") {
            if (ownerUsername == null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "仅用于离线新单署名，可留空跳过；修改后只影响此后新单，不改旧单、草稿原署名，也不会代认领账号。",
                        style = MaterialTheme.typography.bodySmall,
                        color = CanteenPalette.InkSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = localNameValue,
                            onValueChange = { localNameValue = it.take(20); localNameSaved = null },
                            label = { Text("本机称呼") },
                            placeholder = { Text("例如：林姐") },
                            singleLine = true,
                            modifier = Modifier.weight(1f).testTag("local_mine_name_field")
                        )
                        OutlinedButton(
                            onClick = {
                                store.setLocalDisplayName(null, localNameValue)
                                val updated = store.load(null)
                                localNameValue = updated.localDisplayName
                                onChanged(updated)
                                localNameSaved = "已保存，仅用于此后离线新单"
                            },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("local_mine_name_save")
                        ) { Text("保存") }
                    }
                    localNameSaved?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = CanteenPalette.Success, modifier = Modifier.testTag("local_mine_name_message"))
                    }
                }
            } else {
                Text(
                    "已登录：新单署名自动使用账号名，本机称呼不会覆盖账号或旧单。退出登录后可在本机称呼中修改离线称呼。",
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.InkSecondary,
                    modifier = Modifier.testTag("local_name_logged_note")
                )
            }
        }
        SectionCard(title = "默认偏好") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "新采购默认单位：${PurchaseCalculator.displayUnit(commonData.defaultUnit)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.InkSecondary
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PROFILE_UNITS.forEach { unit ->
                        FilterChip(
                            selected = PurchaseCalculator.displayUnit(commonData.defaultUnit) == unit,
                            onClick = {
                                store.setDefaultUnit(ownerUsername, unit)
                                itemUnit = unit
                                onChanged(store.load(ownerUsername))
                            },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("default_unit_$unit"),
                            label = { Text(unit, fontSize = 13.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = CanteenPalette.PrimarySoft,
                                selectedLabelColor = CanteenPalette.PrimaryDark
                            )
                        )
                    }
                }
                Text(
                    "默认付款方式：${commonData.defaultPayment}",
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.InkSecondary
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PROFILE_PAYMENTS.forEach { payment ->
                        FilterChip(
                            selected = commonData.defaultPayment == payment,
                            onClick = {
                                store.setDefaultPayment(ownerUsername, payment)
                                onChanged(store.load(ownerUsername))
                            },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("default_payment_$payment"),
                            label = { Text(payment, fontSize = 13.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = CanteenPalette.PrimarySoft,
                                selectedLabelColor = CanteenPalette.PrimaryDark
                            )
                        )
                    }
                }
            }
        }

        SectionCard(title = "常用物品（${commonData.items.size}）") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "按账号隔离保存；停用物品不会出现在记采购快捷项中，旧单单位只保留可读。",
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.InkSecondary
                )
                commonData.items.sortedWith(compareBy<CommonItem> { it.sortOrder }.thenByDescending { it.usageCount })
                    .forEachIndexed { index, item ->
                        Surface(
                            modifier = Modifier.fillMaxWidth().testTag("common_item_${item.name}"),
                            shape = RoundedCornerShape(12.dp),
                            color = if (item.enabled) CanteenPalette.Canvas else CanteenPalette.WarningBg
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "${item.name} · ${item.category} · ${PurchaseCalculator.displayUnit(item.unit)}",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = CanteenPalette.Ink,
                                        modifier = Modifier.weight(1f)
                                    )
                                    StatusPill(
                                        if (item.enabled) "启用 · 用过 ${item.usageCount} 次" else "已停用",
                                        if (item.enabled) PillTone.Green else PillTone.Amber
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    TextButton(
                                        onClick = {
                                            editingItemName = item.name
                                            itemName = item.name
                                            itemCategory = item.category
                                            itemUnit = PurchaseCalculator.displayUnit(item.unit)
                                            itemFormError = null
                                            showItemForm = true
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("common_item_edit_${item.name}")
                                    ) { Text("编辑") }
                                    TextButton(
                                        onClick = {
                                            store.setItemEnabled(ownerUsername, item.name, !item.enabled)
                                            onChanged(store.load(ownerUsername))
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("common_item_toggle_${item.name}")
                                    ) { Text(if (item.enabled) "停用" else "启用") }
                                    TextButton(
                                        onClick = {
                                            store.moveItem(ownerUsername, item.name, -1)
                                            onChanged(store.load(ownerUsername))
                                        },
                                        enabled = index > 0,
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("common_item_up_${item.name}")
                                    ) { Text("上移") }
                                    TextButton(
                                        onClick = {
                                            store.moveItem(ownerUsername, item.name, 1)
                                            onChanged(store.load(ownerUsername))
                                        },
                                        enabled = index < commonData.items.size - 1,
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("common_item_down_${item.name}")
                                    ) { Text("下移") }
                                }
                            }
                        }
                    }
                OutlinedButton(
                    onClick = {
                        if (showItemForm && editingItemName == null) {
                            resetItemForm()
                        } else {
                            resetItemForm()
                            showItemForm = true
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("common_item_add_toggle")
                ) { Text(if (showItemForm && editingItemName == null) "收起添加" else "＋ 添加常用物品") }
                if (showItemForm) {
                    Surface(shape = RoundedCornerShape(12.dp), color = CanteenPalette.PrimarySoft) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                if (editingItemName == null) "添加常用物品" else "编辑常用物品：$editingItemName",
                                style = MaterialTheme.typography.labelLarge,
                                color = CanteenPalette.PrimaryDark
                            )
                            OutlinedTextField(
                                value = itemName,
                                onValueChange = { itemName = it },
                                label = { Text("物品名称 *") },
                                singleLine = true,
                                enabled = editingItemName == null,
                                modifier = Modifier.fillMaxWidth().testTag("common_item_name")
                            )
                            val categoryOptions = (ItemCategories.BUILTIN_CATEGORIES + commonData.customCategories).distinct()
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("common_item_category"),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                categoryOptions.forEach { cat ->
                                    FilterChip(
                                        selected = itemCategory == cat,
                                        onClick = { itemCategory = cat; showNewCategory = false },
                                        modifier = Modifier.heightIn(min = 40.dp).testTag("common_item_category_$cat"),
                                        label = { Text(cat, fontSize = 13.sp) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = CanteenPalette.PrimarySoft,
                                            selectedLabelColor = CanteenPalette.PrimaryDark
                                        )
                                    )
                                }
                                TextButton(onClick = { showNewCategory = !showNewCategory }) { Text("＋ 新分类") }
                            }
                            if (showNewCategory) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = newCategoryName,
                                        onValueChange = { newCategoryName = it },
                                        label = { Text("新分类名称") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f).testTag("common_item_category_new")
                                    )
                                    OutlinedButton(onClick = {
                                        val cat = ItemCategories.normalizeCategory(newCategoryName)
                                        if (cat != ItemCategories.OTHER) {
                                            itemCategory = cat
                                            showNewCategory = false
                                            newCategoryName = ""
                                        }
                                    }) { Text("添加") }
                                }
                            }
                            OutlinedTextField(
                                value = itemUnit,
                                onValueChange = { itemUnit = it },
                                label = { Text("默认单位 *（斤/个/箱/桶/袋/件/瓶/升或自定义）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("common_item_unit")
                            )
                            itemFormError?.let { Text(it, color = CanteenPalette.Danger, fontSize = 12.sp) }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { resetItemForm() },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("common_item_cancel")
                                ) { Text("取消") }
                                androidx.compose.material3.Button(
                                    onClick = {
                                        val name = itemName.trim()
                                        val unit = PurchaseCalculator.displayUnit(PurchaseCalculator.normalizeNewUnitInput(itemUnit))
                                        if (name.isEmpty()) {
                                            itemFormError = "请填写物品名称"
                                        } else if (unit.isEmpty()) {
                                            itemFormError = "请填写默认单位"
                                        } else if (PurchaseCalculator.isLegacyOnlyUnit(unit)) {
                                            itemFormError = "新采购不再使用“公斤/千克/克”等旧单位，请改用斤、个、箱、桶、袋、件、瓶、升或自定义单位"
                                        } else if (unit.length > 8) {
                                            itemFormError = "单位名称不能超过 8 个字"
                                        } else {
                                            val old = commonData.items.firstOrNull { it.name == (editingItemName ?: name) }
                                            store.upsertItem(
                                                ownerUsername,
                                                CommonItem(
                                                    name = editingItemName ?: name,
                                                    category = ItemCategories.normalizeCategory(itemCategory),
                                                    unit = unit,
                                                    usageCount = old?.usageCount ?: 0,
                                                    enabled = old?.enabled ?: true,
                                                    sortOrder = old?.sortOrder ?: (commonData.items.maxOfOrNull { it.sortOrder } ?: -1) + 1
                                                )
                                            )
                                            onChanged(store.load(ownerUsername))
                                            resetItemForm()
                                        }
                                    },
                                    modifier = Modifier.weight(1.3f).heightIn(min = 48.dp).testTag("common_item_save")
                                ) { Text("保存") }
                            }
                        }
                    }
                }
            }
        }

        SectionCard(title = "常用商家（${commonData.merchants.size}）") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "常用商家按使用次数排在记采购顶部，可直接点选带出商家名。",
                    style = MaterialTheme.typography.bodySmall,
                    color = CanteenPalette.InkSecondary
                )
                commonData.recentMerchants.forEach { merchant ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().testTag("common_merchant_${merchant.name}"),
                        shape = RoundedCornerShape(12.dp),
                        color = CanteenPalette.Canvas
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    merchant.name,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = CanteenPalette.Ink
                                )
                                val detail = listOf(merchant.contact, merchant.note).filter { it.isNotBlank() }.joinToString(" · ")
                                Text(
                                    (if (detail.isBlank()) "" else "$detail · ") + "用过 ${merchant.usageCount} 次",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CanteenPalette.InkSecondary
                                )
                            }
                            TextButton(
                                onClick = {
                                    editingMerchantName = merchant.name
                                    merchantName = merchant.name
                                    merchantContact = merchant.contact
                                    merchantNote = merchant.note
                                    merchantFormError = null
                                    showMerchantForm = true
                                },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("common_merchant_edit_${merchant.name}")
                            ) { Text("编辑") }
                        }
                    }
                }
                OutlinedButton(
                    onClick = {
                        if (showMerchantForm && editingMerchantName == null) {
                            resetMerchantForm()
                        } else {
                            resetMerchantForm()
                            showMerchantForm = true
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("common_merchant_add_toggle")
                ) { Text(if (showMerchantForm && editingMerchantName == null) "收起添加" else "＋ 添加常用商家") }
                if (showMerchantForm) {
                    Surface(shape = RoundedCornerShape(12.dp), color = CanteenPalette.PrimarySoft) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                if (editingMerchantName == null) "添加常用商家" else "编辑常用商家：$editingMerchantName",
                                style = MaterialTheme.typography.labelLarge,
                                color = CanteenPalette.PrimaryDark
                            )
                            OutlinedTextField(
                                value = merchantName,
                                onValueChange = { merchantName = it },
                                label = { Text("商家名称 *") },
                                singleLine = true,
                                enabled = editingMerchantName == null,
                                modifier = Modifier.fillMaxWidth().testTag("common_merchant_name")
                            )
                            OutlinedTextField(
                                value = merchantContact,
                                onValueChange = { merchantContact = it },
                                label = { Text("联系人/电话（可选）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("common_merchant_contact")
                            )
                            OutlinedTextField(
                                value = merchantNote,
                                onValueChange = { merchantNote = it },
                                label = { Text("备注（可选）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("common_merchant_note")
                            )
                            merchantFormError?.let { Text(it, color = CanteenPalette.Danger, fontSize = 12.sp) }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { resetMerchantForm() },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("common_merchant_cancel")
                                ) { Text("取消") }
                                androidx.compose.material3.Button(
                                    onClick = {
                                        val name = merchantName.trim()
                                        if (name.isEmpty()) {
                                            merchantFormError = "请填写商家名称"
                                        } else {
                                            val old = commonData.merchants.firstOrNull { it.name == (editingMerchantName ?: name) }
                                            store.upsertMerchant(
                                                ownerUsername,
                                                CommonMerchant(
                                                    name = editingMerchantName ?: name,
                                                    contact = merchantContact.trim(),
                                                    note = merchantNote.trim(),
                                                    usageCount = old?.usageCount ?: 0,
                                                    sortOrder = old?.sortOrder ?: ((commonData.merchants.maxOfOrNull { it.sortOrder } ?: -1) + 1)
                                                )
                                            )
                                            onChanged(store.load(ownerUsername))
                                            resetMerchantForm()
                                        }
                                    },
                                    modifier = Modifier.weight(1.3f).heightIn(min = 48.dp).testTag("common_merchant_save")
                                ) { Text("保存") }
                            }
                        }
                    }
                }
            }
        }

        if (onOpenRecords != null) {
            OutlinedButton(
                onClick = onOpenRecords,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("mine_open_records")
            ) { Text("查看我的采购记录") }
        }
    }
}