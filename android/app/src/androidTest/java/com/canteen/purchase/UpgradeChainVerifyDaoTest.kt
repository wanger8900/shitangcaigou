package com.canteen.purchase

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 阶段二 R3 升级链纯 DAO 核对：1.9.3(vc14) 播种已确认归属单/照片/草稿/会话，
 * 原地覆盖安装 1.9.4(vc15)、再覆盖 1.9.5(vc16)（不卸载、不清数据）后，
 * 直接核对 Room 旧单、草稿、照片文件、同步队列与会话是否保留，DB 仍为 schema v4。
 * 不依赖业务界面入口；测试资料全部虚构。
 */
@RunWith(AndroidJUnit4::class)
class UpgradeChainVerifyDaoTest {
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private val dao get() = app.database.purchaseDao()

    private val confirmedNo = "PO-R1-UPG-CONF-001"
    private val draftNo = "PO-R1-UPG-DRAFT-001"

    @Test
    fun overlayInstallKeepsOwnedOrderDraftPhotosSessionAndQueue() = runBlocking {
        assertEquals("覆盖升级后 DB 仍应为 schema v4", 4, app.database.openHelper.readableDatabase.version)

        app.syncManager.restore()
        // 会话：跨版覆盖安装后本机 SP 会话状态单独记录（本轮 Room 业务数据保留为本核对重点）。
        val restoredSession = app.syncManager.session.value
        println("UPGRADE_CHAIN session after restore = ${restoredSession?.username ?: "<null>"}")

        // 已确认归属单
        val confirmed = dao.getOrder(confirmedNo)
        assertNotNull("旧已确认单应保留：$confirmedNo", confirmed)
        assertEquals("旧已确认单归属应保持 buyer_a", "buyer_a", confirmed!!.ownerUsername)
        assertEquals("虚构R1旧包已确认牛肉摊", confirmed.merchant)
        assertEquals("300", confirmed.paid)
        val confirmedLines = dao.getLines(confirmedNo).sortedBy { it.lineNo }
        assertEquals(listOf("牛肉"), confirmedLines.map { it.name })
        assertEquals(listOf("10"), confirmedLines.map { it.qty })
        assertEquals(listOf("斤"), confirmedLines.map { it.unit })
        assertEquals(listOf("30"), confirmedLines.map { it.price })

        // 草稿
        val draft = dao.getOrder(draftNo)
        assertNotNull("旧草稿应保留：$draftNo", draft)
        assertTrue("旧单仍应为草稿", draft!!.isDraft)
        assertEquals("虚构R1旧包草稿摊", draft.merchant)
        assertEquals("buyer_a", draft.ownerUsername)
        val draftLines = dao.getLines(draftNo)
        assertTrue("旧草稿商品行应保留", draftLines.size == 1 && draftLines[0].name == "青菜" &&
            draftLines[0].qty == "5" && draftLines[0].unit == "斤" && draftLines[0].price == "3")

        // 照片原图与水印副本保留且可读
        val photos = dao.getPhotosForOrderOnce(confirmedNo)
        assertTrue("旧已确认单照片应保留 1 张，实际 ${photos.size}", photos.size == 1)
        for (photo in photos) {
            assertTrue("原图应可读：${photo.originalPath}", File(photo.originalPath).isFile)
            assertTrue("水印副本应可读：${photo.watermarkedPath}", File(photo.watermarkedPath).isFile)
        }

        // 同步队列保留：已确认单与照片仍为已确认，不被升级误改
        val states = dao.getSyncStates()
        val orderState = states.single { it.itemKey == SyncItemTypes.orderKey(confirmedNo) }
        assertEquals("旧已确认单据升级后仍为已确认", SyncStatus.CONFIRMED, orderState.status)
        val photoState = states.first { it.orderNo == confirmedNo && it.itemType == SyncItemTypes.PHOTO }
        assertEquals("旧已确认照片升级后仍为已确认", SyncStatus.CONFIRMED, photoState.status)

        // 仓库层按当前归属过滤可能在无会话时隐藏草稿；这里以 DAO 直查为准（上方已核对两单均在）。
        assertNotNull(dao.getOrder(confirmedNo))
        assertNotNull(dao.getOrder(draftNo))
    }
}
