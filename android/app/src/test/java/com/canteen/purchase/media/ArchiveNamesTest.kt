package com.canteen.purchase.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * R9 归档路径/命名纯逻辑回归：采集日目录、安全文件名、跨年补拍按采集日归档。
 */
class ArchiveNamesTest {

    @Test
    fun `archive dir uses YYYY slash MM slash DD`() {
        assertEquals("2026/12/29", ArchiveNames.archiveDir(LocalDate.of(2026, 12, 29)))
    }

    @Test
    fun `sanitize keeps safe chars and truncates`() {
        assertEquals("PO-012", ArchiveNames.sanitize("PO-012"))
        assertEquals("a_b_c", ArchiveNames.sanitize("a/b/c"))
        assertEquals("x", ArchiveNames.sanitize("   "))
        assertTrue(ArchiveNames.sanitize("白菜/秤面").matches(Regex("^[A-Za-z0-9_-]+$")))
    }

    @Test
    fun `rel path follows capture date beijing not purchase date`() {
        // 采购日 2026-12-31，2027-01-02 导入：归档落在采集日 2027/01/02。
        val rel = ArchiveNames.buildRelPath(
            captureIso = "2027-01-02T09:05:21+08:00",
            orderNo = "PO-012",
            lineNo = 2,
            lineName = "白菜",
            categoryLabel = PhotoCategories.SCALE,
            sourceLabel = PhotoCategories.SOURCE_GALLERY,
            photoId = "PH-1a2b"
        )
        assertTrue(rel.startsWith("2027/01/02/"))
        assertTrue(rel.contains("20270102_090521"))
        assertTrue(rel.contains("PO-012"))
        assertTrue(rel.contains("L02"))
        assertTrue(rel.contains("PH-1a2b"))
    }

    @Test
    fun `filename only safe chars and ends jpg`() {
        val name = ArchiveNames.buildFilename(
            captureIso = "2026-12-29T08:15:30+08:00",
            orderNo = "PO/012",
            lineNo = 1,
            lineName = "牛肉/五花肉",
            categoryLabel = PhotoCategories.RECEIPT,
            sourceLabel = PhotoCategories.SOURCE_CAMERA,
            photoId = "PH-9z8y"
        )
        assertTrue(name.endsWith(".jpg"))
        assertFalse(name.contains("/"))
        assertTrue(name.matches(Regex("^[A-Za-z0-9_.-]+$")))
    }

    @Test
    fun `unparseable capture time yields empty rel path`() {
        assertEquals("", ArchiveNames.buildRelPath(
            captureIso = "not-a-date",
            orderNo = "PO-1", lineNo = null, lineName = null,
            categoryLabel = PhotoCategories.RECEIPT,
            sourceLabel = PhotoCategories.SOURCE_CAMERA, photoId = "PH-1"
        ))
    }
}
