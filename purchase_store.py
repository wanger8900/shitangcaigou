"""食堂采购单存储层（Python 3.12 + SQLAlchemy 2.x）。

本轮只做后端持久化，供下一轮 FastAPI 接口复用；不涉及界面、照片上传和审批。

对外主要接口：
    store = PurchaseStore(database_url)
    store.create_tables()
    detail = store.submit_order(order)
    detail_or_none = store.get_order(order_no)
    details = store.query_orders(start_date=None, end_date=None, source=None)
    store.close()

存储约定：
    - 单头表 purchase_orders，明细表 purchase_order_items；明细以 line_no 保留顺序。
    - order_no 是客户端首次提交前生成并持续复用的单号，有数据库唯一约束。
    - 同号同内容重试返回原单，server_received_at 不变；同号不同内容抛出
      OrderConflictError，不覆盖原单；同内容不同单号各自入账。
    - purchased_at 必须带时区，入库前统一转 UTC；server_received_at 由后端生成。
    - 按北京时间（固定 UTC+8）自然日筛选，起止日期均包含。
    - 所有金额、数量、单价在数据库中以十进制字符串（TEXT）保存，不经过 float，
      也不使用在 SQLite 下会转成浮点数的 Numeric 类型。单头原始金额字段保留输入
      精度（至少两位小数，仅去掉第二位以后多余的尾零，负零归零）；读取详情时由
      purchase.calculate 重新给出按分舍入的核算结果。

数据库可移植性：
    - 仅使用 SQLAlchemy 通用类型和表达式；正式目标为 PostgreSQL，本轮用文件
      SQLite 做离线测试。日期筛选用“>= 起始 UTC 时刻、< 次日 UTC 时刻”实现。
"""

from __future__ import annotations

import re
from collections.abc import Callable, Mapping
from datetime import date, datetime, time, timedelta, timezone
from decimal import Decimal, InvalidOperation
from typing import Any

from sqlalchemy import (
    DateTime,
    ForeignKey,
    Index,
    Integer,
    String,
    Text,
    UniqueConstraint,
    create_engine,
    event,
    inspect,
    select,
    text,
)
from sqlalchemy.engine import Engine, URL
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import (
    DeclarativeBase,
    Mapped,
    Session,
    mapped_column,
    relationship,
    sessionmaker,
)

from item_categories import normalize_category
from purchase import PurchaseValidationError as CalculationValidationError
from purchase import calculate

__all__ = [
    "PurchaseStore",
    "Base",
    "PurchaseOrder",
    "PurchaseOrderItem",
    "PurchaseStoreError",
    "StoreValidationError",
    "OrderConflictError",
]

_MAX_ORDER_NO_LENGTH = 128
_MAX_TEXT_LENGTH = 200
_MAX_UNIT_LENGTH = 50

_DATE_PATTERN = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
_ISO_OFFSET_PATTERN = re.compile(
    r"^[+-](?P<hours>[0-9]{2})(?::?(?P<minutes>[0-9]{2}))?"
    r"(?::?(?P<seconds>[0-9]{2})(?:\.[0-9]+)?)?$"
)
_BEIJING_TZ = timezone(timedelta(hours=8), name="Asia/Shanghai")


class PurchaseStoreError(Exception):
    """采购单存储层异常基类。"""


class StoreValidationError(PurchaseStoreError, ValueError):
    """采购单字段、时间、日期区间或核算输入不合法。"""


class OrderConflictError(PurchaseStoreError):
    """同一单号已存在，但本次提交内容与已保存原单不同。"""


class Base(DeclarativeBase):
    pass


