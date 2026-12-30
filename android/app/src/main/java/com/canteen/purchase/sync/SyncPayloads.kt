package com.canteen.purchase.sync

import com.canteen.purchase.calc.ItemCategories
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.PhotoEntity
import com.canteen.purchase.data.ReweighEventEntity
import com.canteen.purchase.media.PhotoCategories
import org.json.JSONArray
import org.json.JSONObject

/** 本地 Room 数据到服务端 JSON / 表单字段的纯映射（便于 JVM 单测）。 */
object SyncPayloads {
    fun categoryToApi(local: String): String = when (local) {
        PhotoCategories.RECEIPT -> "receipt"
        PhotoCategories.PAYMENT -> "payment"
        PhotoCategories.GOODS -> "goods"
        PhotoCategories.SCALE -> "scale"
        PhotoCategories.REWEIGH -> "reweigh"
        else -> throw IllegalArgumentException("未知照片类别：$local")
    }

    fun sourceToApi(local: String): String = when (local) {
        PhotoCategories.SOURCE_CAMERA -> "camera"
        PhotoCategories.SOURCE_GALLERY -> "gallery"
        else -> throw IllegalArgumentException("未知照片来源：$local")
    }

    /**
     * R7 契约：订单载荷只保留服务端 [purchase_api.py] 严格校验允许的字段。
     * 幂等由稳定的 `order_no` 保证（服务端按单号查既有记录并核对归属），不再附带冗余的
     * `idempotency_key` / `client_version_code`；`legacyRecord` 仅标记升级前已正式保存的旧记录。
     */
    fun buildOrderPayload(
        order: OrderEntity,
        lines: List<OrderLineEntity>,
        legacyRecord: Boolean = false
    ): JSONObject {
        val json = JSONObject()
        json.put("order_no", order.orderNo)
        json.put("client_version", com.canteen.purchase.AppInfo.CLIENT_VERSION_NAME)
        json.put("legacy_record", legacyRecord)
        json.put("purchaser", order.purchaser.ifBlank { "未填写采购人" })
        val merchant = order.merchant.trim()
        // 商家选填：缺省保持空字符串/未指定来源，不虚构店名，也不用于同店价格匹配。
        json.put("source", merchant)
        json.put("merchant", merchant)
        json.put("difference_reason", order.differenceReason)
        json.put("purchased_at", TimeUtils.normalizePurchasedAt(order.purchasedAt))
        json.put("payment_method", order.paymentMethod.ifBlank { "未填写" })
        json.put("receipt_status", order.receiptStatus.ifBlank { "未填写" })
        val items = JSONArray()
        for (line in lines.sortedBy { it.lineNo }) {
            val item = JSONObject()
            item.put("line_no", line.lineNo)
            item.put("name", line.name)
            item.put("qty", line.qty)
            item.put("unit", line.unit)
            item.put("price", line.price)
            // 物品分类为附加字段：NULL/空白归一「其他」；不参与行号冲突判断。
            item.put("category", ItemCategories.normalizeCategory(line.category))
            items.put(item)
        }
        json.put("items", items)
        json.put("paid", order.paid.ifBlank { "0" })
        json.put("refund", order.refund.ifBlank { "0" })
        json.put("reimbursed", order.reimbursed.ifBlank { "0" })
        return json
    }

    fun buildReweighPayload(event: ReweighEventEntity): JSONObject {
        val json = JSONObject()
        json.put("event_id", event.eventId)
        json.put("line_no", event.lineNo)
        json.put("received", event.received)
        json.put("received_unit", event.receivedUnit)
        json.put("weighed_at", TimeUtils.normalizePurchasedAt(event.weighedAt))
        json.put("expected_version", event.version - 1)
        val reason = event.reason.trim()
        if (reason.isEmpty()) {
            json.put("reason", JSONObject.NULL)
        } else {
            json.put("reason", reason)
        }
        return json
    }

    fun buildPhotoFields(photo: PhotoEntity): Map<String, String> {
        val fields = linkedMapOf(
            "photo_id" to photo.photoId,
            "category" to categoryToApi(photo.category),
            "source" to sourceToApi(photo.source),
            "taken_at" to TimeUtils.normalizePurchasedAt(photo.eventTime)
        )
        photo.lineNo?.let { fields["line_no"] = it.toString() }
        photo.reweighVersion?.let { fields["reweigh_version"] = it.toString() }
        return fields
    }

    /** R9 契约 v1：照片角色映射（item_scale / order_receipt / reweigh / supplement）。 */
    fun photoRoleToApi(local: String): String = when (local) {
        PhotoCategories.RECEIPT, PhotoCategories.PAYMENT -> "order_receipt"
        PhotoCategories.GOODS, PhotoCategories.SCALE -> "item_scale"
        PhotoCategories.REWEIGH -> "reweigh"
        else -> "supplement"
    }

