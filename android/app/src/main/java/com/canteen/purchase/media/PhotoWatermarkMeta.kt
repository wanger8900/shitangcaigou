package com.canteen.purchase.media

/**
 * R9 成品水印元数据（纯模型，可 JVM 单测）。
 *
 * 水印像素内容必须包含：采集/导入时间到秒、来源、稳定单号或草稿标识、类别、
 * 物品与份次（行号）、复称实收关联；长字段走底部扩展带，不在裁掉读数的位置排版。
 * 设备时间与服务端收件时间分别记录，水印不宣称可独立证明现场真实性。
 */
data class PhotoWatermarkMeta(
    /** 采集/导入北京时间 ISO（带偏移）。 */
    val capturedAt: String,
    /** 来源：camera 或 gallery。 */
    val source: String,
    /** 稳定采购单号或草稿 ID。 */
    val orderRef: String,
    /** 类别标签：小票/付款/实物/秤面/复称照。 */
    val categoryLabel: String,
    /** 品名；整单凭证可为空。 */
    val lineName: String?,
    /** 明细行号；整单凭证为 null。 */
    val lineNo: Int?,
    /** 复称关联：复称版本号；非复称照为 null。 */
    val reweighVersion: Int?
) {
    /** 水印必须写入的关键锚点；任一缺失不应保存/上传成品。 */
    fun hasRequiredAnchors(): Boolean =
        capturedAt.isNotBlank() &&
            orderRef.isNotBlank() &&
            categoryLabel.isNotBlank() &&
            source in listOf("camera", "gallery")

    /** 复称照必须绑定真实版本；其它类别不要求。 */
    fun reweighBindingValid(): Boolean =
        categoryLabel != PhotoCategories.REWEIGH || reweighVersion != null

    /** 待水印渲染的文本行（小图/长字段由渲染层放到底部扩展带）。 */
    fun watermarkLines(): List<String> {
        val sourceLabel = if (source == "camera") PhotoCategories.SOURCE_CAMERA else PhotoCategories.SOURCE_GALLERY
        val parts = mutableListOf<String>()
        parts.add("单号：$orderRef")
        val item = when {
            lineNo != null && !lineName.isNullOrBlank() -> "L%02d %s".format(lineNo, lineName)
            lineNo != null -> "L%02d".format(lineNo)
            !lineName.isNullOrBlank() -> lineName
            else -> "整单凭证"
        }
        parts.add(item)
        parts.add(categoryLabel)
        if (reweighVersion != null) parts.add("复称第${reweighVersion}版")
        parts.add(sourceLabel)
        return parts
    }
}
