package com.canteen.purchase.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime

/** 内存键值存储，供 JVM 单测替换私有 SP。 */
class MemoryKeyValueStore : KeyValueStore {
    private val map = mutableMapOf<String, String?>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String?) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
    override fun clear() { map.clear() }
    fun raw(key: String): String? = map[key]
    fun all(): Map<String, String?> = map.toMap()
}

/** 伪密码器：可解析的 Base64 回环，模拟密封/解封；available 可切换。JVM 实现避免 android 依赖。 */
class JvmFakeCipher(override var available: Boolean = true) : SecretCipher {
    private fun enc(s: String) = java.util.Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))
    private fun dec(s: String) = String(java.util.Base64.getDecoder().decode(s), Charsets.UTF_8)
    override fun seal(plain: String): EncryptedSecret? =
        if (available) EncryptedSecret("fake-iv", enc(plain)) else null
    override fun open(iv: String, data: String): String? =
        if (available) dec(data) else null
}

class CredentialStoreTest {
    private fun futureExpiry() = OffsetDateTime.now().plusDays(1).toString()

    private fun session(user: String, token: String = "token-$user") = AccountSession(
        serverUrl = "http://10.0.2.2:8000",
        username = user,
        displayName = user,
        role = "purchaser",
        token = token,
        expiresAt = futureExpiry()
    )

    @Test
    fun `rememberAndAutoPersistSessionSealedNotPlaintext`() {
        val prefs = MemoryKeyValueStore()
        val cipher = JvmFakeCipher()
        val store = CredentialStore(prefs, cipher)
        store.saveSession(session("buyer_a"), rememberPassword = true, autoLogin = true, password = "pw-a")

        // 明文令牌/口令不得直接出现在键值存储里。
        assertFalse(prefs.all().values.any { it?.contains("token-buyer_a") == true })
        assertFalse(prefs.all().values.any { it == "pw-a" })

        val restored = store.loadSession(autoLoginOnly = true)
        assertNotNull(restored)
        assertEquals("buyer_a", restored!!.username)
        assertEquals("token-buyer_a", restored.token)
        assertEquals("pw-a", store.rememberedPassword())
    }

    @Test
    fun `rememberOnlyDoesNotAutoResumeSession`() {
        val prefs = MemoryKeyValueStore()
        val store = CredentialStore(prefs, JvmFakeCipher())
        store.saveSession(session("buyer_a"), rememberPassword = true, autoLogin = false, password = "pw-a")

        // 只记住密码：自动登录关闭，loadSession(autoLoginOnly) 不恢复会话。
        assertNull(store.loadSession(autoLoginOnly = true))
        val loginPrefs = store.loginPrefs()
        assertFalse(loginPrefs.autoLogin)
        assertTrue(loginPrefs.rememberPassword)
        assertEquals("pw-a", store.rememberedPassword())
    }

    @Test
    fun `autoOnlyPersistsSessionWithoutPassword`() {
        val prefs = MemoryKeyValueStore()
        val store = CredentialStore(prefs, JvmFakeCipher())
        store.saveSession(session("buyer_b"), rememberPassword = false, autoLogin = true, password = "pw-b")

        assertNotNull(store.loadSession(autoLoginOnly = true))
        assertNull(store.rememberedPassword())
        assertFalse(store.loginPrefs().rememberPassword)
    }

    @Test
    fun `neitherOnPersistsNoSession`() {
        val prefs = MemoryKeyValueStore()
        val store = CredentialStore(prefs, JvmFakeCipher())
        store.saveSession(session("buyer_c"), rememberPassword = false, autoLogin = false, password = "pw-c")
        assertNull(store.loadSession(autoLoginOnly = true))
        assertNull(store.rememberedPassword())
    }

    @Test
    fun `clearSessionKeepsRememberedPassword`() {
        val prefs = MemoryKeyValueStore()
        val store = CredentialStore(prefs, JvmFakeCipher())
        store.saveSession(session("buyer_a"), rememberPassword = true, autoLogin = true, password = "pw-a")
        store.clearSession()
        assertNull(store.loadSession(autoLoginOnly = true))
        assertEquals("pw-a", store.rememberedPassword())
    }

    @Test
    fun `clearAllSecretsRemovesPasswordAndToken`() {
        val prefs = MemoryKeyValueStore()
        val store = CredentialStore(prefs, JvmFakeCipher())
        store.saveSession(session("buyer_a"), rememberPassword = true, autoLogin = true, password = "pw-a")
        store.clearAllSecrets()
        assertNull(store.loadSession(autoLoginOnly = true))
        assertNull(store.rememberedPassword())
    }

