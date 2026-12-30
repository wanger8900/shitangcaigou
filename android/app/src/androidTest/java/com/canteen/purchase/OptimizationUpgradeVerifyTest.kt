package com.canteen.purchase

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 本轮旧版保数据升级复核：从上一轮已交付 v1.7.1 包（versionCode 9）原地覆盖安装 v1.8.0（versionCode 10），
 * 不清数据、不卸载。旧包先播种虚构的已确认归属单/照片、旧草稿与断网待传队列。
 * 新界面默认把旧草稿显示在“继续草稿”横幅，因此不能沿用旧测试对“采购人姓名”副标题的断言，
 * 改为直接核对 Room 数据、照片文件、同步队列与记录页旧单可见性。
 */
@RunWith(AndroidJUnit4::class)
class OptimizationUpgradeVerifyTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val confirmedNo = "PO-R1-UPG-CONF-001"
    private val draftNo = "PO-R1-UPG-DRAFT-001"
    private val pendingNo = "PO-R1-UPG-PENDING-002"

    private fun waitTag(tag: String, timeout: Long = 20000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitText(text: String, timeout: Long = 20000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = false, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun upgradeFromV171KeepsOwnedOrdersDraftPhotosAndPendingQueue() {
        waitTag("merchant_field")
        waitTag("continue_draft_banner")
        waitText("有未完成草稿：虚构R1旧包草稿摊")
        runBlocking {
            assertTrue("旧库应保持 schema v4", app.database.openHelper.readableDatabase.version == 4)
            assertNotNull("旧包登录会话应恢复", app.syncManager.session.value)
            assertEquals("旧包登录账号应保持 buyer_a", "buyer_a", app.syncManager.session.value?.username)
            assertEquals("旧已确认单归属应保持 buyer_a", "buyer_a", dao.getOrder(confirmedNo)?.ownerUsername)
            assertEquals("旧草稿归属应保持 buyer_a", "buyer_a", dao.getOrder(draftNo)?.ownerUsername)
            assertEquals("旧待传单归属应保持 buyer_a", "buyer_a", dao.getOrder(pendingNo)?.ownerUsername)

            val draft = dao.getOrder(draftNo)
            assertNotNull("旧草稿应保留", draft)
            assertTrue("旧单仍应为草稿", draft!!.isDraft)
            assertEquals("虚构R1旧包草稿摊", draft.merchant)
            val draftLines = dao.getLines(draftNo)
            assertTrue("旧草稿商品行应保留", draftLines.size == 1 && draftLines[0].name == "青菜" && draftLines[0].qty == "5" && draftLines[0].unit == "斤" && draftLines[0].price == "3")

            val states = dao.getSyncStates()
            val confirmedOrder = states.single { it.itemKey == SyncItemTypes.orderKey(confirmedNo) }
            assertEquals("旧包已确认单据升级后仍为已确认", SyncStatus.CONFIRMED, confirmedOrder.status)
            val confirmedPhoto = states.first { it.orderNo == confirmedNo && it.itemType == SyncItemTypes.PHOTO }
            assertEquals("旧包已确认照片升级后仍为已确认", SyncStatus.CONFIRMED, confirmedPhoto.status)
            val pendingStates = states.filter { it.orderNo == pendingNo }
            assertTrue("旧待传单队列应保留", pendingStates.isNotEmpty())
            assertTrue("离线重开待传项不得被误标已确认", pendingStates.none { it.status == SyncStatus.CONFIRMED })
            val photos = dao.getPhotosForOrderOnce(confirmedNo) + dao.getPhotosForOrderOnce(pendingNo)
            assertTrue("旧照片原图与水印图应保留且可读", photos.size == 2 && photos.all { File(it.originalPath).isFile && File(it.watermarkedPath).isFile })
        }
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitText("虚构R1旧包已确认牛肉摊")
        waitText("虚构R1旧包待传蔬菜摊")
    }
}