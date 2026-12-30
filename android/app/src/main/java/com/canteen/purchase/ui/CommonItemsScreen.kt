package com.canteen.purchase.ui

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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.canteen.purchase.CanteenApp
import com.canteen.purchase.data.CommonData
import com.canteen.purchase.data.PurchaseRepository
import com.canteen.purchase.sync.SyncManager
import kotlinx.coroutines.launch

/** 「我的」→ 常用物品独立二级页：点一行直接改名、默认单位、启停，无分类编辑。 */
@Composable
fun CommonItemsScreen(
    repository: PurchaseRepository,
    syncManager: SyncManager,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val store = (context.applicationContext as CanteenApp).commonData
    val scope = rememberCoroutineScope()
    val session by syncManager.session.collectAsState()
    val owner = session?.takeIf { it.role == "purchaser" }?.localOwner
    val readOnly = session?.role == "admin"
    var data by remember(owner) { mutableStateOf(store.load(owner)) }
    var query by remember { mutableStateOf("") }
    var editingOriginal by remember { mutableStateOf<String?>(null) }
    var editName by remember { mutableStateOf("") }
    var editUnit by remember { mutableStateOf("") }
    var editEnabled by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    val filtered = data.items
        .sortedWith(compareByDescending<com.canteen.purchase.data.CommonItem> { it.usageCount }.thenBy { it.sortOrder }.thenBy { it.name })
        .filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }
        .filter { !readOnly || it.enabled }

    AppScaffold(title = "常用物品", trailing = { Text("${filtered.size} 项", color = CanteenPalette.InkSecondary) }, subtitle = if (readOnly) "管理员只读" else "点一行修改名称、默认单位与启停", onBack = onBack) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(padding).testTag("common_items_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("查找常用物品") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("common_items_search")
                )
            }
            if (filtered.isEmpty()) {
                item {
                    SectionCard {
                        Text(
                            if (data.items.isEmpty()) "还没有常用物品，正式保存采购后会自动记入。" else "没有匹配的物品",
                            style = MaterialTheme.typography.bodyMedium,
                            color = CanteenPalette.InkSecondary,
                            modifier = Modifier.testTag("common_items_empty")
                        )
                        if (query.isNotBlank()) {
                            TextButton(onClick = { query = "" }, modifier = Modifier.testTag("common_items_clear_search")) { Text("清除筛选") }
                        }
                    }
                }
            }
            items(filtered, key = { it.name }) { item ->
                val editing = editingOriginal == item.name
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !readOnly && !editing) {
                        editingOriginal = item.name
                        editName = item.name
                        editUnit = item.unit
                        editEnabled = item.enabled
                        error = null
                    }.testTag("common_item_row_${item.name}"),
                    shape = RoundedCornerShape(14.dp),
                    color = CanteenPalette.Surface
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!editing) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(item.name, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), color = CanteenPalette.Ink)
                                Text("默认 ${item.unit}", style = MaterialTheme.typography.bodySmall, color = CanteenPalette.InkSecondary)
                                if (!item.enabled) StatusPill("已停用", PillTone.Gray)
                            }
                        } else {
                            OutlinedTextField(
                                value = editName,
                                onValueChange = { editName = it; error = null },
                                label = { Text("品名") },
                                singleLine = true,
                                isError = error != null,
                                modifier = Modifier.fillMaxWidth().testTag("common_item_name_field")
                            )
                            OutlinedTextField(
                                value = editUnit,
                                onValueChange = { editUnit = it; error = null },
                                label = { Text("默认单位") },
                                singleLine = true,
                                isError = error != null,
                                modifier = Modifier.fillMaxWidth().testTag("common_item_unit_field")
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("启用（录入时自动带单位）", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Switch(
                                    checked = editEnabled,
                                    onCheckedChange = { editEnabled = it },
                                    modifier = Modifier.testTag("common_item_enabled_toggle")
                                )
                            }
                            error?.let {
                                Text(it, color = CanteenPalette.Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("common_item_error"))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = {
                                        val err = store.modifyItem(owner, item.name, editName, editUnit, editEnabled)
                                        if (err != null) {
                                            error = err
                                        } else {
                                            data = store.load(owner)
                                            editingOriginal = null
                                            error = null
                                        }
                                    },
                                    enabled = !readOnly,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("common_item_save")
                                ) { Text("保存") }
                                OutlinedButton(
                                    onClick = { editingOriginal = null; error = null },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("common_item_cancel")
                                ) { Text("取消") }
                            }
                        }
                    }
                }
            }
        }
    }
}