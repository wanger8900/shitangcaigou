package com.canteen.purchase

import android.content.Context
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.TimeUtils
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/** R4 记录/待办单列改版：一件一行、查看与补改分离、旧筛选移除、日历和待办总数。 */
@RunWith(AndroidJUnit4::class)
class R4RecordsSingleColumnUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitNoTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
    }

    private fun enter(tag: String, text: String) {
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag(tag))
        composeRule.onNodeWithTag(tag).performTextInput(text)
        composeRule.waitForIdle()
    }

    private fun summaries() = kotlinx.coroutines.runBlocking { app.repository.observeSummaries().first() }

    private fun waitFormalCount(n: Int) = composeRule.waitUntil(15000) {
        summaries().count { !it.order.isDraft } == n
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(300)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败")
        val dir = instrumentation.targetContext.getExternalFilesDir("r4-records-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun saveTwoItemOrder(
        merchant: String,
        first: String,
        second: String,
        paid: String,
        firstQty: String = "20",
        firstPrice: String = "28",
        secondQty: String = "2",
        secondPrice: String = "85"
    ) {
        waitTag("merchant_field")
        composeRule.onNodeWithTag("merchant_field").performTextInput(merchant)
        enter("line_name_1", first)
        enter("line_qty_1", firstQty)
        enter("line_price_1", firstPrice)
        hideKeyboard()
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag("add_line_button"))
        composeRule.onNodeWithTag("add_line_button").performClick()
        composeRule.waitForIdle()
        waitTag("line_name_2", 5000)
        enter("line_name_2", second)
        enter("line_qty_2", secondQty)
        enter("line_price_2", secondPrice)
        enter("paid_field", paid)
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
    }

    @Test
    fun recordsSingleRowsViewCalendarFiltersAndPendingCount() {
        saveTwoItemOrder("甲店", "牛肉", "食用油", "730")
        waitFormalCount(1)
        val firstOrder = summaries().first { !it.order.isDraft }.order.orderNo

        composeRule.onNodeWithTag("nav_new").performClick()
        composeRule.waitForIdle()
        saveTwoItemOrder("乙店", "鸡蛋", "鸭蛋", "730")
        waitFormalCount(2)

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("record_item_${firstOrder}_1")
        waitTag("record_item_${firstOrder}_2")

        val firstBounds = composeRule.onNodeWithTag("record_item_${firstOrder}_1", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val secondBounds = composeRule.onNodeWithTag("record_item_${firstOrder}_2", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertTrue("R4 所有屏宽均单列，两件应上下排列", kotlin.math.abs(firstBounds.top - secondBounds.top) >= 4f)
        assertTrue("两件左边界应对齐", kotlin.math.abs(firstBounds.left - secondBounds.left) < 4f)
        composeRule.onNodeWithTag("record_edit_${firstOrder}_1").assertTextContains("补充 / 修改")
        shot("r4_records_01_single_column.png")

        // 点记录主体只查看定位，不自动打开更正表单。
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${firstOrder}_1"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("record_item_${firstOrder}_1").performClick()
        waitTag("detail_line_title_1")
        composeRule.onNodeWithTag("correction_reason_input").assertDoesNotExist()
        shot("r4_records_02_view_without_edit_form.png")
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("records_list")
        waitTag("record_item_${firstOrder}_1")

        // 旧“采购人归属”“补件”筛选不能只藏控件，测试标签也不应残留。
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitTag("filter_sync_ALL")
        composeRule.onNodeWithTag("filter_ownership_ALL").assertDoesNotExist()
        composeRule.onNodeWithTag("filter_supplement_ALL").assertDoesNotExist()
        composeRule.onNodeWithTag("sync_help_button").performClick()
        waitTag("sync_help_dialog")
        composeRule.onNodeWithTag("sync_help_ok").performClick()
        composeRule.onNodeWithTag("filter_apply").performClick()
        composeRule.waitForIdle()

        // 日历选择单日并应用。
        val today = TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE)
        composeRule.onNodeWithTag("records_date_button").performClick()
        waitTag("date_apply")
        waitTag("calendar_day_$today")
        composeRule.onNodeWithTag("calendar_day_$today").performClick()
        composeRule.onNodeWithTag("date_apply").performClick()
        composeRule.waitForIdle()
        val dateParts = today.split("-")
        val shortDate = "${dateParts[1].trimStart('0')}月${dateParts[2].trimStart('0')}日"
        composeRule.onNodeWithTag("records_date_button").assertTextContains(shortDate, substring = true)
        waitTag("record_item_${firstOrder}_1")
        shot("r4_records_03_calendar_single_day.png")
        composeRule.onNodeWithTag("records_filter_clear").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_total_count")
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithText("4 项", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        // 两单各 2 件且均未复称，共 4 条每日复称待办；周确认不混入该总数。
        composeRule.onNodeWithTag("pending_total_count").assertTextContains("4 项")
        shot("r4_pending_01_day_groups_and_total.png")
        SystemClock.sleep(1_000)
        composeRule.waitForIdle()
        shot("r4_pending_02_after_delay.png")
        composeRule.onNodeWithTag("pending_total_count").assertTextContains("4 项")
    }

    @Test
    fun duplicateCopiesFilterCollapseAndFilterChipsWrap() {
        saveTwoItemOrder(
            merchant = "甲店",
            first = "牛肉",
            second = "牛肉",
            paid = "1120",
            secondQty = "20",
            secondPrice = "28"
        )
        waitFormalCount(1)
        val orderNo = summaries().first { !it.order.isDraft }.order.orderNo
        val today = TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE)

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("record_item_${orderNo}_1")
        waitTag("record_item_${orderNo}_2")
        composeRule.onNodeWithText("同品第1份").assertIsDisplayed()
        composeRule.onNodeWithText("同品第2份").assertIsDisplayed()
        shot("r4_records_04_identical_copies_distinguished.png")

        // 进入筛选前先手动收起，清空后应恢复这个展开集合。
        composeRule.onNodeWithTag("date_group_$today").performClick()
        composeRule.waitUntil(8000) {
            composeRule.onAllNodesWithTag("record_items_$today").fetchSemanticsNodes().isEmpty()
        }

        // 筛选选项整枚换行，长选项右端不能被横向容器裁掉。
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitTag("filter_merchant___UNSPECIFIED__")
        val screenWidth = instrumentation.targetContext.resources.displayMetrics.widthPixels.toFloat()
        val unspecifiedRight = composeRule.onNodeWithTag("filter_merchant___UNSPECIFIED__", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.right
        assertTrue("未指定来源选项应完整换行展示，right=$unspecifiedRight screenWidth=$screenWidth", unspecifiedRight <= screenWidth + 2f)
        shot("r4_records_06_filter_chips_wrapped.png")
        composeRule.onNodeWithTag("filter_draft_FORMAL").performClick()
        composeRule.onNodeWithTag("filter_apply").performClick()
        composeRule.waitForIdle()

        // 筛选命中时默认展开，但日期组仍可手动收起、再展开。
        waitTag("record_items_$today")
        composeRule.onNodeWithTag("date_group_$today").performClick()
        composeRule.waitUntil(8000) {
            composeRule.onAllNodesWithTag("record_items_$today").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("date_group_$today").performClick()
        waitTag("record_items_$today")

        // 清空筛选后恢复进入筛选前的展开集合；进入前该日期组是收起的。
        composeRule.onNodeWithTag("date_group_$today").performClick()
        composeRule.waitUntil(8000) {
            composeRule.onAllNodesWithTag("record_items_$today").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("records_filter_clear").performClick()
        composeRule.waitForIdle()
        composeRule.waitUntil(8000) {
            composeRule.onAllNodesWithTag("record_items_$today").fetchSemanticsNodes().isEmpty()
        }
        shot("r4_records_05_clear_filter_restores_collapsed_day.png")
    }

    @Test
    fun calendarCrossMonthRangeCancelRestoresAndClearShowsAll() {
        saveTwoItemOrder("甲店", "牛肉", "食用油", "730")
        waitFormalCount(1)
        val orderNo = summaries().first { !it.order.isDraft }.order.orderNo
        val today = TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE)
        val nextMonthFirst = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
            .plusMonths(1).withDayOfMonth(1).toString()

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("record_item_${orderNo}_1")

        composeRule.onNodeWithTag("records_date_button").performClick()
        waitTag("date_apply")
        composeRule.onNodeWithTag("date_mode_range").performClick()
        composeRule.onNodeWithTag("calendar_day_$today").performClick()
        composeRule.onNodeWithTag("date_next_month").performClick()
        waitTag("calendar_day_$nextMonthFirst")
        composeRule.onNodeWithTag("calendar_day_$nextMonthFirst").performClick()
        shot("r4_records_07_calendar_cross_month_range.png")
        composeRule.onNodeWithTag("date_apply").performClick()
        composeRule.waitForIdle()
        waitTag("record_item_${orderNo}_1")

        // 改了月份但取消：不应用弹层中的临时选择，原跨月范围仍保留。
        composeRule.onNodeWithTag("records_date_button").performClick()
        waitTag("date_apply")
        composeRule.onNodeWithTag("date_prev_month").performClick()
        composeRule.onNodeWithTag("date_cancel").performClick()
        composeRule.waitForIdle()
        waitTag("record_item_${orderNo}_1")

        composeRule.onNodeWithTag("records_filter_clear").performClick()
        composeRule.waitForIdle()
        waitTag("record_item_${orderNo}_1")
        composeRule.onNodeWithTag("records_date_button").assertTextContains("日期", substring = true)
        shot("r4_records_08_date_clear_restores_all.png")
    }

    @Test
    fun editButtonOpensCorrectionAndCancelReturnsToRecords() {
        saveTwoItemOrder("甲店", "牛肉", "食用油", "730")
        waitFormalCount(1)
        val orderNo = summaries().first { !it.order.isDraft }.order.orderNo

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("record_item_${orderNo}_1")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_${orderNo}_1"))
        composeRule.onNodeWithTag("record_edit_${orderNo}_1").performClick()
        waitTag("correction_reason_input")
        shot("r4_records_09_edit_opens_correction.png")
        composeRule.onNodeWithText("取消").performClick()
        waitNoTag("correction_reason_input")
        waitTag("record_item_${orderNo}_1")
        shot("r4_records_10_edit_cancel_returned.png")
    }

    @Test
    fun pendingReweighActionOpensTargetFormDirectly() {
        saveTwoItemOrder("甲店", "牛肉", "食用油", "730")
        waitFormalCount(1)
        val orderNo = summaries().first { !it.order.isDraft }.order.orderNo

        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_total_count")
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithText("2 项", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("pending_task_open_reweigh_${orderNo}_1").performClick()
        waitTag("reweigh_received_field")
        shot("r4_pending_03_reweigh_direct.png")
        composeRule.onNodeWithText("取消").performClick()
        waitNoTag("reweigh_received_field")
    }

    @Test
    fun accountSwitchClearsInMemoryRecordsFilter() {
        saveTwoItemOrder("甲店", "牛肉", "食用油", "730")
        waitFormalCount(1)
        val orderNo = summaries().first { !it.order.isDraft }.order.orderNo

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("record_item_${orderNo}_1")
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitTag("filter_draft_FORMAL")
        composeRule.onNodeWithTag("filter_draft_FORMAL").performClick()
        composeRule.onNodeWithTag("filter_apply").performClick()
        composeRule.waitForIdle()
        waitTag("record_item_${orderNo}_1")
        composeRule.onNodeWithTag("records_filter_toggle").assertTextContains("筛选 1")

        fun switchAccount(username: String) {
            kotlinx.coroutines.runBlocking {
                app.sessionStore.save(
                    com.canteen.purchase.sync.AccountSession(
                        serverUrl = "http://127.0.0.1:9",
                        username = username,
                        displayName = username,
                        role = "purchaser",
                        token = "test-token-$username",
                        expiresAt = java.time.OffsetDateTime.now().plusDays(1)
                            .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    )
                )
                app.syncManager.restore()
            }
            composeRule.waitForIdle()
        }

        switchAccount("buyer_a")
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("records_filter_toggle", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("筛选 1", useUnmergedTree = true)
                    .fetchSemanticsNodes().isEmpty()
        }
        waitTag("record_item_${orderNo}_1")

        switchAccount("buyer_b")
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("records_filter_toggle", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("筛选 1", useUnmergedTree = true)
                    .fetchSemanticsNodes().isEmpty()
        }
        waitTag("record_item_${orderNo}_1")
        shot("r4_records_11_account_switch_filter_reset.png")
    }

    @Test
    fun headerOnlyDraftBodyOpensContinuationEditor() {
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).minusDays(1).toString()
        val draftNo = "PO-R4-DRAFT-BODY-01"
        kotlinx.coroutines.runBlocking {
            app.repository.saveDraft(
                com.canteen.purchase.calc.OrderForm(
                    orderNo = draftNo,
                    merchant = "草稿主体点击店",
                    purchasedAtText = "$today 09:10",
                    lines = emptyList(),
                    paid = ""
                )
            )
        }

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("record_item_${draftNo}_0")
        composeRule.onNodeWithTag("record_item_${draftNo}_0").performClick()
        waitTag("line_name_1")
        shot("r4_draft_01_body_opens_continuation.png")
    }

    @Test
    fun returnFromDetailRestoresListPosition() {
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).minusDays(1).toString()
        val targetOrder = "PO-R4-POSITION-00"
        kotlinx.coroutines.runBlocking {
            repeat(8) { index ->
                val orderNo = "PO-R4-POSITION-%02d".format(index)
                app.repository.saveOrder(
                    com.canteen.purchase.calc.OrderForm(
                        orderNo = orderNo,
                        merchant = "位置回归店$index",
                        purchasedAtText = "$today 08:${String.format("%02d", 10 + index)}",
                        paid = "10",
                        lines = listOf(
                            com.canteen.purchase.calc.LineForm(
                                lineNo = 1,
                                name = "位置物品$index",
                                qty = "1",
                                unit = "斤",
                                price = "10"
                            )
                        )
                    )
                )
            }
        }
        waitFormalCount(8)

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("record_item_${targetOrder}_1")
        composeRule.onNodeWithTag("records_list")
            .performScrollToNode(hasTestTag("record_item_${targetOrder}_1"))
        composeRule.waitForIdle()
        val before = composeRule.onNodeWithTag("record_item_${targetOrder}_1", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot

        composeRule.onNodeWithTag("record_item_${targetOrder}_1").performClick()
        waitTag("detail_line_title_1")
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("records_list")
        waitTag("record_item_${targetOrder}_1")
        composeRule.waitForIdle()
        val after = composeRule.onNodeWithTag("record_item_${targetOrder}_1", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot

        assertTrue(
            "返回后应恢复原列表纵向位置，beforeTop=${before.top} afterTop=${after.top}",
            kotlin.math.abs(before.top - after.top) <= 6f
        )
        shot("r4_records_12_return_restores_position.png")
    }
}
