package com.canteen.purchase.sync

/**
 * R6-B3：凭据安全存储的可测抽象。
 *
 * 核心逻辑（命名空间、存取、迁移、偏好）只依赖本文件接口，不直接触达 Android 框架，
 * 便于在 JVM 单测中用内存实现与伪密码器覆盖；Android 实现见 [AndroidKeystoreCipher] 与
 * [SharedPrefsKeyValueStore]。
 */

/** 键值存储抽象；Android 侧由私有 SharedPreferences 落地。 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun remove(key: String)
    fun clear()
}

/** 一次密封结果：IV 与密文（含 GCM 认证标签）均 Base64。 */
data class EncryptedSecret(val iv: String, val data: String)

/** 对称密码器抽象；[available]=false 表示系统密钥库不可用，调用方不得落盘明文。 */
interface SecretCipher {
    val available: Boolean
    fun seal(plain: String): EncryptedSecret?
    fun open(iv: String, data: String): String?
}

/** 登录偏好（非敏感）：是否记住密码、是否自动登录、上次服务地址与账号。 */
data class LoginPrefs(
    val rememberPassword: Boolean = false,
    val autoLogin: Boolean = false,
    val lastServerUrl: String? = null,
    val lastUsername: String? = null
)
