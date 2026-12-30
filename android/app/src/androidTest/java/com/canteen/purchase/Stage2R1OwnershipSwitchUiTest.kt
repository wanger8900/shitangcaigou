package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.data.SyncStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * R1 本机归属与账号切换界面联调：未登录旧资料只离线保留、不自动上传；采购人显式认领后才归账并自动上传；
 * 登录期间新建草稿归属当前采购人；退出/切换采购人乙/管理员均看不到采购人甲的资料；
 * 管理员只读且不能认领/写资料；Activity 重建（重开）后会话与归属隔离保持；重新登录采购人甲恢复可见。
 * 运行前需清空应用数据。
 */
@RunWith(AndroidJUnit4::class)
class Stage2R1OwnershipSwitchUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18766"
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

    private fun waitNoTag(tag: String, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty()
        }
    }

    private fun waitNoText(text: String, substring: Boolean = false, timeout: Long = 15000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty()
        }
    }

    private fun scrollAccountTo(tag: String) {
        composeRule.onNodeWithTag("account_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun awaitConfirmed(orderNo: String, timeoutMs: Long = 35000) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val state = runBlocking { dao.getSyncStates().firstOrNull { it.itemKey == "ORDER:$orderNo" } }
            if (state?.status == SyncStatus.CONFIRMED) return
            SystemClock.sleep(250)
        }
        throw AssertionError("等待自动同步确认超时：$orderNo")
    }

    private fun hideKeyboard() {
        composeRule.activity.runOnUiThread {
            val imm = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(250)
    }

    private fun shot(name: String) {
        hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(500)
        composeRule.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r1-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private fun form(orderNo: String, merchant: String = "虚构R1归属测试摊") = OrderForm(
        orderNo = orderNo,
        merchant = merchant,
        purchaser = "测试采购员",
        purchasedAtText = "2026-12-26 09:40",
        paymentMethod = "现金垫付",
        receiptStatus = "有票据",
        lines = listOf(LineForm(1, "虚构青菜", "3", "斤", "4")),
        paid = "12",
        differenceReason = "",
        refund = "0",
        reimbursed = "0"
    )

    private fun login(username: String, password: String, expectedLabel: String) {
        waitTag("sync_login_button")
        composeRule.onNodeWithTag("sync_service_toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("sync_server_url").performScrollTo().performTextReplacement(serverUrl)
        composeRule.onNodeWithTag("sync_username").performScrollTo().performTextReplacement(username)
        composeRule.onNodeWithTag("sync_password").performScrollTo().performTextReplacement(password)
        hideKeyboard()
        composeRule.onNodeWithTag("sync_login_button").performScrollTo().performClick()
        waitText(expectedLabel, timeout = 25000)
        SystemClock.sleep(600)
    }

    private fun logout() {
        scrollAccountTo("account_more_toggle")
        composeRule.onNodeWithTag("account_more_toggle").performClick()
        composeRule.onNodeWithTag("sync_logout_button").performScrollTo()
        composeRule.onNodeWithTag("sync_logout_button").performClick()
        waitTag("sync_login_button", timeout = 20000)
    }

    @Test
    fun unownedClaimDraftOwnershipSwitchAdminReadOnlyAndReopen() {
        assertTrue("请先清空应用数据再运行归属测试", runBlocking { dao.getFormalOrders().isEmpty() })
        waitTag("nav_new")
        waitTag("merchant_field")

        runBlocking {
            app.repository.saveOrder(form(unownedNo, "虚构未归属旧单摊"))
            app.repository.saveDraft(form(unownedDraftNo, "虚构未归属旧草稿"))
            assertNull("未登录新单不自动归属", dao.getOrder(unownedNo)!!.ownerUsername)
            assertNull("未登录草稿不自动归属", dao.getOrder(unownedDraftNo)!!.ownerUsername)
            assertTrue("未登录/未认领不应生成同步队列", dao.getSyncStates().isEmpty())
            assertEquals(listOf(unownedNo), app.repository.observeUnownedFormalOrders().first().map { it.orderNo })
            assertEquals(setOf(unownedNo, unownedDraftNo), app.repository.observeSummaries().first().map { it.order.orderNo }.toSet())
        }

        composeRule.onNodeWithTag("nav_mine").performClick()
        login("buyer_a", "BuyerA-pass-123", "测试采购员甲（采购人）")
        runBlocking {
            assertNull("登录本身不应自动认领旧单", dao.getOrder(unownedNo)!!.ownerUsername)
            assertTrue("未明确认领前不得入队上传", dao.getSyncStates().isEmpty())
            assertEquals(1, app.repository.observeUnownedFormalOrders().first().size)
            assertEquals("采购人仍可离线使用未归属旧资料", setOf(unownedNo, unownedDraftNo), app.repository.observeSummaries().first().map { it.order.orderNo }.toSet())
        }
        waitText("旧离线资料归属确认")
        waitTag("sync_claim_button")
        composeRule.onNodeWithTag("sync_claim_button").performScrollTo().assertIsDisplayed()
        shot("r1_owner_01_unowned_claim_card.png")

        composeRule.onNodeWithTag("sync_claim_button").performClick()
        awaitConfirmed(unownedNo)
        runBlocking {
            assertEquals("buyer_a", dao.getOrder(unownedNo)!!.ownerUsername)
            val state = dao.getSyncStates().single { it.itemKey == "ORDER:$unownedNo" }
            assertEquals("buyer_a", state.ownerUsername)
            assertEquals(SyncStatus.CONFIRMED, state.status)
            assertTrue("认领后旧单从待确认列表消失", app.repository.observeUnownedFormalOrders().first().isEmpty())
            // 登录期间新建草稿必须归属当前采购人，且不自动变成已同步
            app.repository.saveDraft(form(ownedDraftNo, "虚构登录期间新建草稿"))
            assertEquals("buyer_a", dao.getOrder(ownedDraftNo)!!.ownerUsername)
            assertTrue("草稿不进入自动上传队列", dao.getSyncStates().none { it.itemKey.contains(ownedDraftNo) })
        }

        logout()
        runBlocking {
            assertNull("退出后会话清空", app.syncManager.session.value)
            assertNull("退出后 activeOwner 清空", app.repository.currentOwner())
            assertNull("退出后 activeRole 清空", app.repository.currentRole())
            assertNull("退出后已归属采购单读取返回 null", app.repository.getOrder(unownedNo))
            assertNull("退出后登录期间新建的草稿也隐藏", app.repository.getOrder(ownedDraftNo))
            assertEquals("退出后界面只剩未归属旧草稿", listOf(unownedDraftNo), app.repository.observeSummaries().first().map { it.order.orderNo })
            assertNotNull("退出隐藏不是删除：原采购单仍在库中", dao.getOrder(unownedNo))
            assertNotNull("退出隐藏不是删除：登录期间草稿仍在库中", dao.getOrder(ownedDraftNo))
            assertNotNull("旧未归属草稿仍可离线使用", dao.getOrder(unownedDraftNo))
        }
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitText("虚构未归属旧草稿", substring = true)
        assertTrue(
            "退出后只应看到未归属旧草稿，不应看到甲已归属正式单",
            composeRule.onAllNodesWithText("虚构R1归属测试摊", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        shot("r1_owner_02_logout_owned_hidden_unowned_visible.png")

        // 切换到采购人乙：看不到甲的采购单/草稿，也不能重新认领甲已归属的单。
        composeRule.onNodeWithTag("nav_mine").performClick()
        login("buyer_b", "BuyerB-pass-456", "测试采购员乙（采购人）")
        runBlocking {
            assertNull(app.repository.getOrder(unownedNo))
            assertNull(app.repository.getOrder(ownedDraftNo))
            assertEquals("采购人乙只看到未归属旧草稿", listOf(unownedDraftNo), app.repository.observeSummaries().first().map { it.order.orderNo })
            assertEquals(0, app.syncManager.claimUnownedOrders())
            val state = dao.getSyncStates().single { it.itemKey == "ORDER:$unownedNo" }
            assertEquals("甲已归属的单据不能被乙重新认领", "buyer_a", state.ownerUsername)
            assertTrue("乙手动同步不应上传甲的资料", app.syncManager.syncAll().contains("暂无已归属当前账号的采购资料可同步"))
        }
        scrollAccountTo("sync_summary")
        composeRule.onNodeWithTag("sync_summary").performScrollTo()
        waitText("当前账号暂无同步记录（0 项）")
        shot("r1_owner_03_buyer_b_cannot_see_a.png")
        logout()

        // 管理员只读：看不到资料、无新增采购卡、无认领入口，仓库层拒绝认领和写草稿。
        // 采购人乙退出后仍停留在“账号与同步”的登录表单，直接登录管理员即可。
        login("admin_a", "AdminA-pass-789", "测试管理员甲（管理员（只读））")
        waitTag("admin_readonly_note")
        composeRule.onNodeWithTag("admin_readonly_note").assertIsDisplayed()
        waitNoTag("sync_claim_button")
        waitNoTag("weekly_card")
        runBlocking {
            assertTrue("管理员看不到任何本机采购资料", app.repository.observeSummaries().first().isEmpty())
            try {
                app.syncManager.claimUnownedOrders()
                fail("管理员不应能认领未归属资料")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("只读"))
            }
            try {
                app.repository.saveDraft(form("PO-R1-OWN-ADMIN-DENY"))
                fail("管理员不应能写草稿")
            } catch (e: Exception) {
                assertTrue(e.message.orEmpty().contains("管理员为只读角色"))
            }
        }
        shot("r1_owner_04_admin_readonly_no_claim.png")
        // 管理员首页应为只读记录：无“记采购”入口、无新增写入口。
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitTag("records_empty")
        assertTrue(
            "管理员底栏不应提供记采购入口",
            composeRule.onAllNodesWithTag("nav_new", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        )
        composeRule.onNodeWithTag("nav_mine").performClick()
        scrollAccountTo("account_more_toggle")
        composeRule.onNodeWithTag("account_more_toggle").performClick()
        composeRule.onNodeWithTag("sync_logout_button").performScrollTo()
        composeRule.onNodeWithTag("sync_logout_button").performClick()
        waitTag("sync_login_button")
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitText("虚构未归属旧草稿", substring = true)
        composeRule.onNodeWithTag("nav_new").performClick()
        waitTag("merchant_field")
        shot("r1_owner_04_unlogged_new_entry.png")

        // 重新登录采购人甲，恢复看到自己的采购单与登录期间草稿（随后由宿主机 force-stop 重开，
        // 再由 Stage2R1OwnershipReopenUiTest 在不清理数据的情况下验证进程重开后会话与归属隔离保持）。
        composeRule.onNodeWithTag("nav_mine").performClick()
        login("buyer_a", "BuyerA-pass-123", "测试采购员甲（采购人）")
        runBlocking {
            val visible = app.repository.observeSummaries().first().map { it.order.orderNo }.toSet()
            assertTrue("重新登录后应恢复甲自己的正式单与草稿", visible.containsAll(setOf(unownedNo, ownedDraftNo)))
            assertTrue("未归属旧草稿仍可离线使用", visible.contains(unownedDraftNo))
            assertEquals("buyer_a", dao.getOrder(ownedDraftNo)!!.ownerUsername)
        }
        awaitConfirmed(unownedNo)
        shot("r1_owner_05_relogin_a_restores.png")
        // 故意不退出登录，保留会话与本地库供宿主机 force-stop 后重开验证。
    }
}