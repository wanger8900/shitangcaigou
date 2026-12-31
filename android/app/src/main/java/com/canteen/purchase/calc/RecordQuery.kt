package com.canteen.purchase.calc

import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/**
 * R8 记录/待办跨年目录的纯 Kotlin 查询与聚合层（可 JVM 单测，不依赖 Android/Room）。
 *
 * 口径：
 * - 分组基准为「生效采购日」北京时间（周一至周日）；草稿、作废单不计入实付与条数统计。
 * - 金额按单去重：同一正式单在任意分组下只计一次 `paid`；条数按物品行统计。
 * - 年/月/周/日/条目五段；跨月周在「月」视图按当月日期拆分，在「周」视图仍按完整自然周。
 * - 搜索命中品名、商家或单号；筛选结果只统计命中单/命中行，不把整日金额标作命中金额。
 */
enum class RecordLevel(val label: String) {
    YEAR("年"), MONTH("月"), WEEK("周"), DAY("日"), ENTRY("条目");

    companion object {
        fun fromName(name: String): RecordLevel = entries.firstOrNull { it.name == name } ?: DAY
    }
}

data class RecordLine(
    val lineNo: Int,
    val name: String,
    val qty: String = "",
    val unit: String = "",
    val price: String = "",
    val subtotal: String = ""
)

data class RecordOrder(
    val orderNo: String,
    val merchant: String,
    /** 生效采购时间（ISO，可带偏移量）；分组统一按北京时间取日期。 */
    val effectivePurchasedAt: String,
    val paid: String,
    val isDraft: Boolean,
    val voided: Boolean,
    val lines: List<RecordLine>
) {
    /** 草稿/作废不进入实付与条数统计；条目视图另行保留草稿续填入口。 */
    val countable: Boolean get() = !isDraft && !voided
}

data class RecordBucket(
    val key: String,
    val label: String,
    val startDate: String,
    val endDate: String,
    val orderCount: Int,
    val lineCount: Int,
    val paid: BigDecimal,
    val orderNos: List<String>
)

/** 条目层拍平后的单个物品行（同单多件每行一条）。 */
data class RecordEntryLine(
    val orderNo: String,
    val lineNo: Int?,
    val name: String,
    val merchant: String,
    val qty: String,
    val unit: String,
    val price: String,
    val subtotal: String,
    val dateKey: String,
    val isDraft: Boolean,
    val voided: Boolean
)

/**
 * 目录导航光标（纯状态，可 JVM 测试）。
 * level 当前段；year/monthKey/weekStart/selectedDate 为下钻锚点，未选中时为空串。
 */
data class RecordNav(
    val level: RecordLevel = RecordLevel.DAY,
    val year: String = "",
    val monthKey: String = "",
    val weekStart: String = "",
    val selectedDate: String = ""
)

object RecordQuery {

    private val MONTH_DAY = DateTimeFormatterCompat("M月d日")
    private val YEAR_MONTH = DateTimeFormatterCompat("yyyy年M月")
    private val FULL_DATE = DateTimeFormatterCompat("yyyy年M月d日")

    /** 解析北京时间日期键 yyyy-MM-dd；无法解析返回 null（不阻塞其它有效单）。 */
    fun dateKeyOf(iso: String): String? = TimeUtils.dateKey(iso, TimeUtils.BEIJING_ZONE).takeIf {
        it.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$"))
    }

    private fun parseDate(iso: String): LocalDate? = runCatching {
        val key = dateKeyOf(iso) ?: return null
        LocalDate.parse(key)
    }.getOrNull()

    private fun weekStartOf(date: LocalDate): LocalDate =
        date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    fun matches(order: RecordOrder, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        if (order.orderNo.contains(q, ignoreCase = true)) return true
        if (order.merchant.contains(q, ignoreCase = true)) return true
        return order.lines.any { it.name.contains(q, ignoreCase = true) }
    }

    /** 保留日期范围与搜索命中；日期范围用生效采购日闭区间。 */
    fun filter(
        orders: List<RecordOrder>,
        query: String,
        startDate: String = "",
        endDate: String = ""
    ): List<RecordOrder> {
        val valid = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        return orders.filter { order ->
            if (!matches(order, query)) return@filter false
            val date = dateKeyOf(order.effectivePurchasedAt) ?: return@filter false
            val startOk = startDate.isBlank() || !valid.matches(startDate) || date >= startDate.trim()
            val endOk = endDate.isBlank() || !valid.matches(endDate) || date <= endDate.trim()
            startOk && endOk
        }
    }

