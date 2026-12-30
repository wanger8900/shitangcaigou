package com.canteen.purchase

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 自主优化 R1：大列表性能实测。
 * 离线优先架构下服务端单据不进入本地记录列表，本用例在本地 Room DAO 播种约 120 条正式单
 * （跨周/跨月/混合单位/含复称），打开记录列表测量首帧等待、滚动耗时与进程内存，落盘 JSON 与截图。
 * 全部资料虚构；仅本地 DAO，不发起服务端提交。
 */
@RunWith(AndroidJUnit4::class)
class OptimizationLargeListPerfInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()

    private val orderCount = 120
    private val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    private fun waitTag(tag: String, timeout: Long = 20000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun summariesCount() = runBlocking { app.repository.observeSummaries().first().count { !it.order.isDraft } }

    private fun seedOrders(): Long = runBlocking {
        val now = LocalDateTime.now()
        val t0 = SystemClock.elapsedRealtime()
        val catalog = listOf(
            Triple("牛肉", "斤", "30"),
            Triple("青菜", "斤", "4"),
            Triple("土豆", "公斤", "6"),
            Triple("白菜", "斤", "2"),
            Triple("鸡蛋", "斤", "9"),
            Triple("大米", "公斤", "5")
        )
        repeat(orderCount) { i ->
            val ref = catalog[i % catalog.size]
            val dayOffset = i / 6 // 约 20 个自然日跨度
            val when_ = now.minusDays(dayOffset.toLong()).minusHours((i % 8).toLong())
            val qty = (5 + (i % 15)).toString()
            val price = ref.third
            val paid = (qty.toBigDecimal() * price.toBigDecimal()).setScale(2).toPlainString()
            val orderNo = "PO-PERF-" + (i + 1).toString().padStart(3, '0')
            dao.upsertOrder(
                OrderEntity(
                    orderNo = orderNo,
                    purchaser = "测试采购员甲",
                    merchant = "虚构性能摊#${i % 12}",
                    purchasedAt = when_.format(dateFmt),
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    paid = paid,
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
                    OrderLineEntity(
                        orderNo = orderNo,
                        lineNo = 1,
                        name = ref.first,
                        qty = qty,
                        unit = ref.second,
                        price = price,
                        subtotal = paid
                    )
                )
            )
        }
        SystemClock.elapsedRealtime() - t0
    }

    private fun writePerfReport(seedMs: Long, firstFrameMs: Long, scrollDownMs: Long, scrollUpMs: Long, memKb: Long, orderCount: Int) {
        val dir = instrumentation.targetContext.getExternalFilesDir("opt-large-list-perf") ?: error("无目录")
        dir.mkdirs()
        val rt = Runtime.getRuntime()
        val json = JSONObject()
            .put("order_count", orderCount)
            .put("seed_dao_ms", seedMs)
            .put("first_frame_ms", firstFrameMs)
            .put("scroll_down_ms", scrollDownMs)
            .put("scroll_up_ms", scrollUpMs)
            .put("process_heap_kb", memKb)
            .put("runtime_total_kb", rt.totalMemory() / 1024)
            .put("runtime_free_kb", rt.freeMemory() / 1024)
            .put("runtime_max_kb", rt.maxMemory() / 1024)
        FileOutputStream(File(dir, "perf.json")).use { out -> json.toString(2).let { out.write(it.toByteArray()) } }
    }

    private fun shot(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(300)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("opt-large-list-perf") ?: error("无目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    @Test
    fun seed120AndMeasureRecordsListPerformance() {
        // 前置守卫：空库起步
        assertEquals("性能用例应在新鲜库运行", 0, summariesCount())

        val seedMs = seedOrders()
        assertEquals("应播种 120 条正式单", orderCount, summariesCount())

        // 进入记录列表，测首帧等待
        waitTag("nav_records")
        val tNav = SystemClock.elapsedRealtime()
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        // 等待 120 条汇总全部渲染
        composeRule.waitUntil(20000) { summariesCount() == orderCount }
        composeRule.waitForIdle()
        val firstFrameMs = SystemClock.elapsedRealtime() - tNav
        shot("perf_01_list_top.png")

        // 滚动到底部再回顶部，测滚动耗时
        val list = composeRule.onNodeWithTag("records_list")
        val tDown = SystemClock.elapsedRealtime()
        list.performScrollToIndex(orderCount)
        composeRule.waitForIdle()
        val scrollDownMs = SystemClock.elapsedRealtime() - tDown
        shot("perf_02_list_bottom.png")

        val tUp = SystemClock.elapsedRealtime()
        list.performScrollToIndex(0)
        composeRule.waitForIdle()
        val scrollUpMs = SystemClock.elapsedRealtime() - tUp
        shot("perf_03_list_top_again.png")

        val rt = Runtime.getRuntime()
        val memKb = (rt.totalMemory() - rt.freeMemory()) / 1024
        writePerfReport(seedMs, firstFrameMs, scrollDownMs, scrollUpMs, memKb, orderCount)

        assertTrue("首帧应在合理范围：$firstFrameMs ms", firstFrameMs in 0..15000)
        assertTrue("滚动到底应在合理范围：$scrollDownMs ms", scrollDownMs in 0..10000)
    }
}