    /** R9 契约 v1：来源归一为 camera / album（旧 gallery 作为兼容别名保留在旧字段）。 */
    fun sourceToApiV1(local: String): String = when (local) {
        PhotoCategories.SOURCE_CAMERA -> "camera"
        PhotoCategories.SOURCE_GALLERY -> "album"
        else -> throw IllegalArgumentException("未知照片来源：$local")
    }

    /**
     * R9 契约 v1 单图协议字段（加法，不改动旧 `buildPhotoFields`）。
     * 成品哈希/宽高未入库时留空，由采集完成后回填；文件字段名固定为 `photo`，不再传原图。
     */
    fun buildPhotoFieldsV1(
        photo: PhotoEntity,
        itemName: String? = null,
        spec: String? = null,
        unit: String? = null
    ): Map<String, String> {
        val fields = linkedMapOf(
            "client_photo_id" to photo.photoId,
            "order_no" to photo.orderNo,
            "photo_role" to photoRoleToApi(photo.category),
            "category" to categoryToApi(photo.category),
            "source" to sourceToApiV1(photo.source),
            "captured_at" to TimeUtils.normalizePurchasedAt(photo.eventTime),
            "watermark_version" to "r9-single-v1"
        )
        photo.lineNo?.let { fields["line_no"] = it.toString() }
        photo.reweighVersion?.let { fields["reweigh_version"] = it.toString() }
        itemName?.takeIf { it.isNotBlank() }?.let { fields["item_name"] = it }
        spec?.takeIf { it.isNotBlank() }?.let { fields["spec"] = it }
        unit?.takeIf { it.isNotBlank() }?.let { fields["unit"] = it }
        photo.finalSha256?.let { fields["photo_sha256"] = it }
        photo.width?.let { fields["width"] = it.toString() }
        photo.height?.let { fields["height"] = it.toString() }
        return fields
    }

    private fun normalizedNumber(raw: String): String =
        raw.trim().toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: raw.trim()

    fun lineSignature(name: String, qty: String, unit: String, price: String): String =
        listOf(name.trim(), normalizedNumber(qty), unit.trim(), normalizedNumber(price)).joinToString("|")

    /**
     * 旧版队列升级保护：旧 APK 上传订单时未带 line_no，服务端可能把删除行后的 2、3 行重排成 1、2；
     * 此时本机待传复称/照片仍指向本地 2、3 行，不能猜配。逐行比对服务端详情里的真实行号与商品签名，
     * 无法可靠对应时返回给用户复核的说明，并暂停上传这些关联项（不改历史、不删本地图片）。
     */
    fun legacyLineMismatch(localLines: List<OrderLineEntity>, serverOrder: JSONObject): String? {
        val items = serverOrder.optJSONArray("items")
            ?: return "服务器订单缺少商品明细，无法核对本地行号；已暂停上传复称/照片，请复核后再处理"
        val serverByLine = mutableMapOf<Int, String>()
        val serverNames = mutableMapOf<Int, String>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val lineNo = item.optInt("line_no", -1)
            if (lineNo < 1) {
                return "服务器订单未返回商品行号，无法核对本地第 ${localLines.minOfOrNull { it.lineNo } ?: 1} 行起的复称/照片；已暂停上传，请复核后再处理"
            }
            serverByLine[lineNo] = lineSignature(
                item.optString("name"),
                item.optString("qty"),
                item.optString("unit"),
                item.optString("price")
            )
            serverNames[lineNo] = item.optString("name").trim()
        }
        val localSorted = localLines.sortedBy { it.lineNo }
        if (serverByLine.size != localSorted.size) {
            return "本地商品 ${localSorted.size} 行与服务器 ${serverByLine.size} 行不一致，无法确认复称/照片归属；已暂停上传，请复核后再处理，本地图片与历史均保留"
        }
        for (line in localSorted) {
            val serverSig = serverByLine[line.lineNo]
                ?: return "本地第 ${line.lineNo} 行「${line.name.trim()}」在服务器不存在，无法确认复称/照片归属；已暂停上传，请复核后再处理，本地图片与历史均保留"
            val localSig = lineSignature(line.name, line.qty, line.unit, line.price)
            if (serverSig != localSig) {
                val serverName = serverNames[line.lineNo].orEmpty().ifBlank { "另一商品" }
                return "本地第 ${line.lineNo} 行「${line.name.trim()}」与服务器第 ${line.lineNo} 行「$serverName」不一致，无法确认复称/照片归属；已暂停上传，请复核后再处理，本地图片与历史均保留"
            }
        }
        return null
    }
}