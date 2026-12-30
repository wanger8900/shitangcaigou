package com.canteen.purchase.sync

import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.PhotoEntity
import com.canteen.purchase.data.ReweighEventEntity
import com.canteen.purchase.data.SyncItemTypes
import com.canteen.purchase.data.SyncStatus
import com.canteen.purchase.media.PhotoCategories
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段二：同步载荷映射的纯 JVM 单测（不联网、访问隔离的虚构数据）。 */
class SyncPayloadsTest {
    private fun order(
        paid: String = "728",
        refund: String = "0",
        reimbursed: String = "0",
        merchant: String = "虚构菜店",
        differenceReason: String = "少 2 元，商家抹零"
    ) = OrderEntity(
        orderNo = "PO-TEST-001",
        purchaser = "测试采购员",
        merchant = merchant,
        purchasedAt = "2026-12-21 08:30",
        paymentMethod = "微信垫付",
        receiptStatus = "有销货清单",
        paid = paid,
        refund = refund,
        reimbursed = reimbursed,
        differenceReason = differenceReason,
        isDraft = false,
        createdAt = 1_000L,
        savedAt = 2_000L
    )

    @Test
    fun orderPayloadKeepsItemsAmountsAndDifferenceReason() {
        val lines = listOf(
            OrderLineEntity("PO-TEST-001", 2, "虚构食用油", "2", "桶", "85", "170.00"),
            OrderLineEntity("PO-TEST-001", 1, "虚构牛肉", "20", "斤", "28", "560.00")
        )
        val json = SyncPayloads.buildOrderPayload(order(), lines)

        assertEquals("PO-TEST-001", json.getString("order_no"))
        assertEquals("虚构菜店", json.getString("source"))
        assertEquals("虚构菜店", json.getString("merchant"))
        assertEquals("少 2 元，商家抹零", json.getString("difference_reason"))
        assertEquals("728", json.getString("paid"))
        assertEquals("0", json.getString("refund"))
        assertEquals("0", json.getString("reimbursed"))
        assertEquals(2, json.getJSONArray("items").length())
        // 按行号升序，用户填写的数量/单价原文不被改写
        val first = json.getJSONArray("items").getJSONObject(0)
        assertEquals("虚构牛肉", first.getString("name"))
        assertEquals("20", first.getString("qty"))
        assertEquals("斤", first.getString("unit"))
        assertEquals("28", first.getString("price"))
        assertEquals(1, first.getInt("line_no"))
        val second = json.getJSONArray("items").getJSONObject(1)
        assertEquals("虚构食用油", second.getString("name"))
        assertEquals(2, second.getInt("line_no"))
        // 删行保留真实行号：本地第 2、3 行提交时仍为 2、3，服务端无需也不得重排成 1、2。
        val gapLines = listOf(
            OrderLineEntity("PO-TEST-001", 2, "虚构牛肉", "20", "斤", "28", "560.00"),
            OrderLineEntity("PO-TEST-001", 3, "虚构食用油", "2", "桶", "85", "170.00")
        )
        val gapJson = SyncPayloads.buildOrderPayload(order(), gapLines)
        val gapItems = gapJson.getJSONArray("items")
        assertEquals(2, gapItems.getJSONObject(0).getInt("line_no"))
        assertEquals(3, gapItems.getJSONObject(1).getInt("line_no"))

        // 旧队列保护：旧 APK 未带行号导致服务端把 2、3 行存成 1、2 时，不能把本地第 2 行牛肉复称/照片猜配给服务器第 2 行土豆。
        val serverOld = JSONObject(
            """{"order_no":"PO-TEST-001","items":[
                {"line_no":1,"name":"虚构牛肉","qty":"20","unit":"斤","price":"28"},
                {"line_no":2,"name":"虚构食用油","qty":"2","unit":"桶","price":"85"}]}"""
        )
        val mismatch = SyncPayloads.legacyLineMismatch(gapLines, serverOld)
        assertTrue(mismatch != null && mismatch.contains("第 2 行"))
        // 新链路服务端按真实 2、3 行保存时可可靠对应，不拦截。
        val serverNew = JSONObject(
            """{"order_no":"PO-TEST-001","items":[
                {"line_no":2,"name":"虚构牛肉","qty":"20.0","unit":"斤","price":"28.0"},
                {"line_no":3,"name":"虚构食用油","qty":"2.0","unit":"桶","price":"85.00"}]}"""
        )
        assertEquals(null, SyncPayloads.legacyLineMismatch(gapLines, serverNew))

        // 同名商品也不能按名称猜配：数量不同必须拦截。
        val duplicateLocal = listOf(
            OrderLineEntity("PO-TEST-001", 2, "虚构牛肉", "20", "斤", "28", "560.00"),
            OrderLineEntity("PO-TEST-001", 3, "虚构牛肉", "1", "斤", "28", "28.00")
        )
        val serverSwap = JSONObject(
            """{"order_no":"PO-TEST-001","items":[
                {"line_no":2,"name":"虚构牛肉","qty":"1","unit":"斤","price":"28"},
                {"line_no":3,"name":"虚构牛肉","qty":"20","unit":"斤","price":"28"}]}"""
        )
        assertTrue(SyncPayloads.legacyLineMismatch(duplicateLocal, serverSwap) != null)
        // 旧格式响应没有行号时同样拦截，提示复核，不猜配。
        val serverNoLine = JSONObject(
            """{"order_no":"PO-TEST-001","items":[
                {"name":"虚构牛肉","qty":"20","unit":"斤","price":"28"},
                {"name":"虚构食用油","qty":"2","unit":"桶","price":"85"}]}"""
        )
        assertTrue(SyncPayloads.legacyLineMismatch(gapLines, serverNoLine) != null)
    }

