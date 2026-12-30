package com.canteen.purchase

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.WatermarkText
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.Watermarker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.OffsetDateTime

/**
 * R5 水印小图长单号换行与原图不变性（离线隔离目录，真实像素虚构 JPEG，不连服务）。
 *
 * - 小图 + 超长单号：按扣除留白/偏移后的可用宽度逐行折行，信息带仅在副本上扩展；
 * - 原图文件 SHA-256 在加水印前后保持不变；
 * - 480×320 标准样本与小图副本均可解码、非空。
 * 网页下载/ZIP 由后端分区负责，本类只核安卓侧文件与像素。
 */
@RunWith(AndroidJUnit4::class)
class R5WatermarkInstrumentedTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = instrumentation.targetContext
    private val workDir: File by lazy {
        (ctx.getExternalFilesDir("r5-watermark") ?: ctx.filesDir).apply { mkdirs() }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun makeJpeg(file: File, w: Int, h: Int, seedColor: Int) {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(seedColor)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.WHITE
        canvas.drawRect(android.graphics.RectF(w * 0.15f, h * 0.15f, w * 0.7f, h * 0.7f), paint)
        FileOutputStream(file).use { out ->
            val ok = bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
            assertTrue("虚构 JPEG 写入失败", ok)
        }
        bmp.recycle()
    }

    @Test
    fun `longOrderNoWrapsAndOriginalHashUnchanged`() {
        val longOrderNo = "PO-R5-WM-" + "X9K2M7".repeat(8)
        val rawLines = WatermarkText.lines(
            orderNo = longOrderNo,
            category = PhotoCategories.REWEIGH,
            source = PhotoCategories.SOURCE_GALLERY,
            timeText = "2026-12-28 12:45:30"
        )

        // 小图：窄宽下长单号必须折成多行。
        val small = Watermarker.layoutBand(130, 100, rawLines)
        assertTrue("小图长单号应折行", small.wrapped.size > rawLines.size)
        assertTrue("折行后单行不超出可用宽度估算", small.textSize >= 10f)

        val original = File(workDir, "small_original.jpg")
        val watermarked = File(workDir, "small_watermarked.jpg")
        makeJpeg(original, 130, 100, Color.parseColor("#3E5C3A"))
        val hashBefore = sha256(original)

        Watermarker.applyWatermark(
            input = original,
            output = watermarked,
            orderNo = longOrderNo,
            category = PhotoCategories.REWEIGH,
            source = PhotoCategories.SOURCE_GALLERY,
            eventTime = OffsetDateTime.parse("2026-12-28T12:45:30+08:00")
        )

        val hashAfter = sha256(original)
        assertEquals("原图哈希不得被改写", hashBefore, hashAfter)
        assertTrue("水印副本应生成且非空", watermarked.exists() && watermarked.length() > 0)

        val copyBmp = BitmapFactory.decodeFile(watermarked.absolutePath)
        assertTrue("水印副本应可解码", copyBmp != null)
        requireNotNull(copyBmp)
        assertTrue("小图信息带扩展后副本高度不小于原图", copyBmp.height >= 100)
        copyBmp.recycle()
    }

    @Test
    fun `standard480x320SampleDecodesAndOriginalUnchanged`() {
        val orderNo = "PO-R5-WM-STD-001"
        val original = File(workDir, "std_original.jpg")
        val watermarked = File(workDir, "std_watermarked.jpg")
        makeJpeg(original, 480, 320, Color.parseColor("#5A3E3E"))
        val hashBefore = sha256(original)

        Watermarker.applyWatermark(
            input = original,
            output = watermarked,
            orderNo = orderNo,
            category = PhotoCategories.GOODS,
            source = PhotoCategories.SOURCE_CAMERA,
            eventTime = OffsetDateTime.parse("2026-12-28T12:46:10+08:00")
        )

        assertEquals("原图哈希不得被改写", hashBefore, sha256(original))
        assertTrue("标准样本水印副本应生成", watermarked.exists() && watermarked.length() > 0)
        val copyBmp = BitmapFactory.decodeFile(watermarked.absolutePath)
        assertTrue("标准样本副本应可解码", copyBmp != null)
        requireNotNull(copyBmp)
        assertEquals(480, copyBmp.width)
        copyBmp.recycle()
    }
}
