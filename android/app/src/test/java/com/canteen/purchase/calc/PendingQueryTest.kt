package com.canteen.purchase.calc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R8 回炉：待办类型/搜索/今天过滤与年月分组纯逻辑回归（隔离虚构数据，不访问 Room/网络）。
 */
class PendingQueryTest {

    private fun task(
        key: String,
        orderNo: String,
        dateKey: String,
        title: String,
        kind: String,
        lineNo: Int? = null,
        subtitle: String = "青禾生鲜 · 1斤",
        timeKey: String = "2026-12-26 08:30"
    ) = PendingTaskModel(
        key = key, orderNo = orderNo, lineNo = lineNo, title = title, subtitle = subtitle,
        actionLabel = "复称", priority = if (kind == "REWEIGH") 1 else 0,
        dateKey = dateKey, timeKey = timeKey, kind = kind
    )

    @Test
    fun typeFilterSeparatesReweighSupplementSync() {
        val tasks = listOf(
            task("r1", "CG1", "2026-12-26", "牛肉", "REWEIGH", lineNo = 1),
            task("s1", "CG2", "2026-12-26", "整单 · 补票", "SUPPLEMENT"),
            task("y1", "CG3", "2026-12-26", "整单 · 同步问题", "SYNC")
        )
        assertEquals(1, PendingQuery.filter(tasks, "", PendingType.REWEIGH, false, "2026-12-26").size)
        assertEquals(1, PendingQuery.filter(tasks, "", PendingType.SUPPLEMENT, false, "2026-12-26").size)
        assertEquals(1, PendingQuery.filter(tasks, "", PendingType.SYNC, false, "2026-12-26").size)
        assertEquals(3, PendingQuery.filter(tasks, "", PendingType.ALL, false, "2026-12-26").size)
    }

    @Test
    fun searchMatchesTitleSubtitleOrderNo() {
        val tasks = listOf(
            task("r1", "CG20261226001", "2026-12-26", "牛肉", "REWEIGH"),
            task("r2", "CG20261226002", "2026-12-26", "鸡蛋", "REWEIGH")
        )
        assertEquals("CG20261226001", PendingQuery.filter(tasks, "牛肉", PendingType.ALL, false, "2026-12-26").single().orderNo)
        assertEquals("CG20261226002", PendingQuery.filter(tasks, "CG20261226002", PendingType.ALL, false, "2026-12-26").single().orderNo)
        assertTrue(PendingQuery.filter(tasks, "不存在", PendingType.ALL, false, "2026-12-26").isEmpty())
    }

    @Test
    fun todayOnlyKeepsCurrentDayAndAllRestores() {
        val tasks = listOf(
            task("a", "CG1", "2026-12-25", "昨天项", "REWEIGH"),
            task("b", "CG2", "2026-12-26", "今天项", "REWEIGH")
        )
        val today = PendingQuery.filter(tasks, "", PendingType.ALL, todayOnly = true, todayKey = "2026-12-26")
        assertEquals(1, today.size)
        assertEquals("今天项", today.single().title)
        val all = PendingQuery.filter(tasks, "", PendingType.ALL, todayOnly = false, todayKey = "2026-12-26")
        assertEquals(2, all.size)
    }

    @Test
    fun groupByMonthAscendingAndCounts() {
        val tasks = listOf(
            task("b", "CG2", "2026-12-26", "十二月项1", "REWEIGH", timeKey = "2026-12-26 08:30"),
            task("a", "CG1", "2026-11-18", "十一月项", "REWEIGH", timeKey = "2026-11-18 09:00"),
            task("c", "CG3", "2026-12-25", "十二月项2", "SUPPLEMENT", timeKey = "2026-12-25 10:00")
        )
        val groups = PendingQuery.groupByMonth(tasks)
        assertEquals(2, groups.size)
        assertEquals("2026-11", groups[0].first)
        assertEquals(1, groups[0].second.size)
        assertEquals("2026-12", groups[1].first)
        assertEquals(2, groups[1].second.size)
        // 复称置顶：即便 CG2 晚于补件 CG3，复称仍排第一；补件次之。
        assertEquals("CG2", groups[1].second[0].orderNo)
        assertEquals("CG3", groups[1].second[1].orderNo)
        assertEquals("2026年12月", PendingQuery.monthLabel("2026-12"))
    }

    @Test
    fun legacyFirstAscendingTodayFilterAndRestore() {
        val tasks = listOf(
            task("old", "CG1", "2026-11-18", "十一月遗留", "REWEIGH", timeKey = "2026-11-18 09:00"),
            task("early", "CG2", "2026-12-25", "十二月较早", "REWEIGH", timeKey = "2026-12-25 10:00"),
            task("today", "CG3", "2026-12-26", "今天项", "REWEIGH", timeKey = "2026-12-26 08:30")
        )
        // 全部时间：旧→新，遗留优先。
        val all = PendingQuery.filter(tasks, "", PendingType.ALL, todayOnly = false, todayKey = "2026-12-26")
        assertEquals(listOf("old", "early", "today"), all.map { it.key })
        // 今天：只留今天。
        val today = PendingQuery.filter(tasks, "", PendingType.ALL, todayOnly = true, todayKey = "2026-12-26")
        assertEquals(listOf("today"), today.map { it.key })
        // 再切全部：恢复三项。
        val restored = PendingQuery.filter(tasks, "", PendingType.ALL, todayOnly = false, todayKey = "2026-12-26")
        assertEquals(3, restored.size)
    }

    @Test
    fun reweighPinnedAboveSupplementAndSyncRegardlessOfTime() {
        val tasks = listOf(
            task("s1", "CG1", "2026-12-25", "较早补件", "SUPPLEMENT", timeKey = "2026-12-25 08:00"),
            task("y1", "CG2", "2026-12-25", "较早同步异常", "SYNC", timeKey = "2026-12-25 08:10"),
            // 复称时间最晚，但业务优先级最高，必须置顶。
            task("r1", "CG3", "2026-12-26", "晚到复称", "REWEIGH", lineNo = 1, timeKey = "2026-12-26 09:00")
        )
        val sorted = PendingQuery.sorted(tasks)
        assertEquals(listOf("r1", "s1", "y1"), sorted.map { it.key })
        // 按月分组内同样成立：同一月复称仍排在补件/同步之前。
        val groups = PendingQuery.groupByMonth(tasks)
        assertEquals("r1", groups.single().second[0].key)
    }

    @Test
    fun reweighTieBreaksByLegacyTimeOrderNoLineNo() {
        val tasks = listOf(
            task("r2", "CG2", "2026-12-26", "复称B", "REWEIGH", lineNo = 1, timeKey = "2026-12-26 09:00"),
            task("r1", "CG1", "2026-12-26", "复称A", "REWEIGH", lineNo = 2, timeKey = "2026-12-26 08:00")
        )
        // 同属复称：遗留时间升序，再单号、行号。
        assertEquals(listOf("r1", "r2"), PendingQuery.sorted(tasks).map { it.key })
    }
}
