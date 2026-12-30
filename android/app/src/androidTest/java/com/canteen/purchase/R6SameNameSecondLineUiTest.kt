package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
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
 * R6-E3 补充：同名两行（鸡蛋 10 斤 / 5 斤）第二件入口初值与照片归属定向回归。
 *
 * 隔离虚构数据、离线运行，不连服务、不访问正式数据。
 *
 * 串联断言：
 * 1. 精确定位第二行入口 `reweigh_button_2`（不按同名品名第一个节点）；
 * 2. 复称弹窗基线为第二行“原采购 5 斤”，不出现第一行“原采购 10 斤”，实收字段为空、单位为“斤”；
 * 3. 保存第二行复称后直查事件表：仅 1 条、lineNo=2、实收 5 斤，第一行无事件；
 * 4. 给第二行挂真实像素 JPEG（位图 → JPEG → 强制水印副本 → DAO 写入，不依赖系统相机/相册）；
 * 5. 详情界面第二行缩略图槽位存在、第一行无缩略图；库态仅第二行有图；
 * 6. 返回记录页重进详情，槽位与库态归属保持不变。
 *
 * 未覆盖（保留未验，不伪造）：经第二行系统相机/相册槽位真实选图挂图；弱网与在途行为。
 */
@RunWith(AndroidJUnit4::class)
class R6SameNameSecondLineUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = instrumentation.targetContext.applicationContext as CanteenApp
    private val dao get() = app.database.purchaseDao()

    private val orderNo = "PO-R6-SAME-2"

    private fun waitTag(tag: String, timeout: Long = 12000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitNoTag(tag: String, timeout: Long = 12000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 12000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun fieldText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text ?: ""
    }

    private fun nodeText(tag: String): String {
        val node = composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
            .fetchSemanticsNodes().firstOrNull() ?: error("未找到节点：$tag")
        return node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(250)
    }

    private fun scrollDetailTo(tag: String) {
        val list = composeRule.onNodeWithTag("order_detail_list")
        runCatching { list.performScrollToNode(hasTestTag(tag)) }
        composeRule.waitForIdle()
        repeat(12) {
            val shown = runCatching {
                composeRule.onNodeWithTag(tag).assertIsDisplayed()
            }.isSuccess
            if (shown) return
            if (composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()) {
                runCatching { list.performScrollToNode(hasTestTag(tag)) }
                composeRule.waitForIdle()
            }
            list.performTouchInput {
                swipeUp(startY = height * 0.62f, endY = height * 0.36f, durationMillis = 700)
            }
            composeRule.waitForIdle()
            SystemClock.sleep(350)
        }
        composeRule.onNodeWithTag(tag).assertIsDisplayed()
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(300)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("模拟器截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r6-screenshots") ?: error("无法取得截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    @Before
    fun setUp() = runBlocking {
        dao.getFormalOrders().forEach { dao.deleteOrder(it.orderNo) }
    }

    private fun seedOrder() = runBlocking {
        dao.upsertOrder(
            OrderEntity(
                orderNo = orderNo,
                purchaser = "测试采购员甲",
                merchant = "虚构同名第二件鸡蛋摊",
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
            val photoId = "PH-R6-SAME-L2"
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

    @Test
    fun secondLineEntryBaselineEventAndPhotoOwnershipBelongToLine2() {
        seedOrder()

        // 进入记录页并打开本单详情（卡片查看入口，不自动打开更正弹窗）。
        waitTag("nav_records")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${orderNo}_1"))
        composeRule.onNodeWithTag("record_item_${orderNo}_1").performClick()
        waitText("采购单详情")

        // 两行品名均为鸡蛋；滚动到行卡片后读取标题行标识。
        scrollDetailTo("detail_line_title_1")
        waitTag("detail_line_title_1")
        assertEquals("鸡蛋", nodeText("detail_line_title_1"))
        scrollDetailTo("detail_line_title_2")
        waitTag("detail_line_title_2")
        assertEquals("鸡蛋", nodeText("detail_line_title_2"))
        shot("E3_详情_同名两行.png")

        // 精确定位第二行入口，点击第二行复称按钮。
        scrollDetailTo("reweigh_button_2")
        waitTag("reweigh_button_2")
        composeRule.onNodeWithTag("reweigh_button_2").performClick()

        // 弹窗属于第二行：基线 5 斤，不出现第一行 10 斤；实收为空、单位随第二行基线。
        waitText("复称鸡蛋")
        waitText("原采购 5 斤", substring = true)
        assertTrue(
            "不应出现第一行基线“原采购 10 斤”",
            composeRule.onAllNodesWithText("原采购 10 斤", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty()
        )
        assertEquals("首称实收字段应为空", "", fieldText("reweigh_received_field"))
        assertEquals("复称单位应随第二行基线为斤", "斤", fieldText("reweigh_unit_field"))
        shot("E3_第二行复称弹窗_基线5斤.png")

        // 保存第二行复称 5 斤（相符）。
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("5")
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()

        // 保存后自动定位到尚未复称的第一行弹窗，取消它，避免污染后续断言。
        waitTag("reweigh_cancel_button")
        composeRule.onNodeWithTag("reweigh_cancel_button").performClick()
        waitNoTag("reweigh_confirm_button")

        // 库态：复称事件仅 1 条且属于第二行；第一行无事件。
        runBlocking {
            val events = dao.getEventsForOrderOnce(orderNo)
            assertEquals("应只保存第二行 1 条复称事件", 1, events.size)
            val ev = events.first()
            assertEquals(2, ev.lineNo)
            assertEquals("5", ev.received)
            assertEquals("斤", ev.receivedUnit)
            assertFalse("第一行不应有复称事件", events.any { it.lineNo == 1 })
        }

        // 给第二行挂真实像素 JPEG（DAO 稳定路径，不经系统相机/相册选择器）。
        runBlocking { persistLine2Photo() }

        // 第二行实物槽位存在缩略图；第一行无缩略图。
        scrollDetailTo("photo_thumbs_line2_physical")
        waitTag("photo_thumbs_line2_physical")
        waitNoTag("photo_thumbs_line1_physical")

        // 库态：仅第二行有实物照，第一行无图。
        runBlocking {
            val photos = dao.getPhotosForOrderOnce(orderNo)
            assertEquals("仅第二行挂 1 张实物照", 1, photos.size)
            assertEquals(2, photos.first().lineNo)
            assertFalse("第一行不应挂照片", photos.any { it.lineNo == 1 })
        }
        shot("E3_第二行照片_首行空二行有图.png")

        // 返回记录页再重进详情，归属保持不变。
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("record_item_${orderNo}_1").performClick()
        waitText("采购单详情")
        scrollDetailTo("photo_thumbs_line2_physical")
        waitTag("photo_thumbs_line2_physical")
        waitNoTag("photo_thumbs_line1_physical")
        shot("E3_重开后归属不变.png")

        // 重开后库态复核。
        runBlocking {
            val photos = dao.getPhotosForOrderOnce(orderNo)
            assertEquals(1, photos.size)
            assertEquals(2, photos.first().lineNo)
            assertFalse("第一行不应挂照片", photos.any { it.lineNo == 1 })
            val events = dao.getEventsForOrderOnce(orderNo)
            assertEquals(1, events.size)
            assertEquals(2, events.first().lineNo)
        }
    }
}