class PurchaseOrder(Base):
    """采购单单头。金额保存为十进制规范字符串（至少两位小数，不按分舍入）。"""

    __tablename__ = "purchase_orders"
    __table_args__ = (
        UniqueConstraint("order_no", name="uq_purchase_orders_order_no"),
        Index("ix_purchase_orders_purchased_at", "purchased_at"),
        Index("ix_purchase_orders_source", "source"),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    order_no: Mapped[str] = mapped_column(String(_MAX_ORDER_NO_LENGTH), nullable=False)
    purchaser: Mapped[str] = mapped_column(String(_MAX_TEXT_LENGTH), nullable=False)
    source: Mapped[str] = mapped_column(String(_MAX_TEXT_LENGTH), nullable=False)
    purchased_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False
    )
    server_received_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False
    )
    payment_method: Mapped[str] = mapped_column(String(_MAX_TEXT_LENGTH), nullable=False)
    receipt_status: Mapped[str] = mapped_column(String(_MAX_TEXT_LENGTH), nullable=False)
    merchant: Mapped[str] = mapped_column(
        String(_MAX_TEXT_LENGTH), nullable=False, default="", server_default=""
    )
    difference_reason: Mapped[str] = mapped_column(
        String(500), nullable=False, default="", server_default=""
    )
    paid: Mapped[str] = mapped_column(Text, nullable=False)
    refund: Mapped[str] = mapped_column(Text, nullable=False)
    reimbursed: Mapped[str] = mapped_column(Text, nullable=False)

    items: Mapped[list["PurchaseOrderItem"]] = relationship(
        back_populates="order",
        cascade="all, delete-orphan",
        order_by="PurchaseOrderItem.line_no",
        lazy="selectin",
    )


