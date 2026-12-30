package com.canteen.purchase.calc

/**
 * R8 回炉：待办页纯 Kotlin 查询/分组/排序层（可 JVM 单测，不依赖 Compose/Room）。
 *
 * 口径：
 * - 类型筛选：复称/清点、补件补票、同步问题；搜索命中标题、副标题或单号。
 * - 今天只过滤当天；全部时间恢复所有未处理项。
 * - 按年月分组（月份升序），组内按采购时间升序（遗留优先）、优先级、单号、行号稳定排序；整单任务不按物品重复。
 */
enum class PendingType(val label: String) {
    ALL("全部"), REWEIGH("待复称"), SUPPLEMENT("待补件"), SYNC("同步问题")
}

data class PendingTaskModel(
    val key: String,
    val orderNo: String,
    val lineNo: Int?,
    val title: String,
    val subtitle: String,
    val actionLabel: String,
    val priority: Int,
    val dateKey: String,
    val timeKey: String,
    val kind: String // REWEIGH / SUPPLEMENT / SYNC
) {
    val isReweigh: Boolean get() = kind == "REWEIGH"
}

object PendingQuery {

    fun matchesType(task: PendingTaskModel, type: PendingType): Boolean = when (type) {
        PendingType.ALL -> true
        PendingType.REWEIGH -> task.kind == "REWEIGH"
        PendingType.SUPPLEMENT -> task.kind == "SUPPLEMENT"
        PendingType.SYNC -> task.kind == "SYNC"
    }

    fun matchesQuery(task: PendingTaskModel, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return task.title.contains(q, ignoreCase = true) ||
            task.subtitle.contains(q, ignoreCase = true) ||
            task.orderNo.contains(q, ignoreCase = true)
    }

    /** 按类型、搜索、今天/全部时间过滤；今天只保留生效采购日等于今天的任务。 */
    fun filter(
        tasks: List<PendingTaskModel>,
        query: String,
        type: PendingType,
        todayOnly: Boolean,
        todayKey: String
    ): List<PendingTaskModel> = tasks.filter { task ->
        matchesType(task, type) && matchesQuery(task, query) &&
            (!todayOnly || task.dateKey == todayKey)
    }

    /**
     * 组内稳定排序：待复称（入库/到货复称）业务优先级最高，一律置顶；同优先级内再按
     * 遗留时间升序（较早未处理在前）、优先级、单号、行号、任务键。分组/筛选/搜索/今天/按月视图共用本规则。
     */
    fun sorted(tasks: List<PendingTaskModel>): List<PendingTaskModel> = tasks.sortedWith(
        compareBy<PendingTaskModel> { !it.isReweigh }
            .thenBy { it.timeKey }
            .thenBy { it.priority }
            .thenBy { it.orderNo }
            .thenBy { it.lineNo ?: 0 }
            .thenBy { it.key }
    )

    /** 按 yyyy-MM 年月分组，月份升序（11 月→12 月）；组内任务排序后返回。 */
    fun groupByMonth(tasks: List<PendingTaskModel>): List<Pair<String, List<PendingTaskModel>>> =
        tasks.groupBy { it.dateKey.take(7) }
            .toList()
            .sortedBy { it.first }
            .map { (monthKey, list) -> monthKey to sorted(list) }

    /** 月标题展示：yyyy年M月。 */
    fun monthLabel(monthKey: String): String {
        val parts = monthKey.split("-")
        return if (parts.size == 2) "${parts[0]}年${parts[1].toIntOrNull() ?: parts[1]}月" else monthKey
    }
}