    @Test
    fun orderPayloadCarriesCategoryAndKeepsBusinessFields() {
        val lines = listOf(
            OrderLineEntity("PO-TEST-001", 1, "虚构牛肉", "20", "斤", "28", "560.00", category = "肉类"),
            OrderLineEntity("PO-TEST-001", 2, "虚构带鱼", "2", "斤", "30", "60.00")
        )
        val json = SyncPayloads.buildOrderPayload(order(), lines)
        val items = json.getJSONArray("items")
        val first = items.getJSONObject(0)
        assertEquals("肉类", first.getString("category"))
        // 分类附加字段不改变行号/品名/数量/单位/单价等业务字段。
        assertEquals(1, first.getInt("line_no"))
        assertEquals("虚构牛肉", first.getString("name"))
        assertEquals("20", first.getString("qty"))
        assertEquals("斤", first.getString("unit"))
        assertEquals("28", first.getString("price"))
        val second = items.getJSONObject(1)
        // 旧数据分类为 NULL，上送归一为「其他」。
        assertEquals("其他", second.getString("category"))
    }

    @Test
    fun legacyMismatchIgnoresCategoryDifference() {
        val local = listOf(
            OrderLineEntity("PO-TEST-001", 1, "虚构牛肉", "20", "斤", "28", "560.00", category = "肉类")
        )
        // 服务端缺分类字段：业务字段一致，不触发行号冲突。
        val serverNoCategory = JSONObject(
            """{"order_no":"PO-TEST-001","items":[
                {"line_no":1,"name":"虚构牛肉","qty":"20","unit":"斤","price":"28"}]}"""
        )
        assertEquals(null, SyncPayloads.legacyLineMismatch(local, serverNoCategory))
        // 服务端分类与本地不同：不参与签名比对，不触发冲突。
        val serverOtherCategory = JSONObject(
            """{"order_no":"PO-TEST-001","items":[
                {"line_no":1,"name":"虚构牛肉","qty":"20","unit":"斤","price":"28","category":"其他"}]}"""
        )
        assertEquals(null, SyncPayloads.legacyLineMismatch(local, serverOtherCategory))
    }

