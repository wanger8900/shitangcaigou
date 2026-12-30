package com.canteen.purchase.sync

import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.OrderReviewStateEntity
import org.json.JSONObject

/** R2：服务端审核结果与当前生效版本的离线展示模型（只读快照，不改本地原单）。 */
data class EffectiveLineSnapshot(
    val lineNo: Int,
    val name: String,
    val unit: String,
    val effectiveQty: String,
    val effectivePrice: String,
    val effectiveSubtotal: String,
    val originalQty: String,
    val originalPrice: String,
    val correctedQty: Boolean,
    val correctedPrice: Boolean,
    val currentReceived: String?,
    val currentReceivedUnit: String?,
    val difference: String?,
    val differenceUnit: String?,
    val statusLabel: String?,
    val currentVersion: Int
)

data class CorrectionChangeSnapshot(
    val lineNo: Int,
    val fieldLabel: String,
    val before: String,
    val after: String
)

data class CorrectionVersionSnapshot(
    val version: Int,
    val actor: String,
    val reason: String,
    val basis: String,
    val createdAt: String,
    val changes: List<CorrectionChangeSnapshot>
)

/** 已批准版本中某一商品行的数量更正（单价/时间更正不进入复称基准）。 */
data class CorrectionVersionLineSnapshot(
    val lineNo: Int,
    val qty: String?
)

/** 服务端全部已批准生效的更正版本（按版本升序解析），用于复称历史按当时时点还原基准。 */
data class CorrectionHistoryVersionSnapshot(
    val version: Int,
    val createdAt: String,
    val lines: List<CorrectionVersionLineSnapshot>
)

