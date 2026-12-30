package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * R1 进程重开归属复验：由宿主机在 Stage2R1OwnershipSwitchUiTest 结束并保留采购人甲登录会话后，
 * 执行 force-stop 再运行本用例（不清数据、不重启服务）。验证重开后会话恢复、甲资料仅甲可见；
 * 退出后已归属单与登录期间新建草稿隐藏，未归属旧草稿继续离线可用，原始库未丢。
 */
@RunWith(AndroidJUnit4::class)
class Stage2R1OwnershipReopenUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val unownedNo = "PO-R1-OWN-UNOWNED-001"
    private val unownedDraftNo = "PO-R1-OWN-UNOWNED-DRAFT-001"
    private val ownedDraftNo = "PO-R1-OWN-DRAFT-A-001"

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 25000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 25000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun scrollAccountTo(tag: String) {
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasTestTag(tag))
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(200)
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(400)
        composeRule.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r1-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    @Test
    fun forceStopReopenRestoresPurchaserSessionThenLogoutHidesOwnedData() {
        waitTag("nav_new")
        waitTag("merchant_field")
        // 重开后应用恢复采购人甲会话并直接进入记采购新单，不沿用旧单内容。
        runBlocking {
            assertNotNull("重开后登录会话应持久恢复", app.syncManager.session.value)
            assertEquals("buyer_a", app.repository.currentOwner())
            assertEquals("purchaser", app.repository.currentRole())
            val visible = app.repository.observeSummaries().first().map { it.order.orderNo }.toSet()
            assertEquals("重开后甲可见自己的正式单、登录期草稿及未归属旧草稿", setOf(unownedNo, ownedDraftNo, unownedDraftNo), visible)
            assertEquals("buyer_a", dao.getOrder(unownedNo)!!.ownerUsername)
            assertEquals("buyer_a", dao.getOrder(ownedDraftNo)!!.ownerUsername)
            assertNull("未归属旧草稿不应被自动归属", dao.getOrder(unownedDraftNo)!!.ownerUsername)
            assertEquals("已确认同步状态应持久保留", com.canteen.purchase.data.SyncStatus.CONFIRMED, dao.getSyncStates().single().status)
        }
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitText("虚构未归属旧草稿", substring = true)
        waitText("虚构未归属旧单摊", substring = true)
        waitText("虚构登录期间新建草稿", substring = true)
        shot("r1_owner_06_reopen_records_restored.png")

        composeRule.onNodeWithTag("nav_mine").performClick()
        waitText("测试采购员甲（采购人）", timeout = 25000)
        scrollAccountTo("sync_summary")
        composeRule.onNodeWithTag("sync_summary").performScrollTo()
        waitText("已全部同步：服务端已确认 1 项", timeout = 25000)

        scrollAccountTo("account_more_toggle")
        composeRule.onNodeWithTag("account_more_toggle").performClick()
        composeRule.onNodeWithTag("sync_logout_button").performScrollTo()
        composeRule.onNodeWithTag("sync_logout_button").performClick()
        waitTag("sync_login_button", timeout = 20000)
        runBlocking {
            assertNull(app.syncManager.session.value)
            assertNull(app.repository.currentOwner())
            assertNull(app.repository.getOrder(unownedNo))
            assertNull(app.repository.getOrder(ownedDraftNo))
            assertEquals(listOf(unownedDraftNo), app.repository.observeSummaries().first().map { it.order.orderNo })
            assertNotNull("退出隐藏不是删除：正式单仍在", dao.getOrder(unownedNo))
            assertNotNull("退出隐藏不是删除：登录期草稿仍在", dao.getOrder(ownedDraftNo))
            assertTrue("未归属旧草稿仍可离线使用", dao.getOrder(unownedDraftNo) != null)
        }
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitText("虚构未归属旧草稿", substring = true)
        assertTrue(
            "退出后不应看到已归属正式单",
            composeRule.onAllNodesWithText("虚构未归属旧单摊", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        assertTrue(
            "退出后不应看到登录期间新建草稿",
            composeRule.onAllNodesWithText("虚构登录期间新建草稿", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        shot("r1_owner_07_reopen_logout_hides_owned.png")
    }
}