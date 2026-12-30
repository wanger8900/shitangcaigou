package com.canteen.purchase.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** R9-A05 单份成品清理策略回归（隔离虚构路径，不访问文件系统）。 */
class PhotoArchivePolicyTest {

    @Test
    fun `source cache deleted when different from final`() {
        val del = PhotoArchivePolicy.sourcePathToDelete("files/src.jpg", "files/final.jpg")
        assertEquals("files/src.jpg", del)
    }

    @Test
    fun `no delete when source equals final`() {
        assertNull(PhotoArchivePolicy.sourcePathToDelete("files/final.jpg", "files/final.jpg"))
    }

    @Test
    fun `blank source or final yields no delete`() {
        assertNull(PhotoArchivePolicy.sourcePathToDelete("", "files/final.jpg"))
        assertNull(PhotoArchivePolicy.sourcePathToDelete("files/src.jpg", null))
    }

    @Test
    fun `retained final path is watermarked path`() {
        assertEquals("files/final.jpg", PhotoArchivePolicy.retainedFinalPath("files/final.jpg"))
    }
}
