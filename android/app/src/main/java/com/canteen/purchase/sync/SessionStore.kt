package com.canteen.purchase.sync

import android.content.Context
import android.net.Uri
import java.time.OffsetDateTime

data class AccountSession(
    val serverUrl: String,
    val username: String,
    val displayName: String,
    val role: String,
    val token: String,
    val expiresAt: String,
    // Room、待传队列及常用资料共用同一归属键，接口仍使用原始账号。
    val localOwner: String = "$serverUrl|$username"
)

/**
 * R6-B1/B3：会话与登录偏好门面。
 * 令牌/密码材料由 [CredentialStore] 按服务+账号密封落盘；本类只做服务地址校验与对外协调。
 */
class SessionStore(context: Context) {
    private val appContext = context.applicationContext
    private val keyValueStore = SharedPrefsKeyValueStore(appContext)
    private val cipher = AndroidKeystoreCipher()
    private val credentials = CredentialStore(keyValueStore, cipher)

    /** 系统密钥库是否可用；不可用时登录页应降级为仅手动登录并提示。 */
    val secretStoreAvailable: Boolean get() = cipher.available

    init {
        credentials.migrateLegacyPlaintextToken()
        // 只在升级首次启动记录旧库最后一次已知的服务和账号，后续切换不得重绑。
        val binding = appContext.getSharedPreferences("purchase_owner_scope", Context.MODE_PRIVATE)
        if (!binding.contains("legacy")) {
            val old = credentials.loginPrefs()
            val legacy = if (old.lastServerUrl != null && old.lastUsername != null)
                "${old.lastServerUrl}|${old.lastUsername}" else ""
            check(binding.edit().putString("legacy", legacy).commit())
        }
    }

    fun scoped(session: AccountSession): AccountSession {
        val binding = appContext.getSharedPreferences("purchase_owner_scope", Context.MODE_PRIVATE)
        val key = "${session.serverUrl}|${session.username}"
        return session.copy(localOwner = if (binding.getString("legacy", "") == key) session.username else key)
    }

    fun validateServerUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        val uri = try {
            Uri.parse(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("服务器地址格式不正确")
        }
        val scheme = uri.scheme?.lowercase() ?: throw IllegalArgumentException("服务器地址需要 http:// 或 https://")
        val host = uri.host?.lowercase() ?: throw IllegalArgumentException("服务器地址缺少主机名")
        if (!uri.userInfo.isNullOrBlank() || !uri.query.isNullOrBlank() || !uri.fragment.isNullOrBlank()) {
            throw IllegalArgumentException("服务器地址不能包含账号信息、查询参数或片段")
        }
        val debuggable = (appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val loopbackOrEmulator = host in setOf("10.0.2.2", "127.0.0.1", "localhost", "::1")
        if (scheme == "http") {
            if (!debuggable) {
                throw IllegalArgumentException("正式构建只允许 https:// 连接，不放宽传输保护")
            }
            if (!loopbackOrEmulator) {
                throw IllegalArgumentException("调试连接仅允许本机回环或模拟器 10.0.2.2，不能连接其他 http 地址")
            }
        } else if (scheme != "https") {
            throw IllegalArgumentException("服务器地址只支持 http（仅本机调试）或 https")
        }
        return trimmed
    }

    fun save(session: AccountSession, rememberPassword: Boolean, autoLogin: Boolean, password: String?) {
        credentials.saveSession(session, rememberPassword, autoLogin, password)
    }

    /** 兼容旧直播会话路径：视同“自动登录”已保存，便于既有种子/回归用例恢复。 */
    fun save(session: AccountSession) {
        credentials.saveSession(session, rememberPassword = false, autoLogin = true, password = null)
    }

    /** [autoLoginOnly]=true：仅自动登录偏好开启才恢复会话（只记密码不自动回登）。 */
    fun load(autoLoginOnly: Boolean = true): AccountSession? = credentials.loadSession(autoLoginOnly)

    fun loginPrefs(): LoginPrefs = credentials.loginPrefs()

    /** 上次记住的密码材料（仅“记住密码”场景手动回填；不用于自动登录）。 */
    fun rememberedPassword(): String? = credentials.rememberedPassword()

    /** 关闭“记住密码”或切换账号时清除对应槽位密码材料。 */
    fun clearPassword(serverUrl: String?, username: String?) = credentials.clearPassword(serverUrl, username)

    /** 退出/失效：清会话令牌与自动登录；保留记住的密码材料（若开启）。 */
    fun clearSession() = credentials.clearSession()

    fun clear() = credentials.clearAllSecrets()

    private fun validateExpiry(expiresAt: String): Boolean = try {
        OffsetDateTime.parse(expiresAt).toInstant().isAfter(java.time.Instant.now())
    } catch (_: Exception) {
        false
    }
}
