package com.canteen.purchase.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.exifinterface.media.ExifInterface
import com.canteen.purchase.calc.WatermarkText
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * 读取原图，生成带强制文字水印的副本；原图文件保持不动。
 *
 * 水印信息带按“扣除左右留白与文字偏移后的可用宽度”逐行量宽排版：
 * 长单号等单行超长时按字符折行；信息带高度不足时，只在副本底部扩展信息带，不改动原图。
 */
object Watermarker {
    private val TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private const val MIN_TEXT_SIZE = 10f

    fun applyWatermark(
        input: File,
        output: File,
        orderNo: String,
        category: String,
        source: String,
        eventTime: OffsetDateTime
    ) {
        val decoded = decodeScaled(input, 2048) ?: throw IOException("无法解码图片")
        val oriented = applyExifOrientation(input, decoded)
        var mutable = oriented.copy(Bitmap.Config.ARGB_8888, true) ?: throw IOException("无法创建水印画布")
        if (oriented !== mutable) oriented.recycle()
        try {
            val rawLines = WatermarkText.lines(
                orderNo = orderNo,
                category = category,
                source = source,
                timeText = eventTime.format(TIME_FORMAT)
            )
            val layout = layoutBand(mutable.width, mutable.height, rawLines)
            if (layout.extended) {
                // 仅给副本向下扩展信息带高度；原图文件不被改写。
                val extraHeight = (layout.bandBottom - mutable.height).toInt()
                if (extraHeight > 0) {
                    val extended = Bitmap.createBitmap(
                        mutable.width,
                        mutable.height + extraHeight,
                        Bitmap.Config.ARGB_8888,
                        true
                    )
                    val baseCanvas = Canvas(extended)
                    baseCanvas.drawColor(Color.WHITE)
                    baseCanvas.drawBitmap(mutable, 0f, 0f, null)
                    mutable.recycle()
                    mutable = extended
                }
            }
            val canvas = Canvas(mutable)
            drawBand(canvas, mutable.width, mutable.height, layout)
            FileOutputStream(output).use { stream ->
                val ok = mutable.compress(Bitmap.CompressFormat.JPEG, 92, stream)
                if (!ok) throw IOException("写入水印图片失败")
            }
        } finally {
            if (!mutable.isRecycled) mutable.recycle()
        }
    }

    internal data class BandLayout(
        val wrapped: List<String>,
        val textSize: Float,
        val lineHeight: Float,
        val bandTop: Float,
        val bandBottom: Float,
        val bandHeight: Float,
        val textLeft: Float,
        val extended: Boolean
    )

    internal fun layoutBand(width: Int, height: Int, rawLines: List<String>): BandLayout {
        val margin = width * 0.028f
        val padding = width * 0.028f
        val textOffset = width * 0.012f
        val availableWidth = width - 2f * margin - 2f * padding - textOffset
        val availableImage = height - 2f * margin
        val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        var textSize = maxOf(22f, width * 0.036f)
        var wrapped: List<String> = emptyList()
        var lineHeight = textSize * 1.38f
        var bandHeight = 0f
        while (true) {
            measurePaint.textSize = textSize
            wrapped = rawLines.flatMap { wrapLine(measurePaint, it, availableWidth) }
            lineHeight = textSize * 1.38f
            bandHeight = wrapped.size * lineHeight + 2f * padding
            if (bandHeight <= availableImage || textSize <= MIN_TEXT_SIZE) {
                val extended = bandHeight > availableImage
                val bandBottom = if (extended) {
                    height + (bandHeight - availableImage) - margin
                } else {
                    height - margin
                }
                val bandTop = bandBottom - bandHeight
                return BandLayout(
                    wrapped = wrapped,
                    textSize = textSize,
                    lineHeight = lineHeight,
                    bandTop = bandTop,
                    bandBottom = bandBottom,
                    bandHeight = bandHeight,
                    textLeft = margin + padding + textOffset,
                    extended = extended
                )
            }
            textSize = maxOf(MIN_TEXT_SIZE, textSize * 0.9f)
        }
    }

    /** 按可用宽度逐字符折行；空白不产生多余空段。 */
    private fun wrapLine(paint: Paint, text: String, maxWidth: Float): List<String> {
        if (text.isEmpty()) return listOf("")
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var currentWidth = 0f
        for (ch in text) {
            val cw = paint.measureText(ch.toString())
            if (current.isNotEmpty() && currentWidth + cw > maxWidth) {
                result.add(current.toString())
                current.clear()
                current.append(ch)
                currentWidth = cw
            } else {
                current.append(ch)
                currentWidth += cw
            }
        }
        if (current.isNotEmpty()) result.add(current.toString())
        return result
    }

    private fun drawBand(canvas: Canvas, width: Int, height: Int, layout: BandLayout) {
        val margin = width * 0.028f
        val boxLeft = margin
        val boxRight = width - margin
        val background = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(186, 0, 0, 0)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(
            RectF(boxLeft, layout.bandTop, boxRight, layout.bandBottom),
            18f, 18f, background
        )

        val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(217, 139, 58)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(
            RectF(boxLeft, layout.bandTop, boxLeft + width * 0.008f, layout.bandBottom),
            8f, 8f, accent
        )

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = layout.textSize
            setShadowLayer(2f, 1f, 1f, Color.BLACK)
        }
        var baseline = layout.bandTop + margin + layout.textSize
        for (line in layout.wrapped) {
            canvas.drawText(line, layout.textLeft, baseline, textPaint)
            baseline += layout.lineHeight
        }
    }

    private fun decodeScaled(file: File, maxDimension: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDimension) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    private fun applyExifOrientation(file: File, bitmap: Bitmap): Bitmap {
        val orientation = try {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) {
            return bitmap
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }
}
