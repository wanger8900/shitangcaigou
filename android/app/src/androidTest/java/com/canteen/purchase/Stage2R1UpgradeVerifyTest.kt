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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * R2 第二轮覆盖升级复核：第二阶段 R1 旧包（versionCode 3 / Room 3）带已归属已确认单、
 * 照片、草稿、待传队列和登录会话，覆盖安装 R2 包（versionCode 7 / Room 4）后：
 * 1) 离线重开保留原数据、队列和会话；
 * 2) 恢复网络后自动补传待传项，不重漏已确认项。
 */
@RunWith(AndroidJUnit4::class)
class Stage2R1UpgradeVerifyTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()
    private val confirmedNo = "PO-R1-UPG-CONF-001"
    private val draftNo = "PO-R1-UPG-DRAFT-001"
    private val pendingNo = "PO-R1-UPG-PENDING-002"

    private fun waitText(text: String, substring: Boolean = false, timeout: Long = 35000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 35000) {
        composeRule.waitUntil(timeout) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun offlineReopenKeepsUpgradedOwnedDataAndPendingQueue() {
        waitTag("merchant_field")
        waitText("测试采购员甲", substring = true)
        runBlocking {
            assertTrue("R2 应把旧 Room 3 库迁移到 4", app.database.openHelper.readableDatabase.version == 4)
            assertEquals("buyer_a", app.syncManager.session.value?.username)
            assertEquals("buyer_a", dao.getOrder(confirmedNo)?.ownerUsername)
            assertEquals("buyer_a", dao.getOrder(draftNo)?.ownerUsername)
            assertEquals("buyer_a", dao.getOrder(pendingNo)?.ownerUsername)
            val states = dao.getSyncStates()
            val confirmedOrder = states.single { it.itemKey == SyncItemTypes.orderKey(confirmedNo) }
            assertEquals("旧包已确认单据升级后仍为已确认", SyncStatus.CONFIRMED, confirmedOrder.status)
            val confirmedPhoto = states.first { it.orderNo == confirmedNo && it.itemType == SyncItemTypes.PHOTO }
            assertEquals("旧包已确认照片升级后仍为已确认", SyncStatus.CONFIRMED, confirmedPhoto.status)
            val pendingStates = states.filter { it.orderNo == pendingNo }
            assertTrue("待传单应写入队列", pendingStates.isNotEmpty())
            assertTrue("离线重开待传项不得被误标已确认", pendingStates.none { it.status == SyncStatus.CONFIRMED })
            val photos = dao.getPhotosForOrderOnce(confirmedNo) + dao.getPhotosForOrderOnce(pendingNo)
            assertTrue(
                "旧照片原图与水印图应保留且可读",
                photos.isNotEmpty() && photos.all { File(it.originalPath).isFile && File(it.watermarkedPath).isFile }
            )
        }
        // 记录页可打开旧单列表，离线仍见已归属资料。
        composeRule.onNodeWithTag("nav_records").performClick()
        waitTag("records_list")
        waitText("虚构R1旧包已确认牛肉摊")
        waitText("虚构R1旧包待传蔬菜摊")
    }

    @Test
    fun restoreNetworkAutoSyncsPendingWithoutRetransmittingConfirmed() {
        waitTag("merchant_field")
        waitText("测试采购员甲", substring = true)
        val beforeConfirmed = runBlocking {
            dao.getSyncStates().single { it.itemKey == SyncItemTypes.orderKey(confirmedNo) }
        }
        val beforeConfirmedPhoto = runBlocking {
            dao.getSyncStates().single { it.orderNo == confirmedNo && it.itemType == SyncItemTypes.PHOTO }
        }
        composeRule.waitUntil(35000) {
            val states = runBlocking { dao.getSyncStates() }
            states.isNotEmpty() && states.all { it.status == SyncStatus.CONFIRMED }
        }
        runBlocking {
            val states = dao.getSyncStates()
            assertEquals("应共有 4 个同步项（旧已确认 2 + 待传 2）", 4, states.size)
            assertEquals(
                "已确认旧单恢复网络后不应重传或增加尝试次数",
                beforeConfirmed.attempts,
                states.single { it.itemKey == SyncItemTypes.orderKey(confirmedNo) }.attempts
            )
            assertEquals(
                "已确认旧照片恢复网络后不应重传或增加尝试次数",
                beforeConfirmedPhoto.attempts,
                states.single { it.orderNo == confirmedNo && it.itemType == SyncItemTypes.PHOTO }.attempts
            )
            assertEquals("草稿仍保留为草稿", true, dao.getOrder(draftNo)?.isDraft == true)
        }
    }
}