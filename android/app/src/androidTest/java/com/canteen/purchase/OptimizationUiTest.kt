package com.canteen.purchase

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.canteen.purchase.media.PhotoCategories
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 采购界面与操作优化（v1.8.0）模拟器真实界面验收，使用清空后的应用数据与虚构资料：
 * 本机称呼、上次价原位建议/不抢键盘/适用后聚焦数量、改价行内提醒/改回消失、
 * 跨单位带入与改单位清价或保留手填价、商品行旁拍秤面与删行阻止、待办直达首个未称行、
 * 复称保存自动定位下一项、票据默认待补、草稿写入失败可见可重试。
 */
@RunWith(AndroidJUnit4::class)
class OptimizationUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = composeRule.activity.applicationContext as CanteenApp
    private val device by lazy { UiDevice.getInstance(instrumentation) }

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
        SystemClock.sleep(500)
    }

    private fun scrollFormTo(tag: String) {
        composeRule.onNodeWithTag("order_form_list").performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
    }

    private fun enter(tag: String, text: String) {
        scrollFormTo(tag)
        composeRule.onNodeWithTag(tag).performTextInput(text)
        composeRule.waitForIdle()
    }

    private fun replace(tag: String, text: String) {
        scrollFormTo(tag)
        composeRule.onNodeWithTag(tag).performTextReplacement(text)
        composeRule.waitForIdle()
    }

    private fun fieldText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text ?: ""
    }

    private fun summaries() = kotlinx.coroutines.runBlocking { app.repository.observeSummaries().first() }

    private fun waitOrderCount(expectedFormal: Int, expectedDraft: Int, predicate: (List<com.canteen.purchase.data.OrderSummary>) -> Boolean = { true }) {
        composeRule.waitUntil(15000) {
            val list = summaries()
            val formal = list.count { !it.order.isDraft }
            val draft = list.count { it.order.isDraft }
            formal == expectedFormal && draft == expectedDraft && predicate(list)
        }
    }

    private fun shot(name: String, hide: Boolean = true) {
        if (hide) hideKeyboard()
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("模拟器截图失败：$name")
        val dir = instrumentation.targetContext.getExternalFilesDir("optimization-screenshots")
            ?: error("无法取得截图目录")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
    }

    private fun captureFromSystemCamera(cameraTag: String, messageTag: String, thumbsTag: String) {
        scrollFormTo(cameraTag)
        composeRule.onNodeWithTag(cameraTag).assertIsDisplayed().performClick()
        assertTrue("未进入系统相机", device.wait(Until.hasObject(By.pkg("com.android.camera2")), 15000))
        SystemClock.sleep(2500)
        val shutter = device.wait(Until.findObject(By.res("com.android.camera2:id/shutter_button")), 10000)
            ?: error("系统相机没有找到快门按钮")
        shutter.click()
        val deadline = SystemClock.uptimeMillis() + 10000
        while (SystemClock.uptimeMillis() < deadline) {
            val done = device.findObject(By.res("com.android.camera2:id/btn_done"))
                ?: device.findObject(By.res("com.android.camera2:id/done_button"))
            if (done != null) {
                done.click()
                break
            }
            if (device.hasObject(By.pkg("com.canteen.purchase"))) break
            SystemClock.sleep(300)
        }
        waitTag(messageTag, 30000)
        scrollFormTo(thumbsTag)
        waitTag(thumbsTag, 30000)
    }

    private fun subtreeTexts(node: SemanticsNode): String {
        val own = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
        val childTexts = node.children.joinToString(" ") { subtreeTexts(it) }
        return listOf(own, childTexts).filter { it.isNotBlank() }.joinToString(" ")
    }

    private fun assertTagHasText(tag: String, expected: String) {
        val node = composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val text = subtreeTexts(node)
        assertTrue("节点 $tag 应包含文本 [$expected]，实际=[$text]", text.contains(expected))
    }

    @Test
    fun fullOptimizationFlowOnDevice() {
        // 1. 首次离线：可填本机称呼并记住，仅此后新单署名。
        waitTag("merchant_field")
        waitText("本机采购员 · 本机离线")
        waitTag("local_display_name_field")
        assertTrue("首次离线应可跳过本机称呼，直接看到商家输入", composeRule.onAllNodesWithTag("merchant_field").fetchSemanticsNodes().isNotEmpty())
        shot("OPT_01_首次离线可填或跳过本机称呼.png")
        composeRule.onNodeWithTag("local_display_name_field").performTextInput("林姐")
        composeRule.onNodeWithTag("local_display_name_save").performScrollTo().performClick()
        waitTag("local_display_name_message")
        waitText("本机称呼：林姐", substring = true)
        waitText("林姐 · 本机离线", substring = true)

        // 2. 第一单：牛肉 20 斤 × 28 = 560，实付 560；票据初始待补。
        enter("merchant_field", "老李肉摊")
        enter("line_name_1", "牛肉")
        enter("line_qty_1", "20")
        enter("line_price_1", "28")
        enter("paid_field", "560")
        scrollFormTo("subtotal_total")
        composeRule.onNodeWithTag("subtotal_total").assertTextContains("¥ 560.00", substring = true)
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitTag("save_success_summary")
        composeRule.onNodeWithTag("save_success_summary").assertTextContains("老李肉摊 · 560.00 元 · 已存本机 · 待同步")
        waitOrderCount(1, 0)
        val first = summaries().first { !it.order.isDraft }
        assertEquals("林姐", first.order.purchaser)
        assertEquals("待补", first.order.receiptStatus)
        assertEquals("28", first.lines.first().price)
        assertEquals("斤", first.lines.first().unit)
        shot("OPT_02_保存成功摘要与新单待补票据.png")

        // 保存后新单：品名、数量、单价、实付全部空白，署名仍为本机称呼。
        waitTag("merchant_field")
        assertEquals("", fieldText("merchant_field"))
        assertEquals("", fieldText("line_name_1"))
        assertEquals("", fieldText("line_qty_1"))
        assertEquals("", fieldText("line_price_1"))

        // 3. 上次价原位建议：不抢键盘、不自动填值；点一次才带入并聚焦数量。
        enter("merchant_field", "老李肉摊")
        assertEquals("输入商家后立即读取", "老李肉摊", fieldText("merchant_field"))
        enter("line_name_1", "牛肉")
        waitTag("price_suggestions_1")
        assertEquals("历史商家与当前商家应完全一致", first.order.merchant, fieldText("merchant_field"))
        assertTagHasText("price_suggestions_1", "同商家")
        waitTag("apply_last_price_1_0")
        assertTagHasText("price_suggestions_1", "老李肉摊")
        assertTagHasText("price_suggestions_1", "元/斤")
        assertEquals("价格在点用前保持空白，不能后台自动套价", "", fieldText("line_price_1"))
        assertFalse(
            "展示建议不应抢走键盘焦点到数量",
            composeRule.onNodeWithTag("line_qty_1").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true
        )
        shot("OPT_03_上次价原位建议_不抢键盘.png")
        composeRule.onNodeWithTag("apply_last_price_1_0").assertIsEnabled().performScrollTo().performClick()
        composeRule.waitUntil(6000) {
            composeRule.onNodeWithTag("line_qty_1").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true
        }
        composeRule.onNodeWithTag("line_qty_1").assertIsFocused()
        assertEquals("28", fieldText("line_price_1"))
        assertTagHasText("line_unit_display_1", "斤")
        shot("OPT_04_用上次价一次带入并聚焦数量.png")

        // 4. 改价 28→29：离开输入框后在行内提示一次差额；改回 28.00 消失。
        enter("line_qty_1", "20")
        replace("line_price_1", "29")
        scrollFormTo("line_qty_1")
        composeRule.onNodeWithTag("line_qty_1").performClick()
        waitTag("price_change_reminder_1")
        composeRule.onNodeWithTag("price_change_reminder_1").assertTextContains("上次 28 元/斤，这次 29 元/斤，多 1 元/斤")
        shot("OPT_05_改价离开输入框_行内差额提醒.png")
        replace("line_price_1", "28.00")
        scrollFormTo("line_qty_1")
        composeRule.onNodeWithTag("line_qty_1").performClick()
        waitNoTag("price_change_reminder_1")
        shot("OPT_06_改回原价_提醒消失.png")

        // 5. 同摊再买油：加行一次，手选“桶”保留手填 85 并提示核对，合计 730、实付 728 抹零。
        hideKeyboard()
        scrollFormTo("add_line_button")
        composeRule.onNodeWithTag("add_line_button").performClick()
        waitTag("line_name_2")
        assertEquals("加行数量保持空白", "", fieldText("line_qty_2"))
        assertEquals("加行单价保持空白", "", fieldText("line_price_2"))
        enter("line_name_2", "食用油")
        enter("line_qty_2", "2")
        enter("line_price_2", "85")
        scrollFormTo("unit_chip_2_桶")
        composeRule.onNodeWithTag("unit_chip_2_桶").performScrollTo().performClick()
        waitTag("unit_change_reminder_2")
        composeRule.onNodeWithTag("unit_change_reminder_2").assertTextContains("已改为桶，已保留手填价，请核对每桶单价")
        assertEquals("85", fieldText("line_price_2"))
        shot("OPT_07_手选桶保留手填价并提示核对.png")
        scrollFormTo("paid_field")
        composeRule.onNodeWithTag("paid_field").performTextInput("728")
        waitTag("diff_reason_field")
        enter("diff_reason_field", "抹零")
        scrollFormTo("subtotal_total")
        composeRule.onNodeWithTag("subtotal_total").assertTextContains("¥ 730.00", substring = true)
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitTag("save_success_summary")
        composeRule.onNodeWithTag("save_success_summary").assertTextContains("老李肉摊 · 728.00 元 · 已存本机 · 待同步")
        waitOrderCount(2, 0)
        val second = summaries().first { !it.order.isDraft && it.order.purchaser == "林姐" && it.lines.size == 2 }
        assertEquals("待补", second.order.receiptStatus)
        assertEquals("抹零", second.order.differenceReason)
        assertEquals("桶", second.lines.first { it.lineNo == 2 }.unit)
        assertEquals("85", second.lines.first { it.lineNo == 2 }.price)
        assertEquals("728", second.order.paid)
        val secondNo = second.order.orderNo
        shot("OPT_08_第二单保存成功_待补票据.png")

        // 6. 待办直达首个未称行；复称保存后自动定位下一行。
        composeRule.onNodeWithTag("nav_pending").performClick()
        waitTag("pending_reweigh_open_$secondNo")
        composeRule.onNodeWithTag("pending_reweigh_open_$secondNo").performScrollTo().performClick()
        waitText("复称 · 牛肉")
        waitTag("reweigh_confirm_button")
        shot("OPT_09_待办直达首个未称行_牛肉.png")
        composeRule.onNodeWithTag("reweigh_received_field").performTextInput("19")
        hideKeyboard()
        composeRule.onNodeWithTag("reweigh_confirm_button").performClick()
        waitText("复称 · 食用油")
        // 保存后下一行复称弹窗自动打开，标题已切到第 2 行食用油。
        shot("OPT_10_复称保存自动定位下一项_食用油.png")
        composeRule.onNodeWithText("取消").performClick()
        waitNoTag("reweigh_confirm_button")
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitTag("pending_list")
        composeRule.onNodeWithTag("nav_new").performClick()
        waitTag("merchant_field")

        // 7. 跨单位：默认“斤”的新单里输入油，仍展示同店历史“桶”并一次带入桶和 85；斤改箱清除建议带入价并提示核对。
        enter("merchant_field", "老李肉摊")
        enter("line_name_1", "食用油")
        waitTag("price_suggestions_1")
        waitTag("apply_last_price_1_0")
        composeRule.onNodeWithTag("apply_last_price_1_0").assertIsEnabled().performScrollTo()
        composeRule.onNodeWithTag("apply_last_price_1_0").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        composeRule.waitUntil(6000) { fieldText("line_price_1") == "85" }
        composeRule.waitUntil(8000) {
            composeRule.onNodeWithTag("line_qty_1").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true
        }
        assertEquals("85", fieldText("line_price_1"))
        assertTagHasText("line_unit_display_1", "桶")
        shot("OPT_11_跨单位点用上次价带入桶和85.png")
        scrollFormTo("unit_chip_1_箱")
        composeRule.onNodeWithTag("unit_chip_1_箱").performScrollTo().performClick()
        waitTag("unit_change_reminder_1")
        composeRule.onNodeWithTag("unit_change_reminder_1").assertTextContains("已改为箱，已清除上次价，请核对每箱单价")
        assertEquals("改单位不能让建议带入价残留或自动换算", "", fieldText("line_price_1"))
        assertTagHasText("line_unit_display_1", "箱")
        shot("OPT_12_斤改箱清除建议带入价不换算.png")
        // 手填价后改单位：保留手填数字，不换算，只提示核对。
        enter("line_price_1", "120")
        scrollFormTo("unit_chip_1_个")
        composeRule.onNodeWithTag("unit_chip_1_个").performScrollTo()
        composeRule.onNodeWithTag("unit_chip_1_个").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        composeRule.waitUntil(6000) {
            val nodes = composeRule.onAllNodesWithTag("unit_change_reminder_1", useUnmergedTree = true).fetchSemanticsNodes()
            nodes.isNotEmpty() && subtreeTexts(nodes.first()).contains("已改为个，已保留手填价")
        }
        composeRule.onNodeWithTag("unit_change_reminder_1").assertTextContains("已改为个，已保留手填价，请核对每个单价")
        assertEquals("手填 120 不得自动换算", "120", fieldText("line_price_1"))
        shot("OPT_13_手填价改单位保留数字并提示核对.png")
        enter("line_qty_1", "2")

        // 8. 商品行旁拍秤面：点一次打开系统相机，拍完返回原行保留输入和缩略图。
        captureFromSystemCamera("line_scale_camera_1", "photo_message_inline_1_scale", "photo_thumbs_inline_1_scale")
        assertEquals("拍照返回后单价保留", "120", fieldText("line_price_1"))
        assertEquals("拍照返回后数量保留", "2", fieldText("line_qty_1"))
        shot("OPT_14_商品行旁拍秤面_返回保留输入与缩略图.png")
        // 有照片的行不能直接删除，提示保留行并修改或新增一行。
        scrollFormTo("remove_line_1")
        composeRule.onNodeWithTag("remove_line_1").performScrollTo().performClick()
        waitTag("remove_line_blocked_1")
        composeRule.onNodeWithTag("remove_line_blocked_1").assertTextContains("该物品已有已保存或待确认照片", substring = true)
        waitText("物品 1", substring = true)
        shot("OPT_15_有照片的行删除被阻止.png")

        // 9. 草稿写入失败：当前输入不丢，状态区可见失败与重试按钮；重试成功恢复自动保存。
        app.repository.failNextDraftSaveForTest = true
        replace("line_price_1", "121")
        assertEquals("改价输入应立即生效", "121", fieldText("line_price_1"))
        scrollFormTo("draft_status_text")
        waitTag("draft_retry_button", 20000)
        composeRule.onNodeWithTag("draft_status_text").assertTextContains("草稿暂未保存", substring = true)
        assertEquals("草稿写入失败时页面输入保持不变", "121", fieldText("line_price_1"))
        shot("OPT_16_草稿写入失败_输入保留可重试.png")
        scrollFormTo("draft_retry_button")
        composeRule.onNodeWithTag("draft_retry_button").performClick()
        waitNoTag("draft_retry_button", 20000)
        composeRule.waitUntil(8000) {
            val draft = summaries().firstOrNull { it.order.isDraft }
            draft != null && draft.lines.any { it.price == "121" && it.unit == "个" }
        }
        composeRule.onNodeWithTag("draft_status_text").assertTextContains("草稿已自动保存", substring = true)
        shot("OPT_17_重试成功_草稿已自动保存.png")

        val draft = summaries().first { it.order.isDraft }
        assertEquals("草稿保留整单待补票据", "待补", draft.order.receiptStatus)
        assertEquals("林姐", draft.order.purchaser)
        assertEquals("桶改箱再改个后的手填价 121", "121", draft.lines.first().price)
        val photos = kotlinx.coroutines.runBlocking { app.database.purchaseDao().getPhotosForOrderOnce(draft.order.orderNo) }
        val allPhotos = kotlinx.coroutines.runBlocking { app.database.purchaseDao().getAllPhotos() }
        assertTrue(
            "商品行照片已入本机照片库 draft=${draft.order.orderNo} lines=${draft.lines.map { it.lineNo }} all=${allPhotos.map { "${it.orderNo}:${it.lineNo}:${it.category}" }}",
            photos.isNotEmpty()
        )
        assertTrue("草稿未上传为正式单", summaries().none { !it.order.isDraft && it.lines.any { it.price == "121" } })

        // 10. 草稿转正式单：数量 2 × 121 = 242，实付 242；行内秤面照片必须随单保留（不能被覆盖草稿时级联删除）。
        enter("paid_field", "242")
        scrollFormTo("subtotal_total")
        composeRule.onNodeWithTag("subtotal_total").assertTextContains("¥ 242.00", substring = true)
        hideKeyboard()
        composeRule.onNodeWithTag("save_order_button").performClick()
        waitTag("save_success_summary")
        composeRule.onNodeWithTag("save_success_summary").assertTextContains("老李肉摊 · 242.00 元 · 已存本机 · 待同步")
        waitOrderCount(3, 0)
        val third = summaries().first { !it.order.isDraft && it.order.orderNo == draft.order.orderNo }
        assertEquals("转正式单后票据仍为待补", "待补", third.order.receiptStatus)
        assertEquals("121", third.lines.first().price)
        assertEquals("个", third.lines.first().unit)
        val kept = kotlinx.coroutines.runBlocking { app.database.purchaseDao().getPhotosForOrderOnce(third.order.orderNo) }
        assertTrue("转正式单后行内秤面照片仍保留在照片库", kept.isNotEmpty())
        assertTrue("转正式单后商品行仍关联同一照片行", kept.any { it.lineNo == 1 && it.category == PhotoCategories.SCALE })
        shot("OPT_18_草稿转正式单_行内照片保留.png")
    }
}