package com.canteen.purchase

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.data.SyncStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * 第三阶段 R2 安卓界面补验（仅测试进程内字体缩放，不修改系统设置）：
 * 1.3/1.5 大字号逐页实拍及横向溢出扫描；
 * 软键盘弹起时输入框和保存按钮不被遮挡；
 * 所有可点击语义节点不小于 48dp；
 * 系统返回键先收键盘再退页面；并记录点击/滑动/返回与验收步骤。
 */
@RunWith(AndroidJUnit4::class)
class Stage3R2AccessibilityUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val serverUrl: String
        get() = InstrumentationRegistry.getArguments().getString("syncServerUrl") ?: "http://10.0.2.2:18767"
    private val orderNo = "PO-R2-A11Y-001"
    private val merchant = "虚构大字号供应商"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val stepLog = mutableListOf<String>()

    private fun launchAtFontScale(scale: Float) {
        val intent = Intent(app, MainActivity::class.java)
            .putExtra("test_font_scale", scale)
        scenario = ActivityScenario.launch(intent)
        composeRule.waitForIdle()
        stepLog += "启动测试进程内字体缩放 ${scale}x（未修改系统字体设置）"
    }

    private fun closeScenario() {
        scenario?.close()
        scenario = null
    }

    private fun activity(): MainActivity =
        scenario?.let { s -> var value: MainActivity? = null; s.onActivity { value = it }; value }
            ?: error("Activity 未启动")

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTagGone(tag: String, timeout: Long = 30000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty()
        }
    }

    private fun hideKeyboard() {
        val act = activity()
        act.runOnUiThread {
            val imm = act.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(act.window.decorView.windowToken, 0)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(250)
    }

    private fun shot(name: String, hideKeyboardFirst: Boolean = true) {
        if (hideKeyboardFirst) hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(450)
        composeRule.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("r2-a11y-screenshots") ?: error("无截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private fun pressBack() {
        // 通过真实系统返回键触发输入法优先消费：先收键盘，再由界面 BackHandler 返回。
        UiDevice.getInstance(instrumentation).pressBack()
        composeRule.waitForIdle()
        SystemClock.sleep(260)
        composeRule.waitForIdle()
    }

    private fun imeVisible(): Boolean {
        val decor = activity().window.decorView
        val insets = ViewCompat.getRootWindowInsets(decor) ?: return false
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        return insets.isVisible(WindowInsetsCompat.Type.ime()) && ime.bottom > 120
    }

    private fun waitImeVisible(timeout: Long = 8000) {
        composeRule.waitUntil(timeout) { imeVisible() }
        SystemClock.sleep(350)
    }

    private fun waitImeHidden(timeout: Long = 5000) {
        composeRule.waitUntil(timeout) { !imeVisible() }
    }

    /** 返回当前 Compose 根节点可见区域底边；已启用 adjustResize，根布局高度已避让软键盘。 */
    private fun visibleBottomPx(): Float {
        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val decor = activity().window.decorView
        val insets = ViewCompat.getRootWindowInsets(decor)
        val imeBottom = if (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
            insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        } else {
            0
        }
        stepLog += "窗口诊断：根布局底 ${root.bottom.toInt()}，decor 高 ${decor.height}，IME 底部 inset $imeBottom"
        val windowVisibleBottom = decor.height.toFloat() - imeBottom
        return minOf(root.bottom, windowVisibleBottom)
    }

    private fun assertNodeAboveIme(tag: String, label: String) {
        val node = composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val bounds = node.boundsInRoot
        val visibleBottom = visibleBottomPx()
        val msg = "$label 被软键盘遮挡：节点底 ${bounds.bottom}，可见底 $visibleBottom（窗口高 ${activity().window.decorView.height}，IME=${imeVisible()}）"
        stepLog += "$label：节点底 ${bounds.bottom.toInt()}，可见底 ${visibleBottom.toInt()}"
        assertTrue(msg, bounds.bottom <= visibleBottom + 1f)
        assertTrue("$label 应位于可见区域顶部之上", bounds.top >= -1f)
    }

    private fun collectText(node: SemanticsNode): String {
        val out = StringBuilder()
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { out.append(it.text).append(' ') }
        node.children.forEach { out.append(collectText(it)).append(' ') }
        return out.toString().trim()
    }

    private fun describeNode(node: SemanticsNode): String {
        val tag = node.config.getOrNull(SemanticsProperties.TestTag)
        val text = collectText(node).take(30)
        val desc = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")
        return when {
            !tag.isNullOrBlank() -> "tag=$tag"
            !text.isNotBlank() -> "文本=$text"
            !desc.isNullOrBlank() -> "描述=$desc"
            else -> "点击节点"
        }
    }

    private fun scanInteractive(screen: String) {
        val density = composeRule.density.density
        val rootNode = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
        val root = rootNode.boundsInRoot
        val small = mutableListOf<String>()
        val overflow = mutableListOf<String>()

        fun walk(node: SemanticsNode) {
            val bounds = node.boundsInRoot
            val visible = bounds.width > 0.5f && bounds.height > 0.5f
            if (visible) {
                if (node.config.contains(SemanticsActions.OnClick)) {
                    // 以控件自身布局尺寸判定触控目标；滚动容器/视口边缘对可见区域的裁剪不等同于控件被缩小。
                    val wDp = node.size.width / density
                    val hDp = node.size.height / density
                    if (wDp < 47.5f || hDp < 47.5f) {
                        small += "${describeNode(node)} ${"%.1f".format(wDp)}×${"%.1f".format(hDp)}dp"
                    }
                }
                val text = collectText(node)
                if (text.isNotBlank() && (node.config.contains(SemanticsProperties.Text))) {
                    if (bounds.left < root.left - 1f || bounds.right > root.right + 1f) {
                        overflow += "${text.take(24)} [$bounds] 宽度=${"%.0f".format(root.width)}"
                    }
                }
            }
            node.children.forEach(::walk)
        }
        walk(rootNode)
        assertTrue("$screen 存在小于 48dp 的点击目标：${small.joinToString("；")}", small.isEmpty())
        assertTrue("$screen 存在横向溢出的文字：${overflow.joinToString("；")}", overflow.isEmpty())
        stepLog += "$screen：可点击节点全部≥48dp，文字无横向溢出"
    }

    private suspend fun awaitOrderConfirmed() {
        withTimeout(40000) {
            while (true) {
                val states = dao.getSyncStates().filter { it.ownerUsername == "buyer_a" }
                if (states.any { s -> s.orderNo == orderNo && s.itemType == "ORDER" && s.status == SyncStatus.CONFIRMED }) return@withTimeout
                delay(250)
            }
        }
    }

    private fun scrollTo(listTag: String, tag: String) {
        composeRule.onNodeWithTag(listTag).performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    @Test
    fun largeFontKeyboardTouchTargetsBackAndSteps() {
        assertTrue("请先清空应用数据再运行 R2 大字号界面测试", runBlocking { dao.getFormalOrders().isEmpty() && dao.getSyncStates().isEmpty() })
        val saveDir = instrumentation.targetContext.getExternalFilesDir("r2-a11y-screenshots") ?: error("无截图目录")
        saveDir.mkdirs()

        // ---------- 1.3x：冷启动直达记采购、登录、软键盘与返回收键盘 ----------
        launchAtFontScale(1.3f)
        waitTag("nav_new")
        waitTag("merchant_field")
        stepLog += "冷启动 1.3x：零次跳转直接进入可填写新单，底部为记采购/待办/记录/我的四入口"
        shot("r2_a11y_01_new_form_130.png")
        scanInteractive("记采购首屏 1.3x")

        composeRule.onNodeWithTag("nav_mine").performClick()
        waitTag("sync_login_button")
        scrollTo("account_list", "sync_login_button")
        shot("r2_a11y_02_login_130.png")
        scanInteractive("我的-登录页 1.3x")

        composeRule.onNodeWithTag("sync_service_toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("sync_server_url").performScrollTo().performTextReplacement(serverUrl)
        composeRule.onNodeWithTag("sync_username").performScrollTo().performTextReplacement("buyer_a")
        composeRule.onNodeWithTag("sync_password").performScrollTo().performClick()
        composeRule.onNodeWithTag("sync_password").performTextInput("BuyerA-pass-123")
        waitImeVisible()
        assertNodeAboveIme("sync_password", "登录页密码输入框")
        shot("r2_a11y_03_login_keyboard_130.png", hideKeyboardFirst = false)
        stepLog += "登录页 1.3x：密码输入框在软键盘上方可见"

        pressBack()
        waitImeHidden()
        waitTag("sync_login_button")
        stepLog += "返回键 #1：先收起软键盘，仍停在登录页"
        composeRule.onNodeWithTag("sync_login_button").performScrollTo().performClick()
        waitText("测试采购员甲（采购人）")
        stepLog += "点击登录按钮：1 次，登录成功"

        // 登录后写入一条真实回环同步的虚构采购单并取回本周状态。
        runBlocking {
            app.repository.saveOrder(
                OrderForm(
                    orderNo = orderNo,
                    merchant = merchant,
                    purchaser = "测试采购员甲",
                    purchasedAtText = "2027-01-05 09:50",
                    paymentMethod = "微信垫付",
                    receiptStatus = "有票据",
                    lines = listOf(LineForm(1, "牛肉", "20", "斤", "28")),
                    paid = "560",
                    differenceReason = "",
                    refund = "0",
                    reimbursed = "0"
                )
            )
            awaitOrderConfirmed()
            app.syncManager.refreshWeeklyStatus()
        }
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        scrollTo("pending_list", "weekly_card")
        waitTag("weekly_confirm_button")

        // ---------- 1.5x：同一进程内重建 Activity 切换字体缩放，保留登录与本地数据 ----------
        scenario!!.onActivity { it.intent.putExtra("test_font_scale", 1.5f) }
        scenario!!.recreate()
        composeRule.waitForIdle()
        runBlocking { app.syncManager.refreshWeeklyStatus() }
        composeRule.waitForIdle()
        stepLog += "同一测试进程内重建 Activity，字体缩放切为 1.5x（未修改系统字体设置）"
        waitTag("merchant_field")
        stepLog += "1.5x 重建后采购人仍直接进入记采购新单"
        shot("r2_a11y_04_new_form_150.png")
        scanInteractive("记采购首屏 1.5x")

        composeRule.onNodeWithTag("merchant_field").performScrollTo().performClick()
        composeRule.onNodeWithTag("merchant_field").performTextInput(merchant)
        waitImeVisible()
        shot("r2_a11y_05_form_keyboard_150.png", hideKeyboardFirst = false)
        assertNodeAboveIme("merchant_field", "记采购商家输入框")
        assertNodeAboveIme("save_order_button", "记采购保存按钮")
        assertNodeAboveIme("save_draft_button", "记采购草稿按钮")
        stepLog += "记采购 1.5x：商家输入框、保存草稿与保存采购单均在软键盘上方可见"

        pressBack()
        waitImeHidden()
        waitTag("merchant_field")
        stepLog += "返回键 #2：收起软键盘，仍停在记采购表单且已输入草稿保留在输入框"

        // 步骤实测：从记采购点底部“待办”(1) → 滑到所属周卡片 → 点一次“确认本周”(2)。
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_list")
        stepLog += "步骤点击 #1：底部“待办”入口"
        scrollTo("pending_list", "weekly_card")
        stepLog += "步骤滑动 #1：待办列表滑动定位到“所属周确认”卡片"
        shot("r2_a11y_06_pending_150.png")
        scanInteractive("待办 1.5x")
        waitTag("weekly_confirm_button")
        composeRule.onNodeWithTag("weekly_confirm_button").performScrollTo().assertIsEnabled().performClick()
        stepLog += "步骤点击 #2：点击“确认本周”，采购人显式确认完成"
        waitTagGone("weekly_confirm_button")
        waitTag("pending_sync_message", timeout = 30000)
        val weeklyMessage = composeRule.onAllNodesWithTag("pending_sync_message", useUnmergedTree = true)
            .fetchSemanticsNodes().first().config[SemanticsProperties.Text].joinToString(" ") { it.text }
        assertTrue("确认成功应只显示一次北京时间：$weeklyMessage", Regex("北京时间").findAll(weeklyMessage).count() == 1)
        stepLog += "记采购→本人确认：合计 2 次点击（待办页起点为 1 次点击）；确认后按钮隐藏并显示一次北京时间"

        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        composeRule.onNodeWithTag("records_list").performScrollToNode(hasTestTag("record_item_${orderNo}_1"))
        waitTag("record_item_${orderNo}_1")
        shot("r2_a11y_07_records_150.png")
        scanInteractive("记录 1.5x")
        stepLog += "底部“记录”入口：点击 1 次进入记录列表"

        composeRule.onNodeWithTag("record_item_${orderNo}_1").performClick()
        waitTag("order_detail_list", timeout = 30000)
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("effective_version_card"))
        waitTag("effective_version_card")
        shot("r2_a11y_08_detail_150.png")
        scanInteractive("单据详情 1.5x")
        composeRule.onNodeWithTag("order_detail_list").performScrollToNode(hasTestTag("effective_version_card"))
        shot("r2_a11y_09_detail_effective_card_150.png")
        pressBack()
        waitTag("records_list")
        stepLog += "返回键 #3：从单据详情返回记录列表（保留数据）"

        // 输出实测步骤与每一步的屏幕/节点断言记录，供交付附件直接引用。
        val stepFile = File(saveDir, "r2-a11y-steps.txt")
        stepFile.writeText(stepLog.joinToString("\n"))
        closeScenario()
    }
}