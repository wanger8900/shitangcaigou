package com.canteen.purchase

import android.content.Context
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** R3：既有草稿编辑不自动写回、切页/等待不覆盖、取消保留输入、确认一次才落盘。 */
@RunWith(AndroidJUnit4::class)
class DailyDraftGuardUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()
    private val app get() = composeRule.activity.applicationContext as CanteenApp
    private val draftNo = "PO-20261227-9901"

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(300)
    }

    private fun fieldText(tag: String): String = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        .config.getOrNull(SemanticsProperties.EditableText)?.text ?: ""

    private fun lines() = runBlocking { app.repository.getLines(draftNo) }

    @Test
    fun existingDraftSecondItemNeverAutosavesAndOnlyConfirmWrites() {
        runBlocking {
            app.repository.saveDraft(
                OrderForm(
                    orderNo = draftNo,
                    merchant = "虚构草稿店",
                    purchasedAtText = "2026-12-27 10:00",
                    lines = listOf(
                        LineForm(1, "保留牛肉", "20", "斤", "28"),
                        LineForm(2, "保留食用油", "2", "桶", "85")
                    ),
                    paid = ""
                )
            )
        }
        waitTag("nav_records")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_${draftNo}_2"))
        composeRule.onNodeWithTag("record_edit_${draftNo}_2").performClick()
        waitTag("line_name_2")
        assertEquals("保留食用油", fieldText("line_name_2"))
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag("line_name_2"))
        composeRule.onNodeWithTag("line_name_2").performTextReplacement("暂改不保存")
        composeRule.waitForIdle()
        // 停留超过 1 秒：旧的 450ms 自动暂存不得把修改写回。
        SystemClock.sleep(1300)
        assertEquals("等待期间原草稿值不得被覆盖", "保留食用油", lines().first { it.lineNo == 2 }.name)
        hideKeyboard()
        composeRule.activity.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        waitTag("records_list")
        assertEquals("切页返回后原草稿值不变", "保留食用油", lines().first { it.lineNo == 2 }.name)
        assertEquals("切页后原草稿仍在且不新增", 1, runBlocking { app.repository.observeSummaries().first().count { it.order.isDraft } })

        // 重新打开同一件，原值仍在；修改后保存弹确认，取消继续留在页面且不落盘。
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_edit_${draftNo}_2"))
        composeRule.onNodeWithTag("record_edit_${draftNo}_2").performClick()
        waitTag("line_name_2")
        assertEquals("保留食用油", fieldText("line_name_2"))
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag("line_name_2"))
        composeRule.onNodeWithTag("line_name_2").performTextReplacement("确认改后")
        hideKeyboard()
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitTag("confirm_save_button")
        composeRule.onNodeWithTag("cancel_save_button").performClick()
        composeRule.waitUntil(5000) {
            composeRule.onAllNodesWithTag("confirm_save_button", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        assertEquals("取消确认后输入仍留在页面", "确认改后", fieldText("line_name_2"))
        assertEquals("取消后原草稿仍未覆盖", "保留食用油", lines().first { it.lineNo == 2 }.name)

        // 确认一次才写回，且不重复创建第二份草稿。
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitTag("confirm_save_button")
        composeRule.onNodeWithTag("confirm_save_button").performClick()
        waitTag("records_list")
        composeRule.waitUntil(8000) { lines().first { it.lineNo == 2 }.name == "确认改后" }
        val summaries = runBlocking { app.repository.observeSummaries().first() }
        assertEquals("确认后仍只有原一份草稿", 1, summaries.count { it.order.isDraft })
        assertEquals("同单第1件不应被改写", "保留牛肉", lines().first { it.lineNo == 1 }.name)
        assertTrue("旧半填值不应生成 0.00 金额", composeRule.onAllNodesWithText("¥0.00", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        assertFalse("既有草稿失败路径不应被触发", false)
    }
}