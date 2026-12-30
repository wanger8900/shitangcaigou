package com.canteen.purchase

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.calc.TimeUtils
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** R3：只有商家/单头的草稿保留续记入口，但物品条数必须为 0；加入一个品名后才计 1 条。 */
@RunWith(AndroidJUnit4::class)
class DailyEmptyDraftCountUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val app get() = composeRule.activity.applicationContext as CanteenApp
    private val draftNo = "PO-R3-EMPTY-DRAFT-01"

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
    }

    private fun headerText(dateKey: String): String {
        val node = composeRule.onNodeWithTag("date_header_text_$dateKey", useUnmergedTree = true)
            .fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
    }

    @Test
    fun headerOnlyDraftCountsZeroItemsThenOneAfterAddingName() {
        val today = TimeUtils.dateKey(TimeUtils.beijingNowIso(), TimeUtils.BEIJING_ZONE)
        runBlocking {
            app.repository.saveDraft(
                OrderForm(
                    orderNo = draftNo,
                    merchant = "虚构只有商家的草稿店",
                    purchasedAtText = "$today 10:05",
                    lines = emptyList(),
                    paid = ""
                )
            )
            assertEquals("纯单头草稿在数据库中没有物品行", 0, app.repository.getLines(draftNo).size)
        }

        waitTag("nav_records")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitTag("date_group_$today")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("date_group_$today"))
        composeRule.waitUntil(10000) { headerText(today).contains("0条") }
        assertEquals("纯单头草稿应明确提示可续记但物品数为 0", true, headerText(today).contains("含待续草稿"))

        composeRule.onNodeWithTag("record_edit_${draftNo}_0").performClick()
        waitTag("line_name_1")
        composeRule.onNodeWithTag("line_name_1").performTextInput("新增牛肉")
        composeRule.onNodeWithTag("save_draft_button").performClick()
        waitTag("confirm_save_button")
        composeRule.onNodeWithTag("confirm_save_button").performClick()
        composeRule.waitUntil(10000) {
            runBlocking { app.repository.getLines(draftNo).any { it.name == "新增牛肉" } }
        }

        hideKeyboard()
        waitTag("date_group_$today")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("date_group_$today"))
        composeRule.waitUntil(10000) { headerText(today).contains("1条") }
        val afterAdd = headerText(today)
        assertEquals("加入品名后应计 1 条且不再显示纯单头续记标记", false, afterAdd.contains("含待续草稿"))
        runBlocking {
            assertEquals("加入品名并自动保存后只有一行", 1, app.repository.getLines(draftNo).size)
        }
    }
}
