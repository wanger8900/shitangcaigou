package com.canteen.purchase

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.data.*
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.PhotoRequest
import com.canteen.purchase.sync.*
import com.canteen.purchase.ui.NewOrderScreen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.util.UUID

/** 专用模拟器，syncServerUrl 和相邻端口运行两份独立的 stage2 临时库。 */
class CriticalSyncTest {
    @get:Rule val compose = createComposeRule()
    private val app: CanteenApp = ApplicationProvider.getApplicationContext()
    private val db = Room.inMemoryDatabaseBuilder(app, PurchaseDatabase::class.java).build()
    private val repo = PurchaseRepository(db, app)
    private val dao = db.purchaseDao()
    private val api = SyncApi()
    private val sync = SyncManager(db, repo, SessionStore(app), app)
    private val number = "TEST-" + UUID.randomUUID()
    private val url get() = requireNotNull(InstrumentationRegistry.getArguments().getString("syncServerUrl"))
    private val form = OrderForm(number, merchant = "测试摊", paid = "20",
        lines = listOf(LineForm(1, "白菜", "10", "斤", "2")))

    @After fun close() {
        runBlocking {
            sync.shutdownAutoSync()
            dao.getAllPhotos().forEach { File(it.watermarkedPath).delete() }
        }
        db.close()
    }

    private fun jpeg(color: Int): File {
        val file = File.createTempFile("test", ".jpg", app.cacheDir)
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bitmap.recycle()
        return file
    }

    @Test fun restoreDraft() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            NewOrderScreen(repo, null, null, {}, {}, {}, {})
        }
        compose.onNodeWithTag("line_name_1").performTextInput("白菜")
        compose.onNodeWithTag("merchant_field").performScrollTo().performTextInput("测试摊")
        compose.waitUntil(10000) { runBlocking {
            dao.observeOrders().first().any { it.merchant == "测试摊" && dao.getLines(it.orderNo).size == 1 }
        } }
        val id = runBlocking { dao.observeOrders().first().single().orderNo }
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1000)
        compose.waitForIdle()
        compose.onNodeWithTag("line_name_1").assertTextContains("白菜")
        assertEquals("白菜", runBlocking { dao.getLines(id).single().name })
    }

    @Test fun isolateSameLogin() = runBlocking {
        sync.login(url, "buyer_a", "BuyerA-pass-123")
        repo.saveOrder(form)
        sync.logout()
        val other = url.substringBeforeLast(":") + ":" + (url.substringAfterLast(":").toInt() + 1)
        sync.login(other, "buyer_a", "BuyerA-pass-123")
        assertNull(repo.getOrder(number))
        sync.syncAll()
        assertEquals(404, api.getJson(other, sync.session.value!!.token, "/api/v1/orders/$number").code)
        sync.logout()
        sync.login(url, "buyer_a", "BuyerA-pass-123")
        assertNotNull(repo.getOrder(number))
        sync.syncAll()
        assertEquals(200, api.getJson(url, sync.session.value!!.token, "/api/v1/orders/$number").code)
    }

    @Test fun blockDescendantAfterConflict() = runBlocking {
        sync.login(url, "buyer_a", "BuyerA-pass-123")
        repo.saveOrder(form)
        sync.syncAll()
        val path = "/api/v1/orders/$number/reweighs"
        val token = sync.session.value!!.token
        val remote = JSONObject().put("event_id", "REMOTE-$number").put("line_no", 1)
            .put("received", "9").put("received_unit", "斤").put("expected_version", 0)
            .put("weighed_at", java.time.OffsetDateTime.now().toString())
        val first = api.postJson(url, token, path, remote)
        assertEquals(first.toString(), 200, first.code)
        repo.recordReweigh(number, 1, "11", "斤", "", jpeg(Color.BLUE))
        repo.recordReweigh(number, 1, "12", "斤", "读数更正", jpeg(Color.RED))
        repeat(2) { sync.syncAll() }
        val line = api.getJson(url, token, path).json()!!.getJSONArray("items").getJSONObject(0)
        assertEquals(1, line.getInt("current_version"))
        assertEquals(2, dao.getSyncStates().count { it.status == SyncStatus.CONFLICT })
        assertEquals(2, dao.getEventsForOrderOnce(number).size)
    }

    @Test fun uploadCameraAndAlbum() = runBlocking {
        sync.login(url, "buyer_a", "BuyerA-pass-123")
        repo.saveOrder(form)
        repo.savePhotoFromCapture(PhotoRequest(number, null, null, PhotoCategories.RECEIPT), jpeg(Color.GREEN))
        val file = jpeg(Color.RED)
        try {
            repo.savePhotoFromGallery(PhotoRequest(number, null, null, PhotoCategories.PAYMENT),
                android.net.Uri.fromFile(file))
        } finally { file.delete() }
        val outcome = sync.syncAll()
        assertTrue(outcome, dao.getSyncStates().all { it.status == SyncStatus.CONFIRMED })
        assertEquals(2, dao.getAllPhotos().size)
        val photos = api.getJson(url, sync.session.value!!.token, "/api/v1/orders/$number/photos")
        assertTrue(photos.toString(), photos.body.contains("payment") && photos.body.contains("receipt"))
    }
}
