package com.canteen.purchase.media

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import com.canteen.purchase.data.PhotoEntity
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * 管理应用内持久原图与水印副本。
 * 相机照片先写入 cache/capture 临时文件，确认成功后再移动为持久原图；
 * 相册图片复制到应用内，不依赖相册原始位置是否继续可读。
 */
class PhotoStorage(context: Context) {
    private val appContext = context.applicationContext
    private val originalsDir = File(appContext.filesDir, "photos/originals").apply { mkdirs() }
    private val watermarkedDir = File(appContext.filesDir, "photos/watermarked").apply { mkdirs() }
    private val captureDir = File(appContext.cacheDir, "capture").apply { mkdirs() }

    private fun safeName(orderNo: String): String =
        orderNo.replace(Regex("[^A-Za-z0-9_-]"), "_").take(60)

    fun createCaptureFile(orderNo: String): File {
        captureDir.mkdirs()
        return File(captureDir, "capture_${safeName(orderNo)}_${System.currentTimeMillis()}.jpg")
    }

    fun persistFromCapture(request: PhotoRequest, tempFile: File): PhotoEntity {
        if (!tempFile.exists() || tempFile.length() == 0L) {
            throw IOException("未获得相机照片，请重试或稍后补拍")
        }
        val photoId = "PH-${UUID.randomUUID()}"
        val original = File(originalsDir, "${photoId}_original.jpg")
        if (!tempFile.renameTo(original)) {
            try {
                tempFile.copyTo(original, overwrite = true)
            } catch (e: Exception) {
                throw IOException("保存相机原图失败：${e.message}", e)
            }
            tempFile.delete()
        }
        return try {
            createWatermarkedAndEntity(photoId, original, request, PhotoCategories.SOURCE_CAMERA)
        } catch (e: Exception) {
            original.delete()
            throw e
        }
    }

    fun persistFromGallery(request: PhotoRequest, uri: Uri): PhotoEntity {
        val resolver = appContext.contentResolver
        val photoId = "PH-${UUID.randomUUID()}"
        val original = File(originalsDir, "${photoId}_original.jpg")
        try {
            val input = resolver.openInputStream(uri) ?: throw IOException("无法读取所选图片")
            input.use { source ->
                original.outputStream().use { target ->
                    source.copyTo(target)
                }
            }
            if (original.length() == 0L) throw IOException("所选图片内容为空")
        } catch (e: Exception) {
            original.delete()
            if (e is IOException) throw e
            throw IOException("导入相册图片失败：${e.message}", e)
        }
        return try {
            createWatermarkedAndEntity(photoId, original, request, PhotoCategories.SOURCE_GALLERY)
        } catch (e: Exception) {
            original.delete()
            throw e
        }
    }

    private fun createWatermarkedAndEntity(
        photoId: String,
        original: File,
        request: PhotoRequest,
        source: String
    ): PhotoEntity {
        val watermarked = File(watermarkedDir, "${photoId}_watermarked.jpg")
        val now = OffsetDateTime.now()
        try {
            Watermarker.applyWatermark(
                input = original,
                output = watermarked,
                orderNo = request.orderNo,
                category = request.category,
                source = source,
                eventTime = now
            )
            if (!watermarked.exists() || watermarked.length() == 0L) {
                throw IOException("水印图片未生成")
            }
        } catch (e: Exception) {
            watermarked.delete()
            if (e is IOException && e.message?.startsWith("照片水印") == true) throw e
            throw IOException("照片水印生成失败：${e.message}", e)
        }
        // v1 单份成品：水印/压缩/去 EXIF/哈希/尺寸全部落在最终 JPEG 后，删除输入原图缓存，
        // 仅保留最终成品；实体原路径与水印路径都指向同一最终文件。
        val sourceToDelete = PhotoArchivePolicy.sourcePathToDelete(original.absolutePath, watermarked.absolutePath)
        if (sourceToDelete != null) runCatching { File(sourceToDelete).delete() }
        val finalSha = sha256(watermarked)
        val (finalWidth, finalHeight) = dimensions(watermarked)
        return PhotoEntity(
            photoId = photoId,
            orderNo = request.orderNo,
            lineNo = request.lineNo,
            reweighVersion = request.reweighVersion,
            category = request.category,
            source = source,
            originalPath = watermarked.absolutePath,
            watermarkedPath = watermarked.absolutePath,
            eventTime = now.withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            eventTimeEpochMs = now.toInstant().toEpochMilli(),
            createdAt = System.currentTimeMillis(),
            finalSha256 = finalSha,
            finalSize = watermarked.length(),
            width = finalWidth,
            height = finalHeight,
            protocol = "r9-single-v1"
        )
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

    private fun dimensions(file: File): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        return (opts.outWidth to opts.outHeight)
    }

    /** 持久归档目录下的全部成品文件绝对路径，供启动恢复扫描比对孤儿/缺失文件。 */
    fun listArchiveFiles(): List<String> {
        val out = mutableListOf<String>()
        runCatching {
            sequenceOf(originalsDir, watermarkedDir).forEach { dir ->
                dir.listFiles()?.forEach { f -> if (f.isFile) out.add(f.absolutePath) }
            }
        }
        return out
    }

    /** 取消/重拍/失败时清理本次临时暂存，不触碰已登记成品。 */
    fun clearCaptureTemp() {
        runCatching { captureDir.listFiles()?.forEach { it.delete() } }
    }

    fun deleteFiles(originalPath: String, watermarkedPath: String) {
        runCatching { File(originalPath).delete() }
        runCatching { File(watermarkedPath).delete() }
    }
}