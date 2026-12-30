package com.canteen.purchase.calc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PriceHistoryTest {
    private fun rec(
        no: String,
        merchant: String,
        name: String = "牛肉",
        unit: String = "斤",
        price: String = "28",
        time: String = "2026-12-26 09:00",
        owner: String? = "lin",
        conflict: Boolean = false,
        voided: Boolean = false,
        draft: Boolean = false
    ) = PriceHistoryRecord(no, owner, merchant, name, unit, price, time, conflict, voided || draft)

    @Test
    fun sameMerchantSameProductUnitLatestPriorRecordOnlyAndAtMostThree() {
        val records = listOf(
            rec("o1", "老李肉摊", price = "26.00", time = "2026-12-20 08:00"),
            rec("o2", "老李肉摊", price = "28", time = "2026-12-26 09:00"),
            rec("o3", "老李肉摊", price = "27", time = "2026-12-24 10:00"),
            rec("o4", "老李肉摊", price = "99", time = "2026-12-28 09:00"), // 晚于本次时间，不出现
            rec("o5", "老李肉摊", unit = "箱", price = "120", time = "2026-12-27 08:00"), // 单位不同，不出现
            rec("o6", "西门肉摊", price = "25", time = "2026-12-27 07:00"), // 异店只作参考
            rec("o7", "老李肉摊", owner = "wang", price = "1", time = "2026-12-27 06:00"), // 其他账号，不出现
            rec("o8", "老李肉摊", price = "2", time = "2026-12-27 05:00", conflict = true),
            rec("o9", "老李肉摊", price = "3", time = "2026-12-27 04:00", voided = true),
            rec("o10", "老李肉摊", price = "4", time = "2026-12-27 03:00", draft = true)
        )
        val suggestions = PriceHistory.suggestions(
            records, "lin", "老李肉摊", "牛肉", "斤", "2026-12-27 10:00", limit = 5
        )
        assertEquals(5, suggestions.size)
        assertEquals(listOf("o5", "o2", "o3", "o1", "o6"), suggestions.map { it.orderNo })
        assertTrue(suggestions[0].sameMerchant)
        assertTrue(suggestions[1].sameMerchant)
        assertTrue(suggestions[2].sameMerchant)
        assertTrue(suggestions[3].sameMerchant)
        assertFalse(suggestions[4].sameMerchant)
        // 默认上限 3 条：同商家优先，异店参考不会挤掉同商家记录。
        val capped = PriceHistory.suggestions(
            records, "lin", "老李肉摊", "牛肉", "斤", "2026-12-27 10:00"
        )
        assertEquals(listOf("o5", "o2", "o3"), capped.map { it.orderNo })
        // 当前默认单位“斤”不妨碍命中同店最近一次“箱”的记录：点“用上次价”时连单位一起带入。
        val exact = PriceHistory.exactSameMerchant(suggestions)!!
        assertEquals("箱", exact.unit)
        assertEquals("120", exact.priceDisplay)
        assertNull(PriceHistory.priceChangeReminder(exact, "130", "斤"))
        assertEquals("上次 120 元/箱，这次 130 元/箱，多 10 元/箱", PriceHistory.priceChangeReminder(exact, "130", "箱"))
        // o2 为同店同单位“斤”的最近记录。
        val jinOnly = PriceHistory.suggestions(
            records.filter { it.unit == "斤" }, "lin", "老李肉摊", "牛肉", "斤", "2026-12-27 10:00"
        )
        assertTrue(jinOnly.all { it.unit == "斤" })
        assertEquals("28", PriceHistory.exactSameMerchant(jinOnly)!!.priceDisplay)
        assertEquals("12-26", PriceHistory.exactSameMerchant(jinOnly)!!.dateLabel)
        assertEquals("28", PriceHistory.plainPrice("28.00"))
        assertEquals("26", PriceHistory.plainPrice("26.00"))
        assertEquals("27.5", PriceHistory.plainPrice("27.50"))
    }

    @Test
    fun otherMerchantOnlyReferenceNeverAutoAppliedOrCompared() {
        val records = listOf(rec("o1", "西门肉摊", price = "25", time = "2026-12-26 09:00"))
        val suggestions = PriceHistory.suggestions(
            records, "lin", "老李肉摊", "牛肉", "斤", "2026-12-27 10:00"
        )
        assertEquals(1, suggestions.size)
        assertFalse(suggestions[0].sameMerchant)
        assertNull(PriceHistory.exactSameMerchant(suggestions))
        assertNull(PriceHistory.priceChangeReminder(suggestions[0], "29", "斤"))
    }

    @Test
    fun crossWeekAndApprovedCorrectionValuesAreUsed() {
        val records = listOf(
            rec("prev-week", "老李肉摊", price = "27.5", time = "2026-12-18 09:00"),
            // 调用方已将“已批准更正”后的生效单价 29 作为记录价；跨周与同日较早记录都应匹配。
            rec("approved-corrected", "老李肉摊", price = "29", time = "2026-12-27 08:30")
        )
        val suggestions = PriceHistory.suggestions(
            records, "lin", "老李肉摊", "牛肉", "斤", "2026-12-27 10:00"
        )
        assertEquals(listOf("approved-corrected", "prev-week"), suggestions.map { it.orderNo })
        assertEquals("29", PriceHistory.exactSameMerchant(suggestions)!!.priceDisplay)
    }

    @Test
    fun priceChangeReminderOnlyOnSameStoreSameUnitAndDisappearsWhenEqual() {
        val last = PriceHistory.suggestions(
            listOf(rec("o1", "老李肉摊", price = "28.00", time = "2026-12-26 09:00")),
            "lin", "老李肉摊", "牛肉", "斤", "2026-12-27 10:00"
        ).first()
        assertEquals("上次 28 元/斤，这次 29 元/斤，多 1 元/斤", PriceHistory.priceChangeReminder(last, "29", "斤"))
        assertEquals("上次 28 元/斤，这次 27.5 元/斤，少 0.5 元/斤", PriceHistory.priceChangeReminder(last, "27.50", "斤"))
        assertNull(PriceHistory.priceChangeReminder(last, "28.00", "斤"))
        assertNull(PriceHistory.priceChangeReminder(last, "29", "箱"))
        assertNull(PriceHistory.priceChangeReminder(last, "abc", "斤"))
    }

    @Test
    fun legacyUnitBlankNameAndInvalidPriceNeverSuggested() {
        val records = listOf(
            rec("legacy", "老李肉摊", price = "28", time = "2026-12-26 09:00", unit = "公斤"),
            rec("free", "老李肉摊", price = "0", time = "2026-12-26 09:00"),
            rec("blank", "老李肉摊", name = " ", price = "28", time = "2026-12-26 09:00")
        )
        assertTrue(PriceHistory.suggestions(records, "lin", "老李肉摊", "牛肉", "斤", "2026-12-27 10:00").isEmpty())
        assertTrue(PriceHistory.suggestions(records, "lin", "老李肉摊", "", "斤", "2026-12-27 10:00").isEmpty())
    }
}