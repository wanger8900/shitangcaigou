package com.canteen.purchase.sync

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** 私有 SharedPreferences 键值存储实现。 */
class SharedPrefsKeyValueStore(context: Context, name: String = "account_session") : KeyValueStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }
}

/**
 * R6-B3：Android Keystore AES/GCM 密封本地凭据。
 *
 * - 主密钥留在 Android Keystore，不导出；仅把密文 + IV 写入应用私有 SP。
 * - 任一环节不可用即 [available]=false，调用方不得回退到明文落盘。
 * - 异常与日志不输出明文口令/令牌。
 */
class AndroidKeystoreCipher : SecretCipher {
    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "canteen_r2_credential_key"
        const val GCM_TAG_BITS = 128
        const val IV_BYTES = 12
    }

    private val cipher: Cipher?
    private val keyStore: KeyStore?

    override val available: Boolean

    init {
        var cs: Cipher? = null
        var ks: KeyStore? = null
        var ok = false
        try {
            ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!ks.containsAlias(KEY_ALIAS)) {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                generator.init(
                    KeyGenParameterSpec.Builder(KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
                generator.generateKey()
            }
            cs = Cipher.getInstance("AES/GCM/NoPadding")
            ok = true
        } catch (_: Throwable) {
            cs = null
            ks = null
            ok = false
        }
        cipher = cs
        keyStore = ks
        available = ok
    }

    override fun seal(plain: String): EncryptedSecret? {
        val c = cipher ?: return null
        return try {
            val iv = ByteArray(IV_BYTES).apply { java.security.SecureRandom().nextBytes(this) }
            val secretKey = keyStore?.getKey(KEY_ALIAS, null) ?: return null
            c.init(Cipher.ENCRYPT_MODE, secretKey, javax.crypto.spec.IvParameterSpec(iv))
            val sealed = c.doFinal(plain.toByteArray(Charsets.UTF_8))
            EncryptedSecret(
                iv = Base64.encodeToString(iv, Base64.NO_WRAP),
                data = Base64.encodeToString(sealed, Base64.NO_WRAP)
            )
        } catch (_: Throwable) {
            null
        }
    }

    override fun open(iv: String, data: String): String? {
        val c = cipher ?: return null
        return try {
            val secretKey = keyStore?.getKey(KEY_ALIAS, null) ?: return null
            val ivBytes = Base64.decode(iv, Base64.NO_WRAP)
            val sealed = Base64.decode(data, Base64.NO_WRAP)
            c.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, ivBytes))
            String(c.doFinal(sealed), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }
}