data class ReviewSnapshot(
    val orderNo: String,
    val reviewStatus: String,
    val reviewStatusLabel: String,
    val reviewMethodLabel: String,
    val correctionStatus: String,
    val correctionStatusLabel: String,
    val effectiveVersion: Int,
    val effectiveVersionLabel: String,
    val originalSubtotal: String,
    val effectiveSubtotal: String,
    val lines: List<EffectiveLineSnapshot>,
    val latestCorrection: CorrectionVersionSnapshot?,
    val correctionVersions: List<CorrectionHistoryVersionSnapshot> = emptyList(),
    val pendingRequestReason: String?,
    val pendingRequestDiff: String?,
    val latestRejectedReason: String?,
    val weekStart: String?,
    val weekEnd: String?,
    val weeklyStatus: String?,
    val weeklyStatusLabel: String,
    val syncedAt: Long?,
    val latestEventVersion: Int,
    val correctionRequestCount: Int,
    val reviewHistoryCount: Int,
    /** 服务端生效版本中的采购时间（UTC ISO）；批准采购时间更正后与本地原单不同。 */
    val effectivePurchasedAt: String? = null,
    val originalPurchasedAt: String? = null,
    val purchasedAtChanged: Boolean = false,
    /** 服务端作废状态只追加保留；作废单仍展示历史，但不计实付汇总、待办和上次价。 */
    val voided: Boolean = false
) {
    val hasEffectiveCorrection: Boolean
        get() = effectiveVersion > 0 || purchasedAtChanged || lines.any { it.correctedQty || it.correctedPrice }

    val needsReconfirmation: Boolean
        get() = weeklyStatus == "needs_reconfirmation"

    companion object {
        fun parse(entity: OrderReviewStateEntity?): ReviewSnapshot? {
            if (entity == null) return null
            return try {
                val obj = JSONObject(entity.payloadJson)
                val effective = obj.optJSONObject("effective_order")
                val reweigh = obj.optJSONObject("effective_reweighs")
                val reweighItems = reweigh?.optJSONArray("items")
                val items = effective?.optJSONArray("items")
                val lines = mutableListOf<EffectiveLineSnapshot>()
                if (items != null) {
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i) ?: continue
                        val lineNo = item.optInt("line_no", i + 1)
                        var rw: JSONObject? = null
                        if (reweighItems != null) {
                            for (j in 0 until reweighItems.length()) {
                                val cand = reweighItems.optJSONObject(j) ?: continue
                                if (cand.optInt("line_no", -1) == lineNo) {
                                    rw = cand
                                    break
                                }
                            }
                        }
                        lines.add(
                            EffectiveLineSnapshot(
                                lineNo = lineNo,
                                name = item.optString("name", ""),
                                unit = item.optString("unit", ""),
                                effectiveQty = item.optString("qty", ""),
                                effectivePrice = item.optString("price", ""),
                                effectiveSubtotal = item.optString("subtotal", ""),
                                originalQty = item.optString("original_qty", item.optString("qty", "")),
                                originalPrice = item.optString("original_price", item.optString("price", "")),
                                correctedQty = item.optBoolean("corrected_qty", false),
                                correctedPrice = item.optBoolean("corrected_price", false),
                                currentReceived = rw?.optString("current_received")?.takeIf { it.isNotBlank() && it != "null" },
                                currentReceivedUnit = rw?.optString("current_received_unit")?.takeIf { it.isNotBlank() && it != "null" },
                                difference = rw?.optString("difference")?.takeIf { it.isNotBlank() && it != "null" },
                                differenceUnit = rw?.optString("difference_unit")?.takeIf { it.isNotBlank() && it != "null" }
                                    ?: item.optString("unit", "").takeIf { it.isNotBlank() },
                                statusLabel = rw?.optString("status_label")?.takeIf { it.isNotBlank() && it != "null" },
                                currentVersion = rw?.optInt("current_version", 0) ?: 0
                            )
                        )
                    }
                }
                val latestCorrObj = obj.optJSONObject("latest_correction")
                    ?: effective?.optJSONObject("latest_correction")
                val latestCorrection = latestCorrObj?.let { parseCorrection(it) }
                val correctionVersions = effective?.optJSONArray("correction_versions")
                    ?.let { parseCorrectionVersions(it) }.orEmpty()
                val pending = obj.optJSONObject("pending_correction_request")
                val pendingDiff = pending?.optJSONArray("diff")?.let { parseDiff(it) }
                val rejected = obj.optJSONObject("latest_rejected_correction")
                val history = obj.optJSONArray("review_history")
                val requests = obj.optJSONArray("correction_requests")
                ReviewSnapshot(
                    orderNo = entity.orderNo,
                    reviewStatus = obj.optString("status", entity.reviewStatus),
                    reviewStatusLabel = obj.optString("status_label", "未核对（采购人自报）"),
                    reviewMethodLabel = obj.optString("review_method_label", "采购人自报"),
                    correctionStatus = obj.optString("correction_status", entity.correctionStatus),
                    correctionStatusLabel = obj.optString("correction_status_label", "无更正申请（原单值）"),
                    effectiveVersion = obj.optInt("effective_version", entity.effectiveVersion),
                    effectiveVersionLabel = obj.optString(
                        "effective_version_label",
                        if (entity.effectiveVersion > 0) "更正生效版本（复核事件第 ${entity.effectiveVersion} 版）" else "原单生效（尚未有更正版本）"
                    ),
                    originalSubtotal = effective?.optString("original_subtotal_total")
                        ?.takeIf { it.isNotBlank() && it != "null" } ?: "",
                    effectiveSubtotal = effective?.optString("subtotal_total") ?: "",
                    lines = lines,
                    latestCorrection = latestCorrection,
                    correctionVersions = correctionVersions,
                    pendingRequestReason = pending?.optString("reason")?.takeIf { it.isNotBlank() && it != "null" },
                    pendingRequestDiff = pendingDiff,
                    latestRejectedReason = rejected?.optString("decision_reason")?.takeIf { it.isNotBlank() && it != "null" },
                    weekStart = obj.optString("week_start").takeIf { it.isNotBlank() && it != "null" },
                    weekEnd = obj.optString("week_end").takeIf { it.isNotBlank() && it != "null" },
                    weeklyStatus = obj.optString("weekly_confirmation_status").takeIf { it.isNotBlank() && it != "null" },
                    weeklyStatusLabel = obj.optString("weekly_confirmation_label", ""),
                    syncedAt = entity.syncedAt,
                    latestEventVersion = entity.latestEventVersion,
                    correctionRequestCount = requests?.length() ?: 0,
                    reviewHistoryCount = history?.length() ?: 0,
                    effectivePurchasedAt = effective?.optString("purchased_at")?.takeIf { it.isNotBlank() && it != "null" },
                    originalPurchasedAt = (
                        effective?.optString("original_purchased_at")
                            ?: obj.optString("original_purchased_at")
                        )?.takeIf { it.isNotBlank() && it != "null" },
                    purchasedAtChanged = effective?.optBoolean("purchased_at_changed", false) ?: false,
                    voided = obj.optBoolean("voided", false)
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun parseDiff(diff: org.json.JSONArray): String {
            val parts = mutableListOf<String>()
            for (i in 0 until diff.length()) {
                val d = diff.optJSONObject(i) ?: continue
                val fieldRaw = d.optString("field")
                if (fieldRaw == "purchased_at") {
                    val before = d.optString("before").let { beijingText(it) }
                    val after = d.optString("after").let { beijingText(it) }
                    parts.add("采购时间 $before → $after")
                } else {
                    val lineNo = d.optInt("line_no", 1)
                    val field = if (fieldRaw == "qty") "数量" else "单价"
                    parts.add("第${lineNo}行${field} ${d.optString("before")} → ${d.optString("after")}")
                }
            }
            return parts.joinToString("；")
        }

        private fun parseCorrectionVersions(arr: org.json.JSONArray): List<CorrectionHistoryVersionSnapshot> {
            val out = mutableListOf<CorrectionHistoryVersionSnapshot>()
            for (i in 0 until arr.length()) {
                val ver = arr.optJSONObject(i) ?: continue
                val lineArr = ver.optJSONArray("lines")
                val lines = mutableListOf<CorrectionVersionLineSnapshot>()
                if (lineArr != null) {
                    for (j in 0 until lineArr.length()) {
                        val line = lineArr.optJSONObject(j) ?: continue
                        val field = line.optString("field", "qty")
                        if (field == "price" || field == "purchased_at") continue
                        val lineNo = line.optInt("line_no", -1)
                        if (lineNo < 0) continue
                        val qty = line.optString("after", line.optString("qty", ""))
                            .takeIf { it.isNotBlank() && it != "null" }
                        lines.add(CorrectionVersionLineSnapshot(lineNo, qty))
                    }
                }
                out.add(
                    CorrectionHistoryVersionSnapshot(
                        version = ver.optInt("version", 0),
                        createdAt = ver.optString("created_at_beijing", ver.optString("created_at", "")),
                        lines = lines
                    )
                )
            }
            return out.sortedBy { it.version }
        }

        private fun parseCorrection(obj: JSONObject): CorrectionVersionSnapshot {
            val changes = mutableListOf<CorrectionChangeSnapshot>()
            val arr = obj.optJSONArray("lines")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val line = arr.optJSONObject(i) ?: continue
                    val lineNo = line.optInt("line_no", 1)
                    if (line.has("before") && line.has("after")) {
                        val field = when (line.optString("field")) {
                            "price" -> "单价"
                            "purchased_at" -> "采购时间（北京时间）"
                            else -> "数量"
                        }
                        val before = if (line.optString("field") == "purchased_at") beijingText(line.optString("before")) else line.optString("before")
                        val after = if (line.optString("field") == "purchased_at") beijingText(line.optString("after")) else line.optString("after")
                        changes.add(
                            CorrectionChangeSnapshot(if (line.optString("field") == "purchased_at") 0 else lineNo, field, before, after)
                        )
                    } else if (line.has("qty")) {
                        changes.add(CorrectionChangeSnapshot(lineNo, "数量", "", line.optString("qty")))
                    } else if (line.has("price")) {
                        changes.add(CorrectionChangeSnapshot(lineNo, "单价", "", line.optString("price")))
                    }
                }
            }
            obj.optJSONObject("purchased_at")?.let { timeChange ->
                val before = timeChange.optString("before")
                val after = timeChange.optString("after")
                if (before.isNotBlank() || after.isNotBlank()) {
                    changes.add(CorrectionChangeSnapshot(0, "采购时间（北京时间）", beijingText(before), beijingText(after)))
                }
            }
            return CorrectionVersionSnapshot(
                version = obj.optInt("version", 0),
                actor = obj.optString("actor", ""),
                reason = obj.optString("reason", "").takeIf { it != "null" } ?: "",
                basis = obj.optString("basis", "").takeIf { it != "null" } ?: "",
                createdAt = obj.optString("created_at_beijing", obj.optString("created_at", "")),
                changes = changes
            )
        }

        private fun beijingText(value: String): String {
            val trimmed = value.trim()
            if (trimmed.isEmpty() || trimmed == "null") return "—"
            return runCatching {
                TimeUtils.formatLocal(trimmed, zone = TimeUtils.BEIJING_ZONE)
            }.getOrElse { trimmed }
        }
    }
}