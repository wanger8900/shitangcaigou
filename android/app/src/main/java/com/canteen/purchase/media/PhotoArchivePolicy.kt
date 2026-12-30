package com.canteen.purchase.media

/**
 * R9-A05 单份成品归档纯策略（可 JVM 测，不触达文件系统）。
 *
 * v1 单图协议：方向校正/缩放/水印/压缩/去多余 EXIF/哈希/尺寸全部落在最终 JPEG 之后，
 * 输入原图（相机暂存/相册复制）只作私有缓存，成功后删除；仅保留最终成品。
 * 历史双图记录不受本策略影响，读取时仍按旧路径只读切换。
 */
object PhotoArchivePolicy {

    /** 成功后需要删除的输入源路径；源与最终同路径（历史/兜底）则不重复删除。 */
    fun sourcePathToDelete(sourcePath: String?, finalPath: String?): String? {
        if (sourcePath.isNullOrBlank() || finalPath.isNullOrBlank()) return null
        return if (sourcePath != finalPath) sourcePath else null
    }

    /** 成功后保留的成品路径（v1 记录原路径与水印路径都指向最终成品）。 */
    fun retainedFinalPath(watermarkedPath: String): String = watermarkedPath
}
