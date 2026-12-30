package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.calc.PurchaseCalculator
import com.canteen.purchase.calc.PurchaseValidationException
import com.canteen.purchase.data.PurchaseDatabase
import com.canteen.purchase.data.PurchaseRepository
import com.canteen.purchase.media.PhotoCategories
import com.canteen.purchase.media.PhotoRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
class PurchaseFlowInstrumentedTest {
    private lateinit var context: Context
    private lateinit var database: PurchaseDatabase
    private lateinit var repository: PurchaseRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, PurchaseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = PurchaseRepository(database, context)
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun acceptanceForm(orderNo: String) = OrderForm(
        orderNo = orderNo,
        merchant = "虚构老李牛肉摊",
        purchaser = "测试采购员",
        purchasedAtText = "2026-12-26 10:30",
        paymentMethod = "微信",
        receiptStatus = "有票据",
        lines = listOf(
            LineForm(1, "牛肉", "20", "斤", "28"),
            LineForm(2, "食用油", "2", "桶", "85")
        ),
        paid = "728",
        differenceReason = "商家抹零 2 元"
    )

    @Test
    fun offlineOrderSaveDedupeReweighHistoryAndAmountUnchanged() = runBlocking {
        val orderNo = "PO-ANDROID-TEST-001"
        repository.saveOrder(acceptanceForm(orderNo))
        // 连续保存同一单号不生成第二单
        repository.saveOrder(acceptanceForm(orderNo))
        repository.saveOrder(acceptanceForm(orderNo))

        val orders = repository.observeOrders().first()
        assertEquals(1, orders.size)
        assertEquals(orderNo, orders[0].orderNo)
        assertFalse(orders[0].isDraft)
        val lines = repository.getLines(orderNo)
        assertEquals(listOf(1, 2), lines.map { it.lineNo })
        assertEquals(listOf("牛肉", "食用油"), lines.map { it.name })
        assertEquals("560.00", lines[0].subtotal)
        assertEquals("170.00", lines[1].subtotal)

        // 清点油 2 桶：相符
        val oilEvent = repository.recordReweigh(orderNo, 2, "2", "桶", "")
        assertEquals(1, oilEvent.version)
        val oilEval = PurchaseCalculator.evaluateLine("2", "桶", "2", "桶")
        assertEquals("matched", oilEval.status)

        // 牛肉复称 9.5 公斤：短收 1 斤
        val beefFirst = repository.recordReweigh(orderNo, 1, "9.5", "公斤", "")
        assertEquals(1, beefFirst.version)
        assertEquals("9.5", beefFirst.received)
        assertEquals("公斤", beefFirst.receivedUnit)
        val beefFirstEval = PurchaseCalculator.evaluateLine("20", "斤", "9.5", "公斤")
        assertEquals("-1", beefFirstEval.difference)
        assertEquals("short", beefFirstEval.status)

        // 空更正理由必须被拒绝，且不新增版本
        try {
            repository.recordReweigh(orderNo, 1, "10", "公斤", "   ")
            fail("空更正理由不应保存成功")
        } catch (expected: PurchaseValidationException) {
            assertTrue(expected.message!!.contains("原因"))
        }
        assertEquals(1, repository.observeEvents(orderNo).first().count { it.lineNo == 1 })

        // 带原因的更正为 10 公斤：相符，旧版保留，历史顺序 1 -> 2
        val beefSecond = repository.recordReweigh(orderNo, 1, "10", "公斤", "首次读数看错秤盘")
        assertEquals(2, beefSecond.version)
        assertEquals("首次读数看错秤盘", beefSecond.reason)
        assertEquals("10", beefSecond.received)
        val beefEvents = repository.observeEvents(orderNo).first().filter { it.lineNo == 1 }.sortedBy { it.version }
        assertEquals(2, beefEvents.size)
        assertEquals(listOf(1, 2), beefEvents.map { it.version })
        assertEquals("9.5", beefEvents[0].received)
        assertEquals("10", beefEvents[1].received)
        assertNotNull(beefEvents[0].weighedAt)
        assertNotNull(beefEvents[1].weighedAt)

        // 付款、应计和原明细均未因复称改变
        val savedOrder = repository.getOrder(orderNo)!!
        val calc = PurchaseCalculator.calculate(
            items = lines.map { PurchaseCalculator.ItemInput(it.name, it.qty, it.unit, it.price) },
            paidRaw = savedOrder.paid,
            refundRaw = savedOrder.refund,
            reimbursedRaw = savedOrder.reimbursed
        )
        assertEquals("730.00", calc.subtotalTotal)
        assertEquals("728.00", calc.paid)
        assertEquals("商家抹零 2 元", savedOrder.differenceReason)

        // 重新打开同一个数据库连接对象前核对 Room 持久化数据仍在
        assertEquals(2, repository.getLines(orderNo).size)
        assertNull(repository.observeEvents(orderNo).first().firstOrNull { it.lineNo == 3 })
    }

