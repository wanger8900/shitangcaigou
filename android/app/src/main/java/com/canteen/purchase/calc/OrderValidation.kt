package com.canteen.purchase.calc

/** 编辑采购单时使用的表单模型。 */
data class LineForm(
    val lineNo: Int,
    val name: String = "",
    val qty: String = "",
    val unit: String = "斤",
    val price: String = "",
    val category: String = ItemCategories.OTHER,
    /** 本行分类是否被用户手动改过；未改过不被品名联动自动覆盖。 */
    val categoryTouched: Boolean = false,
    /** 是否勾选「记住为该物品默认分类」；未勾选只作为本单明细快照，不写常用物品默认分类。 */
    val rememberCategory: Boolean = false
)

data class OrderForm(
    val orderNo: String,
    val merchant: String = "",
    val purchaser: String = "采购员",
    val purchasedAtText: String = TimeUtils.nowInputText(TimeUtils.BEIJING_ZONE),
    val paymentMethod: String = "微信",
    val receiptStatus: String = "有票据",
    val lines: List<LineForm> = emptyList(),
    val paid: String = "",
    val differenceReason: String = "",
    val refund: String = "0",
    val reimbursed: String = "0"
)

data class ComputedLine(
    val lineNo: Int,
    val name: String,
    val qty: String,
    val unit: String,
    val price: String,
    val subtotal: String,
    val category: String = ItemCategories.OTHER
)

data class ComputedOrder(
    val lines: List<ComputedLine>,
    val subtotalTotal: String,
    val paid: String,
    val difference: String,
    val paymentDifference: String
)

object OrderValidation {
    fun isBlankLine(line: LineForm): Boolean =
        line.name.isBlank() && line.qty.isBlank() && line.price.isBlank()

    fun editableLines(lines: List<LineForm>): List<LineForm> = lines.filterNot { isBlankLine(it) }

    /** 计算当前表单的有效小计；输入尚未填完整时返回 null，不把错误值当成功。 */
    fun computeOrder(form: OrderForm): ComputedOrder {
        val lines = editableLines(form.lines)
        if (lines.isEmpty()) {
            throw PurchaseValidationException("至少需要一项采购物品")
        }
        val computedLines = lines.mapIndexed { index, line ->
            val prefix = "第 ${index + 1} 行"
            val name = line.name.trim()
            if (name.isEmpty()) throw PurchaseValidationException("${prefix}的品名不能为空")
            val unit = line.unit.trim()
            if (unit.isEmpty()) throw PurchaseValidationException("${prefix}的采购单位不能为空")
            val qty = PurchaseCalculator.parseDecimal(line.qty, "${prefix}的采购数量")
            if (qty <= java.math.BigDecimal.ZERO) throw PurchaseValidationException("${prefix}的采购数量必须大于 0")
            val price = PurchaseCalculator.parseNonNegative(line.price, "${prefix}的单价")
            val subtotal = PurchaseCalculator.roundMoney(qty.multiply(price))
            ComputedLine(
                lineNo = line.lineNo,
                name = name,
                qty = PurchaseCalculator.formatQuantity(qty),
                unit = unit,
                price = PurchaseCalculator.formatQuantity(price),
                subtotal = PurchaseCalculator.formatMoney(subtotal),
                category = ItemCategories.normalizeCategory(line.category)
            )
        }
        val subtotalTotal = computedLines.fold(java.math.BigDecimal("0.00")) { acc, item ->
            acc.add(java.math.BigDecimal(item.subtotal))
        }
        val paid = PurchaseCalculator.roundMoney(PurchaseCalculator.parseNonNegative(form.paid, "实付金额"))
        val diff = paid.subtract(subtotalTotal).setScale(2, java.math.RoundingMode.HALF_UP)
        val paymentDifference = if (diff.compareTo(java.math.BigDecimal.ZERO) == 0) "0.00" else diff.toPlainString()
        return ComputedOrder(
            lines = computedLines,
            subtotalTotal = PurchaseCalculator.formatMoney(subtotalTotal),
            paid = PurchaseCalculator.formatMoney(paid),
            difference = PurchaseCalculator.formatQuantity(diff),
            paymentDifference = paymentDifference
        )
    }

    /**
     * 校验采购单能否正式保存。草稿不调用此函数，允许未填完。
     */
    fun validateForSave(form: OrderForm): List<String> {
        val errors = ArrayList<String>()
        if (form.purchaser.isBlank()) errors.add("采购人不能为空")
        if (form.merchant.isBlank()) errors.add("请填写商家")
        try {
            TimeUtils.normalizePurchasedAt(form.purchasedAtText, TimeUtils.BEIJING_ZONE)
            if (TimeUtils.isFuture(form.purchasedAtText, TimeUtils.nowLocal(TimeUtils.BEIJING_ZONE))) {
                errors.add("采购时间不能晚于当前时间")
            }
        } catch (e: PurchaseValidationException) {
            errors.add(e.message ?: "采购时间不合法")
        }
        if (form.paymentMethod.isBlank()) errors.add("付款方式不能为空")
        if (form.receiptStatus.isBlank()) errors.add("票据状态不能为空")

        val lines = editableLines(form.lines)
        if (lines.isEmpty()) {
            errors.add("至少添加一项采购物品")
        }

        lines.forEachIndexed { index, line ->
            val prefix = "第 ${index + 1} 行"
            if (line.name.isBlank()) errors.add("${prefix}：品名不能为空")
            if (line.unit.isBlank()) errors.add("${prefix}：采购单位不能为空")
            try {
                val qty = PurchaseCalculator.parseDecimal(line.qty, "采购数量")
                if (qty <= java.math.BigDecimal.ZERO) errors.add("${prefix}：采购数量必须大于 0")
            } catch (e: PurchaseValidationException) {
                errors.add("${prefix}：${e.message}")
            }
            try {
                PurchaseCalculator.parseNonNegative(line.price, "单价")
            } catch (e: PurchaseValidationException) {
                errors.add("${prefix}：${e.message}")
            }
        }

        var paidOk = true
        try {
            PurchaseCalculator.parseNonNegative(form.paid, "实付金额")
        } catch (e: PurchaseValidationException) {
            paidOk = false
            errors.add(e.message ?: "实付金额不合法")
        }
        try {
            PurchaseCalculator.parseNonNegative(form.refund, "退款金额")
        } catch (e: PurchaseValidationException) {
            errors.add("退款金额：${e.message}")
        }
        try {
            PurchaseCalculator.parseNonNegative(form.reimbursed, "已报销金额")
        } catch (e: PurchaseValidationException) {
            errors.add("已报销金额：${e.message}")
        }

        if (errors.isEmpty() && paidOk) {
            val computed = computeOrder(form)
            val diff = java.math.BigDecimal(computed.paymentDifference)
            if (diff.compareTo(java.math.BigDecimal.ZERO) != 0 && form.differenceReason.isBlank()) {
                errors.add("实付 ${computed.paid} 元与应计 ${computed.subtotalTotal} 元不一致，请填写差额说明")
            }
        }
        return errors
    }
}