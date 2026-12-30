package com.canteen.purchase.calc

import org.junit.Assert.assertTrue
import org.junit.Test

/** R6-A2：商家正式保存必填；草稿不走该校验。 */
class OrderValidationMerchantTest {

    private fun form(merchant: String) = OrderForm(
        orderNo = "PO-R6-001",
        merchant = merchant,
        purchaser = "采购员甲",
        paymentMethod = "微信",
        receiptStatus = "有票据",
        lines = listOf(LineForm(lineNo = 1, name = "虚构白菜", qty = "2", unit = "斤", price = "3")),
        paid = "6"
    )

    @Test
    fun `blankMerchantFormalSaveRejected`() {
        val errors = OrderValidation.validateForSave(form("   "))
        assertTrue(errors.any { it.contains("请填写商家") })
    }

    @Test
    fun `filledMerchantPassesMerchantCheck`() {
        val errors = OrderValidation.validateForSave(form("虚构菜店"))
        assertTrue(errors.none { it.contains("请填写商家") })
    }
}