    /** 按所选层级聚合；entry 层级返回每个命中单一条，不做上层汇总。 */
    fun group(orders: List<RecordOrder>, level: RecordLevel): List<RecordBucket> {
        if (level == RecordLevel.ENTRY) {
            return orders.map { order ->
                val date = parseDate(order.effectivePurchasedAt)
                RecordBucket(
                    key = order.orderNo,
                    label = order.lines.firstOrNull()?.name?.ifBlank { "未填品名" } ?: "未填品名",
                    startDate = date?.toString().orEmpty(),
                    endDate = date?.toString().orEmpty(),
                    orderCount = if (order.countable) 1 else 0,
                    lineCount = order.lines.size,
                    paid = if (order.countable) parseMoney(order.paid) else BigDecimal.ZERO,
                    orderNos = listOf(order.orderNo)
                )
            }
        }

        val grouped = orders.groupBy { order -> bucketKey(order, level) }
        return grouped.map { (key, list) ->
            val countable = list.filter { it.countable }
            val start = list.minOfOrNull { parseDate(it.effectivePurchasedAt)?.toString() ?: "" } ?: ""
            val end = list.maxOfOrNull { parseDate(it.effectivePurchasedAt)?.toString() ?: "" } ?: ""
            RecordBucket(
                key = key,
                label = labelFor(key, level),
                startDate = start,
                endDate = end,
                orderCount = countable.size,
                lineCount = countable.sumOf { it.lines.size },
                paid = countable.mapNotNull { parseMoney(it.paid) }.fold(BigDecimal.ZERO) { a, b -> a.add(b) },
                orderNos = list.map { it.orderNo }
            )
        }.sortedWith(compareByDescending { it.key })
    }

    private fun bucketKey(order: RecordOrder, level: RecordLevel): String {
        val date = parseDate(order.effectivePurchasedAt) ?: return order.orderNo
        return when (level) {
            RecordLevel.YEAR -> date.year.toString()
            RecordLevel.MONTH -> date.toString().take(7)
            RecordLevel.WEEK -> weekStartOf(date).toString()
            RecordLevel.DAY -> date.toString()
            RecordLevel.ENTRY -> order.orderNo
        }
    }

    private fun labelFor(key: String, level: RecordLevel): String = when (level) {
        RecordLevel.YEAR -> "${key}年"
        RecordLevel.MONTH -> runCatching { LocalDate.parse("$key-01").formatCompat(YEAR_MONTH) }.getOrDefault(key)
        RecordLevel.WEEK -> runCatching {
            val start = LocalDate.parse(key)
            val end = start.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
            if (start.year == end.year) {
                "${start.formatCompat(MONTH_DAY)}–${end.formatCompat(MONTH_DAY)}"
            } else {
                "${start.formatCompat(FULL_DATE)}–${end.formatCompat(FULL_DATE)}"
            }
        }.getOrDefault(key)
        RecordLevel.DAY -> runCatching { LocalDate.parse(key).formatCompat(MONTH_DAY) }.getOrDefault(key)
        RecordLevel.ENTRY -> key
    }

    private fun parseMoney(raw: String): BigDecimal =
        runCatching { PurchaseCalculator.roundMoney(raw.trim().toBigDecimal()) }.getOrNull() ?: BigDecimal.ZERO

    /** 轻量日期格式化，避免在纯逻辑层引入 Compose/Android 资源。 */
    private class DateTimeFormatterCompat(private val pattern: String) {
        fun format(date: LocalDate): String = when (pattern) {
            "M月d日" -> "${date.monthValue}月${date.dayOfMonth}日"
            "yyyy年M月" -> "${date.year}年${date.monthValue}月"
            "yyyy年M月d日" -> "${date.year}年${date.monthValue}月${date.dayOfMonth}日"
            else -> date.toString()
        }
    }

    private fun LocalDate.formatCompat(fmt: DateTimeFormatterCompat): String = fmt.format(this)

    /** 计算本周/本月实付口径，供汇总条复用；金额按单去重、草稿作废不计。 */
    fun paidByDate(orders: List<RecordOrder>, dateKey: String): BigDecimal =
        orders.filter { it.countable && dateKeyOf(it.effectivePurchasedAt) == dateKey }
            .mapNotNull { parseMoney(it.paid) }.fold(BigDecimal.ZERO) { a, b -> a.add(b) }

    fun paidByMonth(orders: List<RecordOrder>, monthKey: String): BigDecimal =
        orders.filter { it.countable && dateKeyOf(it.effectivePurchasedAt)?.startsWith(monthKey) == true }
            .mapNotNull { parseMoney(it.paid) }.fold(BigDecimal.ZERO) { a, b -> a.add(b) }

    // ------------------------------------------------------------------ //
    // 目录导航 reducer（纯函数，可 JVM 单测）

