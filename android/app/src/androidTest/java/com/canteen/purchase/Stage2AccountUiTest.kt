package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 阶段二界面自测：在已完成联调数据的保留状态下，通过真实「账号与同步」页面登录，
 * 验证错误口令提示、登录成功后的账号归属与「已全部同步」展示，并保存界面截图。
 * 运行前需保持 Stage2SyncInstrumentedTest 阶段 6 结束后的应用数据（且已退出登录）。
 */
@RunWith(AndroidJUnit4::class)
class Stage2AccountUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun scrollAccountTo(tag: String) {
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasTestTag(tag))
    }

    private fun scrollPendingTo(tag: String) {
        composeRule.onNodeWithTag("pending_list").performScrollToNode(hasTestTag(tag))
    }

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun shot(name: String) {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(600)
        composeRule.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("stage2-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    @Test
    fun realAccountScreenRejectsBadPasswordThenLogsInAndShowsAllConfirmed() {
        // 改版后冷启动直达记采购，账号与同步在「我的」。
        waitTag("nav_new")
        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("account_list")
        waitText("离线记账 · 登录后按账号同步", timeout = 15000)
        waitTag("sync_login_button")
        shot("stage2_01_account_login_form.png")

        composeRule.onNodeWithTag("sync_service_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sync_server_url").performTextReplacement("http://10.0.2.2:18766")
        composeRule.onNodeWithTag("sync_username").performTextReplacement("buyer_a")
        composeRule.onNodeWithTag("sync_password").performTextReplacement("Wrong-pass-000")
        composeRule.onNodeWithTag("sync_login_button").performClick()
        try {
            waitText("用户名或密码错误", substring = true)
        } catch (e: Throwable) {
            throw AssertionError("错误口令后未出现预期提示，当前界面：\n" + composeRule.onRoot().printToString(), e)
        }
        waitTag("sync_error")
        composeRule.onNodeWithTag("sync_error").assertIsDisplayed()
        shot("stage2_02_account_bad_password.png")

        composeRule.onNodeWithTag("sync_password").performTextReplacement("BuyerA-pass-123")
        composeRule.onNodeWithTag("sync_login_button").performClick()
        waitText("测试采购员甲（采购人）")
        scrollAccountTo("sync_summary")
        waitText("已全部同步：服务端已确认 6 项", timeout = 20000)
        waitText("本地待传 0 · 传输中 0 · 失败 0 · 冲突 0 · 已确认 6（共 6 项）")
        waitTag("sync_summary")
        shot("stage2_03_account_all_confirmed.png")

        // R1：首单/全部同步完成仍只是“已收到未确认”，必须由采购人在安卓端显式点击确认本周资料；R2 起周确认在「待办」。
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        scrollPendingTo("weekly_card")
        waitTag("weekly_card")
        waitText("服务端已收到本周 1 单，但采购人尚未显式确认；收到数据不等于确认。", timeout = 25000)
        composeRule.onNodeWithTag("weekly_confirm_button").assertIsEnabled()
        shot("stage2_04_weekly_received_unconfirmed.png")
        composeRule.onNodeWithTag("weekly_confirm_button").performClick()
        // 改版后待办隐藏空组：确认成功后周确认组收起，顶部概览与空待办提示即时反映已确认。
        composeRule.waitUntil(25000) {
            composeRule.onAllNodesWithTag("pending_count_weekly", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("已确认", useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag("weekly_card", useUnmergedTree = true)
                    .fetchSemanticsNodes().isEmpty()
        }
        // 本样例仍有待复称单，故只隐藏已确认的周确认组，不应伪造“当前没有待办”。
        assertTrue("确认成功后周确认组应隐藏", composeRule.onAllNodesWithTag("weekly_card", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        assertTrue("已确认后不应重复显示成功提示", composeRule.onAllNodesWithTag("weekly_message", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        shot("stage2_05_weekly_confirmed_group_hidden.png")
    }
}