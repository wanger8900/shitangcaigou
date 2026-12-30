"""食堂采购核算模块（仅使用 Python 标准库）。

对外函数：
    calculate(items, paid, refund="0", reimbursed="0") -> dict

返回的字典可直接交给 json.dumps()：所有十进制数均输出为字符串，金额固定保留
两位小数，避免 JSON 浮点数带来精度损失。

输入约定：
    - 数字输入必须是十进制字符串（允许首尾空白），不接受 float、int 等类型。
    - items 必须是非空 list 或 tuple。每项为映射，包含：
      name、qty、unit、price，可选 received、received_unit。
    - qty 必须大于 0；price、paid、refund、reimbursed、received 不得为负。
    - received 缺失、为 None 或空白字符串时视为未复称；received="0" 是有效复称。
      填写 received 时必须同时提供非空的 received_unit。

计算约定：
    - 重量换算：1 公斤 = 1 千克 = 1 kg = 1000 克；1 斤 = 1 市斤 = 500 克；
      1 克 = 1 g。重量单位之间自动换算。
    - 其他单位（如件、袋、桶）仅在采购单位与复称单位相同（忽略首尾空白和英文
      大小写）时可直接比较；否则判为“单位不可比较”。
    - 差异 = 复称数量换算到采购单位后的数量 - 采购数量，单位为采购单位。
    - 每项小计 = qty * price，按 ROUND_HALF_UP 逐项保留两位小数；整单小计合计
      为逐项已舍入小计之和。
    - paid、refund、reimbursed 各自按 ROUND_HALF_UP 保留两位小数；未报销余额
      = paid - refund - reimbursed（使用已舍入金额）。余额为负时写入 warnings。
    - 复称差异只影响明细的 received_in_purchase_unit、difference、status 等字段，
      不改变 paid，也不改变按采购数量计算的小计。

状态值（status）：
    matched             数量一致
    short               短收
    over                多收
    not_reweighed       未复称
    incomparable_unit   单位不可比较
"""

from __future__ import annotations

import re
from collections.abc import Mapping
from decimal import Decimal, DecimalException, InvalidOperation, ROUND_HALF_UP, localcontext
from typing import Any

__all__ = [
    "calculate",
    "PurchaseValidationError",
    "STATUS_MATCHED",
    "STATUS_SHORT",
    "STATUS_OVER",
    "STATUS_NOT_REWEIGHED",
    "STATUS_INCOMPARABLE_UNIT",
    "STATUS_LABELS",
]

STATUS_MATCHED = "matched"
STATUS_SHORT = "short"
STATUS_OVER = "over"
STATUS_NOT_REWEIGHED = "not_reweighed"
STATUS_INCOMPARABLE_UNIT = "incomparable_unit"

STATUS_LABELS = {
    STATUS_MATCHED: "数量一致",
    STATUS_SHORT: "短收",
    STATUS_OVER: "多收",
    STATUS_NOT_REWEIGHED: "未复称",
    STATUS_INCOMPARABLE_UNIT: "单位不可比较",
}

_ZERO_CENTS = Decimal("0.00")
_CENT = Decimal("0.01")

# 统一小写后的单位 -> 每单位折合克数
_WEIGHT_FACTORS = {
    "公斤": Decimal("1000"),
    "千克": Decimal("1000"),
    "kg": Decimal("1000"),
    "斤": Decimal("500"),
    "市斤": Decimal("500"),
    "克": Decimal("1"),
    "g": Decimal("1"),
}

# 纯十进制写法：不接受科学计数法、NaN、Infinity、下划线、千分位逗号等。
_DECIMAL_PATTERN = re.compile(r"^[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)$")


class PurchaseValidationError(ValueError):
    """采购核算输入不合法。"""


def _parse_decimal(value: object, field: str) -> Decimal:
    """把十进制字符串解析为有限 Decimal；不合法时抛出 PurchaseValidationError。"""
    if not isinstance(value, str):
        raise PurchaseValidationError(
            f"{field} 必须是十进制字符串，实际类型为 {type(value).__name__}"
        )

    text = value.strip()
    if not text:
        raise PurchaseValidationError(f"{field} 不能为空")
    if _DECIMAL_PATTERN.fullmatch(text) is None:
        raise PurchaseValidationError(f"{field} 不是合法的十进制字符串：{value!r}")

    try:
        number = Decimal(text)
    except InvalidOperation as exc:  # 正则已拦截，保留防御性检查
        raise PurchaseValidationError(
            f"{field} 不是合法的十进制字符串：{value!r}"
        ) from exc

    if not number.is_finite():
        raise PurchaseValidationError(f"{field} 必须是有限数：{value!r}")
    return number