    @Test
    fun orderPayloadDefaultsBlankOptionalFields() {
        val blank = order(merchant = " ", differenceReason = "").copy(purchaser = " ")
        val json = SyncPayloads.buildOrderPayload(blank, emptyList())
        // 商家选填：缺省来源保持空字符串（未指定来源），不虚构“未填写商家”。
        assertEquals("", json.getString("source"))
        assertEquals("", json.getString("merchant"))
        assertEquals("未填写采购人", json.getString("purchaser"))
        assertEquals("", json.getString("difference_reason"))
        // 空明细仍生成合法载荷，由服务端统一报校验错误，不在客户端伪造一行
        assertEquals(0, json.getJSONArray("items").length())
    }

    @Test
    fun orderPayloadDropsRedundantContractFieldsAndFlagsLegacyRecord() {
        val fresh = SyncPayloads.buildOrderPayload(order(), emptyList(), legacyRecord = false)
        assertEquals(com.canteen.purchase.AppInfo.CLIENT_VERSION_NAME, fresh.getString("client_version"))
        // R7：移除与严格契约不符的冗余字段；幂等由 order_no 保证。
        assertFalse(fresh.has("idempotency_key"))
        assertFalse(fresh.has("client_version_code"))
        assertFalse(fresh.getBoolean("legacy_record"))

        val legacy = SyncPayloads.buildOrderPayload(order(), emptyList(), legacyRecord = true)
        assertTrue(legacy.getBoolean("legacy_record"))
        assertFalse(legacy.has("idempotency_key"))
        assertFalse(legacy.has("client_version_code"))
    }

    @Test
    fun reweighPayloadCarriesExpectedVersionAndNullReason() {
        val v1 = ReweighEventEntity(
            eventId = "RW-TEST-1", orderNo = "PO-TEST-001", lineNo = 1, version = 1,
            received = "9.5", receivedUnit = "公斤", weighedAt = "2026-12-21 09:00",
            recordedAt = "2026-12-21T09:01:00+08:00", reason = " "
        )
        val first = SyncPayloads.buildReweighPayload(v1)
        assertEquals("RW-TEST-1", first.getString("event_id"))
        assertEquals(1, first.getInt("line_no"))
        assertEquals("9.5", first.getString("received"))
        assertEquals("公斤", first.getString("received_unit"))
        assertEquals(0, first.getInt("expected_version"))
        assertTrue(first.isNull("reason"))

        val second = SyncPayloads.buildReweighPayload(
            v1.copy(eventId = "RW-TEST-2", version = 2, received = "10", reason = "复秤修正")
        )
        assertEquals(1, second.getInt("expected_version"))
        assertEquals("复秤修正", second.getString("reason"))
        assertNotEquals(first.getInt("expected_version"), second.getInt("expected_version"))
    }

    @Test
    fun photoFieldsMapChineseCategoriesAndSource() {
        val base = PhotoEntity(
            photoId = "PH-TEST-1", orderNo = "PO-TEST-001", lineNo = null, reweighVersion = null,
            category = PhotoCategories.PAYMENT, source = PhotoCategories.SOURCE_GALLERY,
            originalPath = "/tmp/a.jpg", watermarkedPath = "/tmp/b.jpg",
            eventTime = "2026-12-21 09:10", eventTimeEpochMs = 1L, createdAt = 2L
        )
        val payment = SyncPayloads.buildPhotoFields(base)
        assertEquals("PH-TEST-1", payment["photo_id"])
        assertEquals("payment", payment["category"])
        assertEquals("gallery", payment["source"])
        assertFalse(payment.containsKey("line_no"))
        assertFalse(payment.containsKey("reweigh_version"))
        assertFalse(payment.containsKey("original_path"))

        val scale = SyncPayloads.buildPhotoFields(
            base.copy(photoId = "PH-TEST-2", category = PhotoCategories.SCALE, source = PhotoCategories.SOURCE_CAMERA)
        )
        assertEquals("scale", scale["category"])
        assertEquals("camera", scale["source"])

        val reweigh = SyncPayloads.buildPhotoFields(
            base.copy(photoId = "PH-TEST-3", lineNo = 1, reweighVersion = 1, category = PhotoCategories.REWEIGH)
        )
        assertEquals("reweigh", reweigh["category"])
        assertEquals("1", reweigh["line_no"])
        assertEquals("1", reweigh["reweigh_version"])

        assertEquals("receipt", SyncPayloads.categoryToApi(PhotoCategories.RECEIPT))
        assertEquals("goods", SyncPayloads.categoryToApi(PhotoCategories.GOODS))
    }