    @Test
    fun draftCanBeSavedAndResumedThenConvertedWithoutDuplicate() = runBlocking {
        val orderNo = "PO-ANDROID-TEST-002"
        val draft = OrderForm(
            orderNo = orderNo,
            merchant = "虚构早市摊位",
            purchaser = "测试采购员",
            purchasedAtText = "2026-12-26 08:10",
            paymentMethod = "现金",
            receiptStatus = "待补",
            lines = listOf(LineForm(1, "青菜", "3", "斤", "")),
            paid = ""
        )
        repository.saveDraft(draft)
        val loaded = repository.getOrder(orderNo)!!
        assertTrue(loaded.isDraft)
        assertEquals("虚构早市摊位", loaded.merchant)
        assertEquals(1, repository.getLines(orderNo).size)

        // 保存草稿后再次保存不会多出行
        repository.saveDraft(draft)
        assertEquals(1, repository.getLines(orderNo).size)

        val complete = draft.copy(
            lines = listOf(LineForm(1, "青菜", "3", "斤", "2.5")),
            paid = "7.5"
        )
        repository.saveOrder(complete)
        val saved = repository.getOrder(orderNo)!!
        assertFalse(saved.isDraft)
        assertEquals("7.50", repository.getLines(orderNo).first().subtotal)
        assertEquals(1, repository.observeOrders().first().count { it.orderNo == orderNo })
    }

    @Test
    fun cameraPhotoKeepsOriginalAndWatermarkedCopyWithRequiredMetadata() = runBlocking {
        val orderNo = "PO-ANDROID-TEST-003"
        repository.saveOrder(acceptanceForm(orderNo))
        val temp = repository.createCaptureFile(orderNo)
        val sourceBitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sourceBitmap)
        canvas.drawColor(Color.rgb(210, 220, 200))
        val paint = Paint().apply {
            color = Color.BLACK
            textSize = 44f
        }
        canvas.drawText("虚构测试：秤面 9.5 公斤", 40f, 220f, paint)
        FileOutputStream(temp).use { out ->
            sourceBitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        sourceBitmap.recycle()
        val originalBytes = temp.readBytes()

        val request = PhotoRequest(orderNo, 1, 1, PhotoCategories.SCALE)
        val photo = repository.savePhotoFromCapture(request, temp)
        try {
            assertEquals(PhotoCategories.SCALE, photo.category)
            assertEquals(PhotoCategories.SOURCE_CAMERA, photo.source)
            assertEquals(1, photo.lineNo)
            assertEquals(1, photo.reweighVersion)
            assertTrue(photo.eventTime.isNotBlank())
            val original = File(photo.originalPath)
            val watermarked = File(photo.watermarkedPath)
            assertTrue(original.exists())
            assertTrue(watermarked.exists())
            assertTrue(original.length() > 0)
            assertTrue(watermarked.length() > 0)
            assertTrue(original.readBytes().contentEquals(originalBytes))
            assertFalse(watermarked.readBytes().contentEquals(originalBytes))
            val decoded = BitmapFactory.decodeFile(photo.watermarkedPath)
            assertNotNull(decoded)
            assertEquals(640, decoded.width)
            assertEquals(480, decoded.height)
            decoded.recycle()

            val photos = repository.observePhotos(orderNo).first()
            assertEquals(1, photos.size)
            assertEquals(photo.photoId, photos[0].photoId)
        } finally {
            File(photo.originalPath).delete()
            File(photo.watermarkedPath).delete()
        }
    }
}