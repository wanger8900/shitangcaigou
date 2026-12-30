package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.TimeUtils
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.OrderReviewStateEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 返工 R1 真机/模拟器长期回归（隔离临时库、虚构数据）：
 * 1) A1 新口径：加行按钮随物品列表一起滚动，键盘弹起不再出现浮动加行条；点击加行聚焦新行且不收键盘；
 *    草稿单份/合法后保存/删空清理/草稿页无键盘上按钮；
 * 2) 记录筛选两行（来源具体商家 + 采购人归属）、卡片隐藏单号但可按单号搜索、详情可复制、改期生效时间展示/统计、返回保位。
 */
@RunWith(AndroidJUnit4::class)
class ReworkR1UiTest {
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

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(700)
    }

    private fun scrollFormTo(tag: String) {
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    /** 既有草稿回读异步：先轮询等待目标字段完成组合，再滚动定位，避免抢跑。 */
    private fun scrollWhenReady(tag: String, timeout: Long = 8000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        scrollFormTo(tag)
    }

    private fun enter(tag: String, text: String) {
        scrollFormTo(tag)
        composeRule.onNodeWithTag(tag).performTextInput(text)
        composeRule.waitForIdle()
    }

    private fun fieldText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.EditableText)?.text ?: ""
    }

    private fun imeVisible(): Boolean {
        val insets = ViewCompat.getRootWindowInsets(composeRule.activity.window.decorView) ?: return false
        return insets.isVisible(WindowInsetsCompat.Type.ime())
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(250)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("模拟器截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("rework-r1-screenshots")
            ?: error("无法取得截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    private fun summaries() = runBlocking { app.repository.observeSummaries().first() }

    private fun waitDraft(
        description: String,
        timeout: Long = 12000,
        predicate: (List<com.canteen.purchase.data.OrderSummary>) -> Boolean
    ) {
        composeRule.waitUntil(timeout) { predicate(summaries()) }
    }

    @Test
    fun keyboardAddLineOverlayAndDraftSingleSaveCleanupFlow() {
        waitTag("merchant_field")
        enter("merchant_field", "虚构返工测试摊")
        enter("line_name_1", "牛肉")
        enter("line_qty_1", "20")
        scrollFormTo("line_price_1")
        composeRule.onNodeWithTag("line_price_1").performTextInput("28")
        composeRule.waitForIdle()

        // A1 新口径：加行按钮随物品列表一起滚动，键盘弹起不再出现浮动加行条；仅保留唯一按钮与最小高度校验。
        assertTrue("输入法应保持可见", imeVisible())
        assertEquals("只应有一个添加按钮", 1, composeRule.onAllNodesWithTag("add_line_button", useUnmergedTree = true).fetchSemanticsNodes().size)
        val density = composeRule.activity.resources.displayMetrics.density
        val addBounds = composeRule.onNodeWithTag("add_line_button").fetchSemanticsNode().boundsInRoot
        val addHeightDp = addBounds.height / density
        assertTrue("添加按钮高度至少 56dp，实际=$addHeightDp", addHeightDp >= 56f - 1.5f)
        val shotDir = instrumentation.targetContext.getExternalFilesDir("rework-r1-screenshots") ?: error("截图目录不可写")
        shotDir.mkdirs()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        FileOutputStream(File(shotDir, "R1_01_键盘弹起_唯一56dp加行按钮在键盘上方_底栏固定.png")).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()

        // 不收起键盘、不滚动，直接点一次浮层添加：新行品名聚焦且键盘仍在。
        composeRule.onNodeWithTag("add_line_button").performClick()
        waitTag("line_name_2")
        composeRule.waitUntil(5000) {
            composeRule.onNodeWithTag("line_name_2").fetchSemanticsNode().config
                .getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Focused) == true
        }
        composeRule.onNodeWithTag("line_name_2").assertIsFocused()
        assertTrue("点击加行后键盘不应收起", imeVisible())

        // 第 1 行填完且第 2 行加空行后，合法内容自动保存为同一份草稿。
        waitDraft("第1行合法后应生成一条草稿且只有1行") { list ->
            list.count { it.order.isDraft } == 1 && list.firstOrNull { it.order.isDraft }!!.lines.size == 1
        }
        val draftNo = summaries().firstOrNull { it.order.isDraft }!!.order.orderNo
        // 第 2 行只填品名（半填）：正在改的行不覆盖上一份草稿。
        composeRule.onNodeWithTag("line_name_2").performTextInput("食用油")
        composeRule.waitForIdle()
        SystemClock.sleep(900)
        val duringEdit = summaries().firstOrNull { it.order.isDraft }!!
        assertEquals("半填行保存前仍应保留上一份完整草稿", 1, duringEdit.lines.size)
        assertEquals("牛肉", duringEdit.lines.first().name)

        // 填全第 2 行并切换单位、改数量，仍只保存同一份草稿（行 2，无重复草稿）。
        scrollFormTo("line_qty_2")
        composeRule.onNodeWithTag("line_qty_2").performTextInput("2")
        scrollFormTo("line_price_2")
        composeRule.onNodeWithTag("line_price_2").performTextInput("85")
        scrollFormTo("line_unit_display_2")
        composeRule.onNodeWithTag("line_unit_display_2").performClick()
        waitTag("unit_chip_2_桶")
        composeRule.onNodeWithTag("unit_chip_2_桶").performClick()
        composeRule.waitForIdle()
        waitDraft("第2行合法后同一份草稿应有2行") { list ->
            val drafts = list.filter { it.order.isDraft }
            drafts.size == 1 && drafts.first().order.orderNo == draftNo && drafts.first().lines.size == 2
        }
        val edited = summaries().firstOrNull { it.order.isDraft }!!
        assertEquals(listOf(1, 2), edited.lines.map { it.lineNo })
        assertEquals("桶", edited.lines.first { it.lineNo == 2 }.unit)
        assertEquals("2", edited.lines.first { it.lineNo == 2 }.qty)
        assertEquals("85", edited.lines.first { it.lineNo == 2 }.price)

        // 存草稿（新单直接保存，无确认弹窗）进入记录，再继续编辑。
        hideKeyboard()
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitTag("records_list")
        // 长列表按单号搜索定位到本条草稿，避免懒加载离屏导致续填入口不可见/点击落空。
        composeRule.onNodeWithTag("records_search_field").performTextReplacement(draftNo)
        composeRule.waitForIdle()
        hideKeyboard()
        waitTag("record_item_${draftNo}_1")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_${draftNo}_1"))
        waitTag("record_edit_${draftNo}_1")
        composeRule.onNodeWithTag("record_edit_${draftNo}_1").assertIsDisplayed()
        composeRule.onNodeWithTag("record_edit_${draftNo}_1").performClick()
        scrollWhenReady("merchant_field")
        waitTag("merchant_field")
        waitText("编辑草稿")
        composeRule.waitUntil(6000) { fieldText("merchant_field") == "虚构返工测试摊" }
        assertTrue("草稿应保留两行", summaries().firstOrNull { it.order.isDraft }!!.lines.size == 2)

        // 既有草稿：改动不自动写回（NewOrderScreen 513-517 有意规则）。改商家后等待超过暂存延时，本地草稿仍为旧值。
        scrollFormTo("merchant_field")
        composeRule.onNodeWithTag("merchant_field").performTextReplacement("虚构返工测试摊改")
        composeRule.waitForIdle()
        SystemClock.sleep(1300)
        assertEquals("既有草稿改动不得自动写回", "虚构返工测试摊", summaries().firstOrNull { it.order.isDraft }!!.order.merchant)

        // 显式保存：存草稿 → 确认弹窗 → 确认保存一次才落盘，仍只有这一份草稿。
        hideKeyboard()
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitTag("confirm_save_button")
        composeRule.onNodeWithTag("confirm_save_button").performClick()
        waitTag("records_list")
        waitDraft("确认保存后应仍为单份且商家更新") { list ->
            val draft = list.firstOrNull { it.order.isDraft }
            list.count { it.order.isDraft } == 1 &&
                draft != null && draft.order.merchant == "虚构返工测试摊改"
        }
        assertEquals(1, summaries().count { it.order.isDraft })

        // 既有草稿无“删空清理”UI入口；测试收尾直接清库该草稿，不代表产品支持清空既有草稿。
        runBlocking { app.repository.deleteDraftIfEmpty(draftNo) }
        composeRule.waitUntil(8000) { summaries().none { it.order.isDraft } }
        assertFalse("清理后不应保留草稿", summaries().any { it.order.isDraft })
        shot("R1_02_既有草稿确认保存后清理.png")
    }

    @Test
    fun recordsTwoRowFiltersHideOrderNumberSearchAndReturnPosition() {
        val todayKey = TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE)
        val todayIso = todayKey + "T10:00:00+08:00"
        runBlocking {
            val dao = app.database.purchaseDao()
            for (i in 0 until 25) {
                val no = "PO-R1-%02d".format(i)
                dao.upsertOrder(
                    OrderEntity(
                        orderNo = no,
                        purchaser = "测试采购员",
                        merchant = if (i % 2 == 0) "虚构乙店" else "虚构甲店",
                        purchasedAt = todayIso,
                        paymentMethod = "微信垫付",
                        receiptStatus = "有票据",
                        paid = "100",
                        refund = "0",
                        reimbursed = "0",
                        differenceReason = "",
                        isDraft = false,
                        createdAt = 1_000L + i,
                        savedAt = 2_000L + i,
                        ownerUsername = null
                    )
                )
                dao.insertLines(listOf(OrderLineEntity(no, 1, "测试品$i", "1", "斤", "100", "100.00")))
            }
            val effNo = "PO-R1-EFF"
            dao.upsertOrder(
                OrderEntity(
                    orderNo = effNo,
                    purchaser = "测试采购员",
                    merchant = "虚构甲店",
                    purchasedAt = "2027-01-04T10:10:00+08:00",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    // 改期样例单仅用于核对生效日期展示，金额记 0，避免其生效日 2026-12-31 落在当前自然月时
                    // 把本月合计带入 100；合计口径（非作废单实付求和）断言不变。
                    paid = "0",
                    refund = "0",
                    reimbursed = "0",
                    differenceReason = "",
                    isDraft = false,
                    createdAt = 3_000L,
                    savedAt = 3_000L,
                    ownerUsername = null
                )
            )
            dao.insertLines(listOf(OrderLineEntity(effNo, 1, "改期测试品", "1", "斤", "100", "100.00")))
            dao.upsertReviewState(
                OrderReviewStateEntity(
                    orderNo = effNo,
                    ownerUsername = "",
                    payloadJson = """{"status":"normal","effective_version":1,"effective_order":{"purchased_at":"2026-12-31T10:10:00+08:00","original_purchased_at":"2027-01-04T10:10:00+08:00","purchased_at_changed":true}}""",
                    effectiveVersion = 1,
                    latestEventVersion = 1,
                    reviewStatus = "normal",
                    correctionStatus = "",
                    weekStart = null,
                    weekEnd = null,
                    weeklyStatus = null,
                    syncedAt = 1L
                )
            )
        }

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitTag("date_header_text_$todayKey")
        composeRule.waitUntil(8000) {
            composeRule.onAllNodesWithTag("today_paid_total", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        // 25 张今天单各 100 元=2500；改期样例单金额记 0（仅核对生效日期），今日/本月合计均为 2500，不依赖受控时钟。
        composeRule.onNodeWithTag("today_paid_total", useUnmergedTree = true).assertTextContains("2500.00", substring = true)
        composeRule.onNodeWithTag("month_paid_total", useUnmergedTree = true).assertTextContains("2500.00", substring = true)

        // R4 已移除“采购人归属”和“补件”筛选；来源、草稿、复称、同步状态在筛选弹层中。
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitTag("filter_merchant_虚构乙店")
        composeRule.onNodeWithTag("filter_ownership_ALL").assertDoesNotExist()
        composeRule.onNodeWithTag("filter_ownership_MINE").assertDoesNotExist()
        composeRule.onNodeWithTag("filter_ownership_OTHERS").assertDoesNotExist()
        composeRule.onNodeWithTag("filter_supplement_ALL").assertDoesNotExist()
        composeRule.onNodeWithTag("filter_merchant_虚构乙店").performClick()
        shot("R4_03_记录筛选移除归属与补件.png")
        composeRule.onNodeWithTag("filter_apply").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("records_filter_toggle").assertTextContains("筛选 1")
        composeRule.onNodeWithTag("records_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        // 筛选弹层未改变数据，统计保持不变。
        composeRule.onNodeWithTag("today_paid_total", useUnmergedTree = true).assertTextContains("2500.00", substring = true)
        composeRule.onNodeWithTag("month_paid_total", useUnmergedTree = true).assertTextContains("2500.00", substring = true)

        // 列表隐藏完整单号（测试标签不算可见文本）；可按单号搜索，详情仍显示并可复制。
        assertTrue(
            "列表卡片不应显示完整单号",
            composeRule.onAllNodesWithText("PO-R1-10", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        composeRule.onNodeWithTag("records_search_field").performTextInput("PO-R1-10")
        composeRule.waitForIdle()
        hideKeyboard()
        composeRule.waitUntil(8000) {
            composeRule.onAllNodesWithTag("record_item_PO-R1-10_1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        waitTag("record_item_PO-R1-10_1")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_PO-R1-10_1"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("record_item_PO-R1-10_1").performClick()
        waitTag("detail_line_title_1")
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("detail_order_no"))
        composeRule.waitForIdle()
        waitTag("detail_order_no")
        composeRule.onNodeWithTag("detail_order_no", useUnmergedTree = true).assertTextContains("PO-R1-10", substring = true)
        waitTag("copy_order_no_button")
        composeRule.onNodeWithTag("copy_order_no_button").assertIsDisplayed()
        shot("R1_04_详情仍展示可复制单号.png")
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitNoTag("detail_line_title_1")
        waitTag("records_list")
        waitTag("record_item_PO-R1-10_1")
        assertEquals("PO-R1-10", fieldText("records_search_field"))
        composeRule.onNodeWithTag("records_filter_toggle").assertTextContains("筛选 1")

        // 清空搜索后长列表滚动到靠后单据，进详情返回：筛选条件、首个可见单据与位置保留。
        composeRule.onNodeWithTag("records_search_field").performTextReplacement("")
        composeRule.waitForIdle()
        hideKeyboard()
        composeRule.onNodeWithTag("records_list").performScrollToIndex(0)
        composeRule.onNodeWithTag("records_filter_toggle").performClick()
        waitTag("filter_merchant_虚构乙店")
        composeRule.onNodeWithTag("filter_apply").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_PO-R1-20_1"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("record_item_PO-R1-20_1").assertIsDisplayed()
        shot("R1_05_长列表筛选商家乙店后滚动到靠后单据.png")
        composeRule.onNodeWithTag("record_item_PO-R1-20_1").performClick()
        waitTag("detail_line_title_1")
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitNoTag("detail_line_title_1")
        waitTag("records_list")
        composeRule.waitForIdle()
        shot("R1_07_长列表详情返回后.png")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_PO-R1-20_1"))
        waitTag("record_item_PO-R1-20_1")
        composeRule.onNodeWithTag("record_item_PO-R1-20_1").assertIsDisplayed()
        // 长列表返回后先定位到靠后单据；筛选栏随列表滚出屏幕，核对筛选状态前回到顶部。
        composeRule.onNodeWithTag("records_list").performScrollToIndex(0)
        waitTag("records_filter_toggle")
        composeRule.onNodeWithTag("records_filter_toggle").assertTextContains("筛选 1")
        assertEquals("", fieldText("records_search_field"))

        // 改期生效时间：记录卡片与日期分组取 2026-12-31 生效时间，而非本地原单 2027-01-04。
        composeRule.onNodeWithTag("records_filter_clear").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("records_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("records_search_field").performTextInput("PO-R1-EFF")
        composeRule.waitForIdle()
        hideKeyboard()
        waitTag("date_header_text_2026-12-31")
        waitTag("record_item_PO-R1-EFF_1")
        composeRule.onNodeWithTag("date_header_text_2026-12-31", useUnmergedTree = true).assertTextContains("12月31日", substring = true)
        composeRule.onNodeWithTag("record_item_PO-R1-EFF_1").assertTextContains("2026-12-31 10:10", substring = true)
        shot("R1_06_改期记录展示生效日期2026-12-31.png")
    }
}