package com.canteen.purchase.calc

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** 采购时间与展示时间的统一处理。 */
object TimeUtils {
    private val INPUT_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private val INPUT_SECONDS_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val DISPLAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private val DISPLAY_SECONDS_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun nowInputText(zone: ZoneId = BEIJING_ZONE): String =
        OffsetDateTime.now(zone).format(INPUT_FORMAT)

    fun nowIso(zone: ZoneId = ZoneId.systemDefault()): String =
        OffsetDateTime.now(zone).withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    /**
     * 接受 "yyyy-MM-dd HH:mm"（按设备时区补偏移量）或带偏移量的 ISO 时间字符串。
     */
    fun normalizePurchasedAt(text: String, zone: ZoneId = BEIJING_ZONE): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            throw PurchaseValidationException("采购时间不能为空")
        }
        try {
            return OffsetDateTime.parse(trimmed).withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        } catch (_: DateTimeParseException) {
            // 继续尝试本地时间输入
        }
        val local = try {
            LocalDateTime.parse(trimmed, INPUT_FORMAT)
        } catch (_: DateTimeParseException) {
            try {
                LocalDateTime.parse(trimmed, INPUT_SECONDS_FORMAT)
            } catch (_: DateTimeParseException) {
                throw PurchaseValidationException("采购时间格式应为 yyyy-MM-dd HH:mm")
            }
        }
        return local.atZone(zone).toOffsetDateTime().withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }

    fun formatLocal(iso: String, withSeconds: Boolean = false, zone: ZoneId = ZoneId.systemDefault()): String {
        return try {
            val local = OffsetDateTime.parse(iso).atZoneSameInstant(zone)
            local.format(if (withSeconds) DISPLAY_SECONDS_FORMAT else DISPLAY_FORMAT)
        } catch (_: Exception) {
            iso
        }
    }

    fun dateKey(iso: String, zone: ZoneId = ZoneId.systemDefault()): String {
        return try {
            OffsetDateTime.parse(iso).atZoneSameInstant(zone).toLocalDate().toString()
        } catch (_: Exception) {
            iso
        }
    }

    // ---------- 第三阶段：按北京时间自然周（周一至周日）判断单据归属 ----------
    val BEIJING_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
    private val SHORT_BEIJING_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.CHINA)
    private val MONTH_DAY_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("M月d日", Locale.CHINA)

    /** 统一以北京时间展示为“12月26日 18:00”，不向界面暴露 UTC 原串。 */
    fun formatBeijingShort(iso: String?): String? {
        if (iso.isNullOrBlank()) return null
        return try {
            OffsetDateTime.parse(iso.trim()).atZoneSameInstant(BEIJING_ZONE).format(SHORT_BEIJING_FORMAT)
        } catch (_: Exception) {
            null
        }
    }

    /** 把 yyyy-MM-dd 的周起止日期展示为“12月21日”。 */
    fun formatMonthDay(date: String?): String? {
        if (date.isNullOrBlank()) return null
        return try {
            LocalDate.parse(date.trim()).format(MONTH_DAY_FORMAT)
        } catch (_: Exception) {
            null
        }
    }

    fun beijingWeekStartOfDate(date: LocalDate): String =
        date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toString()

    /** 采购时间按北京时间归周；无法解析返回 null（不阻塞其它有效单据）。 */
    fun beijingWeekStartOf(iso: String): String? {
        return try {
            val localDate = OffsetDateTime.parse(iso.trim())
                .atZoneSameInstant(BEIJING_ZONE)
                .toLocalDate()
            beijingWeekStartOfDate(localDate)
        } catch (_: Exception) {
            null
        }
    }

    fun currentBeijingWeekStart(): String =
        beijingWeekStartOfDate(LocalDate.now(BEIJING_ZONE))

    fun beijingWeekEnd(weekStart: String): String? {
        return try {
            LocalDate.parse(weekStart)
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
                .toString()
        } catch (_: Exception) {
            null
        }
    }

    // ---------- 采购录入改版：时间选择器、相对日期与未来校验 ----------
    fun parseToLocal(text: String, zone: ZoneId = BEIJING_ZONE): LocalDateTime? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        return try {
            OffsetDateTime.parse(trimmed).atZoneSameInstant(zone).toLocalDateTime().withSecond(0).withNano(0)
        } catch (_: Exception) {
            try {
                LocalDateTime.parse(trimmed, INPUT_FORMAT)
            } catch (_: Exception) {
                try {
                    LocalDateTime.parse(trimmed, INPUT_SECONDS_FORMAT).withSecond(0)
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    fun localDateTimeToInput(value: LocalDateTime): String = value.format(INPUT_FORMAT)

    fun localDateTimeToIso(value: LocalDateTime, zone: ZoneId = ZoneId.systemDefault()): String =
        value.atZone(zone).toOffsetDateTime().withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    fun nowLocal(zone: ZoneId = ZoneId.systemDefault()): LocalDateTime =
        OffsetDateTime.now(zone).toLocalDateTime().withSecond(0).withNano(0)

    /** 只允许选到当前分钟或更早；同一分钟视为“现在”。 */
    fun isFuture(text: String, now: LocalDateTime = nowLocal(BEIJING_ZONE)): Boolean {
        val value = parseToLocal(text, BEIJING_ZONE) ?: return false
        return value.withSecond(0).withNano(0).isAfter(now.withSecond(0).withNano(0))
    }

    fun isFutureIso(iso: String, now: OffsetDateTime = OffsetDateTime.now()): Boolean {
        return try {
            OffsetDateTime.parse(iso.trim()).withNano(0).isAfter(now.withNano(0))
        } catch (_: Exception) {
            false
        }
    }

    fun todayInput(zone: ZoneId = BEIJING_ZONE): String =
        localDateTimeToInput(OffsetDateTime.now(zone).toLocalDateTime().withSecond(0).withNano(0))

    fun yesterdaySameTimeInput(now: LocalDateTime = nowLocal(BEIJING_ZONE)): String =
        localDateTimeToInput(now.minusDays(1).withSecond(0).withNano(0))

    fun relativeDisplay(text: String, now: LocalDateTime = nowLocal(BEIJING_ZONE), zone: ZoneId = BEIJING_ZONE): String {
        val value = parseToLocal(text, zone) ?: return text
        val today = now.toLocalDate()
        return when (value.toLocalDate()) {
            today -> "今天 ${value.format(DateTimeFormatter.ofPattern("HH:mm"))}"
            today.minusDays(1) -> "昨天 ${value.format(DateTimeFormatter.ofPattern("HH:mm"))}"
            else -> {
                val pattern = if (value.year == today.year) "M月d日 HH:mm" else "yyyy年M月d日 HH:mm"
                value.format(DateTimeFormatter.ofPattern(pattern, Locale.CHINA))
            }
        }
    }

    fun relativeDisplayIso(iso: String, now: LocalDateTime = nowLocal(BEIJING_ZONE), zone: ZoneId = BEIJING_ZONE): String {
        return try {
            val local = OffsetDateTime.parse(iso.trim()).atZoneSameInstant(zone).toLocalDateTime()
            relativeDisplay(localDateTimeToInput(local), now, zone)
        } catch (_: Exception) {
            relativeDisplay(iso, now, zone)
        }
    }

    fun beijingNowIso(): String =
        OffsetDateTime.now(BEIJING_ZONE).withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    fun beijingWeekRangeLabel(weekStart: String?): String {
        if (weekStart.isNullOrBlank()) return "所属周待同步"
        val end = beijingWeekEnd(weekStart) ?: return weekStart
        return try {
            val startDate = LocalDate.parse(weekStart)
            val endDate = LocalDate.parse(end)
            "${startDate.monthValue}月${startDate.dayOfMonth}日–${endDate.monthValue}月${endDate.dayOfMonth}日所属周"
        } catch (_: Exception) {
            "$weekStart 至 $end"
        }
    }

    /** 采购日期不同时给出跨周补录提示；不改采购时间本身。 */
    fun weekAssignmentHint(selectedText: String, now: LocalDateTime = nowLocal(BEIJING_ZONE)): String? {
        val value = parseToLocal(selectedText, BEIJING_ZONE) ?: return null
        val currentStart = beijingWeekStartOfDate(now.toLocalDate())
        val selectedStart = beijingWeekStartOfDate(value.toLocalDate())
        if (currentStart == selectedStart) return null
        return "将记入 ${beijingWeekRangeLabel(selectedStart)}（${selectedStart} 至 ${beijingWeekEnd(selectedStart)}）"
    }
}