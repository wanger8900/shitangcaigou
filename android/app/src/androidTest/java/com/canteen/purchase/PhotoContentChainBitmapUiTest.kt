package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.data.PhotoEntity
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.Watermarker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * 阶段二 R3：照片内容链——两件同名商品配不同、可辨的虚构 JPEG（Bitmap.compress 生成真实像素，
 * 不用系统相机灰帧/仿真帧头图），原图 + 强制水印副本落库；从详情入口重开预览核对原图/水印，
 * 两张图案可辨、文件与水印路径相互独立。screenrecord 连续录像由宿主机在本类运行前后拉取存档。
 * 运行前清空应用数据并使用 FreshServer 隔离服务。
 */
@RunWith(AndroidJUnit4::class)
class PhotoContentChainBitmapUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18766"

    private val orderNo = "PO-R3-PHOTO-CHAIN-001"

    private fun waitTag(tag: String, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun scrollDetailTo(tag: String) {
        val list = composeRule.onNodeWithTag("order_detail_list")
        list.performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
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
        SystemClock.sleep(350)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r3-photo-chain") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private suspend fun awaitOrderConfirmed() {
        withTimeout(40000) {
            while (true) {
                val states = dao.getSyncStates()
                if (states.any { s -> s.orderNo == orderNo && s.itemType == "ORDER" && s.status == SyncStatus.CONFIRMED }) return@withTimeout
                delay(250)
            }
        }
    }

    /** 生成一张可辨图案 Bitmap：variant=1 红底白实心方块；variant=2 蓝底黄斜条纹。 */
    private fun drawDistinctBitmap(variant: Int): Bitmap {
        val w = 180
        val h = 140
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = if (variant == 1) Color.parseColor("#B3261E") else Color.parseColor("#1E5FB3")
        canvas.drawColor(bg)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        if (variant == 1) {
            paint.color = Color.WHITE
            canvas.drawRect(RectF(30f, 30f, 120f, 110f), paint)
        } else {
            paint.color = Color.parseColor("#F2C94C")
            paint.strokeWidth = 14f
            for (x in -h..w step 30) {
                canvas.drawLine(x.toFloat(), h.toFloat(), (x + h).toFloat(), 0f, paint)
            }
        }
        return bmp
    }

    private fun persistSyntheticPhoto(lineNo: Int, variant: Int, timeOffsetSec: Long): PhotoEntity = runBlocking {
        val originalsDir = File(app.filesDir, "photos/originals").apply { mkdirs() }
        val watermarkedDir = File(app.filesDir, "photos/watermarked").apply { mkdirs() }
        withContext(Dispatchers.IO) {
            val bmp = drawDistinctBitmap(variant)
            val photoId = "PH-R3-CHAIN-L$lineNo"
            val original = File(originalsDir, "${photoId}_original.jpg")
            FileOutputStream(original).use { out ->
                val ok = bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                assertTrue("原图 JPEG 写入失败", ok)
            }
            bmp.recycle()
            assertTrue("原图不得为空", original.exists() && original.length() > 0)

            val watermarked = File(watermarkedDir, "${photoId}_watermarked.jpg")
            val now = OffsetDateTime.now().plusSeconds(timeOffsetSec)
            Watermarker.applyWatermark(
                input = original,
                output = watermarked,
                orderNo = orderNo,
                category = PhotoCategories.GOODS,
                source = PhotoCategories.SOURCE_GALLERY,
                eventTime = now
            )
            assertTrue("水印副本应生成", watermarked.exists() && watermarked.length() > 0)

            val entity = PhotoEntity(
                photoId = photoId,
                orderNo = orderNo,
                lineNo = lineNo,
                reweighVersion = null,
                category = PhotoCategories.GOODS,
                source = PhotoCategories.SOURCE_GALLERY,
                originalPath = original.absolutePath,
                watermarkedPath = watermarked.absolutePath,
                eventTime = now.withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                eventTimeEpochMs = now.toInstant().toEpochMilli(),
                createdAt = System.currentTimeMillis()
            )
            dao.insertPhoto(entity)
            entity
        }
    }

    @Test
    fun twoSameNameLinesWithDistinctSyntheticPhotosReopenAndWatermarkPersist() {
        assertTrue("请先清空应用数据再运行照片内容链", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")

        runBlocking {
            app.syncManager.login(serverUrl, "buyer_a", "BuyerA-pass-123")
            assertTrue(app.syncManager.session.value?.username == "buyer_a")
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = "虚构R3照片链鸡蛋摊",
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2026-12-26 09:20",
                    paymentMethod = "现金垫付",
                    receiptStatus = "有票据",
                    lines = listOf(
                        LineForm(1, "鸡蛋", "2", "箱", "15"),
                        LineForm(2, "鸡蛋", "2", "箱", "15")
                    ),
                    paid = "60",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            app.syncManager.syncAll()
            awaitOrderConfirmed()
        }

        // 两行同名“鸡蛋”各挂一张图案不同的可辨虚构 JPEG。
        val photo1 = persistSyntheticPhoto(1, 1, 0)
        val photo2 = persistSyntheticPhoto(2, 2, 1)

        runBlocking {
            val photos = dao.getPhotosForOrderOnce(orderNo)
            assertEquals("两行各挂 1 张实物照片", 2, photos.size)
            val originals = photos.map { File(it.originalPath) }
            val watermarks = photos.map { File(it.watermarkedPath) }
            originals.forEach { assertTrue("原图应存在：${it.absolutePath}", it.exists() && it.length() > 0) }
            watermarks.forEach { assertTrue("水印副本应存在：${it.absolutePath}", it.exists() && it.length() > 0) }
            // 两张原图字节不同（图案可辨），水印路径与拍摄时间相互独立。
            val bytes1 = originals[0].readBytes()
            val bytes2 = originals[1].readBytes()
            assertFalse("两张虚构照片内容不得相同", bytes1.contentEquals(bytes2))
            assertTrue("两张水印路径不得相同", photos[0].watermarkedPath != photos[1].watermarkedPath)
            assertTrue("两张拍摄时间应不同", photos[0].eventTime != photos[1].eventTime)
        }

        // 进入记录列表并打开详情。
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_$orderNo" + "_1"))
        composeRule.onNodeWithTag("record_edit_${orderNo}_1").performClick()
        waitTag("correction_open_detail")
        composeRule.onNodeWithTag("correction_open_detail").performClick()
        waitText("采购单详情")

        // 两张行级实物缩略图均应展示。
        runBlocking {
            val lines = dao.getLines(orderNo).map { "L${it.lineNo}:${it.name}" }
            val photos = dao.getPhotosForOrderOnce(orderNo).map { "P${it.lineNo}:${it.category}" }
            assertTrue("诊断 lines=$lines photos=$photos", lines.isNotEmpty() && photos.size == 2)
        }
        scrollDetailTo("photo_gallery_line1_physical")
        waitTag("photo_gallery_line1_physical")
        waitTag("photo_thumbs_line1_physical")
        scrollDetailTo("photo_gallery_line2_physical")
        waitTag("photo_gallery_line2_physical")
        waitTag("photo_thumbs_line2_physical")
        scrollDetailTo("photo_thumb_line1_physical_0")
        shot("r3_chain_01_two_distinct_physical_thumbs.png")

        // 点开第 1 张：原图/水印可切换，原图预览可见。
        scrollDetailTo("photo_thumb_line1_physical_0")
        composeRule.onNodeWithTag("photo_thumb_line1_physical_0").performClick()
        waitTag("watermark_preview_image")
        composeRule.onNodeWithTag("preview_show_original").performClick()
        waitTag("original_preview_image")
        composeRule.onNodeWithTag("preview_show_watermark").performClick()
        waitTag("watermark_preview_image")
        SystemClock.sleep(500)
        shot("r3_chain_02_line1_preview_original_watermark.png")
        composeRule.onNodeWithTag("watermark_preview_close").performClick()

        // 重开第 2 张（不同图案）。
        scrollDetailTo("photo_thumb_line2_physical_0")
        composeRule.onNodeWithTag("photo_thumb_line2_physical_0").performClick()
        waitTag("watermark_preview_image")
        composeRule.onNodeWithTag("preview_show_original").performClick()
        waitTag("original_preview_image")
        SystemClock.sleep(500)
        shot("r3_chain_03_line2_preview_original.png")
        composeRule.onNodeWithTag("watermark_preview_close").performClick()

        // 最终库态复核：两张照片仍在、路径与字节保持。
        runBlocking {
            val photos = dao.getPhotosForOrderOnce(orderNo)
            assertEquals("重开后两张照片仍保留", 2, photos.size)
            assertTrue(photos[0].originalPath.isNotBlank())
            assertTrue(photos[1].originalPath.isNotBlank())
            assertTrue(File(photos[0].watermarkedPath).exists())
            assertTrue(File(photos[1].watermarkedPath).exists())
            assertNotNull(photo1)
            assertNotNull(photo2)
        }
    }

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }
}
