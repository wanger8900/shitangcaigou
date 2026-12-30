package com.canteen.purchase.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM 内存实现，避免 Android 依赖。 */
class MemoryPrefs : com.canteen.purchase.sync.KeyValueStore {
    private val map = mutableMapOf<String, String?>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String?) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
    override fun clear() { map.clear() }
}

/** R7：旧记录升级标记与按账号+服务持久化暂停闭锁的纯逻辑回归。 */
class AppStateStoreTest {

    @Test
    fun `oldFormalOrderSavedBeforeCutoffIsLegacy`() {
        val prefs = MemoryPrefs()
        var now = 1_000L
        val store = AppStateStore(prefs) { now }
        store.ensureLegacyCutoff()
        now = 2_000L
        store.ensureLegacyCutoff() // 已存在不回写
        // 创建时间与正式保存时间都在截止前：旧正式未传单 => 旧记录。
        assertTrue(store.isLegacyFormalOrder(500L))
        assertTrue(store.isLegacyFormalOrder(1_000L))
        assertFalse(store.isLegacyFormalOrder(1_500L))
        assertFalse(store.isLegacyFormalOrder(null))
    }

    @Test
    fun `draftConvertedToFormalAfterCutoffIsNotLegacy`() {
        val prefs = MemoryPrefs()
        var now = 1_000L
        val store = AppStateStore(prefs) { now }
        store.ensureLegacyCutoff()
        // 草稿创建于截止前（createdAt=500），升级后才转正式（savedAt=1_500）=> 不得标旧单。
        assertFalse(store.isLegacyFormalOrder(1_500L))
    }

    @Test
    fun `freshInstallNoCutoffTreatsAllOrdersAsNew`() {
        val store = AppStateStore(MemoryPrefs())
        assertFalse(store.isLegacyFormalOrder(500L))
    }

    @Test
    fun `pauseIsPersistedPerAccountAndServer`() {
        val prefs = MemoryPrefs()
        val store = AppStateStore(prefs)
        store.setSyncPaused("http://a:8000", "buyer_a", paused = true)
        assertTrue(store.isSyncPaused("http://a:8000", "buyer_a"))
        // 换账号/换服务互不影响。
        assertFalse(store.isSyncPaused("http://a:8000", "buyer_b"))
        assertFalse(store.isSyncPaused("http://b:9000", "buyer_a"))
        store.setSyncPaused("http://a:8000", "buyer_a", paused = false)
        assertFalse(store.isSyncPaused("http://a:8000", "buyer_a"))
    }

    @Test
    fun `clearAccountRemovesOnlyThatAccountPause`() {
        val prefs = MemoryPrefs()
        val store = AppStateStore(prefs)
        store.setSyncPaused("http://a:8000", "buyer_a", true)
        store.setSyncPaused("http://a:8000", "buyer_b", true)
        store.clearAccount("http://a:8000", "buyer_a")
        assertFalse(store.isSyncPaused("http://a:8000", "buyer_a"))
        assertTrue(store.isSyncPaused("http://a:8000", "buyer_b"))
    }
}