def _parse_nonnegative(value: object, field: str) -> Decimal:
    number = _parse_decimal(value, field)
    if number < 0:
        raise PurchaseValidationError(f"{field} 不能为负数：{value!r}")
    return number


def _digits_count(number: Decimal) -> int:
    return len(number.as_tuple().digits)


def _add_exact(left: Decimal, right: Decimal) -> Decimal:
    """在当前十进制精度足够的前提下做精确加法，避免默认 28 位精度截断。"""
    left_exponent = left.as_tuple().exponent
    right_exponent = right.as_tuple().exponent
    integer_digits = max(left.adjusted() + 1, right.adjusted() + 1, 1)
    fraction_digits = max(-left_exponent, -right_exponent, 0)
    precision = max(28, integer_digits + fraction_digits + 12)
    with localcontext() as ctx:
        ctx.prec = precision
        return left + right


def _sub_exact(left: Decimal, right: Decimal) -> Decimal:
    return _add_exact(left, right.copy_negate())


def _mul_exact(left: Decimal, right: Decimal) -> Decimal:
    """精确乘法：结果有效位数不超过两因子有效位数之和。"""
    precision = max(28, _digits_count(left) + _digits_count(right) + 12)
    with localcontext() as ctx:
        ctx.prec = precision
        return left * right


def _convert_weight(value: Decimal, from_factor: Decimal, to_factor: Decimal) -> Decimal:
    """重量换算；本模块所有重量换算比例均为有限小数，可精确除尽。"""
    precision = max(50, _digits_count(value) + 20)
    with localcontext() as ctx:
        ctx.prec = precision
        return (value * from_factor) / to_factor


def _round_money(value: Decimal, field: str) -> Decimal:
    """四舍五入到分（ROUND_HALF_UP），并把负零归一为 0.00。"""
    exponent = value.as_tuple().exponent
    integer_digits = max(value.adjusted() + 1, 1)
    fraction_digits = max(-exponent, 0)
    precision = max(
        28,
        _digits_count(value) + 12,
        integer_digits + max(fraction_digits, 2) + 12,
    )
    with localcontext() as ctx:
        ctx.prec = precision
        try:
            rounded = value.quantize(_CENT, rounding=ROUND_HALF_UP)
        except DecimalException as exc:
            raise PurchaseValidationError(f"{field} 金额超出可处理范围") from exc
    if rounded == 0:
        return _ZERO_CENTS
    return rounded


def _format_quantity(value: Decimal) -> str:
    """数量/差异的规范十进制字符串：不用科学计数法，去掉小数末尾的零。"""
    text = format(value, "f")
    if "." in text:
        text = text.rstrip("0").rstrip(".")
    if text in ("", "-0", "+0"):
        return "0"
    return text


def _format_money(value: Decimal) -> str:
    """已舍入到分的金额固定输出两位小数。"""
    return format(value, "f")


def _unit_key(unit: str) -> str:
    return unit.strip().casefold()


def _read_received(
    raw: Mapping[str, Any], prefix: str
) -> tuple[Decimal | None, str | None]:
    """读取复称数量与单位；未复称返回 (None, None)。"""
    raw_received = raw.get("received")
    if raw_received is None or (
        isinstance(raw_received, str) and not raw_received.strip()
    ):
        # 未复称时忽略可能残留的 received_unit，不按零收货处理。
        return None, None

    received = _parse_decimal(raw_received, f"{prefix}的 received")
    if received < 0:
        raise PurchaseValidationError(
            f"{prefix}的 received 不能为负数：{raw_received!r}"
        )

    raw_received_unit = raw.get("received_unit")
    if not isinstance(raw_received_unit, str) or not raw_received_unit.strip():
        raise PurchaseValidationError(
            f"{prefix}填写 received 时必须同时提供非空的 received_unit"
        )
    return received, raw_received_unit.strip()


