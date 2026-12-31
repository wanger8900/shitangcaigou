package com.canteen.purchase

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.*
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
import com.canteen.purchase.ui.PendingScreen
import com.canteen.purchase.ui.NewOrderScreen
import com.canteen.purchase.calc.RecordQuery
import com.canteen.purchase.calc.RecordOrder
import com.canteen.purchase.calc.RecordLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.util.UUID

/** 专用模拟器，syncServerUrl 指向全新的 stage2 临时库。 */
class HighPriorityTest {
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

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(app.getExternalFilesDir("high-review"), "$name.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        image.recycle()
    }

    @Test fun reopenBlankPhotoRowAndAddProduct() {
        runBlocking {
            repo.saveDraft(form.copy(lines = form.lines + LineForm(2, "番茄", "1", "斤", "3")))
            repo.savePhotoFromCapture(PhotoRequest(number, 2, null, PhotoCategories.GOODS), jpeg(Color.BLUE))
            repo.saveDraft(form.copy(lines = form.lines + LineForm(2)))
        }
        compose.setContent {
            NewOrderScreen(repo, number, null, {}, {}, {}, {}, initialFocusLineNo = 2)
        }
        compose.waitUntil(10000) {
            compose.onAllNodesWithTag("remove_line_blocked_2").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("remove_line_blocked_2").performScrollTo()
        screenshot("draft")
        compose.onNodeWithTag("add_line_button").performScrollTo().performClick()
        compose.onNodeWithTag("line_name_3").performScrollTo().performTextInput("土豆")
        compose.onNodeWithTag("line_name_3").assertTextContains("土豆")
        assertEquals(2, runBlocking { dao.getAllPhotos().single().lineNo })
    }

    @Test fun roundEachOrderBeforeAdding() = runBlocking {
        val orders = (1..2).map {
            val key = "$number-$it"
            repo.saveOrder(form.copy(orderNo = key, paid = "1.005",
                lines = listOf(LineForm(1, "白菜", "1", "斤", "1.005"))))
            val saved = requireNotNull(repo.getOrder(key))
            assertEquals("1.01", saved.paid)
            // 旧库中还可能保留三位小数。
            RecordOrder(key, saved.merchant, saved.purchasedAt, "1.005", false, false, emptyList())
        }
        assertEquals("2.02", RecordQuery.group(orders, RecordLevel.DAY).single().paid.toPlainString())
    }

    @Test fun failedPhotoLeavesEditableDraft() = runBlocking {
        repo.saveDraft(form)
        val request = PhotoRequest(number, null, null, PhotoCategories.RECEIPT)
        val broken = File.createTempFile("bad", ".jpg", app.cacheDir)
        val failed = runCatching {
            repo.finalizeDraft(form, emptySet()) { repo.savePhotoFromCapture(request, broken) }
        }
        assertTrue(failed.isFailure)
        assertTrue(requireNotNull(repo.getOrder(number)).isDraft)
        assertTrue(dao.getSyncStates().isEmpty())
        val revised = form.copy(paid = "30", lines = listOf(LineForm(1, "白菜", "10", "斤", "3")))
        repo.finalizeDraft(revised, emptySet()) { repo.savePhotoFromCapture(request, jpeg(Color.GREEN)) }
        assertEquals("30.00", repo.getOrder(number)?.paid)
        assertEquals(1, dao.getAllPhotos().size)
        assertTrue(runCatching { repo.saveOrder(form) }.isFailure)
        assertEquals(number, repo.saveOrder(revised))
    }

    @Test fun preservePhotoLineWhenBlank() = runBlocking {
        val two = form.copy(lines = form.lines + LineForm(2, "番茄", "1", "斤", "3"))
        repo.saveDraft(two)
        repo.savePhotoFromCapture(PhotoRequest(number, 2, null, PhotoCategories.GOODS), jpeg(Color.GREEN))
        repo.saveDraft(form.copy(lines = form.lines + LineForm(2)))
        val stored = repo.getLines(number)
        assertEquals(listOf(1, 2), stored.map { it.lineNo })
        val next = stored.maxOf { it.lineNo } + 1
        val added = form.copy(lines = form.lines + LineForm(2) + LineForm(next, "土豆", "1", "斤", "0"))
        repo.saveDraft(added)
        assertEquals(3, next)
        assertTrue(runCatching { repo.saveOrder(added) }.isFailure)
        assertEquals(2, dao.getAllPhotos().single().lineNo)
        assertTrue(repo.getOrder(number)!!.isDraft)
    }

    @Test fun voidEvenWithMatchingCachedVersions() = runBlocking {
        sync.login(url, "buyer_a", "BuyerA-pass-123")
        val owner = sync.session.value!!.localOwner
        repo.saveOrder(form)
        sync.syncAll()
        sync.refreshReviewTasks()
        val cached = requireNotNull(dao.getReviewState(number, owner))
        assertFalse(ReviewSnapshot.parse(cached)!!.voided)
        val admin = api.login(url, "admin_a", "AdminA-pass-789").getString("token")
        val response = api.postJson(url, admin, "/api/v1/admin/orders/$number/review-events",
            JSONObject().put("event_id", "VOID-$number").put("action", "admin_void")
                .put("reason", "重复单").put("basis", "票据"))
        assertEquals(response.toString(), 200, response.code)
        // 模拟版本字段已一致但作废位未刷新的缓存。
        dao.upsertReviewState(cached.copy(latestEventVersion = 1))
        sync.refreshReviewTasks()
        val state = dao.getReviewState(number, owner)
        assertTrue(ReviewSnapshot.parse(state)!!.voided)
        assertEquals(1, state!!.latestEventVersion)
    }

    @Test fun lateResponsesCannotOverwriteNextLogin() = runBlocking {
        for (mode in listOf("tasks", "week", "expired")) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val first = AccountSession("http://127.0.0.1:${server.localPort}", "a", "甲", "purchaser",
                    "old", "2099-01-01T00:00:00Z")
                sync.setSessionForTest(first)
                val request = launch(Dispatchers.IO) {
                    if (mode == "tasks") sync.refreshReviewTasks() else sync.refreshWeeklyStatus()
                }
                withContext(Dispatchers.IO) {
                    server.soTimeout = 8000
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) Unit
                        sync.setSessionForTest(first.copy(username = "b", token = "new", localOwner = "b"))
                        val status = if (mode == "expired") "401 Unauthorized" else "200 OK"
                        val data = if (mode == "tasks")
                            """{"tasks":[{"order_no":"PRIVATE","review_status":"returned","latest_note":"补件"}]}"""
                        else """{"week_start":"2026-12-21","order_nos":["PRIVATE"]}"""
                        socket.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${data.toByteArray().size}\r\nConnection: close\r\n\r\n$data").toByteArray())
                    }
                }
                request.join()
                assertEquals("new", sync.session.value?.token)
                assertTrue(sync.reviewTasks.value.isEmpty())
                assertNull(sync.weekly.value)
            }
        }
    }

    @Test fun reconfirmHistoricalWeekFromPicker() {
        val week = "2025-12-29"
        val owner = runBlocking {
            sync.login(url, "buyer_b", "BuyerB-pass-456")
            val key = sync.session.value!!.localOwner
            repo.saveOrder(form.copy(purchasedAtText = "2025-12-30 12:00"))
            sync.syncAll()
            sync.refreshWeeklyStatus()
            val original = requireNotNull(sync.loadHistoricalWeek(week, key))
            assertEquals(listOf(number), original.orderNos)
            sync.confirmWeek(original, key)
            assertTrue(sync.loadHistoricalWeek(week, key)!!.submissionConfirmed)
            repo.savePhotoFromCapture(PhotoRequest(number, null, null, PhotoCategories.RECEIPT), jpeg(Color.RED))
            sync.syncAll()
            assertTrue(sync.loadHistoricalWeek(week, key)!!.needsReconfirmation)
            key
        }
        val current = sync.weekly.value
        compose.setContent {
            PendingScreen(repo, sync, sync.session.value, { _, _, _ -> }, {})
        }
        compose.waitForIdle()
        compose.onNodeWithTag("pending_list").performScrollToNode(hasTestTag("week_picker"))
        compose.onNodeWithTag("week_picker").performClick()
        compose.onNodeWithTag("week_option_$week").performClick()
        compose.waitUntil(15000) {
            compose.onAllNodesWithText("重新确认该周资料").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("weekly_confirm_button").performScrollTo()
        screenshot("historical")
        compose.onNodeWithTag("weekly_confirm_button").performClick()
        compose.waitUntil(15000) {
            compose.onAllNodesWithText("已按所属周", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        val updated = runBlocking { sync.loadHistoricalWeek(week, owner)!! }
        assertTrue(updated.submissionConfirmed)
        assertEquals(2, updated.confirmationCount)
        assertEquals(current?.weekStart, sync.weekly.value?.weekStart)
        assertEquals(current?.confirmationCount, sync.weekly.value?.confirmationCount)
    }
}
