package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.PhotoEntity
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.Watermarker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * R5 二轮 乙-2a：同名两件行级照片归属（离线隔离数据，不连服务）。
 *
 * 构造同名“鸡蛋”两行（10 斤 / 5 斤），仅给第二行挂一张真实像素虚构 JPEG；
 * 断言详情页第二行缩略图槽位存在、第一行槽位无缩略图，离开再重开归属不变；
 * 数据库层复核照片 lineNo=2、第一行无照片，不串到第一行。
 */
@RunWith(AndroidJUnit4::class)
class R5Round2PhotoOwnershipUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()

    private val orderNo = "PO-R2-PHOTO-001"

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitNoTag(tag: String, timeout: Long = 6000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(250)
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(300)
        val bmp = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r5-round2-photo") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    @Before
    fun setUp() = runBlocking {
        dao.getFormalOrders().forEach { dao.deleteOrder(it.orderNo) }
    }

    private fun drawDistinctBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(180, 140, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.parseColor("#1E5FB3"))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.parseColor("#F2C94C")
        canvas.drawRect(RectF(30f, 30f, 150f, 110f), paint)
        return bmp
    }

    private suspend fun persistLine2Photo() {
        val originalsDir = File(app.filesDir, "photos/originals").apply { mkdirs() }
        val watermarkedDir = File(app.filesDir, "photos/watermarked").apply { mkdirs() }
        withContext(Dispatchers.IO) {
            val bmp = drawDistinctBitmap()
            val photoId = "PH-R2-OWN-L2"
            val original = File(originalsDir, "${photoId}_original.jpg")
            FileOutputStream(original).use { out ->
                val ok = bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                assertTrue("原图 JPEG 写入失败", ok)
            }
            bmp.recycle()
            val watermarked = File(watermarkedDir, "${photoId}_watermarked.jpg")
            val now = OffsetDateTime.now().withNano(0)
            Watermarker.applyWatermark(
                input = original,
                output = watermarked,
                orderNo = orderNo,
                category = PhotoCategories.GOODS,
                source = PhotoCategories.SOURCE_GALLERY,
                eventTime = now
            )
            dao.insertPhoto(
                PhotoEntity(
                    photoId = photoId,
                    orderNo = orderNo,
                    lineNo = 2,
                    reweighVersion = null,
                    category = PhotoCategories.GOODS,
                    source = PhotoCategories.SOURCE_GALLERY,
                    originalPath = original.absolutePath,
                    watermarkedPath = watermarked.absolutePath,
                    eventTime = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                    eventTimeEpochMs = now.toInstant().toEpochMilli(),
                    createdAt = System.currentTimeMillis()
                )
            )
        }
    }

    private fun seedOrder() = runBlocking {
        dao.upsertOrder(
            OrderEntity(
                orderNo = orderNo,
                purchaser = "测试采购员甲",
                merchant = "虚构二轮归属鸡蛋摊",
                purchasedAt = "2026-12-28T09:30:00+08:00",
                paymentMethod = "现金垫付",
                receiptStatus = "有票据",
                paid = "75",
                refund = "0",
                reimbursed = "0",
                differenceReason = "",
                isDraft = false,
                createdAt = System.currentTimeMillis(),
                savedAt = System.currentTimeMillis(),
                ownerUsername = null
            )
        )
        dao.insertLines(
            listOf(
                OrderLineEntity(orderNo, 1, "鸡蛋", "10", "斤", "5", "50.00"),
                OrderLineEntity(orderNo, 2, "鸡蛋", "5", "斤", "5", "25.00")
            )
        )
        persistLine2Photo()
    }

    @Test
    fun `line2PhotoAttributedOnlyToLine2AndReopenKeepsOwnership`() {
        seedOrder()

        // 库态：仅第二行照片，第一行无。
        runBlocking {
            val photos = dao.getPhotosForOrderOnce(orderNo)
            assertEquals("仅第二行挂 1 张实物照", 1, photos.size)
            assertEquals(2, photos.first().lineNo)
            assertTrue(photos.none { it.lineNo == 1 })
        }

        waitTag("nav_records")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_${orderNo}_1"))
        composeRule.onNodeWithTag("record_edit_${orderNo}_1").performClick()
        waitText("采购单详情")

        // 第二行实物缩略图槽位应存在；第一行无缩略图槽位。
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("photo_thumbs_line2_physical"))
        waitTag("photo_thumbs_line2_physical")
        waitNoTag("photo_thumbs_line1_physical")
        shot("R2_照片归属_详情_仅第二行缩略图.png")

        // 点开第二行缩略图，预览可打开（不串到第一行）。
        composeRule.onNodeWithTag("photo_thumb_line2_physical_0").performClick()
        waitTag("watermark_preview_image")
        SystemClock.sleep(300)
        shot("R2_照片归属_第二行预览.png")
        composeRule.onNodeWithTag("watermark_preview_close").performClick()

        // 返回记录页再重进详情，归属保持。
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("record_edit_${orderNo}_1").performClick()
        waitText("采购单详情")
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("photo_thumbs_line2_physical"))
        waitTag("photo_thumbs_line2_physical")
        waitNoTag("photo_thumbs_line1_physical")
        shot("R2_照片归属_重开后归属不变.png")

        // 重开后库态复核。
        runBlocking {
            val photos = dao.getPhotosForOrderOnce(orderNo)
            assertEquals(1, photos.size)
            assertEquals(2, photos.first().lineNo)
            assertFalse("第一行不应挂照片", photos.any { it.lineNo == 1 })
        }
    }
}