class PurchaseOrderItem(Base):
    """采购单明细，只保存 001 原始业务字段，派生核算结果读取时计算。"""

    __tablename__ = "purchase_order_items"
    __table_args__ = (
        UniqueConstraint(
            "purchase_order_id",
            "line_no",
            name="uq_purchase_order_items_order_line",
        ),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    purchase_order_id: Mapped[int] = mapped_column(
        ForeignKey("purchase_orders.id", ondelete="CASCADE"),
        nullable=False,
        index=True,
    )
    line_no: Mapped[int] = mapped_column(Integer, nullable=False)
    name: Mapped[str] = mapped_column(String(_MAX_TEXT_LENGTH), nullable=False)
    qty: Mapped[str] = mapped_column(Text, nullable=False)
    unit: Mapped[str] = mapped_column(String(_MAX_UNIT_LENGTH), nullable=False)
    price: Mapped[str] = mapped_column(Text, nullable=False)
    received: Mapped[str | None] = mapped_column(Text, nullable=True)
    received_unit: Mapped[str | None] = mapped_column(
        String(_MAX_UNIT_LENGTH), nullable=True
    )
    # 可选附加分类；NULL 表示旧客户端/未指定，不强制写成“其他”参与幂等指纹。
    category: Mapped[str | None] = mapped_column(String(20), nullable=True)

    order: Mapped[PurchaseOrder] = relationship(back_populates="items")


def _ensure_utc(value: datetime) -> datetime:
    """把数据库读出的时间统一规范为带 UTC 时区的 datetime。

    SQLite 的 DateTime(timezone=True) 读回时可能不带 tzinfo，但该值已按 UTC
    写入；PostgreSQL 读回通常带时区。两种情况在这里统一。
    """
    if value.tzinfo is None or value.utcoffset() is None:
        return value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def _format_utc(value: datetime) -> str:
    return _ensure_utc(value).isoformat()


def _beijing_day_start_utc(day: date) -> datetime:
    if day == date.min:
        # 北京时间 0001-01-01 00:00 对应 UTC 公元 0 年，超出 Python datetime
        # 可表示范围。接口能保存的最早 UTC 时刻是 0001-01-01 00:00:00Z，
        # 因此以该时刻作为有效查询的下界，不会漏掉任何可保存的数据。
        return datetime(1, 1, 1, 0, 0, tzinfo=timezone.utc)
    return datetime.combine(day, time.min, tzinfo=_BEIJING_TZ).astimezone(timezone.utc)


def _beijing_next_day_start_utc(day: date) -> datetime:
    if day == date.max:
        # 北京时间 9999-12-31 的次日 00:00 对应 UTC 9999-12-31 16:00，
        # 不能先用 date + timedelta(days=1)，否则在 9999-12-31 会越界。
        return datetime(9999, 12, 31, 16, 0, tzinfo=timezone.utc)
    return _beijing_day_start_utc(day + timedelta(days=1))


def _require_text(mapping: Mapping[str, Any], field: str, max_length: int) -> str:
    value = mapping.get(field)
    if not isinstance(value, str) or not value.strip():
        raise StoreValidationError(f"{field} 必须是非空字符串")
    text = value.strip()
    if len(text) > max_length:
        raise StoreValidationError(
            f"{field} 长度不能超过 {max_length} 个字符"
        )
    return text


def _optional_text(mapping: Mapping[str, Any], field: str, max_length: int) -> str:
    """可选文本字段：缺省或 None 视为空串，保留去首尾空白后的文本。"""
    value = mapping.get(field)
    if value is None:
        return ""
    if not isinstance(value, str):
        raise StoreValidationError(f"{field} 必须是字符串")
    text_value = value.strip()
    if len(text_value) > max_length:
        raise StoreValidationError(
            f"{field} 长度不能超过 {max_length} 个字符"
        )
    return text_value


def _canonical_raw_money(value: object, field: str) -> str:
    """规范单头原始金额：保留精度，至少两位小数，去掉多余尾零，负零归零。

    不经过 float，也不按分舍入；仅当输入为负数或非法时防御性报错。
    """
    if not isinstance(value, str):
        raise StoreValidationError(f"{field} 必须是十进制字符串")
    text = value.strip()
    try:
        number = Decimal(text)
    except (InvalidOperation, ValueError) as exc:
        raise StoreValidationError(f"{field} 不是合法的十进制字符串：{value!r}") from exc
    if not number.is_finite():
        raise StoreValidationError(f"{field} 必须是有限数：{value!r}")
    if number < 0:
        raise StoreValidationError(f"{field} 不能为负数：{value!r}")
    if number == 0:
        return "0.00"

    formatted = format(number, "f")
    if "." not in formatted:
        formatted += "."
    integer_part, fraction_part = formatted.split(".", 1)
    fraction_part = fraction_part.rstrip("0")
    if len(fraction_part) < 2:
        fraction_part = fraction_part.ljust(2, "0")
    return f"{integer_part}.{fraction_part}"


def _validate_iso_timezone_suffix(text: str) -> None:
    """校验 ISO 时间末尾的数值时区偏移，避免 fromisoformat 自动进位。

    Python 的 datetime.fromisoformat 会把 +07:60 当作 +08:00；这里要求
    偏移的小时在 00–23、分钟和秒在 00–59。
    """
    if text.endswith(("Z", "z")):
        return
    sign_index = max(text.rfind("+"), text.rfind("-"))
    if sign_index < 0:
        return
    suffix = text[sign_index:]
    match = _ISO_OFFSET_PATTERN.fullmatch(suffix)
    if match is None:
        raise StoreValidationError(f"purchased_at 的时区偏移不合法：{suffix!r}")
    hours = int(match.group("hours"))
    minutes = int(match.group("minutes") or 0)
    seconds = int(match.group("seconds") or 0)
    if hours > 23 or minutes > 59 or seconds > 59:
        raise StoreValidationError(
            f"purchased_at 的时区偏移不合法：{suffix!r}；"
            "小时须为 00–23，分钟和秒须为 00–59"
        )


def _parse_purchased_at(value: object) -> datetime:
    if isinstance(value, datetime):
        parsed = value
    elif isinstance(value, str):
        text = value.strip()
        if not text:
            raise StoreValidationError("purchased_at 不能为空")
        try:
            parsed = datetime.fromisoformat(text)
        except ValueError as exc:
            raise StoreValidationError(
                f"purchased_at 不是有效的 ISO 8601 时间：{value!r}"
            ) from exc
        if parsed.tzinfo is not None:
            _validate_iso_timezone_suffix(text)
    else:
        raise StoreValidationError(
            "purchased_at 必须是带时区的 ISO 8601 时间字符串或 datetime"
        )

    if parsed.tzinfo is None:
        raise StoreValidationError(
            "purchased_at 必须带时区，不能使用无时区时间；"
            "例如 2026-12-26T23:30:00+08:00 或 2026-12-26T15:30:00Z"
        )
    try:
        offset = parsed.utcoffset()
    except (OverflowError, ValueError) as exc:
        raise StoreValidationError(
            f"purchased_at 的时区偏移不合法：{value!r}"
        ) from exc
    if offset is None:
        raise StoreValidationError(
            "purchased_at 必须带时区，不能使用无时区时间；"
            "例如 2026-12-26T23:30:00+08:00 或 2026-12-26T15:30:00Z"
        )
    try:
        return parsed.astimezone(timezone.utc)
    except (OverflowError, ValueError) as exc:
        raise StoreValidationError(
            f"purchased_at 转换为 UTC 后超出可保存时间范围：{value!r}"
        ) from exc


def _coerce_query_date(value: object, field: str) -> date | None:
    if value is None:
        return None
    if isinstance(value, datetime):
        raise StoreValidationError(
            f"{field} 必须是 YYYY-MM-DD 日期，不能传入带时间的 datetime"
        )
    if isinstance(value, date):
        return value
    if isinstance(value, str):
        text = value.strip()
        if _DATE_PATTERN.fullmatch(text) is None:
            raise StoreValidationError(
                f"{field} 必须是 YYYY-MM-DD 格式的有效日期：{value!r}"
            )
        try:
            return date.fromisoformat(text)
        except ValueError as exc:
            raise StoreValidationError(f"{field} 不是有效日期：{value!r}") from exc
    raise StoreValidationError(f"{field} 必须是 date 或 YYYY-MM-DD 日期字符串")


def _normalize_order(order: Mapping[str, Any]) -> dict[str, Any]:
    """校验并规范化一张采购单，返回用于入库及幂等比较的规范内容。"""
    if not isinstance(order, Mapping):
        raise StoreValidationError("采购单必须是包含单头和明细字段的映射对象")

    order_no = _require_text(order, "order_no", _MAX_ORDER_NO_LENGTH)
    purchaser = _require_text(order, "purchaser", _MAX_TEXT_LENGTH)
    # 商家选填后 source 不再强制非空；空字符串显式表示未指定来源（不等同于全部来源）。
    source = _optional_text(order, "source", _MAX_TEXT_LENGTH)
    payment_method = _require_text(order, "payment_method", _MAX_TEXT_LENGTH)
    receipt_status = _require_text(order, "receipt_status", _MAX_TEXT_LENGTH)
    merchant = _optional_text(order, "merchant", _MAX_TEXT_LENGTH)
    difference_reason = _optional_text(order, "difference_reason", 500)

    if "purchased_at" not in order or order.get("purchased_at") is None:
        raise StoreValidationError(
            "purchased_at 不能为空，必须是带时区的 ISO 8601 时间"
        )
    purchased_at = _parse_purchased_at(order["purchased_at"])

    items = order.get("items")
    paid_value = order.get("paid")
    refund_value = order.get("refund", "0")
    reimbursed_value = order.get("reimbursed", "0")

    raw_items = order.get("items")
    if not isinstance(raw_items, list) or not raw_items:
        raise StoreValidationError("items 必须是非空列表")
    # 行号策略：客户端携带 line_no 时全部保留原号（删行不重排），不携带时兼容旧接口按 1..n 顺排。
    explicit_flags = [isinstance(raw, dict) and raw.get("line_no") is not None for raw in raw_items]
    if any(explicit_flags) and not all(explicit_flags):
        raise StoreValidationError("items 的 line_no 必须全部提供或全部省略，不能混用两种行号格式")
    line_nos: list[int] = []
    if all(explicit_flags):
        for index, raw in enumerate(raw_items, start=1):
            value = raw.get("line_no")
            if isinstance(value, bool) or not isinstance(value, int) or value < 1:
                raise StoreValidationError(f"第 {index} 项物品的 line_no 必须是大于等于 1 的整数")
            if value > 9999:
                raise StoreValidationError(f"第 {index} 项物品的 line_no 不能超过 9999")
            if value in line_nos:
                raise StoreValidationError(f"第 {index} 项物品的 line_no={value} 重复；同一采购单行号必须唯一")
            line_nos.append(value)
    else:
        line_nos = list(range(1, len(raw_items) + 1))

    # 核算入参只保留金额计算原本需要的字段；category 等附加键不进入 calculate。
    calc_items: list[dict[str, Any]] = []
    for raw in raw_items:
        if isinstance(raw, Mapping):
            calc_items.append(
                {
                    key: raw.get(key)
                    for key in ("name", "qty", "unit", "price", "received", "received_unit")
                }
            )
        else:
            calc_items.append(dict(raw))

    try:
        accounting = calculate(
            calc_items,
            paid_value,
            refund=refund_value,
            reimbursed=reimbursed_value,
        )
    except CalculationValidationError as exc:
        raise StoreValidationError(f"采购明细或金额校验失败：{exc}") from exc

    canonical_items: list[dict[str, Any]] = []
    for index, (raw, item, stable_line_no) in enumerate(
        zip(raw_items, accounting["items"], line_nos), start=1
    ):
        if len(item["name"]) > _MAX_TEXT_LENGTH:
            raise StoreValidationError(
                f"第 {stable_line_no} 行物品的 name 长度不能超过 {_MAX_TEXT_LENGTH} 个字符"
            )
        if len(item["unit"]) > _MAX_UNIT_LENGTH:
            raise StoreValidationError(
                f"第 {stable_line_no} 行物品的 unit 长度不能超过 {_MAX_UNIT_LENGTH} 个字符"
            )
        received_unit = item["received_unit"]
        if received_unit is not None and len(received_unit) > _MAX_UNIT_LENGTH:
            raise StoreValidationError(
                f"第 {stable_line_no} 行物品的 received_unit 长度不能超过 "
                f"{_MAX_UNIT_LENGTH} 个字符"
            )
        raw_category = raw.get("category") if isinstance(raw, Mapping) else None
        try:
            normalized_category = normalize_category(raw_category)
        except ValueError as exc:
            raise StoreValidationError(
                f"第 {stable_line_no} 行物品的分类不合法：{exc}"
            ) from exc
        canonical_items.append(
            {
                "line_no": stable_line_no,
                "name": item["name"],
                "qty": item["qty"],
                "unit": item["unit"],
                "price": item["price"],
                "received": item["received"],
                "received_unit": received_unit,
                "category": normalized_category,
            }
        )

    canonical = {
        "order_no": order_no,
        "purchaser": purchaser,
        "source": source,
        "purchased_at": purchased_at,
        "payment_method": payment_method,
        "receipt_status": receipt_status,
        "merchant": merchant,
        "difference_reason": difference_reason,
        "paid": _canonical_raw_money(paid_value, "paid"),
        "refund": _canonical_raw_money(refund_value, "refund"),
        "reimbursed": _canonical_raw_money(reimbursed_value, "reimbursed"),
        "items": canonical_items,
    }
    return canonical


def _canonical_from_header(header: PurchaseOrder) -> dict[str, Any]:
    ordered_items = sorted(header.items, key=lambda item: item.line_no)
    return {
        "order_no": header.order_no,
        "purchaser": header.purchaser,
        "source": header.source,
        "purchased_at": _ensure_utc(header.purchased_at),
        "payment_method": header.payment_method,
        "receipt_status": header.receipt_status,
        "merchant": getattr(header, "merchant", "") or "",
        "difference_reason": getattr(header, "difference_reason", "") or "",
        "paid": header.paid,
        "refund": header.refund,
        "reimbursed": header.reimbursed,
        "items": [
            {
                "line_no": item.line_no,
                "name": item.name,
                "qty": item.qty,
                "unit": item.unit,
                "price": item.price,
                "received": item.received,
                "received_unit": item.received_unit,
                "category": getattr(item, "category", None),
            }
            for item in ordered_items
        ],
    }


def _detail_from_header(header: PurchaseOrder) -> dict[str, Any]:
    ordered_items = sorted(header.items, key=lambda item: item.line_no)
    calc_items: list[dict[str, Any]] = []
    raw_items: list[dict[str, Any]] = []
    for item in ordered_items:
        calc_items.append(
            {
                "name": item.name,
                "qty": item.qty,
                "unit": item.unit,
                "price": item.price,
                "received": item.received,
                "received_unit": item.received_unit,
            }
        )
        raw_items.append(
            {
                "line_no": item.line_no,
                "name": item.name,
                "qty": item.qty,
                "unit": item.unit,
                "price": item.price,
                "received": item.received,
                "received_unit": item.received_unit,
                "category": getattr(item, "category", None),
            }
        )
    try:
        accounting = calculate(
            calc_items,
            header.paid,
            refund=header.refund,
            reimbursed=header.reimbursed,
        )
    except CalculationValidationError as exc:
        raise PurchaseStoreError(
            f"已保存采购单 {header.order_no!r} 的核算数据无法重新计算：{exc}"
        ) from exc

    detail_items: list[dict[str, Any]] = []
    for raw_item, accounting_item in zip(raw_items, accounting["items"]):
        item_with_line_no = dict(accounting_item)
        item_with_line_no["line_no"] = raw_item["line_no"]
        # R8 分类已持久化并参与入站校验，但暂不加入既有订单详情/报表/封账 JSON，
        # 避免改变历史接口与冻结快照；后续展示/导出按确认模板单独开放投影。
        detail_items.append(item_with_line_no)

    return {
        "order_no": header.order_no,
        "purchaser": header.purchaser,
        "source": header.source,
        "purchased_at": _format_utc(header.purchased_at),
        "server_received_at": _format_utc(header.server_received_at),
        "payment_method": header.payment_method,
        "receipt_status": header.receipt_status,
        "merchant": getattr(header, "merchant", "") or "",
        "difference_reason": getattr(header, "difference_reason", "") or "",
        "items": detail_items,
        "subtotal_total": accounting["subtotal_total"],
        "paid": accounting["paid"],
        "refund": accounting["refund"],
        "reimbursed": accounting["reimbursed"],
        "unreimbursed": accounting["unreimbursed"],
        "warnings": accounting["warnings"],
    }


def _load_header(session: Session, order_no: str) -> PurchaseOrder | None:
    stmt = select(PurchaseOrder).where(PurchaseOrder.order_no == order_no)
    return session.scalars(stmt).one_or_none()


def _build_header(canonical: dict[str, Any]) -> PurchaseOrder:
    header = PurchaseOrder(
        order_no=canonical["order_no"],
        purchaser=canonical["purchaser"],
        source=canonical["source"],
        purchased_at=canonical["purchased_at"],
        server_received_at=datetime.now(timezone.utc),
        payment_method=canonical["payment_method"],
        receipt_status=canonical["receipt_status"],
        merchant=canonical.get("merchant", ""),
        difference_reason=canonical.get("difference_reason", ""),
        paid=canonical["paid"],
        refund=canonical["refund"],
        reimbursed=canonical["reimbursed"],
    )
    for item in canonical["items"]:
        stable_line_no = item.get("line_no")
        if isinstance(stable_line_no, bool) or not isinstance(stable_line_no, int) or stable_line_no < 1:
            stable_line_no = len(header.items) + 1
        header.items.append(
            PurchaseOrderItem(
                line_no=stable_line_no,
                name=item["name"],
                qty=item["qty"],
                unit=item["unit"],
                price=item["price"],
                received=item["received"],
                received_unit=item["received_unit"],
                category=item.get("category"),
            )
        )
    return header


def _business_canonical_without_item_category(
    canonical: dict[str, Any],
) -> dict[str, Any]:
    """剔除分类附加字段，仅比较金额、数量、单位、时间和报销等原有业务契约。"""
    result = dict(canonical)
    result["items"] = [
        {key: value for key, value in item.items() if key != "category"}
        for item in canonical.get("items", [])
    ]
    return result


def _resolve_existing(
    header: PurchaseOrder, canonical: dict[str, Any]
) -> dict[str, Any]:
    existing = _canonical_from_header(header)
    if existing == canonical:
        return _detail_from_header(header)

    # R8 分类是附加元数据：旧版本已落库单据的分类为 NULL，新版本弱网重试或升级后
    # 自动补带分类时，不能仅因 category 从空变为默认值而判定同单内容冲突。
    if _business_canonical_without_item_category(existing) == (
        _business_canonical_without_item_category(canonical)
    ):
        incoming_by_line = {
            item.get("line_no"): item.get("category")
            for item in canonical.get("items", [])
        }
        for old_item in existing.get("items", []):
            old_category = old_item.get("category")
            incoming_category = incoming_by_line.get(old_item.get("line_no"))
            if old_category is not None and old_category != incoming_category:
                raise OrderConflictError(
                    f"采购单号 {header.order_no!r} 已存在且分类等内容不同，拒绝覆盖原单"
                )
        return _detail_from_header(header)

    raise OrderConflictError(
        f"采购单号 {header.order_no!r} 已存在且内容不同，拒绝覆盖原单"
    )


class PurchaseStore:
    """采购单存储层入口。"""

    def __init__(self, database_url: str | URL, *, echo: bool = False) -> None:
        self.database_url = database_url
        self.engine: Engine = create_engine(database_url, echo=echo)
        self._session_factory = sessionmaker(
            bind=self.engine,
            expire_on_commit=False,
        )
        self._attach_sqlite_pragmas()

    def _attach_sqlite_pragmas(self) -> None:
        """SQLite 连接建立后挂载 WAL 与外键约束；其他后端不动。

        - journal_mode=WAL：读写不互斥，并发写排队压力下降；
        - foreign_keys=ON：SQLite 层强制 order_no/明细等外键关联；
        - synchronous 保持 SQLite 默认 FULL（掉电安全），不显式改为 NORMAL。
        """
        if self.engine.url.get_backend_name() != "sqlite":
            return

        @event.listens_for(self.engine, "connect")
        def _apply_pragmas(dbapi_connection: Any, _connection_record: Any) -> None:
            cursor = dbapi_connection.cursor()
            try:
                cursor.execute("PRAGMA journal_mode=WAL")
                cursor.execute("PRAGMA foreign_keys=ON")
            finally:
                cursor.close()

    def create_tables(self) -> None:
        """创建单头表和明细表；可重复调用（含旧库补列）。"""
        Base.metadata.create_all(self.engine)
        inspector = inspect(self.engine)
        table_names = set(inspector.get_table_names())
        if "purchase_orders" in table_names:
            columns = {col["name"] for col in inspector.get_columns("purchase_orders")}
            with self.engine.begin() as conn:
                if "merchant" not in columns:
                    conn.execute(text(
                        "ALTER TABLE purchase_orders ADD COLUMN merchant VARCHAR(200) NOT NULL DEFAULT ''"
                    ))
                if "difference_reason" not in columns:
                    conn.execute(text(
                        "ALTER TABLE purchase_orders ADD COLUMN difference_reason VARCHAR(500) NOT NULL DEFAULT ''"
                    ))
        if "purchase_order_items" in table_names:
            item_columns = {
                col["name"] for col in inspector.get_columns("purchase_order_items")
            }
            with self.engine.begin() as conn:
                if "category" not in item_columns:
                    conn.execute(text(
                        "ALTER TABLE purchase_order_items ADD COLUMN category VARCHAR(20)"
                    ))

    def submit_order(
        self, order: Mapping[str, Any], *,
        check_ownership: Callable[[Any, bool], None] | None = None,
    ) -> dict[str, Any]:
        """提交一张采购单。

        同号同内容重试返回原单（server_received_at 不变）；同号不同内容抛出
        OrderConflictError；其他校验不通过抛出 StoreValidationError。
        """
        canonical = _normalize_order(order)
        order_no = canonical["order_no"]

        try:
            with self._session_factory() as session:
                existing = _load_header(session, order_no)
                if existing is not None:
                    if check_ownership:
                        check_ownership(session, False)
                    return _resolve_existing(existing, canonical)

                header = _build_header(canonical)
                session.add(header)
                if check_ownership:
                    session.flush()
                    check_ownership(session, True)
                session.commit()
                return _detail_from_header(header)
        except IntegrityError:
            # 并发首次提交时由数据库唯一约束兜底：回滚后重新读取已落库原单。
            with self._session_factory() as session:
                existing = _load_header(session, order_no)
                if existing is None:
                    raise
                if check_ownership:
                    check_ownership(session, False)
                return _resolve_existing(existing, canonical)

    def get_order(self, order_no: str) -> dict[str, Any] | None:
        """按单号取详情；不存在返回 None。"""
        if not isinstance(order_no, str) or not order_no.strip():
            raise StoreValidationError("order_no 必须是非空字符串")
        key = order_no.strip()
        if len(key) > _MAX_ORDER_NO_LENGTH:
            raise StoreValidationError(
                f"order_no 长度不能超过 {_MAX_ORDER_NO_LENGTH} 个字符"
            )
        with self._session_factory() as session:
            header = _load_header(session, key)
            if header is None:
                return None
            return _detail_from_header(header)

    def query_orders(
        self,
        start_date: date | str | None = None,
        end_date: date | str | None = None,
        source: str | None = None,
    ) -> list[dict[str, Any]]:
        """按采购日期区间及来源组合查询，返回完整详情列表。

        - 日期按北京时间（UTC+8）自然日筛选，start_date、end_date 均包含。
        - start_date/end_date 必须是 date 或 YYYY-MM-DD 字符串。
        - source 为 None 时不过滤；给定字符串时按去除首尾空白后的精确值过滤。
        - 排序：purchased_at 升序，同一采购时间按 order_no 升序。
        """
        start = _coerce_query_date(start_date, "start_date")
        end = _coerce_query_date(end_date, "end_date")
        if start is not None and end is not None and start > end:
            raise StoreValidationError(
                "采购日期区间倒置：start_date 不能晚于 end_date"
            )

        source_value: str | None = None
        if source is not None:
            if not isinstance(source, str) or not source.strip():
                raise StoreValidationError("source 过滤条件必须是非空字符串或 None")
            source_value = source.strip()
            if len(source_value) > _MAX_TEXT_LENGTH:
                raise StoreValidationError(
                    f"source 过滤条件长度不能超过 {_MAX_TEXT_LENGTH} 个字符"
                )

        stmt = select(PurchaseOrder)
        if start is not None:
            stmt = stmt.where(
                PurchaseOrder.purchased_at >= _beijing_day_start_utc(start)
            )
        if end is not None:
            end_exclusive = _beijing_next_day_start_utc(end)
            stmt = stmt.where(PurchaseOrder.purchased_at < end_exclusive)
        if source_value is not None:
            stmt = stmt.where(PurchaseOrder.source == source_value)

        stmt = stmt.order_by(
            PurchaseOrder.purchased_at.asc(),
            PurchaseOrder.order_no.asc(),
        )

        with self._session_factory() as session:
            headers = session.scalars(stmt).all()
            return [_detail_from_header(header) for header in headers]

    def close(self) -> None:
        """释放数据库连接池；可重复调用。"""
        self.engine.dispose()

    def __enter__(self) -> "PurchaseStore":
        return self

    def __exit__(self, exc_type: object, exc: object, tb: object) -> None:
        self.close()