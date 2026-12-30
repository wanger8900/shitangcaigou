package com.canteen.purchase.calc

import java.time.OffsetDateTime

/**
 * 一次已批准并生效的更正版本中，各商品行更正后的数量。
 * 仅收录数量更正；单价/采购时间更正不影响复称采购量基准。
 */
data class ApprovedCorrectionVersion(
    val version: Int,
    val approvedAt: String,
    val lineQty: Map<Int, String>
)

/**
 * 某次复称/清点记录在当时应参照的采购量基准。
 *
 * @property qty 当时生效的采购量；null 表示旧记录无法还原，需提示“当时采购量待核实”，实收保留展示。
 * @property label 基准标签：原采购 / 当时采购 / 当前生效采购 / 采购 / 待核实。
 * @property note 无法还原时的提示文案；可空。
 */
data class BaselineResolution(
    val qty: String?,
    val label: String,
    val note: String?
)

/**
 * 复称历史基准解析规则（纯 Kotlin，便于 JVM 单测核对）。
 *
 * 基准按“该商品 + 复称时点”实际已批准生效的版本固定：
 * 1. 未发生过任何数量更正：基准取当前生效量，标签“采购”。
 * 2. 复称时点之前已批准的最后一个数量更正版本，其该行更正后数量即当时基准；
 *    若该版本就是当前生效版本，标签“当前生效采购”，否则标签“当时采购”。
 * 3. 复称时点之前没有生效更正：基准为原采购量，标签“原采购”。
 * 4. 快照存在更正痕迹但时点/版本无法还原：基准留空，提示“当时采购量待核实”，实收不丢。
 *
 * 不按最后一次整单更正时间、申请时间或序号猜测；其他商品的更正不影响本行基准。
 */
object ReweighBaseline {

    /**
     * @param completeHistory 本机/服务端快照是否保留了本行完整的已批准更正历史。
     * 仅剩后段、本地缺历史等不可还原场景传 false；审批事件版本号（如 2、4）不等于批准条数，
     * 不得再用版本序号与条数比较来判断历史是否完整。
     */
    fun resolve(
        lineNo: Int,
        originalQty: String?,
        currentQty: String?,
        correctedQty: Boolean,
        eventTime: String?,
        versions: List<ApprovedCorrectionVersion>,
        latestVersion: Int,
        completeHistory: Boolean = true
    ): BaselineResolution {
        val original = originalQty?.takeIf { it.isNotBlank() }
        val current = currentQty?.takeIf { it.isNotBlank() }

        // 仅收录本行商品；其他商品的更正不参与本行基准。
        val touching = versions.filter { it.lineQty.containsKey(lineNo) }

        // 本行从未改量（未标记更正且无本行已批准版本）：基准取当前/原量，不误判待核实。
        if (!correctedQty && touching.isEmpty()) {
            return BaselineResolution(current ?: original, "采购", null)
        }

        val eventMoment = runCatching {
            eventTime?.takeIf { it.isNotBlank() }?.let { OffsetDateTime.parse(it.trim()) }
        }.getOrNull()

        if (eventMoment == null) {
            return BaselineResolution(null, "待核实", "当时采购量待核实")
        }

        // 任一已批准版本的审批时间损坏/无法解析，就无法可靠排定先后顺序：保留实收并标待核实，
        // 不得退回原采购量去报“短称”。
        val parsedTouching = touching.mapNotNull { v ->
            val moment = runCatching { OffsetDateTime.parse(v.approvedAt.trim()) }.getOrNull()
                ?: return BaselineResolution(null, "待核实", "当时采购量待核实")
            v to moment
        }

        val applicable = parsedTouching
            .filter { (_, moment) -> !moment.isAfter(eventMoment) }
            .sortedBy { (v, _) -> v.version }

        val applied = applicable.lastOrNull()

        if (applied == null) {
            // 没有复称时点之前已批准的版本，分三种闭合口径：
            // - 历史完整、实收早于首次批准：按原采购量对照；
            // - 已知改量但完全没有可解析的本行已批准版本（待审/驳回/本地缺历史）：历史不可还原，
            //   标待核实，不回退原采购量去推断短称；
            // - completeHistory=false（仅剩后段/本地无服务端快照）：待核实。
            // 注意：版本号（事件第 2、4 版）不是批准条数，不与条数做比较。
            val noApprovedVersion = parsedTouching.isEmpty()
            if (!completeHistory || noApprovedVersion) {
                return BaselineResolution(null, "待核实", "当时采购量待核实")
            }
            val baseQty = original ?: current
                ?: return BaselineResolution(null, "待核实", "当时采购量待核实")
            return BaselineResolution(baseQty, "原采购", null)
        }

        // 生效版本理应携带本行更正后数量；缺失即视为历史不可还原，标待核实，不用原采购量顶替。
        val baseQty = applied.first.lineQty[lineNo]?.takeIf { it.isNotBlank() }
            ?: return BaselineResolution(null, "待核实", "当时采购量待核实")

        val label = when {
            applied.first.version == latestVersion -> "当前生效采购"
            else -> "当时采购"
        }
        return BaselineResolution(baseQty, label, null)
    }
}
