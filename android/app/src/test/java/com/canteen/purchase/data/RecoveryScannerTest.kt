package com.canteen.purchase.data

import com.canteen.purchase.sync.RecoveryKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R9-A02 启动恢复比对纯逻辑回归。 */
class RecoveryScannerTest {

    private val exists: (String) -> Boolean = { path ->
        path in setOf("files/present.jpg")
    }

    @Test
    fun `registered record with file is kept`() {
        val items = RecoveryScanner.scan(
            records = listOf(
                RecoveryRecord("PH-1", "PO-1", "files/present.jpg", "LOCAL_PENDING")
            ),
            diskFiles = setOf("files/present.jpg"),
            fileExists = exists
        )
        assertEquals(RecoveryKind.REGISTERED, items.single().kind)
    }

    @Test
    fun `registered record missing file flagged missing`() {
        val items = RecoveryScanner.scan(
            records = listOf(
                RecoveryRecord("PH-2", "PO-2", "files/absent.jpg", "LOCAL_PENDING")
            ),
            diskFiles = emptySet(),
            fileExists = exists
        )
        assertEquals(RecoveryKind.MISSING_FILE, items.single().kind)
    }

    @Test
    fun `unreferenced disk file flagged orphan without auto cleanup`() {
        val items = RecoveryScanner.scan(
            records = emptyList(),
            diskFiles = setOf("files/orphan.jpg"),
            fileExists = { true }
        )
        assertEquals(RecoveryKind.ORPHAN_FILE, items.single().kind)
    }

    @Test
    fun `confirmed record classified confirmed`() {
        val items = RecoveryScanner.scan(
            records = listOf(
                RecoveryRecord("PH-3", "PO-3", "files/present.jpg", "CONFIRMED")
            ),
            diskFiles = setOf("files/present.jpg"),
            fileExists = exists
        )
        assertEquals(RecoveryKind.CONFIRMED, items.single().kind)
    }

    @Test
    fun `orphan and registered items coexist without overwriting`() {
        val items = RecoveryScanner.scan(
            records = listOf(
                RecoveryRecord("PH-4", "PO-4", "files/present.jpg", "LOCAL_PENDING")
            ),
            diskFiles = setOf("files/present.jpg", "files/loose.jpg"),
            fileExists = exists
        )
        assertEquals(2, items.size)
        assertTrue(items.any { it.kind == RecoveryKind.ORPHAN_FILE })
    }
}
