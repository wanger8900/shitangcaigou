package com.canteen.purchase

import android.app.Application
import com.canteen.purchase.data.CommonDataStore
import com.canteen.purchase.data.PurchaseDatabase
import com.canteen.purchase.data.PurchaseRepository
import com.canteen.purchase.sync.SessionStore
import com.canteen.purchase.sync.SyncManager
import kotlinx.coroutines.runBlocking

class CanteenApp : Application() {
    val database: PurchaseDatabase by lazy { PurchaseDatabase.create(this) }
    val repository: PurchaseRepository by lazy { PurchaseRepository(database, this) }
    val commonData: CommonDataStore by lazy { CommonDataStore(this) }
    val sessionStore: SessionStore by lazy { SessionStore(this) }
    val syncManager: SyncManager by lazy { SyncManager(database, repository, sessionStore, this) }

    override fun onCreate() {
        super.onCreate()
        // R9-A02 启动恢复扫描：后台比对成品文件/登记记录/结果不明队列，失败不阻断进入应用。
        Thread {
            runCatching { runBlocking { repository.refreshRecovery() } }
        }.start()
    }
}