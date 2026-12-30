package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.sync.AccountSession
import com.canteen.purchase.sync.SyncPhase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * R6 第三轮稳定界面回归（隔离临时库、虚构数据）：
 * - A2：空商家正式保存提示“请填写商家”且留在表单；
 * - B1：记住密码/自动登录两开关默认关、可独立切换；
 * - B2：密码眼睛切换不丢失已输入文本；
 * - C1：同步相位注入下取消/正在取消/立即同步按钮状态分支。
 * 不依赖真实弱网或服务端；弱网/在途行为沿用未验项。
 */
@RunWith(AndroidJUnit4::class)
class R6Round3UiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = instrumentation.targetContext.applicationContext as CanteenApp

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
        return node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.EditableText)?.text ?: ""
    }

    private fun toggleState(tag: String): ToggleableState {
        return composeRule.onNodeWithTag(tag).fetchSemanticsNode()
            .config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ToggleableState)
            ?: error("节点无 ToggleableState：$tag")
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(600)
    }

    private fun seedSession() = runBlocking {
        app.syncManager.setSessionForTest(
            AccountSession(
                serverUrl = "http://127.0.0.1:9",
                username = "buyer_a",
                displayName = "buyer_a",
                role = "purchaser",
                token = "r3-test-token",
                expiresAt = OffsetDateTime.now().plusDays(1).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            )
        )
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(250)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("模拟器截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r3-screenshots") ?: error("无法取得截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    @Test
    fun a2EmptyMerchantShowsErrorAndStaysOnForm() {
        // 默认进入新单表单；先填全一行，留商家为空。
        waitTag("line_name_1")
        composeRule.onNodeWithTag("line_name_1").performTextInput("虚构青菜")
        composeRule.onNodeWithTag("line_qty_1").performTextInput("2")
        composeRule.onNodeWithTag("line_price_1").performTextInput("5")
        composeRule.waitForIdle()

        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()

        // 商家必填拦截：提示出现，且仍停留在表单，未跳转记录页。
        waitText("请填写商家")
        composeRule.onNodeWithTag("merchant_field").assertIsDisplayed()
        waitNoTag("records_list")
        shot("A2_空商家保存提示留表单.png")
    }

    @Test
    fun b1LoginSwitchesDefaultOffAndIndependent() {
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_username")

        // 两个开关默认均为关闭。
        assertTrue("记住密码默认应关", toggleState("pref_remember") == ToggleableState.Off)
        assertTrue("自动登录默认应关", toggleState("pref_autologin") == ToggleableState.Off)

        // 只勾“记住密码”：自动登录仍关闭。
        composeRule.onNodeWithTag("pref_remember").performClick()
        assertTrue("记住密码应开", toggleState("pref_remember") == ToggleableState.On)
        assertTrue("自动登录仍应关", toggleState("pref_autologin") == ToggleableState.Off)

        // 再勾“自动登录”：记住密码仍保持勾选（相互独立）。
        composeRule.onNodeWithTag("pref_autologin").performClick()
        assertTrue("自动登录应开", toggleState("pref_autologin") == ToggleableState.On)
        assertTrue("记住密码仍应开", toggleState("pref_remember") == ToggleableState.On)
        shot("B1_双开关默认关独立切换.png")
    }

    @Test
    fun b2EyeToggleKeepsPasswordInput() {
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_password")

        val secret = "BuyerA-pass-123"
        composeRule.onNodeWithTag("sync_password").performTextInput(secret)
        composeRule.waitForIdle()
        // 遮蔽态语义文本为圆点，长度应与原文一致。
        assertEquals("遮蔽态长度应与原文一致", secret.length, fieldText("sync_password").length)

        // 睁眼：可见明文且等于输入。
        composeRule.onNodeWithTag("password_eye").performClick()
        composeRule.waitForIdle()
        assertEquals("睁眼后应为明文", secret, fieldText("sync_password"))

        // 回遮蔽：仍是圆点且长度不变、不等于明文。
        composeRule.onNodeWithTag("password_eye").performClick()
        composeRule.waitForIdle()
        assertEquals("回遮蔽后长度不变", secret.length, fieldText("sync_password").length)
        assertNotEquals("回遮蔽后不应为明文", secret, fieldText("sync_password"))
        shot("B2_眼睛切换不丢输入.png")
    }

    @Test
    fun c1SyncPhaseCancelButtonStates() {
        seedSession()
        composeRule.onNodeWithTag("nav_mine").performClick()
        // 账号列表懒加载：先滚动到底部“更多操作”入口再等待其组合。
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasTestTag("account_more_toggle"))
        waitTag("account_more_toggle")
        composeRule.onNodeWithTag("account_more_toggle").performClick()
        composeRule.waitForIdle()

        // IDLE：仅“立即同步”，无取消按钮。
        app.syncManager.setPhaseForTest(SyncPhase.IDLE)
        waitTag("sync_now_button")
        waitNoTag("sync_cancel_button")
        waitNoTag("sync_cancelling_button")

        // RUNNING：出现“取消同步”，不再显示立即同步。
        app.syncManager.setPhaseForTest(SyncPhase.RUNNING)
        waitTag("sync_cancel_button")
        waitNoTag("sync_now_button")

        // CANCELLING：“正在取消…”按钮且禁用，不再出现取消同步。
        app.syncManager.setPhaseForTest(SyncPhase.CANCELLING)
        waitTag("sync_cancelling_button")
        waitNoTag("sync_cancel_button")
        shot("C1_相位取消按钮状态.png")

        // 复位，避免污染后续用例。
        app.syncManager.setPhaseForTest(SyncPhase.IDLE)
        runBlocking { app.syncManager.logout() }
    }
}