    /** 回到今天：默认日视图，锚定今天，周/月/年一并落到今天所在区间。 */
    fun backToToday(todayKey: String): RecordNav {
        val date = LocalDate.parse(todayKey)
        return RecordNav(
            level = RecordLevel.DAY,
            year = date.year.toString(),
            monthKey = date.toString().take(7),
            weekStart = weekStartOf(date).toString(),
            selectedDate = todayKey
        )
    }

    /** 切换到指定段；保留已有锚点，空锚点由调用方按今天补齐。 */
    fun switchLevel(nav: RecordNav, level: RecordLevel): RecordNav = nav.copy(level = level)

    /** 点按上层分组卡片下钻：按目标段写入对应锚点，并清掉更下级的旧锚点，避免残留把列表缩成一个桶。 */
    fun drill(nav: RecordNav, target: RecordLevel, key: String): RecordNav = when (target) {
        RecordLevel.MONTH -> nav.copy(
            level = RecordLevel.MONTH, year = key.take(4), monthKey = "", weekStart = "", selectedDate = ""
        )
        RecordLevel.WEEK -> nav.copy(
            level = RecordLevel.WEEK, monthKey = key.take(7), year = key.take(4), weekStart = "", selectedDate = ""
        )
        RecordLevel.DAY -> nav.copy(
            level = RecordLevel.DAY,
            weekStart = parseDate(key)?.let { weekStartOf(it).toString() } ?: nav.weekStart,
            selectedDate = ""
        )
        RecordLevel.ENTRY -> nav.copy(level = RecordLevel.ENTRY, selectedDate = key)
        RecordLevel.YEAR -> nav.copy(level = RecordLevel.YEAR, year = key, monthKey = "", weekStart = "", selectedDate = "")
    }

    /** 标题跳年月：直接进入该月的周列表。 */
    fun jumpToMonth(nav: RecordNav, year: String, monthKey: String): RecordNav = nav.copy(
        level = RecordLevel.WEEK, year = year, monthKey = monthKey, weekStart = "", selectedDate = ""
    )

    /**
     * 按当前列表层级在父周期上前/后翻：年列表翻年、月列表翻年、周列表翻月、日列表翻周、条目翻日。
     * delta 为 -1（上一期）/ +1（下一期）；边界不跨出今天之后由 UI 决定。
     */
    fun shift(nav: RecordNav, delta: Int, todayKey: String): RecordNav {
        fun parse(key: String, fallback: LocalDate): LocalDate =
            runCatching { LocalDate.parse(key) }.getOrDefault(fallback)
        return when (nav.level) {
            RecordLevel.YEAR -> {
                val base = parse(nav.year, LocalDate.parse(todayKey))
                val next = base.withYear(base.year + delta)
                nav.copy(year = next.year.toString())
            }
            RecordLevel.MONTH -> {
                val base = parse(nav.year + "-01-01", LocalDate.parse(todayKey))
                val next = base.withYear(base.year + delta)
                nav.copy(year = next.year.toString(), monthKey = "", weekStart = "", selectedDate = "")
            }
            RecordLevel.WEEK -> {
                val base = parse(nav.monthKey + "-01", LocalDate.parse(todayKey))
                val next = base.plusMonths(delta.toLong())
                nav.copy(monthKey = next.toString().take(7), year = next.year.toString(), weekStart = "", selectedDate = "")
            }
            RecordLevel.DAY -> {
                val base = parse(nav.weekStart, LocalDate.parse(todayKey))
                val next = base.plusWeeks(delta.toLong())
                val monday = weekStartOf(next)
                nav.copy(weekStart = monday.toString(), monthKey = monday.toString().take(7), selectedDate = "")
            }
            RecordLevel.ENTRY -> {
                val base = parse(nav.selectedDate, LocalDate.parse(todayKey))
                val next = base.plusDays(delta.toLong())
                nav.copy(selectedDate = next.toString())
            }
        }
    }

    /** 当前列表层级对应的父周期起止（含两端）；YEAR 无父区间返回 null。 */
    fun parentRange(nav: RecordNav): Pair<String, String>? = when (nav.level) {
        RecordLevel.YEAR -> null
        RecordLevel.MONTH -> if (nav.year.isBlank()) null else "$nav.year-01-01" to "$nav.year-12-31"
        RecordLevel.WEEK -> if (nav.monthKey.isBlank()) null else {
            val m = runCatching { LocalDate.parse("${nav.monthKey}-01") }.getOrNull() ?: return null
            m.toString() to m.plusMonths(1).minusDays(1).toString()
        }
        RecordLevel.DAY -> if (nav.weekStart.isBlank()) null else {
            val w = runCatching { LocalDate.parse(nav.weekStart) }.getOrNull() ?: return null
            w.toString() to w.plusDays(6).toString()
        }
        RecordLevel.ENTRY -> if (nav.selectedDate.isBlank()) null else nav.selectedDate to nav.selectedDate
    }