def calculate(
    items: list[Mapping[str, Any]] | tuple[Mapping[str, Any], ...],
    paid: str,
    refund: str = "0",
    reimbursed: str = "0",
) -> dict[str, Any]:
    """计算一张采购单的逐项小计、复称差异及整单资金情况。

    参数：
        items: 非空 list/tuple，每项包含 name、qty、unit、price，
               可选 received、received_unit。
        paid: 实际垫付（实付）金额，非负十进制字符串。
        refund: 退款金额，非负十进制字符串，默认 "0"。
        reimbursed: 已报销金额，非负十进制字符串，默认 "0"。

    返回：
        可直接 JSON 序列化的字典，结构见模块说明及测试用例。

    异常：
        PurchaseValidationError: 输入不合法（ValueError 的子类）。
    """
    if not isinstance(items, (list, tuple)):
        raise PurchaseValidationError("items 必须是采购明细组成的非空列表")
    if len(items) == 0:
        raise PurchaseValidationError("采购单不能为空，items 至少需要一项物品")

    paid_value = _round_money(_parse_nonnegative(paid, "paid"), "paid")
    refund_value = _round_money(_parse_nonnegative(refund, "refund"), "refund")
    reimbursed_value = _round_money(
        _parse_nonnegative(reimbursed, "reimbursed"), "reimbursed"
    )

    result_items: list[dict[str, Any]] = []
    subtotal_total = _ZERO_CENTS

    for index, raw_item in enumerate(items, start=1):
        prefix = f"第 {index} 项物品"
        if not isinstance(raw_item, Mapping):
            raise PurchaseValidationError(
                f"{prefix}必须是包含 name、qty、unit、price 的对象"
            )

        raw_name = raw_item.get("name")
        if not isinstance(raw_name, str) or not raw_name.strip():
            raise PurchaseValidationError(f"{prefix}的 name 必须是非空字符串")
        name = raw_name.strip()

        raw_unit = raw_item.get("unit")
        if not isinstance(raw_unit, str) or not raw_unit.strip():
            raise PurchaseValidationError(f"{prefix}的 unit 必须是非空字符串")
        unit = raw_unit.strip()

        raw_qty = raw_item.get("qty")
        qty = _parse_decimal(raw_qty, f"{prefix}的 qty")
        if qty <= 0:
            raise PurchaseValidationError(f"{prefix}的 qty 必须大于 0：{raw_qty!r}")

        raw_price = raw_item.get("price")
        price = _parse_nonnegative(raw_price, f"{prefix}的 price")

        subtotal = _round_money(_mul_exact(qty, price), f"{prefix}的小计")
        subtotal_total = _add_exact(subtotal_total, subtotal)

        received, received_unit = _read_received(raw_item, prefix)

        received_in_purchase_unit: Decimal | None = None
        difference: Decimal | None = None
        difference_unit: str | None = None
        difference_reason: str | None = None

        if received is None:
            status = STATUS_NOT_REWEIGHED
            difference_reason = STATUS_LABELS[status]
        else:
            purchase_key = _unit_key(unit)
            received_key = _unit_key(received_unit or "")
            purchase_factor = _WEIGHT_FACTORS.get(purchase_key)
            received_factor = _WEIGHT_FACTORS.get(received_key)

            if purchase_factor is not None and received_factor is not None:
                received_in_purchase_unit = _convert_weight(
                    received, received_factor, purchase_factor
                )
                difference = _sub_exact(received_in_purchase_unit, qty)
            elif (
                purchase_factor is None
                and received_factor is None
                and purchase_key == received_key
            ):
                received_in_purchase_unit = received
                difference = _sub_exact(received, qty)

            if difference is None:
                status = STATUS_INCOMPARABLE_UNIT
                difference_reason = STATUS_LABELS[status]
            else:
                difference_unit = unit
                if difference == 0:
                    status = STATUS_MATCHED
                elif difference < 0:
                    status = STATUS_SHORT
                else:
                    status = STATUS_OVER

        result_items.append(
            {
                "name": name,
                "qty": _format_quantity(qty),
                "unit": unit,
                "price": _format_quantity(price),
                "received": (
                    _format_quantity(received) if received is not None else None
                ),
                "received_unit": received_unit,
                "subtotal": _format_money(subtotal),
                "received_in_purchase_unit": (
                    _format_quantity(received_in_purchase_unit)
                    if received_in_purchase_unit is not None
                    else None
                ),
                "difference": (
                    _format_quantity(difference) if difference is not None else None
                ),
                "difference_unit": difference_unit,
                "status": status,
                "status_label": STATUS_LABELS[status],
                "difference_reason": difference_reason,
            }
        )

    unreimbursed = _sub_exact(
        _sub_exact(paid_value, refund_value), reimbursed_value
    )
    if unreimbursed == 0:
        unreimbursed = _ZERO_CENTS

    warnings: list[str] = []
    if unreimbursed < 0:
        warnings.append(
            f"未报销余额为负：{_format_money(unreimbursed)} 元"
            "（已报销金额超过实付减退款）。"
        )

    return {
        "items": result_items,
        "subtotal_total": _format_money(subtotal_total),
        "paid": _format_money(paid_value),
        "refund": _format_money(refund_value),
        "reimbursed": _format_money(reimbursed_value),
        "unreimbursed": _format_money(unreimbursed),
        "warnings": warnings,
    }