package com.canteen.purchase.media

import com.canteen.purchase.calc.TimeUtils
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * R9 单份水印成品的受控归档路径与稳定命名（纯逻辑，可 JVM 单测，不触达文件系统）。
 *
 * 口径：
 * - 归档目录按**首次采集/导入**的北京时间 `YYYY/MM/DD` 三级组织，与生效采购日无关；
 *   跨年补拍落在采集日目录，导出仍按生效采购日另组织。
 * - 文件名只含安全字符（A-Z a-z 0-9 - _），短、可读、可排序；同秒/同名靠稳定照片标识与序号区分。
 * - 服务端独立按同一规则构造受控路径，不信任客户端回传路径。
 */
object ArchiveNames {

    private val SAFE = Regex("[^A-Za-z0-9_-]")
    private val DIR_DATE = DateTimeFormatter.ofPattern("yyyy/MM/dd")
    private val FILE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
    private val BEIJING: ZoneId = TimeUtils.BEIJING_ZONE

    /** 归档目录段，例如 `2026/12/29`；无法解析采集时间返回空串。 */
    fun archiveDir(date: LocalDate): String = date.format(DIR_DATE)

    /** 把任意原始标识清洗为安全短标识；空值退化为 `x`。 */
    fun sanitize(raw: String?, maxLen: Int = 24): String {
        val cleaned = SAFE.replace(raw?.trim().orEmpty(), "_")
            .trim('_')
            .replace(Regex("_+"), "_")
        if (cleaned.isEmpty()) return "x"
        return if (cleaned.length <= maxLen) cleaned else cleaned.substring(0, maxLen).trimEnd('_').ifEmpty { "x" }
    }

    /** 解析采集时间为北京时间；无法解析返回 null（调用方按异常提示处理，不静默改写）。 */
    fun beijingDateOf(captureIso: String?): LocalDate? =
        TimeUtils.dateKey(captureIso.orEmpty(), BEIJING).let { key ->
            runCatching { LocalDate.parse(key) }.getOrNull()
        }

    private fun beijingLocal(captureIso: String): LocalDateTime? =
        runCatching {
            OffsetDateTime.parse(captureIso.trim()).atZoneSameInstant(BEIJING).toLocalDateTime()
        }.getOrNull()

    /**
     * 构造成品文件名。示例：`20261229_081530_PO012_L02_白菜_秤面_PH-1a2b.jpg`。
     *
     * @param photoId 稳定照片标识（PH-UUID），作为同秒重拍/同名的去重锚点。
     * @param orderNo 采购单或草稿稳定单号。
     * @param lineNo 明细行号；整单凭证为 null。
     * @param lineName 品名（清洗后入文件名）。
     * @param categoryLabel 类别标签（小票/付款/实物/秤面/复称照）。
     * @param sourceLabel 来源标签（相机拍摄/相册导入）。
     * @param seq 同秒同名附加序号；0 表示不附加。
     */
    fun buildFilename(
        captureIso: String,
        orderNo: String,
        lineNo: Int?,
        lineName: String?,
        categoryLabel: String,
        sourceLabel: String,
        photoId: String,
        seq: Int = 0
    ): String {
        val local = beijingLocal(captureIso)
        val stamp = local?.format(FILE_DATE) ?: "00000000_000000"
        val order = sanitize(orderNo, 24)
        val line = if (lineNo != null) "L%02d".format(lineNo) else "整单"
        val item = sanitize(lineName, 16)
        val category = sanitize(categoryLabel, 12)
        val source = sanitize(sourceLabel, 10)
        val photo = sanitize(photoId, 40)
        val seqPart = if (seq > 0) "_s$seq" else ""
        return "${stamp}_${order}_${line}_${item}_${category}_${source}_${photo}${seqPart}.jpg"
    }

    /** 组装相对受控路径：`YYYY/MM/DD/<文件名>`。采集时间无法解析时返回空 relPath。 */
    fun buildRelPath(
        captureIso: String,
        orderNo: String,
        lineNo: Int?,
        lineName: String?,
        categoryLabel: String,
        sourceLabel: String,
        photoId: String,
        seq: Int = 0
    ): String {
        val date = beijingDateOf(captureIso) ?: return ""
        val fileName = buildFilename(
            captureIso, orderNo, lineNo, lineName, categoryLabel, sourceLabel, photoId, seq
        )
        return "${archiveDir(date)}/$fileName"
    }
}
