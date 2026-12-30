package com.canteen.purchase.calc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class PurchaseCalculatorTest {

    private fun item(
        name: String,
        qty: String,
        unit: String,
        price: String,
        received: String? = null,
        receivedUnit: String? = null
    ) = PurchaseCalculator.ItemInput(name, qty, unit, price, received, receivedUnit)

    @Test
    fun `first phase acceptance order totals 730 with paid 728 and 2 yuan reason`() {
        val calc = PurchaseCalculator.calculate(
            items = listOf(
                item("牛肉", "20", "斤", "28"),
                item("食用油", "2", "桶", "85")
            ),
            paidRaw = "728"
        )
        assertEquals("730.00", calc.subtotalTotal)
        assertEquals("728.00", calc.paid)
        assertEquals("560.00", calc.items[0].subtotal)
        assertEquals("170.00", calc.items[1].subtotal)
        assertEquals("0.00", calc.refund)
        assertEquals("0.00", calc.reimbursed)
        assertEquals("728.00", calc.unreimbursed)
        assertTrue(calc.warnings.isEmpty())
        // 应计 730 - 实付 728 = 2 元差额，由采购单的差额说明保留；金额仍保持原值。
        assertEquals("730.00", calc.subtotalTotal)
        assertEquals("728.00", calc.paid)

        val form = OrderForm(
            orderNo = "PO-TEST-0001",
            merchant = "虚构老李牛肉摊",
            purchaser = "测试采购员",
            purchasedAtText = "2026-12-26 10:30",
            paymentMethod = "微信",
            receiptStatus = "有票据",
            lines = listOf(
                LineForm(1, "牛肉", "20", "斤", "28"),
                LineForm(2, "食用油", "2", "桶", "85")
            ),
            paid = "728",
            differenceReason = "商家抹零 2 元"
        )
        val errors = OrderValidation.validateForSave(form)
        assertTrue(errors.isEmpty())
        val computed = OrderValidation.computeOrder(form)
        assertEquals("730.00", computed.subtotalTotal)
        assertEquals("-2.00", computed.paymentDifference)
    }

    @Test
    fun `missing difference reason is rejected when paid differs from subtotal`() {
        val form = OrderForm(
            orderNo = "PO-TEST-0002",
            merchant = "虚构老李牛肉摊",
            purchaser = "测试采购员",
            purchasedAtText = "2026-12-26 10:30",
            lines = listOf(
                LineForm(1, "牛肉", "20", "斤", "28"),
                LineForm(2, "食用油", "2", "桶", "85")
            ),
            paid = "728",
            differenceReason = ""
        )
        val errors = OrderValidation.validateForSave(form)
        assertTrue(errors.any { it.contains("差额说明") })
    }

    @Test
    fun `beef reweighed 9_5 kg is short 1 jin and does not change paid amount`() {
        val calc = PurchaseCalculator.calculate(
            items = listOf(
                item("牛肉", "20", "斤", "28", "9.5", "公斤"),
                item("食用油", "2", "桶", "85", "2", "桶")
            ),
            paidRaw = "728"
        )
        val beef = calc.items[0]
        assertEquals("19", beef.receivedInPurchaseUnit)
        assertEquals("-1", beef.difference)
        assertEquals("斤", beef.differenceUnit)
        assertEquals("short", beef.status)
        assertEquals("short", beef.displayStatus)
        assertEquals("短收", beef.displayLabel)
        assertEquals("560.00", beef.subtotal)
        assertEquals("730.00", calc.subtotalTotal)
        assertEquals("728.00", calc.paid)

        val oil = calc.items[1]
        assertEquals("matched", oil.status)
        assertEquals("数量一致", oil.statusLabel)
        assertEquals("0", oil.difference)
        assertEquals("桶", oil.differenceUnit)
    }

    @Test
    fun `correcting beef to 10 kg becomes matched and preserves original order values`() {
        val corrected = PurchaseCalculator.evaluateLine("20", "斤", "10", "公斤")
        assertEquals("20", corrected.receivedInPurchaseUnit)
        assertEquals("0", corrected.difference)
        assertEquals("斤", corrected.differenceUnit)
        assertEquals("matched", corrected.status)
        assertEquals("相符", corrected.displayLabel)
        assertNull(corrected.differenceReason)

        val first = PurchaseCalculator.evaluateLine("20", "斤", "9.5", "公斤")
        assertEquals("short", first.status)
        assertEquals("-1", first.difference)
        // 同一原单原值不变，复称仅是独立判断。
        val calc = PurchaseCalculator.calculate(
            items = listOf(item("牛肉", "20", "斤", "28")),
            paidRaw = "560"
        )
        assertEquals("560.00", calc.subtotalTotal)
        assertEquals("560.00", calc.paid)
    }

    @Test
    fun `zero received is distinct from not weighed and keeps negative difference`() {
        val zero = PurchaseCalculator.evaluateLine("20", "斤", "0", "公斤")
        assertEquals("0", zero.receivedInPurchaseUnit)
        assertEquals("-20", zero.difference)
        assertEquals("short", zero.status)
        assertEquals("zero", zero.displayStatus)
        assertEquals("实收为零", zero.displayLabel)

        val notWeighed = PurchaseCalculator.evaluateLine("20", "斤", null, null)
        assertEquals("not_reweighed", notWeighed.status)
        assertEquals("not_weighed", notWeighed.displayStatus)
        assertEquals("未称", notWeighed.displayLabel)
        assertNull(notWeighed.difference)

        val blank = PurchaseCalculator.evaluateLine("20", "斤", "  ", "公斤")
        assertEquals("not_reweighed", blank.status)
        assertNull(blank.difference)
    }

    @Test
    fun `weight unit conversions support kg jin and gram`() {
        // 1 公斤 = 2 斤 = 1000 克
        val oneKg = PurchaseCalculator.evaluateLine("2", "斤", "1", "公斤")
        assertEquals("0", oneKg.difference)
        assertEquals("matched", oneKg.status)

        val fiveHundredGrams = PurchaseCalculator.evaluateLine("1", "斤", "500", "克")
        assertEquals("0", fiveHundredGrams.difference)
        assertEquals("matched", fiveHundredGrams.status)

        val thousandGrams = PurchaseCalculator.evaluateLine("2", "斤", "1000", "g")
        assertEquals("0", thousandGrams.difference)

        val oneJinInGrams = PurchaseCalculator.evaluateLine("1", "公斤", "500", "克")
        assertEquals("-0.5", oneJinInGrams.difference)
        assertEquals("short", oneJinInGrams.status)

        val over = PurchaseCalculator.evaluateLine("20", "斤", "10.5", "公斤")
        assertEquals("1", over.difference)
        assertEquals("over", over.status)
        assertEquals("多收", over.displayLabel)

        val kgAlias = PurchaseCalculator.evaluateLine("1", "KG", "1000", "克")
        assertEquals("0", kgAlias.difference)
    }

    @Test
    fun `whole item count works with same unit and different units are incomparable`() {
        val matched = PurchaseCalculator.evaluateLine("2", "桶", "2", "桶")
        assertEquals("matched", matched.status)
        assertEquals("0", matched.difference)

        val over = PurchaseCalculator.evaluateLine("2", "桶", "3", "桶")
        assertEquals("over", over.status)
        assertEquals("1", over.difference)

        val incomparable = PurchaseCalculator.evaluateLine("20", "斤", "1", "桶")
        assertEquals("incomparable_unit", incomparable.status)
        assertEquals("incomparable_unit", incomparable.displayStatus)
        assertEquals("单位不可比", incomparable.displayLabel)
        assertNull(incomparable.difference)
        assertNull(incomparable.receivedInPurchaseUnit)

        val incomparablePiece = PurchaseCalculator.evaluateLine("2", "桶", "2", "件")
        assertEquals("incomparable_unit", incomparablePiece.status)
    }

    @Test
    fun `same name lines are evaluated separately`() {
        val calc = PurchaseCalculator.calculate(
            items = listOf(
                item("牛肉", "10", "斤", "28", "5", "公斤"),
                item("牛肉", "20", "斤", "28", "9", "公斤")
            ),
            paidRaw = "840"
        )
        assertEquals(2, calc.items.size)
        assertEquals("牛肉", calc.items[0].name)
        assertEquals("0", calc.items[0].difference)
        assertEquals("matched", calc.items[0].status)
        assertEquals("-2", calc.items[1].difference)
        assertEquals("short", calc.items[1].status)
    }

    @Test
    fun `line subtotals round half up individually then sum`() {
        val calc = PurchaseCalculator.calculate(
            items = listOf(
                item("甲", "1", "件", "0.005"),
                item("乙", "1", "件", "0.005")
            ),
            paidRaw = "0"
        )
        assertEquals("0.01", calc.items[0].subtotal)
        assertEquals("0.01", calc.items[1].subtotal)
        assertEquals("0.02", calc.subtotalTotal)
    }

    @Test
    fun `high precision decimal multiplication and subtraction avoid float errors`() {
        val calc = PurchaseCalculator.calculate(
            items = listOf(item("长小数", "1.005", "斤", "2.675", "1.005", "斤")),
            paidRaw = "2.69"
        )
        // 1.005 * 2.675 = 2.688375 -> 2.69
        assertEquals("2.69", calc.subtotalTotal)
        assertEquals("0", calc.items[0].difference)
        assertEquals("matched", calc.items[0].status)

        val huge = PurchaseCalculator.calculate(
            items = listOf(item("长整数", "1", "件", "123456789012345678901234567.89")),
            paidRaw = "123456789012345678901234567.89"
        )
        assertEquals("123456789012345678901234567.89", huge.subtotalTotal)
        assertEquals("0.00", BigDecimalHelper.sub(huge.paid, huge.subtotalTotal))
    }

    @Test
    fun `refund and reimbursement use rounded amounts and warn on negative balance`() {
        val calc = PurchaseCalculator.calculate(
            items = listOf(item("牛肉", "20", "斤", "28")),
            paidRaw = "560",
            refundRaw = "28",
            reimbursedRaw = "500"
        )
        assertEquals("32.00", calc.unreimbursed)
        assertTrue(calc.warnings.isEmpty())

        val negative = PurchaseCalculator.calculate(
            items = listOf(item("牛肉", "20", "斤", "28")),
            paidRaw = "10",
            refundRaw = "2",
            reimbursedRaw = "20"
        )
        assertEquals("-12.00", negative.unreimbursed)
        assertEquals(1, negative.warnings.size)
        assertTrue(negative.warnings[0].contains("未报销余额为负"))
    }

    @Test
    fun `invalid values are rejected`() {
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(emptyList(), "0")
        }
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(listOf(item("牛肉", "0", "斤", "28")), "0")
        }
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(listOf(item("牛肉", "-1", "斤", "28")), "0")
        }
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(listOf(item("牛肉", "20", "斤", "-1")), "0")
        }
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(listOf(item("", "20", "斤", "28")), "0")
        }
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(listOf(item("牛肉", "20", "", "28")), "0")
        }
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(listOf(item("牛肉", "20", "斤", "28")), "-1")
        }
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(listOf(item("牛肉", "1e3", "斤", "28")), "0")
        }
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(listOf(item("牛肉", "NaN", "斤", "28")), "0")
        }
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(listOf(item("牛肉", "20", "斤", "28", "-1", "公斤")), "0")
        }
        assertThrows(PurchaseValidationException::class.java) {
            PurchaseCalculator.calculate(listOf(item("牛肉", "20", "斤", "28", "9.5", " ")), "0")
        }
    }

    @Test
    fun `order validation checks required fields and formats`() {
        val base = OrderForm(
            orderNo = "PO-TEST-0003",
            merchant = "虚构商家",
            purchaser = "测试采购员",
            purchasedAtText = "2026-12-26 10:30",
            lines = listOf(LineForm(1, "牛肉", "20", "斤", "28")),
            paid = "560"
        )
        assertTrue(OrderValidation.validateForSave(base).isEmpty())

        val badTime = base.copy(purchasedAtText = "2026/12/26")
        assertTrue(OrderValidation.validateForSave(badTime).any { it.contains("采购时间") })

        val blankMerchant = base.copy(merchant = " ")
        // R6-A2：商家正式保存必填，空/纯空格商家被拦截并提示“请填写商家”。
        assertTrue(OrderValidation.validateForSave(blankMerchant).any { it.contains("请填写商家") })

        val blankName = base.copy(lines = listOf(LineForm(1, "", "1", "斤", "2")))
        assertTrue(OrderValidation.validateForSave(blankName).any { it.contains("品名") })

        val badQty = base.copy(lines = listOf(LineForm(1, "牛肉", "", "斤", "28")))
        assertTrue(OrderValidation.validateForSave(badQty).any { it.contains("采购数量") })

        val badPrice = base.copy(lines = listOf(LineForm(1, "牛肉", "20", "斤", "")))
        assertTrue(OrderValidation.validateForSave(badPrice).any { it.contains("单价") })

        val blankLine = base.copy(lines = listOf(LineForm(1, "", "", "斤", "")))
        val blankErrors = OrderValidation.validateForSave(blankLine)
        assertTrue(blankErrors.any { it.contains("至少添加一项") })
        assertFalse(blankErrors.isEmpty())
    }

    @Test
    fun `time normalization accepts local and offset values with fake zone`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val iso = TimeUtils.normalizePurchasedAt("2026-12-26 10:30", zone)
        assertEquals("2026-12-26T10:30:00+08:00", iso)
        assertEquals("2026-12-26 10:30", TimeUtils.formatLocal(iso, zone = zone))
        assertEquals("2026-12-26", TimeUtils.dateKey(iso, zone))

        val explicit = TimeUtils.normalizePurchasedAt("2026-12-26T02:30:00Z", zone)
        assertEquals("2026-12-26 10:30", TimeUtils.formatLocal(explicit, zone = zone))

        assertThrows(PurchaseValidationException::class.java) {
            TimeUtils.normalizePurchasedAt("2026-12-26 25:00", zone)
        }
    }

    @Test
    fun `purchase time picker yesterday and future rules hold across midnight`() {
        val beforeMidnight = LocalDateTime.of(2026, 12, 26, 23, 59)
        assertEquals("2026-12-25 23:59", TimeUtils.yesterdaySameTimeInput(beforeMidnight))
        assertEquals("昨天 23:59", TimeUtils.relativeDisplay("2026-12-25 23:59", beforeMidnight))

        val afterMidnight = LocalDateTime.of(2026, 12, 27, 0, 1)
        assertEquals("2026-12-26 00:01", TimeUtils.yesterdaySameTimeInput(afterMidnight))
        // 跨午夜后，前一分钟仍归“昨天”，当天同一分钟算“现在”，未来一分钟不可确认。
        assertEquals("昨天 23:59", TimeUtils.relativeDisplay("2026-12-26 23:59", afterMidnight))
        assertEquals("今天 00:01", TimeUtils.relativeDisplay("2026-12-27 00:01", afterMidnight))
        assertTrue(TimeUtils.isFuture("2026-12-27 00:02", afterMidnight))
        assertFalse(TimeUtils.isFuture("2026-12-27 00:01", afterMidnight))
        assertFalse(TimeUtils.isFuture("2026-12-26 23:59", afterMidnight))
        assertTrue(TimeUtils.isFuture("2027-01-01 00:00", afterMidnight))
        // 跨周补录提示只提示归属，不改采购时间（12月20日周日属上一周，12月27日周日属12月21日开始的周）。
        assertNull(TimeUtils.weekAssignmentHint("2026-12-26 23:59", afterMidnight))
        assertTrue(TimeUtils.weekAssignmentHint("2026-12-20 23:59", afterMidnight)!!.contains("12月14日–12月20日"))
        assertEquals("2027-01-04", TimeUtils.beijingWeekStartOf("2027-01-04T00:00:00+08:00"))
    }

    @Test
    fun `whole item count by bucket piece and individual short matched or over`() {
        // 非称重物品按计数单位清点：桶/件/个 同单位直接相减。
        val shortPiece = PurchaseCalculator.evaluateLine("3", "件", "2", "件")
        assertEquals("short", shortPiece.status)
        assertEquals("-1", shortPiece.difference)
        assertEquals("件", shortPiece.differenceUnit)

        val matchedPiece = PurchaseCalculator.evaluateLine("6", "个", "6", "个")
        assertEquals("matched", matchedPiece.status)
        assertEquals("0", matchedPiece.difference)

        val overBucket = PurchaseCalculator.evaluateLine("2", "桶", "3", "桶")
        assertEquals("over", overBucket.status)
        assertEquals("1", overBucket.difference)
    }

    @Test
    fun `watermark text always includes order number category source and time`() {
        val lines = WatermarkText.lines(
            orderNo = "PO-20261226-143000-1234",
            category = "秤面",
            source = "相机拍摄",
            timeText = "2026-12-26 14:30:05"
        )
        assertEquals(5, lines.size)
        assertTrue(lines.joinToString("\n").contains("PO-20261226-143000-1234"))
        assertTrue(lines.joinToString("\n").contains("类别：秤面"))
        assertTrue(lines.joinToString("\n").contains("来源：相机拍摄"))
        assertTrue(lines.joinToString("\n").contains("时间：2026-12-26 14:30:05"))
    }
}

private object BigDecimalHelper {
    fun sub(left: String, right: String): String =
        java.math.BigDecimal(left).subtract(java.math.BigDecimal(right)).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
}