package com.canteen.purchase.calc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/**
 * R8 跨年目录聚合/查询纯逻辑回归（隔离虚构数据，不访问 Room/网络）。
 * 覆盖：年/月/周/日/条目分组、金额按单去重、条数按物品行、草稿/作废不计、
 * 跨月周拆分、搜索命中口径与北京时间。
 */
class RecordQueryTest {

    private fun iso(dateText: String, hour: Int = 8, minute: Int = 30): String =
        TimeUtils.normalizePurchasedAt("$dateText ${String.format("%02d:%02d", hour, minute)}", TimeUtils.BEIJING_ZONE)

    private fun order(
        no: String,
        date: String,
        merchant: String = "青禾生鲜",
        paid: String = "18.00",
        draft: Boolean = false,
        voided: Boolean = false,
        lines: List<RecordLine> = listOf(RecordLine(1, "土豆", "18.00"))
    ) = RecordOrder(
        orderNo = no,
        merchant = merchant,
        effectivePurchasedAt = iso(date),
        paid = paid,
        isDraft = draft,
        voided = voided,
        lines = lines
    )

    @Test
    fun yearBucketGroupsByYearAndPaidDedupByOrder() {
        val orders = listOf(
            order("CG20251231001", "2025-12-31", paid = "32.00"),
            order("CG20261226001", "2026-12-26", paid = "194.00"),
            order("CG20261226002", "2026-12-26", paid = "186.00")
        )
        val years = RecordQuery.group(orders, RecordLevel.YEAR)
        assertEquals(2, years.size)
        val y2026 = years.first { it.key == "2026" }
        assertEquals(2, y2026.orderCount)
        assertEquals(2, y2026.lineCount)
        assertEquals(BigDecimal("380.00"), y2026.paid)
        val y2025 = years.first { it.key == "2025" }
        assertEquals(BigDecimal("32.00"), y2025.paid)
    }

    @Test
    fun monthBucketSplitsCrossMonthWeekByMonth() {
        // 2025-12-29 周一 与 2026-01-04 周日 同属一个自然周；月视图按当月拆分。
        val orders = listOf(
            order("CG20251229001", "2025-12-29", paid = "50.00"),
            order("CG20260104001", "2026-01-04", paid = "60.00")
        )
        val months = RecordQuery.group(orders, RecordLevel.MONTH)
        assertEquals(2, months.size)
        val dec = months.first { it.key == "2025-12" }
        assertEquals(BigDecimal("50.00"), dec.paid)
        val jan = months.first { it.key == "2026-01" }
        assertEquals(BigDecimal("60.00"), jan.paid)

        val weeks = RecordQuery.group(orders, RecordLevel.WEEK)
        // 完整自然周：两笔归到同一周（周一起 2025-12-29）。
        assertEquals(1, weeks.size)
        assertEquals(2, weeks.first().orderCount)
        assertEquals(BigDecimal("110.00"), weeks.first().paid)
    }

    @Test
    fun lineCountCountsMaterialLinesAndPaidDedupPerOrder() {
        val orders = listOf(
            order(
                "CG20261226001", "2026-12-26", paid = "216.00",
                lines = listOf(
                    RecordLine(1, "牛肉", "160.00"),
                    RecordLine(2, "鸡蛋", "56.00")
                )
            )
        )
        val day = RecordQuery.group(orders, RecordLevel.DAY).single()
        assertEquals(1, day.orderCount)
        assertEquals(2, day.lineCount)
        // 整单实付只计一次，不按两行重复累加。
        assertEquals(BigDecimal("216.00"), day.paid)
    }

    @Test
    fun draftAndVoidedExcludedFromStatistics() {
        val orders = listOf(
            order("CG20261226001", "2026-12-26", paid = "18.00", draft = true),
            order("CG20261226002", "2026-12-26", paid = "20.00", voided = true),
            order("CG20261226003", "2026-12-26", paid = "30.00")
        )
        val day = RecordQuery.group(orders, RecordLevel.DAY).single()
        assertEquals(1, day.orderCount)
        assertEquals(1, day.lineCount)
        assertEquals(BigDecimal("30.00"), day.paid)

        // 条目视图仍保留草稿入口，但不计实付。
        val entries = RecordQuery.group(orders, RecordLevel.ENTRY)
        assertEquals(3, entries.size)
        val draftEntry = entries.first { it.key == "CG20261226001" }
        assertEquals(BigDecimal.ZERO, draftEntry.paid)
    }