    @Test(expected = IllegalArgumentException::class)
    fun unknownPhotoCategoryRejectedLocally() {
        SyncPayloads.categoryToApi("未知类别")
    }

    @Test
    fun syncKeysAndStatusesAreStable() {
        assertEquals("ORDER:PO-TEST-001", SyncItemTypes.orderKey("PO-TEST-001"))
        assertEquals("REWEIGH:RW-TEST-1", SyncItemTypes.reweighKey("RW-TEST-1"))
        assertEquals("PHOTO:PH-TEST-1", SyncItemTypes.photoKey("PH-TEST-1"))
        assertEquals(setOf("LOCAL_PENDING", "UPLOADING", "FAILED", "CONFLICT", "CONFIRMED"), setOf(
            SyncStatus.LOCAL_PENDING, SyncStatus.UPLOADING, SyncStatus.FAILED, SyncStatus.CONFLICT, SyncStatus.CONFIRMED
        ))
        // JSON 中金额仍是字符串，避免二进制浮点误差
        val json = SyncPayloads.buildOrderPayload(order(), emptyList())
        assertTrue(json.get("paid") is String)
        assertEquals("560.00", JSONObject("""{"x":"560.00"}""").getString("x"))
    }

    @Test
    fun `v1 single photo fields carry contract anchors`() {
        val base = PhotoEntity(
            photoId = "PH-V1-1", orderNo = "PO-012", lineNo = 2, reweighVersion = null,
            category = PhotoCategories.SCALE, source = PhotoCategories.SOURCE_GALLERY,
            originalPath = "/tmp/a.jpg", watermarkedPath = "/tmp/b.jpg",
            eventTime = "2026-12-29 08:15", eventTimeEpochMs = 1L, createdAt = 2L,
            finalSha256 = "abc123", finalSize = 120_000L, width = 1920, height = 1440,
            protocol = "r9-single-v1"
        )
        val fields = SyncPayloads.buildPhotoFieldsV1(base, itemName = "白菜", spec = "", unit = "斤")
        assertEquals("PH-V1-1", fields["client_photo_id"])
        assertEquals("PO-012", fields["order_no"])
        assertEquals("item_scale", fields["photo_role"])
        assertEquals("album", fields["source"])
        assertEquals("2", fields["line_no"])
        assertEquals("abc123", fields["photo_sha256"])
        assertEquals("1920", fields["width"])
        assertEquals("1440", fields["height"])
        assertEquals("r9-single-v1", fields["watermark_version"])
        assertEquals("白菜", fields["item_name"])
        // 整单凭证映射为 order_receipt
        val receipt = SyncPayloads.buildPhotoFieldsV1(base.copy(category = PhotoCategories.RECEIPT, lineNo = null))
        assertEquals("order_receipt", receipt["photo_role"])
        // 复称映射为 reweigh
        val reweigh = SyncPayloads.buildPhotoFieldsV1(base.copy(category = PhotoCategories.REWEIGH, reweighVersion = 1))
        assertEquals("reweigh", reweigh["photo_role"])
        assertEquals("1", reweigh["reweigh_version"])
        // 旧双图字段构建不受影响
        val legacy = SyncPayloads.buildPhotoFields(base)
        assertEquals("gallery", legacy["source"])
    }
}
