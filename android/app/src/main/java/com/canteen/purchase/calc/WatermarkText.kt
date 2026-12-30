package com.canteen.purchase.calc

/**
 * 水印文字唯一生成规则；不依赖 Android API，便于在 JVM 单元测试中核对。
 */
object WatermarkText {
    fun lines(orderNo: String, category: String, source: String, timeText: String): List<String> = listOf(
        "食堂采购凭证",
        "单号：$orderNo",
        "类别：$category",
        "来源：$source",
        "时间：$timeText"
    )
}