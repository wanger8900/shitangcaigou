package com.canteen.purchase

import androidx.room.Room
import androidx.room.RoomSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.OrderForm
import com.canteen.purchase.data.OrderEntity
import com.canteen.purchase.data.OrderLineEntity
import com.canteen.purchase.data.PurchaseDatabase
import com.canteen.purchase.data.PurchaseRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 当前版本（Room v5）分类列核对：
 * - 本机数据库 schema 版本为 5，迁移链已含 MIGRATION_4_5；
 * - order_lines 存在 category 列；
 * - 新保存行分类可回读；旧库未写 category 的行经实体读到 NULL；
 * - 行号、数量、单价、金额等原有业务字段不受分类改动影响。
 *
 * 不播种历史旧包链路；历史 v1→4 / v3→4 / vc14→16 升级链仍由对应历史升级测试保留。
 */
@RunWith(AndroidJUnit4::class)
class SchemaCategorySchemaVerifyTest {
    private val app: CanteenApp get() = ApplicationProvider.getApplicationContext()
    private lateinit var context: android.content.Context
    private lateinit var memoryDb: PurchaseDatabase
    private lateinit var memoryRepository: PurchaseRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        memoryDb = Room.inMemoryDatabaseBuilder(context, PurchaseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        memoryRepository = PurchaseRepository(memoryDb, context)
    }

    @After
    fun tearDown() {
        memoryDb.close()
    }

    @Test
    fun currentSchemaIsV5AndOrderLinesHasCategoryColumn() {
        val db = app.database.openHelper.readableDatabase
        assertEquals("当前 Room schema 应为 v5（迁移链 1→2→3→4→5）", 5, db.version)

        val query = RoomSQLiteQuery.acquire("PRAGMA table_info(`order_lines`)", 0)
        val cursor = db.query(query)
        val columns = mutableListOf<String>()
        try {
            while (cursor.moveToNext()) columns.add(cursor.getString(1))
        } finally {
            cursor.close()
            query.release()
        }
        assertTrue("order_lines 应包含 category 列", columns.contains("category"))
    }

    @Test
    fun savedLineCategoryRoundTripsAndLegacyNullReadsAsNull() = runBlocking {
        val orderNo = "PO-SCHEMA-CAT-001"
        memoryRepository.saveOrder(
            OrderForm(
                orderNo = orderNo,
                merchant = "虚构分类核对摊",
                purchaser = "测试采购员",
                purchasedAtText = "2026-12-26 10:00",
                paymentMethod = "微信",
                receiptStatus = "有票据",
                lines = listOf(LineForm(1, "虚构牛肉", "2", "斤", "30", category = "肉类")),
                paid = "60",
                differenceReason = ""
            )
        )
        val line = memoryRepository.getLines(orderNo).single()
        assertEquals("肉类", line.category)
        // 原有业务字段未受分类改动影响。
        assertEquals(1, line.lineNo)
        assertEquals("虚构牛肉", line.name)
        assertEquals("2", line.qty)
        assertEquals("斤", line.unit)
        assertEquals("30", line.price)
        assertEquals("60.00", line.subtotal)

        // 模拟 v5 之前的旧行：不写 category，实体应读到 NULL。
        val legacyNo = "PO-SCHEMA-LEGACY-001"
        memoryDb.purchaseDao().insertOrder(
            OrderEntity(
                orderNo = legacyNo,
                purchaser = "测试采购员",
                merchant = "虚构旧品摊",
                purchasedAt = "2026-12-26 10:00",
                paymentMethod = "微信",
                receiptStatus = "有票据",
                paid = "5",
                refund = "0",
                reimbursed = "0",
                differenceReason = "",
                isDraft = false,
                createdAt = System.currentTimeMillis(),
                savedAt = null
            )
        )
        memoryDb.purchaseDao().insertLines(
            listOf(
                OrderLineEntity(
                    orderNo = legacyNo,
                    lineNo = 1,
                    name = "虚构旧品",
                    qty = "1",
                    unit = "斤",
                    price = "5",
                    subtotal = "5.00",
                    category = null
                )
            )
        )
        val legacy = memoryDb.purchaseDao().getLines(legacyNo).single()
        assertNull("旧行未写 category 应读到 NULL", legacy.category)
        assertEquals("5.00", legacy.subtotal)
    }
}