    private fun dateOf(order: RecordOrder): LocalDate? = parseDate(order.effectivePurchasedAt)

    private fun filterByYear(orders: List<RecordOrder>, year: String): List<RecordOrder> =
        if (year.isBlank()) orders else orders.filter { dateOf(it)?.year.toString() == year }

    private fun filterByMonth(orders: List<RecordOrder>, monthKey: String): List<RecordOrder> =
        if (monthKey.isBlank()) orders else orders.filter { dateOf(it)?.toString()?.take(7) == monthKey }

    private fun filterByWeek(orders: List<RecordOrder>, weekStart: String): List<RecordOrder> {
        if (weekStart.isBlank()) return orders
        return orders.filter { dateOf(it)?.let { weekStartOf(it).toString() } == weekStart }
    }

    private fun filterByDate(orders: List<RecordOrder>, dateKey: String): List<RecordOrder> =
        if (dateKey.isBlank()) orders else orders.filter { dateOf(it)?.toString() == dateKey }

    /**
     * 按「父区间列子桶」返回当前层级可见分组：
     * 年→全部年份；月→选中年的各月；周→选中月内各周（跨月周只聚合本月日期，桶 key 仍是周一）；
     * 日→选中周内有数据的日期；条目层不在此出桶（见 [entryOrders]）。
     */
    fun children(orders: List<RecordOrder>, nav: RecordNav): List<RecordBucket> = when (nav.level) {
        RecordLevel.YEAR -> group(orders, RecordLevel.YEAR)
        RecordLevel.MONTH -> group(filterByYear(orders, nav.year), RecordLevel.MONTH)
        RecordLevel.WEEK -> group(filterByMonth(orders, nav.monthKey), RecordLevel.WEEK)
        RecordLevel.DAY -> group(filterByWeek(orders, nav.weekStart), RecordLevel.DAY)
        RecordLevel.ENTRY -> emptyList()
    }

    /** 条目层可见订单：仅选定一天；未选定则返回全部（由 UI 限定当前区间）。 */
    fun entryOrders(orders: List<RecordOrder>, nav: RecordNav): List<RecordOrder> =
        if (nav.level == RecordLevel.ENTRY) filterByDate(orders, nav.selectedDate) else orders

    // ------------------------------------------------------------------ //
    // 条目层拍平

    /** 把命中单按物品行拍平：同单多件每行一条；无明细草稿单保留一条续填入口。 */
    fun flattenEntries(orders: List<RecordOrder>): List<RecordEntryLine> = orders.flatMap { order ->
        val dateKey = dateKeyOf(order.effectivePurchasedAt) ?: return@flatMap emptyList()
        if (order.lines.isEmpty()) {
            listOf(
                RecordEntryLine(
                    orderNo = order.orderNo,
                    lineNo = null,
                    name = if (order.isDraft) "待续草稿" else "未填品名",
                    merchant = order.merchant.ifBlank { "未指定来源" },
                    qty = "", unit = "", price = "", subtotal = "—",
                    dateKey = dateKey, isDraft = order.isDraft, voided = order.voided
                )
            )
        } else {
            order.lines.map { line ->
                RecordEntryLine(
                    orderNo = order.orderNo,
                    lineNo = line.lineNo,
                    name = line.name.ifBlank { "未填品名" },
                    merchant = order.merchant.ifBlank { "未指定来源" },
                    qty = line.qty, unit = line.unit, price = line.price,
                    subtotal = line.subtotal.ifBlank { "—" },
                    dateKey = dateKey, isDraft = order.isDraft, voided = order.voided
                )
            }
        }
    }

    /** 跨月周在给定月份内的起止日期（无则空串）；用于月视图只标月内日期。 */
    fun weekMonthRange(weekStart: String, monthKey: String): Pair<String, String> {
        val start = runCatching { LocalDate.parse(weekStart) }.getOrNull() ?: return "" to ""
        val end = start.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
        val monthStart = runCatching { LocalDate.parse("$monthKey-01") }.getOrNull() ?: return "" to ""
        val monthEnd = monthStart.plusMonths(1).minusDays(1)
        val lo = if (start.isBefore(monthStart)) monthStart else start
        val hi = if (end.isAfter(monthEnd)) monthEnd else end
        if (lo.isAfter(hi)) return "" to ""
        return lo.toString() to hi.toString()
    }
}
