package com.canteen.purchase.data

import com.canteen.purchase.sync.KeyValueStore

/**
 * R7：本机升级标记与同步暂停状态的纯逻辑存储（可 JVM 单测）。
 *
 * - 旧空商家兼容：不做破坏性 Room 迁移。首次在 R7 启动时记录“升级截止时间”，
 *   该时间之前已正式保存、离线从未上传的记录视为旧记录（legacy），上传时带兼容标记；
 *   截止时间之后新建的单一律按新单校验，草稿转正式同样拦截空商家。
 * - 同步暂停：按服务 + 账号持久化“主动暂停”闭锁；重启/网络恢复不自动重传，
 *   只有本人在本机继续才解除闭锁。自然断网（未主动暂停）仍允许自动续传。
 */
class AppStateStore(
    private val prefs: KeyValueStore,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private companion object {
        const val LEGACY_CUTOFF_MS = "legacy.cutoff_ms"
        const val SYNC_PAUSED_PREFIX = "sync.paused."
    }

    private fun slotId(serverUrl: String?, username: String?): String =
        "${serverUrl?.trim().orEmpty()}|${username?.trim().orEmpty()}"

    /** 首次启动记录截止时间；已存在则不回写，避免把后续新建单误判为旧记录。 */
    fun ensureLegacyCutoff() {
        if (prefs.getString(LEGACY_CUTOFF_MS) == null) {
            prefs.putString(LEGACY_CUTOFF_MS, clock().toString())
        }
    }

    /**
     * 是否属于升级前已正式保存、离线从未上传的旧记录。
     * 判定基准为「正式保存时间」（`savedAt`，草稿转正式时才写入），**不是** `createdAt`：
     * 草稿转正式会保留原 `createdAt`，若按创建时间判定会把升级后才转正式的旧草稿误标旧单。
     * 无截止时间（全新安装）一律按新单处理；调用方须仅对正式单调用。
     */
    fun isLegacyFormalOrder(formalSavedAtMs: Long?): Boolean {
        val cutoff = prefs.getString(LEGACY_CUTOFF_MS)?.toLongOrNull() ?: return false
        return formalSavedAtMs != null && formalSavedAtMs <= cutoff
    }

    fun setSyncPaused(serverUrl: String?, username: String?, paused: Boolean) {
        val key = SYNC_PAUSED_PREFIX + slotId(serverUrl, username)
        if (paused) prefs.putString(key, true.toString()) else prefs.remove(key)
    }

    fun isSyncPaused(serverUrl: String?, username: String?): Boolean =
        prefs.getString(SYNC_PAUSED_PREFIX + slotId(serverUrl, username))?.toBooleanStrictOrNull() == true

    /** 退出/切换账号时清掉该账号的暂停闭锁。 */
    fun clearAccount(serverUrl: String?, username: String?) {
        prefs.remove(SYNC_PAUSED_PREFIX + slotId(serverUrl, username))
    }
}