    @Test
    fun `unavailableCipherDoesNotPersistSecret`() {
        val prefs = MemoryKeyValueStore()
        val store = CredentialStore(prefs, JvmFakeCipher(available = false))
        store.saveSession(session("buyer_a"), rememberPassword = true, autoLogin = true, password = "pw-a")
        assertNull(store.loadSession(autoLoginOnly = true))
        assertNull(store.rememberedPassword())
        // 不可用不得回退明文落盘。
        assertFalse(prefs.all().values.any { it?.contains("token-buyer_a") == true })
    }

    @Test
    fun `migrationRemovesLegacyPlaintextToken`() {
        val prefs = MemoryKeyValueStore()
        prefs.putString("token", "legacy-plain-token")
        val store = CredentialStore(prefs, JvmFakeCipher())
        store.migrateLegacyPlaintextToken()
        assertNull(prefs.raw("token"))
        // 能密封时迁移为密文令牌（IV/密文键存在），不再保留明文副本。
        assertNotNull(prefs.raw("tok.data"))
    }

    @Test
    fun `migrationWithoutCipherDropsPlaintext`() {
        val prefs = MemoryKeyValueStore()
        prefs.putString("token", "legacy-plain-token")
        val store = CredentialStore(prefs, JvmFakeCipher(available = false))
        store.migrateLegacyPlaintextToken()
        assertNull(prefs.raw("token"))
        assertNull(store.loadSession(autoLoginOnly = false))
    }

    @Test
    fun `secondAccountReplacesFirstAccountSecrets`() {
        val prefs = MemoryKeyValueStore()
        val store = CredentialStore(prefs, JvmFakeCipher())
        store.saveSession(session("buyer_a"), rememberPassword = true, autoLogin = true, password = "pw-a")
        store.saveSession(session("buyer_b"), rememberPassword = true, autoLogin = true, password = "pw-b")
        val restored = store.loadSession(autoLoginOnly = true)
        assertEquals("buyer_b", restored!!.username)
        assertEquals("pw-b", store.rememberedPassword())
    }

    @Test
    fun `passwordIsScopedByServerAndAccount`() {
        val prefs = MemoryKeyValueStore()
        val store = CredentialStore(prefs, JvmFakeCipher())
        val a = session("buyer_a")
        val b = session("buyer_b", token = "token-b")
        store.saveSession(a, rememberPassword = true, autoLogin = false, password = "pw-a")
        // 不同账号/不同服务槽位读不到 A 的密码，防串号。
        assertNull(store.rememberedPassword(b.serverUrl, b.username))
        assertEquals("pw-a", store.rememberedPassword(a.serverUrl, a.username))
    }

    @Test
    fun `clearPasswordRemovesOnlyTargetSlot`() {
        val prefs = MemoryKeyValueStore()
        val store = CredentialStore(prefs, JvmFakeCipher())
        val a = session("buyer_a")
        val b = session("buyer_b", token = "token-b")
        store.saveSession(a, rememberPassword = true, autoLogin = false, password = "pw-a")
        store.saveSession(b, rememberPassword = true, autoLogin = false, password = "pw-b")
        store.clearPassword(a.serverUrl, a.username)
        assertNull(store.rememberedPassword(a.serverUrl, a.username))
        assertEquals("pw-b", store.rememberedPassword(b.serverUrl, b.username))
    }

    @Test
    fun `expiredSessionClearsTokenAndPassword`() {
        val prefs = MemoryKeyValueStore()
        val store = CredentialStore(prefs, JvmFakeCipher())
        val expired = session("buyer_a").copy(expiresAt = "2000-01-01T00:00:00Z")
        store.saveSession(expired, rememberPassword = true, autoLogin = true, password = "pw-a")
        // 过期：不自动回登，令牌与密码材料一并清除。
        assertNull(store.loadSession(autoLoginOnly = true))
        assertNull(store.rememberedPassword())
        assertFalse(prefs.all().values.any { it == "pw-a" })
    }

    @Test
    fun `legacySingleSlotPasswordKeysRemovedOnSave`() {
        val prefs = MemoryKeyValueStore()
        prefs.putString("pwd.iv", "legacy-iv")
        prefs.putString("pwd.data", "legacy-data")
        val store = CredentialStore(prefs, JvmFakeCipher())
        store.saveSession(session("buyer_a"), rememberPassword = false, autoLogin = false, password = null)
        assertNull(prefs.raw("pwd.iv"))
        assertNull(prefs.raw("pwd.data"))
    }
}
