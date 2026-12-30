package com.canteen.purchase.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun PurchaseFormPage(
    onDismissRequest: () -> Unit,
    grouped: Boolean = false,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit
) {
    androidx.activity.compose.BackHandler(onBack = onDismissRequest)
    Box(Modifier.fillMaxSize()) {
        Surface(Modifier.fillMaxSize(), color = CanteenPalette.Canvas) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    IconButton(onClick = onDismissRequest) {
                        Icon(androidx.compose.ui.res.painterResource(com.canteen.purchase.R.drawable.ic_back), "返回", tint = CanteenPalette.Primary)
                    }
                    ProvideTextStyle(MaterialTheme.typography.titleLarge, title)
                }
                Box(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    if (grouped) text() else SectionCard { text() }
                }
                Surface(color = CanteenPalette.Surface) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.weight(1f), propagateMinConstraints = true) { dismissButton() }
                        Box(Modifier.weight(2f)) { confirmButton() }
                    }
                }
            }
        }
    }
}