    @Test
    fun searchMatchesNameMerchantOrderNoAndKeepsHitScope() {
        val orders = listOf(
            order("CG20261226001", "2026-12-26", "青禾生鲜", "18.00",
                lines = listOf(RecordLine(1, "土豆", "18.00"))),
            order("CG20261226002", "2026-12-26", "惠民粮油", "80.00",
                lines = listOf(RecordLine(1, "食用油", "80.00")))
        )
        val byName = RecordQuery.filter(orders, "土豆")
        assertEquals(1, byName.size)
        assertEquals("CG20261226001", byName.single().orderNo)

        val byMerchant = RecordQuery.filter(orders, "惠民")
        assertEquals("CG20261226002", byMerchant.single().orderNo)

        val byOrderNo = RecordQuery.filter(orders, "CG20261226001")
        assertEquals(1, byOrderNo.size)

        val none = RecordQuery.filter(orders, "不存在物品")
        assertTrue(none.isEmpty())
    }

    @Test
    fun dateRangeFilterIsClosedInterval() {
        val orders = listOf(
            order("CG20251118001", "2025-11-18", paid = "20.00"),
            order("CG20261225001", "2026-12-25", paid = "40.00"),
            order("CG20261226001", "2026-12-26", paid = "30.00")
        )
        val range = RecordQuery.filter(orders, "", "2026-12-25", "2026-12-26")
        assertEquals(2, range.size)
        assertFalse(range.any { it.orderNo == "CG20251118001" })
    }

    @Test
    fun paidByDayAndMonthReuseDedup() {
        val orders = listOf(
            order("CG20261226001", "2026-12-26", paid = "194.00"),
            order("CG20261226002", "2026-12-26", paid = "186.00"),
            order("CG20261225001", "2026-12-25", paid = "40.00")
        )
        assertEquals(BigDecimal("380.00"), RecordQuery.paidByDate(orders, "2026-12-26"))
        assertEquals(BigDecimal("420.00"), RecordQuery.paidByMonth(orders, "2026-12"))
    }

    @Test
    fun drillNavClearsDeeperAnchors() {
        var nav = RecordQuery.drill(RecordNav(), RecordLevel.MONTH, "2026-12")
        assertEquals(RecordLevel.MONTH, nav.level)
        assertEquals("2026", nav.year)
        assertEquals("", nav.monthKey)

        nav = RecordQuery.drill(nav, RecordLevel.WEEK, "2026-12-21")
        assertEquals(RecordLevel.WEEK, nav.level)
        assertEquals("2026-12", nav.monthKey)
        assertEquals("", nav.weekStart)

        nav = RecordQuery.drill(nav, RecordLevel.DAY, "2026-12-26")
        assertEquals(RecordLevel.DAY, nav.level)
        assertEquals("2026-12-21", nav.weekStart)
        assertEquals("", nav.selectedDate)

        nav = RecordQuery.drill(nav, RecordLevel.ENTRY, "2026-12-26")
        assertEquals(RecordLevel.ENTRY, nav.level)
        assertEquals("2026-12-26", nav.selectedDate)
    }

    @Test
    fun backToTodayResetsToDayAndToday() {
        val nav = RecordQuery.backToToday("2026-12-26")
        assertEquals(RecordLevel.DAY, nav.level)
        assertEquals("2026-12-26", nav.selectedDate)
        assertEquals("2026-12", nav.monthKey)
        assertEquals("2026-12-21", nav.weekStart)
        assertEquals("2026", nav.year)
    }

    @Test
    fun shiftPeriodMovesParentPeriod() {
        val today = "2026-12-26"
        // 月列表翻年，不残留旧月份。
        val month = RecordQuery.shift(RecordNav(level = RecordLevel.MONTH, year = "2026"), -1, today)
        assertEquals("2025", month.year)
        assertEquals("", month.monthKey)

        // 周列表翻月。
        val week = RecordQuery.shift(RecordNav(level = RecordLevel.WEEK, monthKey = "2026-12"), 1, today)
        assertEquals("2027-01", week.monthKey)

        // 日列表翻周。
        val day = RecordQuery.shift(RecordNav(level = RecordLevel.DAY, weekStart = "2026-12-21"), -1, today)
        assertEquals("2026-12-14", day.weekStart)

        // 条目翻日。
        val entry = RecordQuery.shift(RecordNav(level = RecordLevel.ENTRY, selectedDate = "2026-12-26"), -1, today)
        assertEquals("2026-12-25", entry.selectedDate)
    }

