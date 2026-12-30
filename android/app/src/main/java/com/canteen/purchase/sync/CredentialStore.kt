package com.canteen.purchase.sync

import java.security.MessageDigest
import java.time.OffsetDateTime

/**
 * R7-B1/B3：按服务 + 账号隔离的凭据存储（核心逻辑，可 JVM 单测）。
 *
 * - 令牌/密码材料仅以密文 + IV 落地；密钥由 [SecretCipher]（Android Keystore）保护。
 * - 密码材料按「服务地址 + 账号」分槽存放；切服务/换账号时清空原槽，不串号。
 * - 偏好（记住密码 / 自动登录 / 上次服务与账号）为非敏感信息，可明文存。
 * - 密码器不可用时不持久化任何秘密，仅保留本次内存会话，登录页给中文降级提示。
 * - 会话过期/失效后不保留可用令牌或密码材料，不自动回登。
 */
class CredentialStore(
    private val prefs: KeyValueStore,
    private val cipher: SecretCipher?
) {
    private companion object {
        const val PREF_REMEMBER = "prefs.remember"
        const val PREF_AUTO = "prefs.auto"
        const val PREF_SERVER = "prefs.server"
        const val PREF_USERNAME = "prefs.username"
        const val TOKEN_IV = "tok.iv"
        const val TOKEN_DATA = "tok.data"
        const val PWD_SLOT = "pwd.slot"
        const val PWD_IV_PREFIX = "pwd.iv."
        const val PWD_DATA_PREFIX = "pwd.data."
        // R5 遗留明文键，迁移后必须删除。
        const val LEGACY_TOKEN = "token"
        // R6 单一槽位遗留密码键，迁移后必须删除。
        const val LEGACY_PWD_IV = "pwd.iv"
        const val LEGACY_PWD_DATA = "pwd.data"
    }

    private fun seal(plain: String): EncryptedSecret? = cipher?.takeIf { it.available }?.seal(plain)

    private fun open(ivKey: String, dataKey: String): String? {
        val iv = prefs.getString(ivKey) ?: return null
        val data = prefs.getString(dataKey) ?: return null
        return cipher?.takeIf { it.available }?.open(iv, data)
    }

    /** 服务+账号归一化槽位标识；空服务/账号退化为统一空槽，避免误关联。 */
    private fun slotId(serverUrl: String?, username: String?): String {
        val raw = "${serverUrl?.trim().orEmpty()}|${username?.trim().orEmpty()}"
        if (raw == "|") return "anon"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun pwdIvKey(slot: String) = PWD_IV_PREFIX + slot
    private fun pwdDataKey(slot: String) = PWD_DATA_PREFIX + slot

    /** 清空当前活跃密码槽（含 R6 遗留单槽），不触碰令牌。其它服务/账号槽在各自保存时互斥覆盖。 */
    private fun clearAllPasswordSlots() {
        val activeSlot = prefs.getString(PWD_SLOT)
        if (!activeSlot.isNullOrBlank()) {
            prefs.remove(pwdIvKey(activeSlot))
            prefs.remove(pwdDataKey(activeSlot))
        }
        prefs.remove(LEGACY_PWD_IV)
        prefs.remove(LEGACY_PWD_DATA)
        prefs.remove(PWD_SLOT)
    }

    fun saveSession(
        session: AccountSession,
        rememberPassword: Boolean,
        autoLogin: Boolean,
        password: String?
    ) {
        // 非敏感会话字段
        prefs.putString(PREF_SERVER, session.serverUrl)
        prefs.putString(PREF_USERNAME, session.username)
        prefs.putString("displayName", session.displayName)
        prefs.putString("role", session.role)
        prefs.putString("expiresAt", session.expiresAt)
        prefs.putString(PREF_REMEMBER, rememberPassword.toString())
        prefs.putString(PREF_AUTO, autoLogin.toString())

        // 令牌仅在密码器可用时密封落盘。
        val sealedToken = seal(session.token)
        if (sealedToken != null) {
            prefs.putString(TOKEN_IV, sealedToken.iv)
            prefs.putString(TOKEN_DATA, sealedToken.data)
        } else {
            prefs.remove(TOKEN_IV); prefs.remove(TOKEN_DATA)
        }

        // 记住密码：按服务+账号分槽密封；未记住则清空全部密码槽，切账号不留旧密码。
        clearAllPasswordSlots()
        if (rememberPassword && !password.isNullOrBlank()) {
            val slot = slotId(session.serverUrl, session.username)
            val sealedPwd = seal(password)
            if (sealedPwd != null) {
                prefs.putString(PWD_SLOT, slot)
                prefs.putString(pwdIvKey(slot), sealedPwd.iv)
                prefs.putString(pwdDataKey(slot), sealedPwd.data)
            }
        }
    }

    /** 读取会话；[autoLoginOnly]=true 时仅“自动登录”偏好开启才恢复（只记密码不自动回登）。 */
    fun loadSession(autoLoginOnly: Boolean): AccountSession? {
        val auto = prefs.getString(PREF_AUTO)?.toBooleanStrictOrNull() == true
        if (autoLoginOnly && !auto) return null
        val serverUrl = prefs.getString(PREF_SERVER) ?: return null
        val username = prefs.getString(PREF_USERNAME) ?: return null
        val token = open(TOKEN_IV, TOKEN_DATA) ?: run {
            invalidateSession()
            return null
        }
        val expiresAt = prefs.getString("expiresAt") ?: return null
        val valid = try {
            OffsetDateTime.parse(expiresAt).toInstant().isAfter(java.time.Instant.now())
        } catch (_: Exception) {
            false
        }
        if (!valid) {
            // 过期/损坏：清掉可用令牌与自动登录，不自动回登。
            invalidateSession()
            return null
        }
        val displayName = prefs.getString("displayName") ?: username
        val role = prefs.getString("role") ?: "purchaser"
        return AccountSession(serverUrl, username, displayName, role, token, expiresAt)
    }

    /** 读取指定服务+账号记住的密码；槽位不符时返回 null（防串号）。 */
    fun rememberedPassword(serverUrl: String?, username: String?): String? {
        val slot = slotId(serverUrl, username)
        if (prefs.getString(PWD_SLOT) != slot) return null
        return open(pwdIvKey(slot), pwdDataKey(slot))
    }

    /** 读取当前已保存账号记住的密码（兼容旧调用路径）。 */
    fun rememberedPassword(): String? =
        rememberedPassword(prefs.getString(PREF_SERVER), prefs.getString(PREF_USERNAME))

    /** 清除指定服务+账号的密码材料；换服务/换账号/关闭记住时调用。 */
    fun clearPassword(serverUrl: String?, username: String?) {
        val slot = slotId(serverUrl, username)
        prefs.remove(pwdIvKey(slot))
        prefs.remove(pwdDataKey(slot))
        if (prefs.getString(PWD_SLOT) == slot) prefs.remove(PWD_SLOT)
    }

    fun loginPrefs(): LoginPrefs = LoginPrefs(
        rememberPassword = prefs.getString(PREF_REMEMBER)?.toBooleanStrictOrNull() == true,
        autoLogin = prefs.getString(PREF_AUTO)?.toBooleanStrictOrNull() == true,
        lastServerUrl = prefs.getString(PREF_SERVER),
        lastUsername = prefs.getString(PREF_USERNAME)
    )

    /** 仅清会话令牌与自动登录；保留“记住密码”材料（若开启）供下次手动登录。 */
    fun clearSession() {
        prefs.remove(TOKEN_IV); prefs.remove(TOKEN_DATA)
        prefs.putString(PREF_AUTO, false.toString())
    }

    /** 会话失效/过期：清令牌、自动登录与密码材料，不保留可回登信息。 */
    private fun invalidateSession() {
        prefs.remove(TOKEN_IV); prefs.remove(TOKEN_DATA)
        prefs.putString(PREF_AUTO, false.toString())
        clearAllPasswordSlots()
    }

    /** 清掉全部秘密与会话；切账号 / 退出彻底清理时调用。 */
    fun clearAllSecrets() {
        prefs.remove(TOKEN_IV); prefs.remove(TOKEN_DATA)
        clearAllPasswordSlots()
        prefs.remove(LEGACY_TOKEN)
    }

    /** 迁移 R5 遗留明文令牌：能密封则转密文，不能密封则直接删除，绝不保留明文副本。 */
    fun migrateLegacyPlaintextToken() {
        val legacy = prefs.getString(LEGACY_TOKEN) ?: return
        val sealed = seal(legacy)
        if (sealed != null) {
            prefs.putString(TOKEN_IV, sealed.iv)
            prefs.putString(TOKEN_DATA, sealed.data)
        }
        prefs.remove(LEGACY_TOKEN)
    }
}
