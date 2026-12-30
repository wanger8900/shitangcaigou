package com.canteen.purchase.ui

import android.app.TimePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.canteen.purchase.calc.TimeUtils
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

/**
 * 采购时间选择器：北京时间日历 + 时分选择 + 现在/昨天同一时刻。
 * 取消不改原值；未来日期/时刻不可确认；选日期保留当前时分。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PurchaseTimePickerDialog(
    initialInput: String,
    onApply: (String) -> Unit,
    onDismiss: () -> Unit,
    title: String = "采购时间",
    testTagPrefix: String = "purchased_time"
) {
    val context = LocalContext.current
    val initial = remember {
        TimeUtils.parseToLocal(initialInput, TimeUtils.BEIJING_ZONE)
            ?: TimeUtils.nowLocal(TimeUtils.BEIJING_ZONE)
    }
    var selectedDate by remember { mutableStateOf(initial.toLocalDate()) }
    var pendingTime by remember { mutableStateOf(initial.toLocalTime().withSecond(0).withNano(0)) }
    var pickerVersion by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    val today = remember { TimeUtils.nowLocal(TimeUtils.BEIJING_ZONE).toLocalDate() }

    fun setDateFromPicker(millis: Long?) {
        if (millis == null) return
        selectedDate = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    text = "当前选择：${selectedDate.year}年${selectedDate.monthValue}月${selectedDate.dayOfMonth}日 " +
                        "%02d:%02d".format(pendingTime.hour, pendingTime.minute) + "（北京时间）",
                    style = MaterialTheme.typography.bodyMedium,
                    color = CanteenPalette.Primary,
                    modifier = Modifier.testTag("${testTagPrefix}_selection")
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            val now = TimeUtils.nowLocal(TimeUtils.BEIJING_ZONE)
                            selectedDate = now.toLocalDate()
                            pendingTime = now.toLocalTime().withSecond(0).withNano(0)
                            pickerVersion += 1
                            error = null
                        },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("${testTagPrefix}_now")
                    ) { Text("现在") }
                    OutlinedButton(
                        onClick = {
                            selectedDate = TimeUtils.nowLocal(TimeUtils.BEIJING_ZONE).toLocalDate().minusDays(1)
                            pickerVersion += 1
                            error = null
                        },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("${testTagPrefix}_yesterday")
                    ) { Text("昨天") }
                    OutlinedButton(
                        onClick = {
                            TimePickerDialog(
                                context,
                                { _, hour, minute ->
                                    pendingTime = LocalTime.of(hour, minute)
                                    error = null
                                },
                                pendingTime.hour,
                                pendingTime.minute,
                                true
                            ).show()
                        },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("${testTagPrefix}_time")
                    ) { Text("选择时分") }
                }
                key(pickerVersion) {
                    val state = rememberDatePickerState(
                        initialSelectedDateMillis = selectedDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
                        selectableDates = object : SelectableDates {
                            override fun isSelectableDate(utcTimeMillis: Long): Boolean {
                                val date = Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate()
                                return !date.isAfter(today)
                            }
                        }
                    )
                    LaunchedEffect(state.selectedDateMillis) {
                        setDateFromPicker(state.selectedDateMillis)
                    }
                    DatePicker(
                        state = state,
                        showModeToggle = false,
                        title = null,
                        headline = null
                    )
                }
                error?.let {
                    Text(
                        it,
                        color = CanteenPalette.Danger,
                        fontSize = 13.sp,
                        modifier = Modifier.testTag("${testTagPrefix}_error")
                    )
                }
                Spacer(Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("${testTagPrefix}_cancel")
                    ) { Text("取消") }
                    TextButton(
                        onClick = {
                            val now = TimeUtils.nowLocal(TimeUtils.BEIJING_ZONE)
                            val candidate = selectedDate.atTime(pendingTime).withSecond(0).withNano(0)
                            if (candidate.toLocalDate().isAfter(now.toLocalDate()) || candidate.isAfter(now)) {
                                error = "采购时间不能晚于当前北京时间"
                            } else {
                                onApply(TimeUtils.localDateTimeToInput(candidate))
                                onDismiss()
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("${testTagPrefix}_done")
                    ) { Text("完成") }
                }
            }
        }
    }
}