    @Test
    fun childrenListParentRangeBuckets() {
        val orders = listOf(
            order("A", "2025-11-18", paid = "20.00"),
            order("B", "2025-12-29", paid = "50.00"),
            order("C", "2026-01-04", paid = "60.00"),
            order("D", "2026-12-25", paid = "40.00"),
            order("E", "2026-12-26", paid = "30.00")
        )
        // 年列表：全部年份，不按当前选中年过滤。
        val years = RecordQuery.children(orders, RecordNav(level = RecordLevel.YEAR))
        assertEquals(setOf("2025", "2026"), years.map { it.key }.toSet())

        // 月列表：只含选中年 2025 的各月。
        val months = RecordQuery.children(orders, RecordNav(level = RecordLevel.MONTH, year = "2025"))
        assertEquals(setOf("2025-11", "2025-12"), months.map { it.key }.toSet())
        assertFalse(months.any { it.key.startsWith("2026") })

        // 周列表：选中月 2025-12 内的跨月周，只聚合本月日期。
        val weeks = RecordQuery.children(orders, RecordNav(level = RecordLevel.WEEK, monthKey = "2025-12"))
        assertEquals(1, weeks.size)
        assertEquals("2025-12-29", weeks.first().key)
        assertEquals(1, weeks.first().orderCount)

        // 日列表：完整自然周（周一至周日），不被选中日缩成一天。
        val days = RecordQuery.children(orders, RecordNav(level = RecordLevel.DAY, weekStart = "2025-12-29"))
        assertEquals(setOf("2025-12-29", "2026-01-04"), days.map { it.key }.toSet())

        // 条目层：仅选定一天。
        val entries = RecordQuery.entryOrders(orders, RecordNav(level = RecordLevel.ENTRY, selectedDate = "2026-12-26"))
        assertEquals("E", entries.single().orderNo)
    }

    @Test
    fun backToTodayDayListKeepsWholeWeek() {
        val orders = listOf(
            order("M", "2026-12-21", paid = "20.00"),
            order("T", "2026-12-26", paid = "30.00")
        )
        val nav = RecordQuery.backToToday("2026-12-26")
        val days = RecordQuery.children(orders, nav)
        assertEquals(setOf("2026-12-21", "2026-12-26"), days.map { it.key }.toSet())
        val entryNav = nav.copy(level = RecordLevel.ENTRY)
        val todayEntries = RecordQuery.entryOrders(orders, entryNav)
        assertEquals("T", todayEntries.single().orderNo)
    }

    @Test
    fun flattenEntriesCountsEachLineAndKeepsDraftHeader() {
        val orders = listOf(
            order(
                "CG20261226001", "2026-12-26", paid = "216.00",
                lines = listOf(
                    RecordLine(1, "牛肉", qty = "5", unit = "斤", price = "32", subtotal = "160.00"),
                    RecordLine(2, "鸡蛋", qty = "1", unit = "箱", price = "56", subtotal = "56.00")
                )
            ),
            order("CG20261226002", "2026-12-26", paid = "0", draft = true, lines = emptyList())
        )
        val entries = RecordQuery.flattenEntries(orders)
        assertEquals(3, entries.size)
        val multi = entries.filter { it.orderNo == "CG20261226001" }
        assertEquals(2, multi.size)
        assertEquals("牛肉", multi[0].name)
        assertEquals("鸡蛋", multi[1].name)
        assertTrue(multi.all { !it.isDraft })
        val draft = entries.first { it.orderNo == "CG20261226002" }
        assertTrue(draft.isDraft)
        assertEquals(null, draft.lineNo)
    }

    @Test
    fun weekMonthRangeSplitsCrossMonthWeek() {
        // 2025-12-29 周一 ~ 2026-01-04 周日；在 2025-12 月内为 29~31，在 2026-01 月内为 1~4。
        val dec = RecordQuery.weekMonthRange("2025-12-29", "2025-12")
        assertEquals("2025-12-29" to "2025-12-31", dec)
        val jan = RecordQuery.weekMonthRange("2025-12-29", "2026-01")
        assertEquals("2026-01-01" to "2026-01-04", jan)
    }
}
