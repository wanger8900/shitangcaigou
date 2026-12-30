package com.canteen.purchase.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.canteen.purchase.R

enum class PillTone { Green, Amber, Red, Gray, Purple }

@Composable
fun StatusPill(text: String, tone: PillTone, modifier: Modifier = Modifier) {
    val (background, foreground) = when (tone) {
        PillTone.Green -> CanteenPalette.SuccessBg to CanteenPalette.Success
        PillTone.Amber -> CanteenPalette.WarningBg to CanteenPalette.Warning
        PillTone.Red -> CanteenPalette.DangerBg to CanteenPalette.Danger
        PillTone.Gray -> Color(0xFFE7EBF1) to CanteenPalette.InkSecondary
        PillTone.Purple -> CanteenPalette.PrimarySoft to CanteenPalette.PrimaryDark
    }
    Surface(modifier = modifier, shape = RoundedCornerShape(50), color = background) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            color = foreground,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

fun displayStatusTone(displayStatus: String): PillTone = when (displayStatus) {
    "matched" -> PillTone.Green
    "short", "zero" -> PillTone.Red
    "over" -> PillTone.Amber
    "incomparable_unit" -> PillTone.Purple
    else -> PillTone.Gray
}

@Composable
fun OfflineBadge(modifier: Modifier = Modifier) {
    Surface(modifier = modifier, shape = RoundedCornerShape(50), color = CanteenPalette.WarningBg) {
        Text(
            text = "本地保存 · 待同步 · 未上传",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            color = CanteenPalette.Warning,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable () -> Unit
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(15.dp),
        colors = CardDefaults.cardColors(containerColor = CanteenPalette.Surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(contentPadding)) {
            if (title != null) {
                if (trailing == null) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = CanteenPalette.Ink,
                        modifier = Modifier.padding(bottom = 10.dp)
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            color = CanteenPalette.Ink,
                            modifier = Modifier.weight(1f)
                        )
                        trailing()
                    }
                }
            }
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChoiceChipRow(
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { option ->
            FilterChip(
                selected = selected == option,
                onClick = { onSelect(option) },
                modifier = Modifier.heightIn(min = 48.dp),
                label = { Text(option, style = MaterialTheme.typography.labelMedium) },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = CanteenPalette.Surface,
                    labelColor = CanteenPalette.Ink,
                    selectedContainerColor = CanteenPalette.PrimarySoft,
                    selectedLabelColor = CanteenPalette.PrimaryDark
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = selected == option,
                    borderColor = CanteenPalette.Line,
                    selectedBorderColor = CanteenPalette.Primary
                )
            )
        }
    }
}

@Composable
fun AppScaffold(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
    bottomBar: @Composable () -> Unit = {},
    /** 专用标题槽：非空时整块替换默认顶栏，供记采购首页等需要自定义头部的页面使用，不影响其它页。 */
    header: (@Composable () -> Unit)? = null,
    content: @Composable (PaddingValues) -> Unit
) {
    Scaffold(
        containerColor = CanteenPalette.Canvas,
        bottomBar = bottomBar,
        topBar = {
            if (header != null) {
                header()
            } else {
            Surface(color = CanteenPalette.Canvas, shadowElevation = 0.dp) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .padding(
                                start = if (onBack == null) 16.dp else 4.dp,
                                end = 16.dp,
                                top = 8.dp,
                                bottom = 8.dp
                            ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (onBack != null) {
                            IconButton(
                                onClick = onBack,
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_back),
                                    contentDescription = "返回",
                                    tint = CanteenPalette.Primary,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleLarge,
                                color = CanteenPalette.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (subtitle != null && (title == "我的" || subtitle.contains("只读"))) {
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CanteenPalette.InkSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (trailing != null) {
                            trailing()
                        }
                    }
                }
            }
            }
        },
        content = content
    )
}