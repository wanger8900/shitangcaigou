package com.canteen.purchase.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R9 水印元数据锚点与复称绑定校验回归。 */
class PhotoWatermarkMetaTest {

    private fun meta(
        source: String = "camera",
        orderRef: String = "PO-012",
        category: String = PhotoCategories.SCALE,
        reweighVersion: Int? = null
    ) = PhotoWatermarkMeta(
        capturedAt = "2026-12-29T08:15:30+08:00",
        source = source,
        orderRef = orderRef,
        categoryLabel = category,
        lineName = "白菜",
        lineNo = 2,
        reweighVersion = reweighVersion
    )

    @Test
    fun `required anchors present when source valid`() {
        assertTrue(meta().hasRequiredAnchors())
    }

    @Test
    fun `missing order ref or invalid source fails anchors`() {
        assertFalse(meta(orderRef = "  ").hasRequiredAnchors())
        assertFalse(meta(source = "scanner").hasRequiredAnchors())
    }

    @Test
    fun `reweigh must bind real version`() {
        assertFalse(meta(category = PhotoCategories.REWEIGH, reweighVersion = null).reweighBindingValid())
        assertTrue(meta(category = PhotoCategories.REWEIGH, reweighVersion = 1).reweighBindingValid())
        // 非复称照不要求版本
        assertTrue(meta(category = PhotoCategories.SCALE, reweighVersion = null).reweighBindingValid())
    }

    @Test
    fun `watermark lines carry order item category and source`() {
        val lines = meta().watermarkLines()
        assertTrue(lines.any { it.contains("PO-012") })
        assertTrue(lines.any { it.contains("白菜") })
        assertTrue(lines.any { it.contains(PhotoCategories.SOURCE_CAMERA) })
        val reweigh = meta(category = PhotoCategories.REWEIGH, reweighVersion = 2).watermarkLines()
        assertTrue(reweigh.any { it.contains("复称第2版") })
    }
}
