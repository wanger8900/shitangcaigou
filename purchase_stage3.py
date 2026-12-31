"""第三阶段（011～015）：每周核对、复核补证、垫付报销流水、封账版本与导出。

本模块只追加记录，不覆盖采购单、复称历史、照片与已封账快照：
- 复核/补证/更正/作废写入 order_review_events（按订单递增版本）。
- 退款/报销流水写入 finance_entries（唯一 entry_id + 订单锁防重复/超额/并发错账）。
- 同号冲突与旧单非零报销写入 resolution_cases，提供可追溯处理路径。
- 每周封账写入 weekly_closings，固定当时账、图、意见、结算和未结清单。
- Excel 与照片 ZIP 由 purchase_export 生成；封账版导出只读封账快照。
"""

from __future__ import annotations

import base64
import hashlib
import json
import re
import threading
from collections import Counter
from collections.abc import Iterable
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from pathlib import Path
from typing import Any, Callable

from sqlalchemy import (
    Boolean,
    DateTime,
    ForeignKey,
    Index,
    Integer,
    String,
    Text,
    UniqueConstraint,
    func,
    select,
    text,
)
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column, sessionmaker

from purchase import (
    STATUS_MATCHED,
    STATUS_NOT_REWEIGHED,
    STATUS_OVER,
    STATUS_SHORT,
    PurchaseValidationError,
    calculate as purchase_calculate,
)
from purchase_store import (
    OrderConflictError,
    PurchaseOrder,
    PurchaseStore,
    StoreValidationError,
)

__all__ = [
    "Stage3Base",
    "ReviewEvent",
    "FinanceEntry",
    "ResolutionCase",
    "WeeklyClosing",
    "Stage3Error",
    "Stage3ValidationError",
    "Stage3NotFoundError",
    "Stage3ConflictError",
    "Stage3Service",
]

BEIJING_TZ = timezone(timedelta(hours=8), name="Asia/Shanghai")
_DATE_PATTERN = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
_MONTH_PATTERN = re.compile(r"^[0-9]{4}-(0[1-9]|1[0-2])$")
_ORDER_NO_PATTERN = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_MONEY_QUANT = Decimal("0.01")
_WEIGHT_UNITS = {"公斤": Decimal("1000"), "千克": Decimal("1000"), "斤": Decimal("500"), "克": Decimal("1")}

REVIEW_METHOD_LABELS = {
    "self_report": "采购人自报复称（无管理员核对效力）",
    "document_check": "资料核对",
    "onsite_check": "本人现场抽查",
}
ACTION_LABELS = {
    "return_for_supplement": "退回补证",
    "purchaser_response": "采购人回应/补件说明",
    "purchaser_correction_request": "采购人更正申请（待复核）",
    "admin_accept": "管理员复核通过",
    "admin_correction": "采购信息更正（追加版本）",
    "admin_correction_reject": "管理员驳回更正申请",
    "admin_void": "采购单作废（保留原件）",
}
FINANCE_TYPE_LABELS = {
    "advance": "垫付",
    "refund": "退款",
    "reimbursement": "报销",
}
FINANCE_ORIGIN_LABELS = {
    "order_original": "原采购单",
    "ledger": "后续流水",
    "legacy": "旧单非零报销处理",
}
ORDER_CORRECTION_FIELDS = {
    "merchant": 200,
    "difference_reason": 500,
    "payment_method": 200,
    "receipt_status": 200,
    "purchased_at": 40,
}
ANOMALY_META = {
    "unreceived": ("未收资料", 1),
    "unconfirmed": ("未确认", 2),
    "not_weighed": ("漏称", 3),
    "short_received": ("短收", 4),
    "over_received": ("多收", 5),
    "missing_evidence": ("缺证", 6),
    "amount_difference": ("金额差异", 7),
    "late_upload": ("迟传", 8),
    "correction_request": ("采购人更正申请待复核", 9),
    "correction": ("更正", 9),
    "review_returned": ("退回补证/待复核", 10),
    "needs_rereview": ("已核对内容变化，需重新核对", 11),
    "conflict": ("同号冲突待追溯", 12),
    "legacy_reimbursement": ("旧单非零报销待处理", 13),
    "unsettled": ("未结清", 14),
    "voided_with_finance": ("作废单仍有生效资金流水（需核查）", 89),
    "voided": ("已作废", 90),
}

# 采购人周确认状态 → 用户可读中文文案。机器状态码仍保留在结构化字段（status），
# 但预检、看板、导出等用户可见文案一律使用中文，不得透出 received_unconfirmed 等内部码。
WEEK_STATUS_LABELS = {
    "not_received": "未收到本周采购数据（不代表零采购）",
    "received_unconfirmed": "资料已收到，待采购人确认",
    "needs_reconfirmation": "采购人曾确认，但数据有新增或更正，需重新确认",
    "confirmed": "采购人已显式确认当前已同步数据；缺项仍需补齐",
}


def _week_status_label(status: str) -> str:
    return WEEK_STATUS_LABELS.get(status, status or "未知状态")


class Stage3Error(Exception):
    """第三阶段业务异常基类。"""


class Stage3ValidationError(Stage3Error, ValueError):
    """字段、日期、金额或范围不合法（HTTP 422）。"""


class Stage3NotFoundError(Stage3Error):
    """单据、封账版本或处理事项不存在（HTTP 404）。"""


class Stage3ConflictError(Stage3Error):
    """版本、幂等编号或业务状态冲突（HTTP 409）。"""


class Stage3Base(DeclarativeBase):
    pass


class ReviewEvent(Stage3Base):
    """复核、补证回应、更正、作废的只追加事件；按订单递增版本。"""

    __tablename__ = "order_review_events"
    __table_args__ = (
        UniqueConstraint("order_no", "version", name="uq_order_review_events_order_version"),
        UniqueConstraint("event_id", name="uq_order_review_events_event_id"),
        Index("ix_order_review_events_order_no", "order_no"),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    event_id: Mapped[str] = mapped_column(String(160), nullable=False)
    order_no: Mapped[str] = mapped_column(String(128), nullable=False)
    version: Mapped[int] = mapped_column(Integer, nullable=False)
    action: Mapped[str] = mapped_column(String(40), nullable=False)
    actor: Mapped[str] = mapped_column(String(64), nullable=False)
    role: Mapped[str] = mapped_column(String(20), nullable=False)
    note: Mapped[str] = mapped_column(Text, nullable=False, default="")
    reason: Mapped[str] = mapped_column(Text, nullable=False, default="")
    basis: Mapped[str] = mapped_column(Text, nullable=False, default="")
    review_method: Mapped[str | None] = mapped_column(String(30), nullable=True)
    content_fingerprint: Mapped[str | None] = mapped_column(String(64), nullable=True)
    details_json: Mapped[str] = mapped_column(Text, nullable=False, default="{}")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)


class FinanceEntry(Stage3Base):
    """订单级后续退款/报销流水；entry_id 全局唯一，支持幂等重试。"""

    __tablename__ = "finance_entries"
    __table_args__ = (
        UniqueConstraint("entry_id", name="uq_finance_entries_entry_id"),
        Index("ix_finance_entries_order_no", "order_no"),
        Index("ix_finance_entries_date", "entry_date"),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    entry_id: Mapped[str] = mapped_column(String(160), nullable=False)
    order_no: Mapped[str] = mapped_column(String(128), nullable=False)
    entry_type: Mapped[str] = mapped_column(String(20), nullable=False)
    amount: Mapped[str] = mapped_column(Text, nullable=False)
    entry_date: Mapped[str] = mapped_column(String(10), nullable=False)
    actor: Mapped[str] = mapped_column(String(64), nullable=False)
    basis: Mapped[str] = mapped_column(Text, nullable=False)
    note: Mapped[str] = mapped_column(Text, nullable=False, default="")
    origin: Mapped[str] = mapped_column(String(20), nullable=False, default="ledger")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)


class ResolutionCase(Stage3Base):
    """同号冲突、旧单非零报销等需追溯事项。"""

    __tablename__ = "resolution_cases"
    __table_args__ = (
        Index("ix_resolution_cases_order_no", "order_no"),
        Index("ix_resolution_cases_type_status", "case_type", "status"),
    )

    case_id: Mapped[str] = mapped_column(String(200), primary_key=True)
    case_type: Mapped[str] = mapped_column(String(40), nullable=False)
    order_no: Mapped[str] = mapped_column(String(128), nullable=False)
    status: Mapped[str] = mapped_column(String(20), nullable=False, default="open")
    summary: Mapped[str] = mapped_column(Text, nullable=False, default="")
    details_json: Mapped[str] = mapped_column(Text, nullable=False, default="{}")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    resolved_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    resolved_by: Mapped[str | None] = mapped_column(String(64), nullable=True)
    resolution_action: Mapped[str | None] = mapped_column(String(80), nullable=True)
    resolution_reason: Mapped[str | None] = mapped_column(Text, nullable=True)
    resolution_basis: Mapped[str | None] = mapped_column(Text, nullable=True)


class WeeklyClosing(Stage3Base):
    """每周封账版本；snapshot_json 固定当时账、图、意见、结算与未结清单。"""

    __tablename__ = "weekly_closings"
    __table_args__ = (
        UniqueConstraint("week_start", "scope_source", "version", name="uq_weekly_closings_week_scope_version"),
        UniqueConstraint("closing_id", name="uq_weekly_closings_closing_id"),
        Index("ix_weekly_closings_week_start", "week_start"),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    closing_id: Mapped[str] = mapped_column(String(120), nullable=False)
    week_start: Mapped[str] = mapped_column(String(10), nullable=False)
    week_end: Mapped[str] = mapped_column(String(10), nullable=False)
    scope_source: Mapped[str] = mapped_column(String(200), nullable=False, default="")
    version: Mapped[int] = mapped_column(Integer, nullable=False)
    closed_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    closed_by: Mapped[str] = mapped_column(String(64), nullable=False)
    note: Mapped[str] = mapped_column(Text, nullable=False, default="")
    acknowledge_issues: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)
    acknowledge_unreceived: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)
    snapshot_json: Mapped[str] = mapped_column(Text, nullable=False)
    snapshot_path: Mapped[str] = mapped_column(String(500), nullable=False)
    snapshot_sha256: Mapped[str] = mapped_column(String(64), nullable=False)


# ---------- 基础工具 ----------
def _utcnow() -> datetime:
    return datetime.now(timezone.utc)


def _as_utc(value: datetime) -> datetime:
    if value.tzinfo is None or value.utcoffset() is None:
        return value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def _iso(value: datetime | None) -> str | None:
    if value is None:
        return None
    return _as_utc(value).isoformat()


def _beijing_iso(value: datetime | str) -> str:
    dt = _parse_dt(value) if isinstance(value, str) else _as_utc(value)
    return dt.astimezone(BEIJING_TZ).isoformat()


def _parse_dt(value: str) -> datetime:
    text = value.strip()
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    dt = datetime.fromisoformat(text)
    if dt.tzinfo is None or dt.utcoffset() is None:
        raise ValueError("时间必须带时区")
    return dt.astimezone(timezone.utc)


def _parse_date(value: object, field: str) -> date:
    if not isinstance(value, str) or _DATE_PATTERN.fullmatch(value.strip()) is None:
        raise Stage3ValidationError(f"{field} 必须是 YYYY-MM-DD 格式的有效日期")
    try:
        return date.fromisoformat(value.strip())
    except ValueError as exc:
        raise Stage3ValidationError(f"{field} 不是有效日期：{value!r}") from exc


def _parse_week_start(value: object, field: str = "week_start") -> tuple[date, date]:
    start = _parse_date(value, field)
    if start.weekday() != 0:
        raise Stage3ValidationError(f"{field} 必须为周一（北京时间自然周）")
    try:
        end = start + timedelta(days=6)
    except OverflowError as exc:
        raise Stage3ValidationError(f"{field} 超出可计算范围") from exc
    return start, end


def _week_start_of(day: date) -> date:
    return day - timedelta(days=day.weekday())


def _intersecting_weeks(start: date, end: date) -> list[tuple[date, date]]:
    """返回与自然日区间 [start, end] 相交的全部自然周（周一至周日，北京时间）。

    首尾不足一周的日期也会归入其所属自然周；结果按周起始日升序，不含与区间不相交的周。
    """
    weeks: list[tuple[date, date]] = []
    week_start = _week_start_of(start)
    while week_start <= end:
        week_end = week_start + timedelta(days=6)
        if week_end >= start:
            weeks.append((week_start, week_end))
        week_start = week_start + timedelta(days=7)
    return weeks


UNSPECIFIED_SOURCE_FILTER = "__unspecified__"


def _source_scope_label(source: str | None) -> str:
    """将内部筛选值转换为用户可读的来源范围，禁止把筛选代码带进导出。"""
    if not source:
        return "全部来源"
    if source == UNSPECIFIED_SOURCE_FILTER:
        return "来源：未指定来源"
    return f"来源：{source}"


def _decimal(value: object, field: str) -> Decimal:
    if not isinstance(value, str) or not value.strip():
        raise Stage3ValidationError(f"{field} 必须是十进制字符串")
    try:
        number = Decimal(value.strip())
    except InvalidOperation as exc:
        raise Stage3ValidationError(f"{field} 不是合法十进制数：{value!r}") from exc
    if not number.is_finite():
        raise Stage3ValidationError(f"{field} 必须是有限数")
    return number


def _money(value: Decimal) -> str:
    return format(value.quantize(_MONEY_QUANT, rounding=ROUND_HALF_UP), "f")


def _parse_money(value: object, field: str, *, allow_zero: bool = False) -> Decimal:
    number = _decimal(value, field)
    if number < 0 or (number == 0 and not allow_zero):
        raise Stage3ValidationError(f"{field} 必须大于 0" if not allow_zero else f"{field} 不能为负数")
    quantized = number.quantize(_MONEY_QUANT, rounding=ROUND_HALF_UP)
    if quantized != number:
        raise Stage3ValidationError(f"{field} 最多保留两位小数（到分）")
    return quantized


def _qty_text(value: Decimal | None) -> str | None:
    if value is None:
        return None
    text = format(value, "f")
    if "." in text:
        text = text.rstrip("0").rstrip(".")
    return "0" if text in ("", "-0", "+0") else text


def _canonical_json(value: Any) -> str:
    return json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"))


def _sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _clean_text(value: object, field: str, *, required: bool = False, max_len: int = 500) -> str:
    if value is None:
        if required:
            raise Stage3ValidationError(f"{field} 不能为空")
        return ""
    if not isinstance(value, str):
        raise Stage3ValidationError(f"{field} 必须是字符串")
    text = value.strip()
    if required and not text:
        raise Stage3ValidationError(f"{field} 不能为空")
    if len(text) > max_len:
        raise Stage3ValidationError(f"{field} 长度不能超过 {max_len} 个字符")
    return text


def _order_no(value: object) -> str:
    if not isinstance(value, str) or _ORDER_NO_PATTERN.fullmatch(value.strip()) is None:
        raise Stage3ValidationError("order_no 只能包含 1 至 128 位英文字母、数字、短横线、下划线")
    return value.strip()


_DECIMAL_TEXT_PATTERN = re.compile(r"^[0-9]+(?:\.[0-9]+)?$")


def _normalize_line_value(value: object, field: str, *, allow_zero: bool) -> str:
    """更正单价/数量：只接受十进制字符串（拒绝浮点数、负数、NaN 与过深小数）。"""
    if not isinstance(value, str):
        raise Stage3ValidationError(f"{field} 必须是十进制字符串（不能使用数字类型或浮点数）")
    text = value.strip()
    if _DECIMAL_TEXT_PATTERN.fullmatch(text) is None:
        raise Stage3ValidationError(f"{field} 必须是非负十进制字符串，例如 \"28.50\"：{value!r}")
    if len(text) > 30:
        raise Stage3ValidationError(f"{field} 长度不能超过 30 个字符")
    try:
        number = Decimal(text)
    except InvalidOperation as exc:
        raise Stage3ValidationError(f"{field} 不是合法十进制数：{value!r}") from exc
    if not number.is_finite():
        raise Stage3ValidationError(f"{field} 必须是有限数")
    if number < 0 or (number == 0 and not allow_zero):
        raise Stage3ValidationError(f"{field} 必须大于 0：{value!r}")
    exponent = number.as_tuple().exponent
    if isinstance(exponent, int) and exponent < -6:
        raise Stage3ValidationError(f"{field} 最多保留 6 位小数：{value!r}")
    return _qty_text(number) or "0"


def _normalize_correction_purchased_at(value: object, field: str = "changes.purchased_at") -> str:
    """校验采购时间更正：必须是带时区的 ISO 时间，且不得晚于当前时刻。"""
    if not isinstance(value, str) or not value.strip():
        raise Stage3ValidationError(f"{field} 必须是带时区的 ISO 8601 采购时间字符串")
    text = value.strip()
    if len(text) > 40:
        raise Stage3ValidationError(f"{field} 长度不能超过 40 个字符")
    try:
        dt = _parse_dt(text)
    except (TypeError, ValueError) as exc:
        raise Stage3ValidationError(f"{field} 不是合法的带时区 ISO 8601 时间：{value!r}") from exc
    if dt > _utcnow() + timedelta(seconds=5):
        raise Stage3ValidationError("采购时间更正不能选择未来时间")
    return _iso(dt) or text


def _line_numbers_from_items(items: list[dict[str, Any]]) -> set[int]:
    """读取订单当前稳定商品行号；旧数据缺少 line_no 时按顺序位置兼容。"""
    result: set[int] = set()
    for index, item in enumerate(items, start=1):
        raw_line_no = item.get("line_no")
        if isinstance(raw_line_no, int) and not isinstance(raw_line_no, bool) and raw_line_no >= 1:
            result.add(raw_line_no)
        else:
            result.add(index)
    return result


def _parse_line_changes(
    raw_lines: object,
    valid_line_nos: set[int] | list[int] | tuple[int, ...],
    field: str = "changes.lines",
) -> list[dict[str, Any]]:
    """校验并规范化逐行更正（仅允许 qty 与 price；不允许改单位、品名、金额或复称照片）。"""
    valid_set = {int(value) for value in valid_line_nos}
    max_line_no = max(valid_set, default=0)
    if not isinstance(raw_lines, list) or not raw_lines:
        raise Stage3ValidationError(f"{field} 必须是非空数组，至少包含一行更正")
    if len(raw_lines) > 50:
        raise Stage3ValidationError(f"{field} 一次最多更正 50 行")
    parsed: list[dict[str, Any]] = []
    seen: set[int] = set()
    for index, raw in enumerate(raw_lines, start=1):
        prefix = f"{field} 第 {index} 项"
        if not isinstance(raw, dict):
            raise Stage3ValidationError(f"{prefix} 必须是包含 line_no、qty 或 price 的对象")
        extra = set(raw) - {"line_no", "qty", "price"}
        if extra:
            raise Stage3ValidationError(
                f"{prefix} 含不支持字段 {'、'.join(sorted(extra))}；更正申请只允许修改采购数量 qty 与单价 price，"
                "不得覆盖品名、单位、金额、复称或照片"
            )
        line_no = raw.get("line_no")
        if isinstance(line_no, bool) or not isinstance(line_no, int) or line_no < 1:
            raise Stage3ValidationError(f"{prefix} 的 line_no 必须是大于等于 1 的整数")
        if line_no > max_line_no or line_no not in valid_set:
            raise Stage3ValidationError(
                f"{prefix} 的 line_no={line_no} 不是该采购单当前有效的商品行号"
                f"（有效行号：{'、'.join(str(n) for n in sorted(valid_set))}）"
            )
        if line_no in seen:
            raise Stage3ValidationError(f"{prefix} 的 line_no={line_no} 重复；每行只能出现一次")
        seen.add(line_no)
        item: dict[str, Any] = {"line_no": line_no}
        if "qty" in raw and raw.get("qty") is not None:
            item["qty"] = _normalize_line_value(raw.get("qty"), f"{prefix} 的 qty", allow_zero=False)
        if "price" in raw and raw.get("price") is not None:
            item["price"] = _normalize_line_value(raw.get("price"), f"{prefix} 的 price", allow_zero=True)
        if "qty" not in item and "price" not in item:
            raise Stage3ValidationError(f"{prefix} 至少提供 qty 或 price 之一")
        parsed.append(item)
    parsed.sort(key=lambda item: item["line_no"])
    return parsed


def _loads(text: str | None) -> Any:
    try:
        return json.loads(text or "{}")
    except (TypeError, ValueError):
        return {}


class Stage3Service:
    """第三阶段业务服务，复用已验收的第二阶段 R1 工程。"""

    def __init__(
        self,
        store: PurchaseStore,
        reweigh_store: Any,
        evidence: Any | None,
        auth: Any | None,
        *,
        data_dir: str | Path | None = None,
    ) -> None:
        self.store = store
        self.reweigh_store = reweigh_store
        self.evidence = evidence
        self.auth = auth
        self._sf = sessionmaker(bind=store.engine, expire_on_commit=False)
        self.data_dir = Path(data_dir).resolve() if data_dir else None
        self._locks_guard = threading.Lock()
        self._locks: dict[str, threading.RLock] = {}
        self._close_lock = threading.RLock()
        # 全订单写操作与封账提交共用的互斥门：封账校验与快照写入必须原子，
        # 同时把作废与退款/报销等竞争写操作串行化，避免跨锁死锁与半写入。
        self._mutation_lock = threading.RLock()

    # ---------- 初始化与锁 ----------
    def create_tables(self) -> None:
        Stage3Base.metadata.create_all(self.store.engine)
        if self.data_dir is not None:
            (self.data_dir / "closings").mkdir(parents=True, exist_ok=True)

    def _lock_for(self, key: str) -> threading.RLock:
        with self._locks_guard:
            lock = self._locks.get(key)
            if lock is None:
                lock = threading.RLock()
                self._locks[key] = lock
            return lock

    # ---------- 基础读取 ----------
    def _load_order(self, order_no: str) -> dict[str, Any]:
        key = _order_no(order_no)
        detail = self.store.get_order(key)
        if detail is None:
            raise Stage3NotFoundError(f"采购单不存在：{key}")
        return detail

    def _photos_for(self, order_no: str) -> list[dict[str, Any]]:
        if self.evidence is None:
            return []
        photos = []
        for item in self.evidence.list_photos(order_no):
            base = f"/api/v1/orders/{order_no}/photos/{item['photo_id']}"
            photos.append(
                {
                    **item,
                    "original_url": item.get("final_url") or f"{base}/original",
                    "watermarked_url": item.get("final_url") or f"{base}/watermarked",
                }
            )
        return photos

    def _event_dict(self, row: ReviewEvent) -> dict[str, Any]:
        details = _loads(row.details_json)
        return {
            "id": row.id,
            "event_id": row.event_id,
            "order_no": row.order_no,
            "version": row.version,
            "action": row.action,
            "action_label": ACTION_LABELS.get(row.action, row.action),
            "actor": row.actor,
            "role": row.role,
            "note": row.note,
            "reason": row.reason,
            "basis": row.basis,
            "review_method": row.review_method,
            "review_method_label": REVIEW_METHOD_LABELS.get(row.review_method or "self_report"),
            "content_fingerprint": row.content_fingerprint,
            "details": details if isinstance(details, dict) else {},
            "created_at": _iso(row.created_at),
            "created_at_beijing": _beijing_iso(row.created_at) if row.created_at else None,
        }

    def _review_events(self, order_no: str) -> list[ReviewEvent]:
        with self._sf() as session:
            return list(
                session.scalars(
                    select(ReviewEvent)
                    .where(ReviewEvent.order_no == order_no)
                    .order_by(ReviewEvent.version.asc(), ReviewEvent.id.asc())
                ).all()
            )

    def _conflict_cases_for(self, order_no: str) -> list[dict[str, Any]]:
        with self._sf() as session:
            rows = session.scalars(
                select(ResolutionCase)
                .where(
                    ResolutionCase.order_no == order_no,
                    ResolutionCase.case_type == "conflict",
                )
                .order_by(ResolutionCase.created_at.asc(), ResolutionCase.case_id.asc())
            ).all()
            return [self._case_dict(row) for row in rows]

    # ---------- 批量预取（消除聚合链路逐单 N+1） ----------
    @staticmethod
    def _batch_keys(order_nos: Iterable[str]) -> list[str]:
        return [n for n in dict.fromkeys(n.strip() for n in order_nos if isinstance(n, str) and n.strip())]

    def _batch_events(self, order_nos: list[str]) -> dict[str, list[ReviewEvent]]:
        if not order_nos:
            return {}
        with self._sf() as session:
            rows = session.scalars(
                select(ReviewEvent)
                .where(ReviewEvent.order_no.in_(order_nos))
                .order_by(
                    ReviewEvent.order_no.asc(),
                    ReviewEvent.version.asc(),
                    ReviewEvent.id.asc(),
                )
            ).all()
        grouped: dict[str, list[ReviewEvent]] = {}
        for row in rows:
            grouped.setdefault(row.order_no, []).append(row)
        return grouped

    def _batch_ledger(self, order_nos: list[str]) -> dict[str, list[FinanceEntry]]:
        if not order_nos:
            return {}
        with self._sf() as session:
            rows = session.scalars(
                select(FinanceEntry)
                .where(FinanceEntry.order_no.in_(order_nos))
                .order_by(
                    FinanceEntry.order_no.asc(),
                    FinanceEntry.entry_date.asc(),
                    FinanceEntry.created_at.asc(),
                    FinanceEntry.id.asc(),
                )
            ).all()
        grouped: dict[str, list[FinanceEntry]] = {}
        for row in rows:
            grouped.setdefault(row.order_no, []).append(row)
        return grouped

    def _batch_conflict_cases(self, order_nos: list[str]) -> dict[str, list[dict[str, Any]]]:
        if not order_nos:
            return {}
        with self._sf() as session:
            rows = session.scalars(
                select(ResolutionCase)
                .where(
                    ResolutionCase.order_no.in_(order_nos),
                    ResolutionCase.case_type == "conflict",
                )
                .order_by(
                    ResolutionCase.order_no.asc(),
                    ResolutionCase.created_at.asc(),
                    ResolutionCase.case_id.asc(),
                )
            ).all()
        grouped: dict[str, list[dict[str, Any]]] = {}
        for row in rows:
            grouped.setdefault(row.order_no, []).append(self._case_dict(row))
        return grouped

    def _batch_legacy_cases(self, order_nos: list[str]) -> dict[str, ResolutionCase]:
        if not order_nos:
            return {}
        prefix = "LEGACY:"
        with self._sf() as session:
            rows = session.scalars(
                select(ResolutionCase).where(
                    ResolutionCase.case_id.in_([f"{prefix}{n}" for n in order_nos])
                )
            ).all()
        return {row.case_id[len(prefix):]: row for row in rows}

    def _single_order_cache(self, order_no: str) -> dict[str, Any]:
        owner = self._owner_username(order_no)
        return {
            "reweigh": self.reweigh_store.get_reweighs(order_no) if self.reweigh_store is not None else None,
            "photos": self._photos_for(order_no),
            "events": self._review_events(order_no),
            "ledger_rows": self._ledger_rows(order_no),
            "legacy_case": self._legacy_case_row(order_no),
            "conflict_cases": self._conflict_cases_for(order_no),
            "owner": owner,
            "display_name": self._display_name(owner),
        }

    def _batch_caches(self, order_nos: list[str]) -> dict[str, dict[str, Any]]:
        """按单号批量预取归属/复称/照片/复核事件/流水/冲突事项，返回 {order_no: 缓存}。"""
        keys = self._batch_keys(order_nos)
        owners: dict[str, str] = {}
        if self.auth is not None:
            owners = self.auth.get_order_owners(keys)
        photos_map: dict[str, list[dict[str, Any]]] = {}
        if self.evidence is not None:
            photos_map = self.evidence.list_photos_for_orders(keys)
            for no, items in photos_map.items():
                photos_map[no] = [
                    {
                        **item,
                        "original_url": item.get("final_url") or f"/api/v1/orders/{no}/photos/{item['photo_id']}/original",
                        "watermarked_url": item.get("final_url") or f"/api/v1/orders/{no}/photos/{item['photo_id']}/watermarked",
                    }
                    for item in items
                ]
        reweigh_map: dict[str, dict[str, Any]] = {}
        if self.reweigh_store is not None:
            reweigh_map = self.reweigh_store.get_reweighs_for_orders(keys)
        events_map = self._batch_events(keys)
        ledger_map = self._batch_ledger(keys)
        cases_map = self._batch_conflict_cases(keys)
        legacy_map = self._batch_legacy_cases(keys)
        owners_distinct = {owner for owner in owners.values() if owner}
        user_names: dict[str, str] = {}
        if self.auth is not None:
            for username in owners_distinct:
                user = self.auth.get_user(username)
                user_names[username] = (user.get("display_name") or username) if user else username
        caches: dict[str, dict[str, Any]] = {}
        for no in keys:
            owner = owners.get(no)
            caches[no] = {
                "reweigh": reweigh_map.get(no),
                "photos": photos_map.get(no, []),
                "events": events_map.get(no, []),
                "ledger_rows": ledger_map.get(no, []),
                "legacy_case": legacy_map.get(no),
                "conflict_cases": cases_map.get(no, []),
                "owner": owner,
                "display_name": user_names.get(owner) if owner else self._display_name(None),
            }
        return caches

    @staticmethod
    def _case_dict(row: ResolutionCase) -> dict[str, Any]:
        details = _loads(row.details_json)
        return {
            "case_id": row.case_id,
            "case_type": row.case_type,
            "order_no": row.order_no,
            "status": row.status,
            "summary": row.summary,
            "details": details if isinstance(details, dict) else {},
            "created_at": _iso(row.created_at),
            "resolved_at": _iso(row.resolved_at),
            "resolved_by": row.resolved_by,
            "resolution_action": row.resolution_action,
            "resolution_reason": row.resolution_reason,
            "resolution_basis": row.resolution_basis,
        }

    # ---------- 复核状态与内容指纹 ----------
    def _content_fingerprint(
        self,
        order_detail: dict[str, Any],
        reweigh_detail: dict[str, Any],
        photos: list[dict[str, Any]],
        events: list[ReviewEvent],
    ) -> str:
        photo_part = [
            {
                "photo_id": p.get("photo_id"),
                "category": p.get("category"),
                "line_no": p.get("line_no"),
                "reweigh_version": p.get("reweigh_version"),
                "source": p.get("source"),
                "taken_at": p.get("taken_at"),
                "server_received_at": p.get("server_received_at"),
                "original_sha256": p.get("original_sha256"),
                "watermarked_sha256": p.get("watermarked_sha256"),
            }
            for p in sorted(photos, key=lambda x: str(x.get("photo_id")))
        ]
        reweigh_part = []
        for line in reweigh_detail.get("items", []):
            reweigh_part.append(
                {
                    "line_no": line.get("line_no"),
                    "history": [
                        {
                            "event_id": e.get("event_id"),
                            "version": e.get("version"),
                            "received": e.get("received"),
                            "received_unit": e.get("received_unit"),
                            "weighed_at": e.get("weighed_at"),
                            "server_received_at": e.get("server_received_at"),
                            "reason": e.get("reason"),
                            "operator": e.get("operator"),
                        }
                        for e in line.get("history", [])
                    ],
                }
            )
        change_part = [
            {
                "version": row.version,
                "action": row.action,
                "details": _loads(row.details_json),
            }
            for row in events
            if row.action in {"admin_correction", "admin_void"}
        ]
        payload = {
            "order_no": order_detail.get("order_no"),
            "server_received_at": order_detail.get("server_received_at"),
            "order": {
                "items": order_detail.get("items"),
                "paid": order_detail.get("paid"),
                "refund": order_detail.get("refund"),
                "reimbursed": order_detail.get("reimbursed"),
                "merchant": order_detail.get("merchant"),
                "difference_reason": order_detail.get("difference_reason"),
            },
            "reweighs": reweigh_part,
            "photos": photo_part,
            "changes": change_part,
        }
        return _sha256_text(_canonical_json(payload))

    def _effective_order(self, order_detail: dict[str, Any], events: list[ReviewEvent]) -> dict[str, Any]:
        """按管理员复核通过的更正版本计算有效单据；原单字段、复称历史与流水始终保留。

        仅 admin_correction 可改变有效值：
        - 说明类字段 merchant / difference_reason / payment_method / receipt_status 追加覆盖；
        - changes.lines 可更正逐行采购数量 qty 与单价 price，并重新计算逐行小计与整单应计；
        - 不可更改品名、单位、实付、退款、报销或任何历史记录。
        """
        effective = json.loads(json.dumps(order_detail, ensure_ascii=False))
        raw_items = effective.get("items") or []
        items: list[dict[str, Any]] = []
        item_by_no: dict[int, dict[str, Any]] = {}
        used_line_nos: set[int] = set()
        for index, raw in enumerate(raw_items, start=1):
            item = dict(raw)
            candidate = raw.get("line_no")
            if (
                isinstance(candidate, int)
                and not isinstance(candidate, bool)
                and candidate >= 1
                and candidate not in used_line_nos
            ):
                stable_line_no = candidate
            else:
                fallback = index
                while fallback in used_line_nos:
                    fallback += 1
                stable_line_no = fallback
            used_line_nos.add(stable_line_no)
            item["line_no"] = stable_line_no
            item["original_qty"] = str(raw.get("qty", ""))
            item["original_price"] = str(raw.get("price", ""))
            item["corrected_qty"] = False
            item["corrected_price"] = False
            items.append(item)
            item_by_no[stable_line_no] = item
        effective["items"] = items
        effective["line_numbers"] = sorted(used_line_nos)
        applied_versions: list[dict[str, Any]] = []
        for row in events:
            if row.action != "admin_correction":
                continue
            details = _loads(row.details_json)
            changes = details.get("changes") if isinstance(details, dict) else None
            if not isinstance(changes, dict):
                continue
            touched = False
            applied_lines: list[dict[str, Any]] = []
            applied_time_change: dict[str, str] | None = None
            for key, value in changes.items():
                if key in ORDER_CORRECTION_FIELDS and isinstance(value, str):
                    if key == "purchased_at":
                        try:
                            normalized_time = _normalize_correction_purchased_at(value, "changes.purchased_at")
                        except Stage3ValidationError:
                            continue
                        before_time = str(effective.get("purchased_at", ""))
                        if normalized_time == before_time:
                            continue
                        effective["purchased_at"] = normalized_time
                        applied_time_change = {"before": before_time, "after": normalized_time}
                    else:
                        effective[key] = value
                    touched = True
            lines = changes.get("lines")
            if isinstance(lines, list):
                for change in lines:
                    if not isinstance(change, dict):
                        continue
                    line_no = change.get("line_no")
                    if (
                        isinstance(line_no, bool)
                        or not isinstance(line_no, int)
                        or line_no not in item_by_no
                    ):
                        continue
                    item = item_by_no[line_no]
                    try:
                        if "qty" in change:
                            before_qty = str(item.get("qty", ""))
                            qty_text = _normalize_line_value(change["qty"], "qty", allow_zero=False)
                            item["qty"] = qty_text
                            item["corrected_qty"] = qty_text != item["original_qty"]
                            applied_lines.append(
                                {
                                    "line_no": line_no,
                                    "field": "qty",
                                    "before": before_qty,
                                    "after": qty_text,
                                    "qty": qty_text,
                                }
                            )
                            touched = True
                        if "price" in change:
                            before_price = str(item.get("price", ""))
                            price_text = _normalize_line_value(change["price"], "price", allow_zero=True)
                            item["price"] = price_text
                            item["corrected_price"] = price_text != item["original_price"]
                            applied_lines.append(
                                {
                                    "line_no": line_no,
                                    "field": "price",
                                    "before": before_price,
                                    "after": price_text,
                                    "price": price_text,
                                }
                            )
                            touched = True
                    except Stage3ValidationError:
                        # 历史脏数据不应使整单聚合失败：跳过无法应用的行级更正。
                        continue
            if touched:
                applied_versions.append(
                    {
                        "version": row.version,
                        "event_id": row.event_id,
                        "actor": row.actor,
                        "reason": row.reason,
                        "basis": row.basis,
                        "note": row.note,
                        "created_at": _iso(row.created_at),
                        "created_at_beijing": _beijing_iso(row.created_at) if row.created_at else None,
                        "request_event_id": details.get("request_event_id"),
                        "lines": applied_lines,
                        "purchased_at": applied_time_change,
                    }
                )
        effective_items = effective["items"]
        try:
            recalculated = purchase_calculate(
                [
                    {
                        "name": item.get("name", ""),
                        "qty": str(item.get("qty", "")),
                        "unit": item.get("unit", ""),
                        "price": str(item.get("price", "")),
                    }
                    for item in effective_items
                ],
                str(effective.get("paid", "0")),
                refund=str(effective.get("refund", "0")),
                reimbursed=str(effective.get("reimbursed", "0")),
            )
        except PurchaseValidationError:
            recalculated = None
        if recalculated is not None:
            for item, calc in zip(effective_items, recalculated["items"]):
                item["qty"] = calc["qty"]
                item["price"] = calc["price"]
                item["subtotal"] = calc["subtotal"]
                item["corrected_qty"] = calc["qty"] != item["original_qty"]
                item["corrected_price"] = calc["price"] != item["original_price"]
            effective["subtotal_total"] = recalculated["subtotal_total"]
        effective["original_subtotal_total"] = order_detail.get("subtotal_total")
        effective["original_purchased_at"] = order_detail.get("purchased_at")
        effective["purchased_at_changed"] = effective.get("purchased_at") != order_detail.get("purchased_at")
        effective["correction_versions"] = applied_versions
        effective["has_line_correction"] = any(
            item.get("corrected_qty") or item.get("corrected_price") for item in effective_items
        )
        effective["effective_version"] = max((v["version"] for v in applied_versions), default=0)
        effective["effective_version_label"] = (
            f"更正生效版本（复核事件第 {effective['effective_version']} 版）"
            if applied_versions
            else "原单生效（尚未有更正版本）"
        )
        effective["latest_correction"] = applied_versions[-1] if applied_versions else None
        return effective

    def _effective_reweigh(
        self,
        effective_order: dict[str, Any],
        reweigh_detail: dict[str, Any],
    ) -> dict[str, Any]:
        """数量更正后，按更正后的采购数量重新比较最新复称，避免短收/多收状态沿用旧数量。"""
        effective_items = effective_order.get("items", [])
        has_line_change = any(
            item.get("corrected_qty") or item.get("corrected_price") for item in effective_items
        )
        merged = json.loads(json.dumps(reweigh_detail, ensure_ascii=False))
        merged_items = merged.get("items", [])
        if not has_line_change:
            return merged
        line_by_no = {line.get("line_no"): line for line in merged_items}
        if any(item.get("line_no") not in line_by_no for item in effective_items):
            return merged
        if len(effective_items) != len(merged_items):
            return merged
        calc_items: list[dict[str, Any]] = []
        for item in effective_items:
            line = line_by_no[item.get("line_no")]
            raw: dict[str, Any] = {
                "name": item.get("name", ""),
                "qty": str(item.get("qty", "")),
                "unit": item.get("unit", ""),
                "price": str(item.get("price", "")),
            }
            if line.get("current_received") is not None and line.get("current_received_unit"):
                raw["received"] = str(line.get("current_received"))
                raw["received_unit"] = line.get("current_received_unit")
            calc_items.append(raw)
        try:
            recalculated = purchase_calculate(calc_items, "0")
        except PurchaseValidationError:
            return merged
        for item, calc in zip(effective_items, recalculated["items"]):
            line = line_by_no[item.get("line_no")]
            line["original_qty"] = line.get("qty")
            line["original_price"] = line.get("price")
            line["qty"] = item.get("qty")
            line["price"] = item.get("price")
            line["subtotal"] = calc["subtotal"]
            line["received_in_purchase_unit"] = calc["received_in_purchase_unit"]
            line["difference"] = calc["difference"]
            line["difference_unit"] = calc["difference_unit"]
            line["status"] = calc["status"]
            line["status_label"] = calc["status_label"]
            line["difference_reason"] = calc["difference_reason"]
            line["qty_corrected"] = bool(item.get("corrected_qty") or item.get("corrected_price"))
        return merged

    @staticmethod
    def _correction_requests(events: list[ReviewEvent]) -> list[dict[str, Any]]:
        """整理采购人更正申请及其管理员复核结论（待复核 / 已通过 / 已驳回）。"""
        decisions: dict[str, tuple[str, ReviewEvent]] = {}
        for row in events:
            if row.action not in {"admin_correction", "admin_correction_reject"}:
                continue
            details = _loads(row.details_json)
            request_id = details.get("request_event_id") if isinstance(details, dict) else None
            if isinstance(request_id, str) and request_id:
                decisions[request_id] = (
                    "approved" if row.action == "admin_correction" else "rejected",
                    row,
                )
        requests: list[dict[str, Any]] = []
        for row in events:
            if row.action != "purchaser_correction_request":
                continue
            details = _loads(row.details_json)
            changes = details.get("changes") if isinstance(details, dict) else {}
            status = "pending"
            decision_row: ReviewEvent | None = None
            if row.event_id in decisions:
                status, decision_row = decisions[row.event_id]
            status_label = {
                "pending": "待管理员复核",
                "approved": "管理员已复核通过并追加更正版本",
                "rejected": "管理员已驳回更正申请",
            }[status]
            requests.append(
                {
                    "event_id": row.event_id,
                    "version": row.version,
                    "actor": row.actor,
                    "reason": row.reason,
                    "basis": row.basis,
                    "note": row.note,
                    "created_at": _iso(row.created_at),
                    "created_at_beijing": _beijing_iso(row.created_at) if row.created_at else None,
                    "changes": changes,
                    "diff": details.get("diff") if isinstance(details, dict) else None,
                    "snapshot": details.get("snapshot") if isinstance(details, dict) else None,
                    "status": status,
                    "status_label": status_label,
                    "decision_event_id": decision_row.event_id if decision_row is not None else None,
                    "decision_version": decision_row.version if decision_row is not None else None,
                    "decided_by": decision_row.actor if decision_row is not None else None,
                    "decision_reason": decision_row.reason if decision_row is not None else "",
                    "decision_basis": decision_row.basis if decision_row is not None else "",
                    "decided_at": _iso(decision_row.created_at) if decision_row is not None else None,
                    "decided_at_beijing": (
                        _beijing_iso(decision_row.created_at)
                        if decision_row is not None and decision_row.created_at
                        else None
                    ),
                }
            )
        return requests

    @staticmethod
    def _voided(events: list[ReviewEvent]) -> bool:
        return any(row.action == "admin_void" for row in events)

    def _review_state_from(
        self,
        order_detail: dict[str, Any],
        reweigh_detail: dict[str, Any],
        photos: list[dict[str, Any]],
        events: list[ReviewEvent],
    ) -> dict[str, Any]:
        fingerprint = self._content_fingerprint(order_detail, reweigh_detail, photos, events)
        workflow = [
            row
            for row in events
            if row.action in {"return_for_supplement", "purchaser_response", "admin_accept"}
        ]
        latest = workflow[-1] if workflow else None
        latest_accept = next(
            (row for row in reversed(workflow) if row.action == "admin_accept"), None
        )
        if latest is None:
            status = "pending_review"
            label = "未核对（采购人自报）"
            method = "self_report"
        elif latest.action == "return_for_supplement":
            status = "returned"
            label = "管理员已退回补证，等待采购人回应"
            method = "self_report"
        elif latest.action == "purchaser_response":
            status = "responded"
            label = "采购人已回应/补件，等待管理员复核"
            method = "self_report"
        elif latest.action == "admin_accept":
            method = latest.review_method or "document_check"
            if latest.content_fingerprint == fingerprint:
                status = "reviewed"
                label = f"已复核（{REVIEW_METHOD_LABELS.get(method, method)}）"
            else:
                status = "needs_rereview"
                label = "已核对内容有变化，需重新核对"
        else:
            status = "pending_review"
            label = "未核对（采购人自报）"
            method = "self_report"
        correction_requests = self._correction_requests(events)
        pending_correction = next(
            (item for item in reversed(correction_requests) if item["status"] == "pending"),
            None,
        )
        approved_requests = [item for item in correction_requests if item["status"] == "approved"]
        rejected_requests = [item for item in correction_requests if item["status"] == "rejected"]
        latest_approved = approved_requests[-1] if approved_requests else None
        latest_rejected = rejected_requests[-1] if rejected_requests else None
        if pending_correction is not None:
            correction_status = "pending"
            correction_status_label = "更正申请待管理员复核（原值仍有效，未改数）"
        elif latest_approved is not None and (
            latest_rejected is None
            or (latest_approved.get("decision_version") or 0)
            > (latest_rejected.get("decision_version") or 0)
        ):
            correction_status = "approved"
            correction_status_label = "更正已通过并生效（保留原单与历史）"
        elif latest_rejected is not None:
            correction_status = "rejected"
            correction_status_label = "最近一次更正申请已驳回（按当前生效值核对）"
        else:
            correction_status = "none"
            correction_status_label = "无更正申请（原单值）"
        effective = self._effective_order(order_detail, events)
        effective_reweigh = self._effective_reweigh(effective, reweigh_detail)
        purchased_at = effective.get("purchased_at")
        week_start = None
        week_end = None
        if isinstance(purchased_at, str) and purchased_at:
            try:
                day = self._parse_beijing_dt(purchased_at).date()
                week_day = _week_start_of(day)
                week_start = week_day.isoformat()
                week_end = (week_day + timedelta(days=6)).isoformat()
            except (Stage3ValidationError, ValueError):
                week_start = None
                week_end = None
        return {
            "order_no": order_detail.get("order_no"),
            "status": status,
            "status_label": label,
            "review_method": method,
            "review_method_label": REVIEW_METHOD_LABELS.get(method, method),
            "self_reported_only": status in {"pending_review", "returned", "responded"},
            "needs_rereview": status == "needs_rereview",
            "voided": self._voided(events),
            "content_fingerprint": fingerprint,
            "latest_event": self._event_dict(latest) if latest else None,
            "latest_review": self._event_dict(latest_accept) if latest_accept else None,
            "latest_note": (latest.note or latest.reason) if latest else "",
            "review_history": [self._event_dict(row) for row in events],
            "correction_requests": correction_requests,
            "pending_correction_request": pending_correction,
            "has_pending_correction_request": pending_correction is not None,
            "method_definitions": REVIEW_METHOD_LABELS,
            "content_changed_since_review": bool(
                latest_accept is not None and latest_accept.content_fingerprint != fingerprint
            ),
            # R2：按权限随审核结果返回原单、当前生效版本、审核结论与变更原因；原单字段绝不被覆盖。
            "effective_order": effective,
            "effective_reweighs": effective_reweigh,
            "original_reweighs": reweigh_detail,
            "effective_version": effective.get("effective_version", 0),
            "effective_version_label": effective.get("effective_version_label"),
            "latest_correction": effective.get("latest_correction"),
            "correction_status": correction_status,
            "correction_status_label": correction_status_label,
            "latest_approved_correction": latest_approved,
            "latest_rejected_correction": latest_rejected,
            "week_start": week_start,
            "week_end": week_end,
        }

    def review_state(self, order_no: str) -> dict[str, Any]:
        key = _order_no(order_no)
        detail = self._load_order(key)
        reweigh_detail = self.reweigh_store.get_reweighs(key)
        photos = self._photos_for(key)
        events = self._review_events(key)
        state = self._review_state_from(detail, reweigh_detail, photos, events)
        owner = self._owner_username(key)
        state["owner_username"] = owner
        if owner and state.get("week_start") and state.get("week_end"):
            start = date.fromisoformat(state["week_start"])
            end = date.fromisoformat(state["week_end"])
            confirmation = self.week_confirmation_state(owner, start, end)
            state["weekly_confirmation"] = confirmation
            state["weekly_confirmation_status"] = confirmation.get("status")
            state["weekly_confirmation_label"] = {
                "not_received": "所属周未收到数据",
                "received_unconfirmed": "所属周资料已收到，待采购人确认",
                "confirmed": "所属周已确认",
                "needs_reconfirmation": "所属周数据有新增或更正，需采购人重新确认",
            }.get(confirmation.get("status"), confirmation.get("status"))
        else:
            state["weekly_confirmation"] = None
            state["weekly_confirmation_status"] = "unknown"
            state["weekly_confirmation_label"] = "所属周未知"
        return state

    # ---------- 复核、补证、更正与作废 ----------
    def add_review_event(
        self,
        order_no: str,
        payload: dict[str, Any],
        *,
        actor: str,
        role: str,
        before_commit: Callable[[Any], None] | None = None,
    ) -> dict[str, Any]:
        with self._mutation_lock:
            return self._add_review_event_inner(order_no, payload, actor=actor, role=role, before_commit=before_commit)

    def _add_review_event_inner(
        self,
        order_no: str,
        payload: dict[str, Any],
        *,
        actor: str,
        role: str,
        before_commit: Callable[[Any], None] | None = None,
    ) -> dict[str, Any]:
        key = _order_no(order_no)
        event_id = _clean_text(payload.get("event_id"), "event_id", required=True, max_len=160)
        action = _clean_text(payload.get("action"), "action", required=True, max_len=40)
        allowed_admin = {
            "return_for_supplement",
            "admin_accept",
            "admin_correction",
            "admin_correction_reject",
            "admin_void",
        }
        allowed_purchaser = {"purchaser_response", "purchaser_correction_request"}
        if role == "purchaser":
            if action not in allowed_purchaser:
                raise Stage3ValidationError("采购人只能提交回应/补件说明或采购数量、单价、采购时间更正申请")
        elif role == "admin":
            if action not in allowed_admin:
                raise Stage3ValidationError("管理员不支持的复核动作")
        else:
            raise Stage3ValidationError("当前角色无权提交复核事件")

        note = _clean_text(payload.get("note"), "note", required=False, max_len=2000)
        reason = _clean_text(payload.get("reason"), "reason", required=False, max_len=1000)
        basis = _clean_text(payload.get("basis"), "basis", required=False, max_len=1000)
        review_method = _clean_text(payload.get("review_method"), "review_method", required=False, max_len=30)

        metadata_changes: dict[str, str] = {}
        raw_line_changes: list[Any] | None = None
        request_event_id: str | None = None
        input_hash: str | None = None

        if action == "purchaser_response":
            if not (note or reason):
                raise Stage3ValidationError("采购人回应/补件说明不能为空")
            if not note:
                note = reason
        elif action == "purchaser_correction_request":
            if not reason:
                raise Stage3ValidationError("更正申请必须填写原因 reason（说明采购数量、单价或采购时间为何误录）")
            if not basis:
                basis = "采购人发现采购数量、单价或采购时间误录，申请更正（原账图与历史保留）"
            raw_changes = payload.get("changes")
            allowed_request_keys = {"lines", "purchased_at"}
            if (
                not isinstance(raw_changes, dict)
                or not raw_changes
                or not set(raw_changes).issubset(allowed_request_keys)
            ):
                raise Stage3ValidationError(
                    "采购人更正申请只允许提交 changes.lines（逐行更正采购数量 qty 与单价 price）"
                    "或 changes.purchased_at（采购时间），不得修改金额、复称、照片或其它字段"
                )
            if "lines" in raw_changes:
                raw_line_changes = raw_changes.get("lines")
                if not isinstance(raw_line_changes, list) or not raw_line_changes:
                    raise Stage3ValidationError("更正申请必须提供非空的 changes.lines")
            if "purchased_at" in raw_changes:
                metadata_changes["purchased_at"] = _normalize_correction_purchased_at(
                    raw_changes.get("purchased_at"), "changes.purchased_at"
                )
        elif action == "return_for_supplement":
            if not note:
                raise Stage3ValidationError("退回补证必须填写问题说明 note")
            if not basis:
                basis = "管理员退回补证"
        elif action == "admin_accept":
            if review_method not in {"document_check", "onsite_check"}:
                raise Stage3ValidationError("复核方式只能是资料核对(document_check)或本人现场抽查(onsite_check)")
            if not basis:
                raise Stage3ValidationError("复核通过必须填写依据 basis")
        elif action == "admin_correction":
            if not reason or not basis:
                raise Stage3ValidationError("采购信息更正必须填写原因 reason 和依据 basis")
            raw_request_id = payload.get("request_event_id")
            if raw_request_id is not None and not isinstance(raw_request_id, str):
                raise Stage3ValidationError("request_event_id 必须是字符串")
            request_event_id = raw_request_id.strip() if isinstance(raw_request_id, str) and raw_request_id.strip() else None
            raw_changes = payload.get("changes")
            if request_event_id is not None:
                if raw_changes not in (None, {}):
                    raise Stage3ValidationError(
                        "复核采购人更正申请时沿用申请中的 changes，不能另外填写 changes；"
                        "如需直接更正请不传 request_event_id"
                    )
            else:
                if not isinstance(raw_changes, dict) or not raw_changes:
                    raise Stage3ValidationError(
                        "采购信息更正必须提供非空 changes（说明字段、采购时间或 changes.lines 逐行更正数量/单价）"
                    )
                for field_name, field_value in raw_changes.items():
                    if field_name == "lines":
                        raw_line_changes = field_value
                        continue
                    if field_name not in ORDER_CORRECTION_FIELDS:
                        raise Stage3ValidationError(
                            "changes 仅允许说明字段 merchant、difference_reason、payment_method、receipt_status、"
                            "purchased_at（采购时间）或逐行更正 lines（只含 line_no、qty、price）；"
                            "原始金额、品名、单位、原始复称与照片不得覆盖"
                        )
                    if field_name == "purchased_at":
                        metadata_changes[field_name] = _normalize_correction_purchased_at(
                            field_value, "changes.purchased_at"
                        )
                        continue
                    if not isinstance(field_value, str):
                        raise Stage3ValidationError(f"changes.{field_name} 必须是字符串")
                    if len(field_value.strip()) > ORDER_CORRECTION_FIELDS[field_name]:
                        raise Stage3ValidationError(f"changes.{field_name} 长度超出限制")
                    metadata_changes[field_name] = field_value.strip()
                if not metadata_changes and raw_line_changes is None:
                    raise Stage3ValidationError("changes 不能只有空字段；请提供说明字段、采购时间或 lines")
        elif action == "admin_correction_reject":
            if not reason or not basis:
                raise Stage3ValidationError("驳回更正申请必须填写原因 reason 和依据 basis")
            raw_request_id = payload.get("request_event_id")
            if not isinstance(raw_request_id, str) or not raw_request_id.strip():
                raise Stage3ValidationError("驳回更正申请必须提供 request_event_id")
            request_event_id = raw_request_id.strip()
            if len(request_event_id) > 160:
                raise Stage3ValidationError("request_event_id 长度不能超过 160 个字符")
        elif action == "admin_void":
            if not reason or not basis:
                raise Stage3ValidationError("作废必须填写原因 reason 和依据 basis")

        with self._lock_for(f"review:{key}"):
            order_detail = self._load_order(key)
            reweigh_detail = self.reweigh_store.get_reweighs(key)
            photos = self._photos_for(key)
            line_numbers = _line_numbers_from_items(order_detail.get("items") or [])
            supplement_items: list[dict[str, Any]] = []
            if action == "return_for_supplement" and payload.get("supplement_items") is not None:
                raw_items = payload.get("supplement_items")
                if not isinstance(raw_items, list) or len(raw_items) > 50:
                    raise Stage3ValidationError("supplement_items 必须是不超过 50 项的列表")
                allowed_categories = {"receipt", "payment", "goods", "scale"}
                seen_targets: set[tuple[Any, str]] = set()
                for index, raw_item in enumerate(raw_items):
                    if not isinstance(raw_item, dict):
                        raise Stage3ValidationError(f"supplement_items[{index}] 必须是对象")
                    category = raw_item.get("category")
                    if category not in allowed_categories:
                        raise Stage3ValidationError(
                            f"supplement_items[{index}].category 只能是 receipt、payment、goods、scale"
                        )
                    raw_no = raw_item.get("line_no")
                    if category in {"goods", "scale"}:
                        if not isinstance(raw_no, int) or isinstance(raw_no, bool) or raw_no not in line_numbers:
                            raise Stage3ValidationError(f"supplement_items[{index}] 的行级补图必须指向本单有效原行号")
                        target_no: int | None = raw_no
                    else:
                        if raw_no is not None:
                            raise Stage3ValidationError(f"supplement_items[{index}] 的整单补票/补付款凭证不得绑定行号")
                        target_no = None
                    target = (target_no, category)
                    if target in seen_targets:
                        raise Stage3ValidationError("supplement_items 不得重复同一目标行和凭证类别")
                    seen_targets.add(target)
                    supplement_items.append({"line_no": target_no, "category": category})
            normalized_lines: list[dict[str, Any]] | None = None
            if raw_line_changes is not None:
                normalized_lines = _parse_line_changes(raw_line_changes, line_numbers)
            normalized_changes: dict[str, Any] = dict(metadata_changes)
            if normalized_lines is not None:
                normalized_changes["lines"] = normalized_lines
            if action in {
                "purchaser_correction_request",
                "admin_correction",
                "admin_correction_reject",
            }:
                semantic = {
                    "action": action,
                    "note": note,
                    "reason": reason,
                    "basis": basis,
                    "request_event_id": request_event_id,
                    "changes": normalized_changes if action != "admin_correction_reject" else None,
                }
                input_hash = _sha256_text(_canonical_json(semantic))
            details: dict[str, Any] = {}
            if action == "admin_correction" and input_hash is not None:
                details = {"changes": normalized_changes, "input_hash": input_hash}
                if request_event_id is not None:
                    details["request_event_id"] = request_event_id
            if action == "return_for_supplement" and supplement_items:
                details["supplement_items"] = supplement_items
            with self._sf() as session:
                existing = session.scalars(
                    select(ReviewEvent).where(ReviewEvent.event_id == event_id)
                ).first()
                if existing is not None:
                    stored_details = _loads(existing.details_json)
                    if isinstance(stored_details, dict) and "input_hash" in stored_details:
                        details_match = stored_details.get("input_hash") == input_hash
                    else:
                        details_match = stored_details == details
                    same = (
                        existing.order_no == key
                        and existing.action == action
                        and existing.note == note
                        and existing.reason == reason
                        and existing.basis == basis
                        and existing.review_method == (review_method if action == "admin_accept" else None)
                        and details_match
                        and existing.actor == actor
                    )
                    if not same:
                        raise Stage3ConflictError("同一 event_id 已存在且内容不同，拒绝覆盖")
                    events = list(
                        session.scalars(
                            select(ReviewEvent)
                            .where(ReviewEvent.order_no == key)
                            .order_by(ReviewEvent.version.asc(), ReviewEvent.id.asc())
                        ).all()
                    )
                    refreshed = self._review_state_from(order_detail, reweigh_detail, photos, events)
                    refreshed["event"] = self._event_dict(existing)
                    refreshed["created"] = False
                    return refreshed

                current_events = list(
                    session.scalars(
                        select(ReviewEvent)
                        .where(ReviewEvent.order_no == key)
                        .order_by(ReviewEvent.version.asc(), ReviewEvent.id.asc())
                    ).all()
                )
                voided_now = self._voided(current_events)
                if action == "admin_void" and voided_now:
                    raise Stage3ConflictError("采购单已作废，不能重复作废；原件与历史记录均已保留")
                if voided_now and action != "admin_void":
                    raise Stage3ConflictError("采购单已作废；原件已保留，不能继续变更、申请更正或复核")

                prior_effective = None
                if action in {"purchaser_correction_request", "admin_correction"}:
                    prior_effective = self._effective_order(order_detail, current_events)
                prior_items_by_no = (
                    {item["line_no"]: item for item in prior_effective["items"]}
                    if prior_effective is not None
                    else {}
                )

                if action == "admin_void":
                    order_refund = _decimal(order_detail.get("refund", "0"), "refund")
                    ledger_rows = self._ledger_rows(key)
                    ledger_refund = sum(
                        (_decimal(row.amount, "amount") for row in ledger_rows if row.entry_type == "refund"),
                        Decimal("0"),
                    )
                    ledger_reimb = sum(
                        (_decimal(row.amount, "amount") for row in ledger_rows if row.entry_type == "reimbursement"),
                        Decimal("0"),
                    )
                    legacy_reported = _decimal(order_detail.get("reimbursed", "0"), "reimbursed")
                    legacy_case = session.get(ResolutionCase, f"LEGACY:{key}")
                    legacy_unresolved = legacy_reported != 0 and legacy_case is None
                    if order_refund != 0 or ledger_refund != 0 or ledger_reimb != 0 or legacy_unresolved:
                        flow_parts: list[str] = []
                        if order_refund != 0:
                            flow_parts.append(f"原单退款 {_money(order_refund)} 元")
                        if ledger_refund != 0:
                            flow_parts.append(f"后续退款 {_money(ledger_refund)} 元")
                        if ledger_reimb != 0:
                            flow_parts.append(f"报销 {_money(ledger_reimb)} 元")
                        if legacy_unresolved:
                            flow_parts.append(f"旧单自报已报销 {_money(legacy_reported)} 元（尚未处理）")
                        raise Stage3ConflictError(
                            "该采购单已有生效的退款或报销流水（"
                            + "、".join(flow_parts)
                            + "），禁止直接作废：作废会让已发生流水退出对账。"
                            "原单与全部流水保持不变；如需更正误录，请走更正申请/管理员更正版本，"
                            "同号或权属争议请走冲突追溯事项，不能以作废覆盖已入账记录。"
                        )

                if action == "purchaser_correction_request":
                    pending = next(
                        (item for item in self._correction_requests(current_events) if item["status"] == "pending"),
                        None,
                    )
                    if pending is not None:
                        raise Stage3ConflictError(
                            f"该采购单已有待管理员复核的更正申请（event_id={pending['event_id']}，第 {pending['version']} 版），"
                            "请等待复核结果，不要重复提交"
                        )
                    assert prior_effective is not None
                    diffs: list[dict[str, Any]] = []
                    snapshot_lines: list[dict[str, Any]] = []
                    if normalized_lines is not None:
                        for change in normalized_lines:
                            line_no = change["line_no"]
                            before_item = prior_items_by_no[line_no]
                            before_qty = str(before_item.get("qty"))
                            before_price = str(before_item.get("price"))
                            if "qty" in change and change["qty"] != before_qty:
                                diffs.append(
                                    {"line_no": line_no, "field": "qty", "before": before_qty, "after": change["qty"]}
                                )
                            if "price" in change and change["price"] != before_price:
                                diffs.append(
                                    {"line_no": line_no, "field": "price", "before": before_price, "after": change["price"]}
                                )
                            snapshot_lines.append(
                                {
                                    "line_no": line_no,
                                    "name": before_item.get("name", ""),
                                    "qty": before_qty,
                                    "unit": before_item.get("unit", ""),
                                    "price": before_price,
                                    "subtotal": before_item.get("subtotal", ""),
                                }
                            )
                    requested_time = metadata_changes.get("purchased_at")
                    if requested_time is not None:
                        before_effective_time = str(prior_effective.get("purchased_at", ""))
                        if _parse_dt(requested_time) != _parse_dt(before_effective_time):
                            diffs.append(
                                {
                                    "line_no": None,
                                    "field": "purchased_at",
                                    "before": _beijing_iso(before_effective_time),
                                    "after": _beijing_iso(requested_time),
                                }
                            )
                    if not diffs:
                        raise Stage3ValidationError("更正内容与当前有效数量、单价、采购时间完全相同，无需提交更正申请")
                    details = {
                        "changes": normalized_changes,
                        "diff": diffs,
                        "snapshot": {
                            "subtotal_total": prior_effective.get("subtotal_total"),
                            "purchased_at_beijing": _beijing_iso(prior_effective.get("purchased_at")),
                            "lines": snapshot_lines,
                        },
                        "request_status": "pending",
                        "input_hash": input_hash,
                    }
                elif action == "admin_correction":
                    assert prior_effective is not None
                    if request_event_id is not None:
                        request_row = next(
                            (
                                row
                                for row in current_events
                                if row.event_id == request_event_id
                                and row.action == "purchaser_correction_request"
                            ),
                            None,
                        )
                        if request_row is None:
                            raise Stage3NotFoundError("request_event_id 对应的采购人更正申请不存在")
                        already_decided = any(
                            row.action in {"admin_correction", "admin_correction_reject"}
                            and _loads(row.details_json).get("request_event_id") == request_event_id
                            for row in current_events
                        )
                        if already_decided:
                            raise Stage3ConflictError("该更正申请已复核（已通过或已驳回），不能重复处理")
                        request_details = _loads(request_row.details_json)
                        request_changes = request_details.get("changes") if isinstance(request_details, dict) else None
                        raw_request_lines = request_changes.get("lines") if isinstance(request_changes, dict) else None
                        approved_lines = (
                            _parse_line_changes(
                                raw_request_lines,
                                _line_numbers_from_items(prior_effective.get("items") or []),
                                field=f"更正申请 {request_event_id} 的 changes.lines",
                            )
                            if raw_request_lines is not None
                            else None
                        )
                        approved_changes: dict[str, Any] = {}
                        if approved_lines is not None:
                            approved_changes["lines"] = approved_lines
                        diffs = []
                        if approved_lines is not None:
                            for change in approved_lines:
                                line_no = change["line_no"]
                                before_item = prior_items_by_no[line_no]
                                before_qty = str(before_item.get("qty"))
                                before_price = str(before_item.get("price"))
                                if "qty" in change and change["qty"] != before_qty:
                                    diffs.append(
                                        {"line_no": line_no, "field": "qty", "before": before_qty, "after": change["qty"]}
                                    )
                                if "price" in change and change["price"] != before_price:
                                    diffs.append(
                                        {
                                            "line_no": line_no,
                                            "field": "price",
                                            "before": before_price,
                                            "after": change["price"],
                                        }
                                    )
                        raw_request_time = (
                            request_changes.get("purchased_at") if isinstance(request_changes, dict) else None
                        )
                        if raw_request_time is not None:
                            approved_time = _normalize_correction_purchased_at(
                                raw_request_time, f"更正申请 {request_event_id} 的 changes.purchased_at"
                            )
                            approved_changes["purchased_at"] = approved_time
                            before_effective_time = str(prior_effective.get("purchased_at", ""))
                            if _parse_dt(approved_time) != _parse_dt(before_effective_time):
                                diffs.append(
                                    {
                                        "line_no": None,
                                        "field": "purchased_at",
                                        "before": _beijing_iso(before_effective_time),
                                        "after": _beijing_iso(approved_time),
                                    }
                                )
                        if not approved_changes:
                            raise Stage3ValidationError("更正申请缺少可复核的 changes")
                        if not diffs:
                            raise Stage3ConflictError(
                                "当前有效数量/单价/采购时间已与更正申请一致，无需重复更正；请驳回该更正申请并说明原因"
                            )
                        normalized_changes = approved_changes
                        details = {
                            "changes": normalized_changes,
                            "request_event_id": request_event_id,
                            "diff": diffs,
                            "source": "purchaser_request",
                            "input_hash": input_hash,
                        }
                    elif normalized_lines is not None or "purchased_at" in metadata_changes:
                        diffs = []
                        if normalized_lines is not None:
                            for change in normalized_lines:
                                line_no = change["line_no"]
                                before_item = prior_items_by_no[line_no]
                                before_qty = str(before_item.get("qty"))
                                before_price = str(before_item.get("price"))
                                if "qty" in change and change["qty"] != before_qty:
                                    diffs.append(
                                        {"line_no": line_no, "field": "qty", "before": before_qty, "after": change["qty"]}
                                    )
                                if "price" in change and change["price"] != before_price:
                                    diffs.append(
                                        {
                                            "line_no": line_no,
                                            "field": "price",
                                            "before": before_price,
                                            "after": change["price"],
                                        }
                                    )
                        direct_time = metadata_changes.get("purchased_at")
                        if direct_time is not None:
                            before_effective_time = str(prior_effective.get("purchased_at", ""))
                            if _parse_dt(direct_time) != _parse_dt(before_effective_time):
                                diffs.append(
                                    {
                                        "line_no": None,
                                        "field": "purchased_at",
                                        "before": _beijing_iso(before_effective_time),
                                        "after": _beijing_iso(direct_time),
                                    }
                                )
                        if not diffs:
                            raise Stage3ValidationError("更正后的数量/单价/采购时间与当前有效值完全相同，无需更正")
                        details["diff"] = diffs
                elif action == "admin_correction_reject":
                    request_row = next(
                        (
                            row
                            for row in current_events
                            if row.event_id == request_event_id
                            and row.action == "purchaser_correction_request"
                        ),
                        None,
                    )
                    if request_row is None:
                        raise Stage3NotFoundError("request_event_id 对应的采购人更正申请不存在")
                    already_decided = any(
                        row.action in {"admin_correction", "admin_correction_reject"}
                        and _loads(row.details_json).get("request_event_id") == request_event_id
                        for row in current_events
                    )
                    if already_decided:
                        raise Stage3ConflictError("该更正申请已复核（已通过或已驳回），不能重复处理")
                    details = {
                        "request_event_id": request_event_id,
                        "decision": "rejected",
                        "input_hash": input_hash,
                    }

                fingerprint = None
                if action == "admin_accept":
                    fingerprint = self._content_fingerprint(
                        order_detail, reweigh_detail, photos, current_events
                    )
                next_version = (current_events[-1].version + 1) if current_events else 1
                row = ReviewEvent(
                    event_id=event_id,
                    order_no=key,
                    version=next_version,
                    action=action,
                    actor=actor,
                    role=role,
                    note=note,
                    reason=reason,
                    basis=basis,
                    review_method=review_method if action == "admin_accept" else None,
                    content_fingerprint=fingerprint,
                    details_json=json.dumps(details, ensure_ascii=False, sort_keys=True),
                    created_at=_utcnow(),
                )
                session.add(row)
                try:
                    if before_commit:
                        before_commit(session)
                    session.commit()
                except IntegrityError as exc:
                    session.rollback()
                    raise Stage3ConflictError("复核事件并发冲突，请重试") from exc
                session.refresh(row)
                current_events.append(row)
                refreshed = self._review_state_from(order_detail, reweigh_detail, photos, current_events)
                refreshed["event"] = self._event_dict(row)
                refreshed["created"] = True
                return refreshed

    def list_purchaser_review_tasks(self, username: str) -> list[dict[str, Any]]:
        if self.auth is None:
            return []
        owned = self.auth.owned_order_numbers(username)
        if not owned:
            return []
        orders = [o for o in self.store.query_orders() if o["order_no"] in owned]
        tasks: list[dict[str, Any]] = []
        for order in orders:
            key = order["order_no"]
            reweigh_detail = self.reweigh_store.get_reweighs(key)
            photos = self._photos_for(key)
            events = self._review_events(key)
            state = self._review_state_from(order, reweigh_detail, photos, events)
            workflow_events = [
                e for e in state["review_history"]
                if e["action"] in {"return_for_supplement", "purchaser_response", "admin_accept"}
            ]
            latest = workflow_events[-1] if workflow_events else None
            merchant = state["effective_order"].get("merchant", order.get("merchant", ""))
            effective_purchased_at = state["effective_order"].get("purchased_at", order.get("purchased_at"))
            tasks.append(
                {
                    "order_no": key,
                    "source": order.get("source", ""),
                    "merchant": merchant,
                    "purchased_at": effective_purchased_at,
                    "purchased_at_beijing": _beijing_iso(effective_purchased_at),
                    "original_purchased_at": order.get("purchased_at"),
                    "review_status": state["status"],
                    "review_status_label": state["status_label"],
                    "review_method": state["review_method"],
                    "review_method_label": state["review_method_label"],
                    "voided": state["voided"],
                    "latest_note": state["latest_note"],
                    "latest_event": latest,
                    "latest_review": state["latest_review"],
                    "supplement_items": (
                        (latest.get("details") or {}).get("supplement_items", [])
                        if latest and latest.get("action") == "return_for_supplement"
                        else []
                    ),
                    "can_respond": (
                        not state["voided"] and state["status"] in {"returned", "responded"}
                    ),
                    "pending_correction_request": state.get("pending_correction_request"),
                    "correction_requests": state.get("correction_requests", []),
                    "attention_required": bool(
                        not state["voided"]
                        and (
                            state["status"] in {"returned", "responded", "needs_rereview"}
                            or state.get("pending_correction_request") is not None
                        )
                    ),
                    "review_history": state["review_history"],
                    "content_fingerprint": state["content_fingerprint"],
                }
            )
        tasks.sort(key=lambda item: (0 if item["can_respond"] else 1, item["order_no"]))
        return tasks

    def batch_review_states(
        self,
        *,
        usernames: list[str] | None = None,
        order_nos: list[str] | None = None,
        cursor: str | None = None,
        limit: int = 50,
    ) -> dict[str, Any]:
        """C4 批量审核状态拉取：按单号游标分页，支持显式单号补漏。

        覆盖作废、更正待审/通过/驳回、退回、审批通过、跨周迁移与周确认失效；
        每项保留内容指纹与最近事件，供客户端按指纹判断是否需要补查。
        """
        limit = max(1, min(int(limit), 200))
        owned_set: set[str] | None = None
        if usernames:
            owned_set = set()
            for name in usernames:
                if self.auth is not None:
                    owned_set |= self.auth.owned_order_numbers(name)
        whitelist: set[str] | None = None
        if order_nos:
            whitelist = {_order_no(n) for n in order_nos if isinstance(n, str) and n.strip()}
        orders = self.store.query_orders()
        if owned_set is not None:
            orders = [o for o in orders if o["order_no"] in owned_set]
        if whitelist is not None:
            orders = [o for o in orders if o["order_no"] in whitelist]
        orders.sort(key=lambda o: o["order_no"])

        start_idx = 0
        if cursor:
            try:
                decoded = base64.b64decode(cursor).decode("utf-8")
                start_idx = next(
                    (i for i, o in enumerate(orders) if o["order_no"] > decoded),
                    len(orders),
                )
            except (ValueError, UnicodeDecodeError, TypeError):
                start_idx = 0

        page = orders[start_idx:start_idx + limit]
        items: list[dict[str, Any]] = []
        for order in page:
            key = order["order_no"]
            try:
                state = self.review_state(key)
            except (Stage3NotFoundError, Stage3ValidationError, Stage3ConflictError):
                continue
            items.append(
                {
                    "order_no": key,
                    "status": state["status"],
                    "status_label": state["status_label"],
                    "voided": state["voided"],
                    "effective_version": state.get("effective_version", 0),
                    "week_start": state.get("week_start"),
                    "week_end": state.get("week_end"),
                    "weekly_confirmation_status": state.get("weekly_confirmation_status"),
                    "weekly_confirmation_label": state.get("weekly_confirmation_label"),
                    "correction_status": state.get("correction_status"),
                    "correction_status_label": state.get("correction_status_label"),
                    "latest_event": state.get("latest_event"),
                    # 更正申请与驳回不一定改动有效单据或普通复核结论。
                    "latest_event_version": max(
                        (event["version"] for event in state["review_history"]), default=0
                    ),
                    "content_fingerprint": state.get("content_fingerprint"),
                    "owner_username": state.get("owner_username"),
                    "server_received_at": order.get("server_received_at"),
                }
            )
        has_more = start_idx + len(page) < len(orders)
        next_cursor = None
        if has_more and page:
            next_cursor = base64.b64encode(page[-1]["order_no"].encode("utf-8")).decode("ascii")
        return {
            "items": items,
            "next_cursor": next_cursor,
            "has_more": has_more,
            "total": len(orders),
        }

    # ---------- 金额流水 ----------
    @staticmethod
    def _entry_dict(row: FinanceEntry) -> dict[str, Any]:
        return {
            "entry_id": row.entry_id,
            "order_no": row.order_no,
            "entry_type": row.entry_type,
            "entry_type_label": FINANCE_TYPE_LABELS.get(row.entry_type, row.entry_type),
            "origin": row.origin,
            "origin_label": FINANCE_ORIGIN_LABELS.get(row.origin, row.origin),
            "amount": _money(_decimal(row.amount, "amount")),
            "entry_date": row.entry_date,
            "actor": row.actor,
            "basis": row.basis,
            "note": row.note,
            "created_at": _iso(row.created_at),
            "created_at_beijing": _beijing_iso(row.created_at) if row.created_at else None,
        }

    def _ledger_rows(self, order_no: str) -> list[FinanceEntry]:
        with self._sf() as session:
            return list(
                session.scalars(
                    select(FinanceEntry)
                    .where(FinanceEntry.order_no == order_no)
                    .order_by(FinanceEntry.entry_date.asc(), FinanceEntry.created_at.asc(), FinanceEntry.id.asc())
                ).all()
            )

    def _legacy_case_row(self, order_no: str) -> ResolutionCase | None:
        with self._sf() as session:
            return session.get(ResolutionCase, f"LEGACY:{order_no}")

    def _finance_summary_from(
        self,
        order_detail: dict[str, Any],
        rows: list[FinanceEntry],
        legacy_case: ResolutionCase | None,
        *,
        purchased_at: str | None = None,
    ) -> dict[str, Any]:
        order_no = order_detail["order_no"]
        effective_purchased_at = purchased_at or order_detail["purchased_at"]
        paid = _decimal(order_detail["paid"], "paid")
        order_refund = _decimal(order_detail["refund"], "refund")
        reported_reimbursed = _decimal(order_detail["reimbursed"], "reimbursed")
        ledger_refund = sum(
            (_decimal(r.amount, "amount") for r in rows if r.entry_type == "refund"), Decimal("0")
        )
        ledger_reimb = sum(
            (_decimal(r.amount, "amount") for r in rows if r.entry_type == "reimbursement"), Decimal("0")
        )
        total_refund = order_refund + ledger_refund
        total_reimb = ledger_reimb
        unreimbursed = paid - total_refund - total_reimb

        entries: list[dict[str, Any]] = [
            {
                "entry_id": f"ORDER:{order_no}:ADVANCE",
                "order_no": order_no,
                "entry_type": "advance",
                "entry_type_label": FINANCE_TYPE_LABELS["advance"],
                "origin": "order_original",
                "origin_label": FINANCE_ORIGIN_LABELS["order_original"],
                "amount": _money(paid),
                "entry_date": _beijing_iso(effective_purchased_at)[:10],
                "actor": order_detail.get("purchaser", ""),
                "basis": "原采购单实付（采购人垫付，整单只计一次）",
                "note": f"差额说明：{order_detail.get('difference_reason', '')}" if order_detail.get("difference_reason") else "",
                "created_at": order_detail.get("server_received_at"),
                "created_at_beijing": _beijing_iso(order_detail["server_received_at"]),
                "financial_effective": True,
            }
        ]
        if order_refund != 0:
            entries.append(
                {
                    "entry_id": f"ORDER:{order_no}:ORIGINAL_REFUND",
                    "order_no": order_no,
                    "entry_type": "refund",
                    "entry_type_label": "原单退款",
                    "origin": "order_original",
                    "origin_label": "原单退款（原采购单字段）",
                    "amount": _money(order_refund),
                    "entry_date": _beijing_iso(order_detail["purchased_at"])[:10],
                    "actor": order_detail.get("purchaser", ""),
                    "basis": "原采购单 refund 字段（与后续流水区分）",
                    "note": "原单退款",
                    "created_at": order_detail.get("server_received_at"),
                    "created_at_beijing": _beijing_iso(order_detail["server_received_at"]),
                    "financial_effective": True,
                }
            )
        for row in rows:
            item = self._entry_dict(row)
            item["financial_effective"] = True
            entries.append(item)
        if reported_reimbursed != 0:
            entries.append(
                {
                    "entry_id": f"LEGACY:{order_no}:REPORTED",
                    "order_no": order_no,
                    "entry_type": "legacy_reported_reimbursement",
                    "entry_type_label": "旧单自报已报销（不计入余额）",
                    "origin": "order_original",
                    "origin_label": "旧单字段原值（仅追溯）",
                    "amount": _money(reported_reimbursed),
                    "entry_date": _beijing_iso(order_detail["purchased_at"])[:10],
                    "actor": order_detail.get("purchaser", ""),
                    "basis": "旧离线单 reimbursed 非零原值保留；未经管理员处理不具有财务效力",
                    "note": "仅追溯展示，未计入累计报销与未报销余额",
                    "created_at": order_detail.get("server_received_at"),
                    "created_at_beijing": _beijing_iso(order_detail["server_received_at"]),
                    "financial_effective": False,
                }
            )

        legacy_status = "none"
        legacy_resolution = None
        if reported_reimbursed != 0:
            if legacy_case is not None:
                legacy_status = "resolved"
                legacy_resolution = self._case_dict(legacy_case)
            else:
                legacy_status = "unresolved"
        return {
            "order_no": order_no,
            "paid": _money(paid),
            "order_refund": _money(order_refund),
            "subsequent_refund": _money(ledger_refund),
            "total_refund": _money(total_refund),
            "order_reported_reimbursed": _money(reported_reimbursed),
            "reimbursed": _money(total_reimb),
            "unreimbursed": _money(unreimbursed),
            "settled": unreimbursed == 0,
            "warning": "未报销余额为负，请核对流水" if unreimbursed < 0 else None,
            "entries": entries,
            "entry_count": len(entries),
            "formula": "未报销 = 实付 - 原单退款 - 后续退款 - 累计报销；复称差异不自动扣款；整单只计一次",
            "reweigh_affects_payment": False,
            "legacy_reimbursement": {
                "reported_amount": _money(reported_reimbursed),
                "status": legacy_status,
                "resolution": legacy_resolution,
                "policy": "旧单非零报销不计入正式余额；管理员可追溯登记认可（计入流水）或忽略并留痕",
            },
        }

    def finance_summary(self, order_no: str, order_detail: dict[str, Any] | None = None) -> dict[str, Any]:
        key = _order_no(order_no)
        detail = order_detail if order_detail is not None else self._load_order(key)
        rows = self._ledger_rows(key)
        legacy_case = self._legacy_case_row(key)
        effective = self._effective_order(detail, self._review_events(key))
        return self._finance_summary_from(
            detail, rows, legacy_case, purchased_at=effective.get("purchased_at")
        )

    @staticmethod
    def _lock_balance(session, key: str) -> None:
        """锁住同一单的余额直到流水提交，跨 worker 共用数据库锁。"""
        if session.get_bind().dialect.name == "sqlite":
            session.execute(text("BEGIN IMMEDIATE"))
        else:
            session.execute(
                select(PurchaseOrder.order_no)
                .where(PurchaseOrder.order_no == key).with_for_update()
            ).one()

    @staticmethod
    def _locked_ledger(session, key: str) -> list[FinanceEntry]:
        return list(session.scalars(
            select(FinanceEntry).where(FinanceEntry.order_no == key)
            .order_by(FinanceEntry.entry_date, FinanceEntry.created_at, FinanceEntry.id)
        ))

    def add_finance_entry(
        self,
        order_no: str,
        payload: dict[str, Any],
        *,
        actor: str,
        role: str = "admin",
    ) -> dict[str, Any]:
        # 在进入全局资金互斥门之前只读一次作废状态：第三方慢请求/只读检查不会持锁阻塞；
        # 真正写入仍在门内再次读取并核对作废状态，保证并发作废与报销只能一个成功。
        if role == "admin":
            try:
                key = _order_no(order_no)
            except Exception:
                key = None
            if key is not None:
                pre_events = self._review_events(key)
                if self._voided(pre_events):
                    raise Stage3ConflictError("采购单已作废，不能登记退款或报销流水")
        with self._mutation_lock:
            return self._add_finance_entry_inner(order_no, payload, actor=actor, role=role)

    def _add_finance_entry_inner(
        self,
        order_no: str,
        payload: dict[str, Any],
        *,
        actor: str,
        role: str = "admin",
    ) -> dict[str, Any]:
        if role != "admin":
            raise Stage3ValidationError("仅管理员可以登记退款或报销流水；采购人不能确认报销")
        key = _order_no(order_no)
        entry_id = _clean_text(payload.get("entry_id"), "entry_id", required=True, max_len=160)
        entry_type = _clean_text(payload.get("entry_type"), "entry_type", required=True, max_len=20)
        if entry_type not in {"refund", "reimbursement"}:
            raise Stage3ValidationError("entry_type 只能是 refund 或 reimbursement")
        amount = _parse_money(payload.get("amount"), "amount", allow_zero=False)
        entry_date = _parse_date(payload.get("entry_date"), "entry_date").isoformat()
        basis = _clean_text(payload.get("basis"), "basis", required=True, max_len=1000)
        note = _clean_text(payload.get("note"), "note", required=False, max_len=1000)
        origin = _clean_text(payload.get("origin", "ledger"), "origin", required=False, max_len=20) or "ledger"
        if origin not in {"ledger", "legacy"}:
            raise Stage3ValidationError("origin 只能是 ledger 或 legacy")

        with self._lock_for(f"finance:{key}"):
            detail = self._load_order(key)
            events = self._review_events(key)
            if self._voided(events):
                raise Stage3ConflictError("采购单已作废，不能登记退款或报销流水")
            with self._sf() as session:
                self._lock_balance(session, key)
                existing = session.scalars(
                    select(FinanceEntry).where(FinanceEntry.entry_id == entry_id)
                ).first()
                if existing is not None:
                    same = (
                        existing.order_no == key
                        and existing.entry_type == entry_type
                        and existing.amount == _money(amount)
                        and existing.entry_date == entry_date
                        and existing.basis == basis
                        and existing.note == note
                        and existing.origin == origin
                    )
                    if not same:
                        raise Stage3ConflictError("同一 entry_id 已存在且内容不同，拒绝重复或覆盖")
                    summary = self._finance_summary_from(
                        detail, self._locked_ledger(session, key), session.get(ResolutionCase, f"LEGACY:{key}")
                    )
                    summary["created"] = False
                    return summary

                current_rows = self._locked_ledger(session, key)
                current_summary = self._finance_summary_from(
                    detail, current_rows, session.get(ResolutionCase, f"LEGACY:{key}")
                )
                paid = _decimal(current_summary["paid"], "paid")
                total_refund = _decimal(current_summary["total_refund"], "total_refund")
                reimbursed = _decimal(current_summary["reimbursed"], "reimbursed")
                if entry_type == "refund" and total_refund + amount > paid:
                    raise Stage3ValidationError(
                        f"退款累计将超过实付：实付 {_money(paid)}，已累计退款 {_money(total_refund)}，本次退款 {_money(amount)}"
                    )
                if entry_type == "reimbursement" and reimbursed + amount > paid - total_refund:
                    available = paid - total_refund - reimbursed
                    raise Stage3ValidationError(
                        f"报销累计超过可报销余额：当前未报销 {_money(available)}，本次报销 {_money(amount)}"
                    )
                row = FinanceEntry(
                    entry_id=entry_id,
                    order_no=key,
                    entry_type=entry_type,
                    amount=_money(amount),
                    entry_date=entry_date,
                    actor=actor,
                    basis=basis,
                    note=note,
                    origin=origin,
                    created_at=_utcnow(),
                )
                session.add(row)
                try:
                    session.commit()
                except IntegrityError as exc:
                    session.rollback()
                    raise Stage3ConflictError("流水编号并发冲突，请重试") from exc
            summary = self.finance_summary(key, detail)
            summary["created"] = True
            return summary

    def resolve_legacy_reimbursement(
        self,
        order_no: str,
        payload: dict[str, Any],
        *,
        actor: str,
        role: str = "admin",
    ) -> dict[str, Any]:
        with self._mutation_lock:
            return self._resolve_legacy_reimbursement_inner(order_no, payload, actor=actor, role=role)

    def _resolve_legacy_reimbursement_inner(
        self,
        order_no: str,
        payload: dict[str, Any],
        *,
        actor: str,
        role: str = "admin",
    ) -> dict[str, Any]:
        if role != "admin":
            raise Stage3ValidationError("仅管理员可处理旧单非零报销")
        key = _order_no(order_no)
        action = _clean_text(payload.get("action"), "action", required=True, max_len=20)
        if action not in {"recognized", "ignored"}:
            raise Stage3ValidationError("action 只能是 recognized（认可并计入正式报销流水）或 ignored（忽略但留痕）")
        event_id = _clean_text(payload.get("event_id"), "event_id", required=True, max_len=120)
        reason = _clean_text(payload.get("reason"), "reason", required=True, max_len=1000)
        basis = _clean_text(payload.get("basis"), "basis", required=True, max_len=1000)
        note = _clean_text(payload.get("note"), "note", required=False, max_len=1000)
        entry_date_raw = payload.get("entry_date")
        entry_date = (
            _parse_date(entry_date_raw, "entry_date").isoformat()
            if entry_date_raw
            else datetime.now(BEIJING_TZ).date().isoformat()
        )
        case_id = f"LEGACY:{key}"
        with self._lock_for(f"finance:{key}"):
            detail = self._load_order(key)
            reported = _decimal(detail["reimbursed"], "reimbursed")
            if reported == 0:
                raise Stage3ValidationError("该采购单没有旧单非零报销需要处理")
            events = self._review_events(key)
            if self._voided(events) and action == "recognized":
                raise Stage3ConflictError("采购单已作废，不能将旧单自报报销计入正式流水")
            with self._sf() as session:
                self._lock_balance(session, key)
                existing = session.get(ResolutionCase, case_id)
                if existing is not None:
                    details = _loads(existing.details_json)
                    same = (
                        details.get("event_id") == event_id
                        and existing.resolution_action == action
                        and existing.resolution_reason == reason
                        and existing.resolution_basis == basis
                    )
                    if not same:
                        raise Stage3ConflictError("旧单非零报销已经处理，拒绝重复处理或覆盖")
                    if action == "recognized":
                        ledger_entry_id = f"LEGACY:{key}:{event_id}"
                        existing_entry = session.scalars(
                            select(FinanceEntry).where(FinanceEntry.entry_id == ledger_entry_id)
                        ).first()
                        if existing_entry is None:
                            raise Stage3ConflictError("旧单处理记录与流水不一致，请核查")
                    summary = self.finance_summary(key, detail)
                    summary["legacy_resolution"] = self._case_dict(existing)
                    summary["created"] = False
                    return summary

                recognized_entry: FinanceEntry | None = None
                if action == "recognized":
                    entry_id = f"LEGACY:{key}:{event_id}"
                    amount = reported
                    rows = self._locked_ledger(session, key)
                    current_summary = self._finance_summary_from(detail, rows, None)
                    paid = _decimal(current_summary["paid"], "paid")
                    total_refund = _decimal(current_summary["total_refund"], "total_refund")
                    reimbursed = _decimal(current_summary["reimbursed"], "reimbursed")
                    if reimbursed + amount > paid - total_refund:
                        available = paid - total_refund - reimbursed
                        raise Stage3ValidationError(
                            f"认可的旧单报销超过可报销余额：当前未报销 {_money(available)}，旧单自报 {_money(amount)}"
                        )
                    now = _utcnow()
                    recognized_entry = FinanceEntry(
                        entry_id=entry_id,
                        order_no=key,
                        entry_type="reimbursement",
                        amount=_money(amount),
                        entry_date=entry_date,
                        actor=actor,
                        basis=f"旧单非零报销认可：{basis}",
                        note=note or f"旧单原值 { _money(reported) }；原因：{reason}",
                        origin="legacy",
                        created_at=now,
                    )
                    session.add(recognized_entry)
                now = _utcnow()
                case = ResolutionCase(
                    case_id=case_id,
                    case_type="legacy_reimbursement",
                    order_no=key,
                    status="resolved",
                    summary=(
                        f"旧单自报已报销 {_money(reported)} 元："
                        + ("认可并计入正式报销流水" if action == "recognized" else "忽略，不计入正式余额")
                    ),
                    details_json=json.dumps(
                        {
                            "event_id": event_id,
                            "reported_amount": _money(reported),
                            "action": action,
                            "reason": reason,
                            "basis": basis,
                            "note": note,
                            "entry_date": entry_date,
                            "ledger_entry_id": f"LEGACY:{key}:{event_id}" if action == "recognized" else None,
                        },
                        ensure_ascii=False,
                        sort_keys=True,
                    ),
                    created_at=now,
                    resolved_at=now,
                    resolved_by=actor,
                    resolution_action=action,
                    resolution_reason=reason,
                    resolution_basis=basis,
                )
                session.add(case)
                try:
                    session.commit()
                except IntegrityError as exc:
                    session.rollback()
                    raise Stage3ConflictError("旧单非零报销处理并发冲突，请重试") from exc
            summary = self.finance_summary(key, detail)
            summary["legacy_resolution"] = self._case_dict(case)
            summary["created"] = True
            return summary

    # ---------- 冲突/追溯事项 ----------
    def record_conflict(self, order_no: str, actor: str, submitted: dict[str, Any]) -> dict[str, Any]:
        key = _order_no(order_no)
        digest = _sha256_text(_canonical_json(submitted))
        case_id = f"CONFLICT:{key}:{digest[:12]}"
        safe_summary = {
            "order_no": submitted.get("order_no"),
            "purchaser": submitted.get("purchaser"),
            "source": submitted.get("source"),
            "purchased_at": submitted.get("purchased_at"),
            "paid": submitted.get("paid"),
            "item_count": len(submitted.get("items", [])) if isinstance(submitted.get("items"), list) else 0,
            "submitted_sha256": digest,
        }
        with self._sf() as session:
            existing = session.get(ResolutionCase, case_id)
            if existing is not None:
                return self._case_dict(existing)
            row = ResolutionCase(
                case_id=case_id,
                case_type="conflict",
                order_no=key,
                status="open",
                summary="同号冲突：提交内容与已保存原单不同，服务端拒绝覆盖，原单保持不变",
                details_json=json.dumps(
                    {"actor": actor, "submitted": safe_summary},
                    ensure_ascii=False,
                    sort_keys=True,
                ),
                created_at=_utcnow(),
            )
            session.add(row)
            try:
                session.commit()
                session.refresh(row)
            except IntegrityError:
                session.rollback()
                row = session.get(ResolutionCase, case_id)
                if row is None:
                    raise
            return self._case_dict(row)

    def list_cases(
        self,
        *,
        case_type: str | None = None,
        status: str | None = None,
        order_no: str | None = None,
    ) -> list[dict[str, Any]]:
        stmt = select(ResolutionCase)
        if case_type:
            stmt = stmt.where(ResolutionCase.case_type == case_type)
        if status:
            stmt = stmt.where(ResolutionCase.status == status)
        if order_no:
            stmt = stmt.where(ResolutionCase.order_no == order_no)
        stmt = stmt.order_by(ResolutionCase.created_at.desc(), ResolutionCase.case_id.asc())
        with self._sf() as session:
            return [self._case_dict(row) for row in session.scalars(stmt).all()]

    def resolve_case(
        self,
        case_id: str,
        payload: dict[str, Any],
        *,
        actor: str,
        role: str = "admin",
    ) -> dict[str, Any]:
        if role != "admin":
            raise Stage3ValidationError("仅管理员可处理冲突追溯事项")
        clean_case_id = _clean_text(case_id, "case_id", required=True, max_len=200)
        action = _clean_text(payload.get("action"), "action", required=True, max_len=80)
        reason = _clean_text(payload.get("reason"), "reason", required=True, max_len=1000)
        basis = _clean_text(payload.get("basis"), "basis", required=True, max_len=1000)
        with self._lock_for(f"case:{clean_case_id}"):
            with self._sf() as session:
                row = session.get(ResolutionCase, clean_case_id)
                if row is None:
                    raise Stage3NotFoundError("追溯事项不存在")
                if row.case_type != "conflict":
                    raise Stage3ValidationError("该事项不属于同号冲突，请使用对应处理接口")
                if row.status == "resolved":
                    raise Stage3ConflictError("该冲突事项已处理，拒绝重复覆盖")
                row.status = "resolved"
                row.resolved_at = _utcnow()
                row.resolved_by = actor
                row.resolution_action = action
                row.resolution_reason = reason
                row.resolution_basis = basis
                details = _loads(row.details_json)
                details["resolution"] = {"action": action, "reason": reason, "basis": basis}
                row.details_json = json.dumps(details, ensure_ascii=False, sort_keys=True)
                session.commit()
                session.refresh(row)
                return self._case_dict(row)

    # ---------- 周确认（第三阶段跨周重确认） ----------
    def _weekly_snapshot(
        self, username: str, start: date, end: date
    ) -> tuple[list[dict[str, Any]], str]:
        details = self.store.query_orders()
        owned_set: set[str] | None = (
            self.auth.owned_order_numbers(username) if self.auth is not None else None
        )
        events_map = self._batch_events([d["order_no"] for d in details])
        owned_orders: list[dict[str, Any]] = []
        # 按采购时间更正后的“当前生效采购日期”归周；原单与审核历史保留在周快照指纹中。
        for order in details:
            order_no = order["order_no"]
            if owned_set is not None and order_no not in owned_set:
                continue
            events = events_map.get(order_no, [])
            effective = self._effective_order(order, events)
            day = self._parse_beijing_dt(effective["purchased_at"]).date()
            if start <= day <= end:
                owned_orders.append(order)
        owned_orders.sort(key=lambda item: item["order_no"])
        caches = self._batch_caches([o["order_no"] for o in owned_orders])
        snapshot: list[dict[str, Any]] = []
        for order in owned_orders:
            order_no = order["order_no"]
            cache = caches[order_no]
            snapshot.append(
                {
                    "type": "order",
                    "order_no": order_no,
                    "server_received_at": order["server_received_at"],
                }
            )
            reweigh_detail = cache["reweigh"] or {}
            for item in reweigh_detail.get("items", []):
                for event in item.get("history", []):
                    snapshot.append(
                        {
                            "type": "reweigh",
                            "order_no": order_no,
                            "event_id": event.get("event_id"),
                            "line_no": event.get("line_no"),
                            "version": event.get("version"),
                            "received": event.get("received"),
                            "received_unit": event.get("received_unit"),
                            "weighed_at": event.get("weighed_at"),
                            "server_received_at": event.get("server_received_at"),
                            "reason": event.get("reason"),
                            "operator": event.get("operator"),
                        }
                    )
            for photo in sorted(cache["photos"], key=lambda item: item["photo_id"]):
                snapshot.append(
                    {
                        "type": "photo",
                        "order_no": order_no,
                        "photo_id": photo.get("photo_id"),
                        "category": photo.get("category"),
                        "line_no": photo.get("line_no"),
                        "reweigh_version": photo.get("reweigh_version"),
                        "source": photo.get("source"),
                        "taken_at": photo.get("taken_at"),
                        "server_received_at": photo.get("server_received_at"),
                        "original_sha256": photo.get("original_sha256"),
                        "watermarked_sha256": photo.get("watermarked_sha256"),
                    }
                )
            for row in cache["events"]:
                if row.action in {"admin_correction", "admin_void"}:
                    snapshot.append(
                        {
                            "type": "review_change",
                            "order_no": order_no,
                            "event_id": row.event_id,
                            "version": row.version,
                            "action": row.action,
                            "details": _loads(row.details_json),
                            "created_at": _iso(row.created_at),
                        }
                    )
        return owned_orders, _sha256_text(_canonical_json(snapshot))

    def week_confirmation_state(self, username: str, start: date, end: date) -> dict[str, Any]:
        owned_orders, fingerprint = self._weekly_snapshot(username, start, end)
        week_start_text = start.isoformat()
        history = self.auth.weekly_confirmation_history(username, week_start_text) if self.auth else []
        latest = history[0] if history else None
        if not owned_orders:
            status = "not_received"
            needs_reconfirmation = False
            confirmed = False
            # 曾经确认过但单据被全部更正调出：撤下旧成功，本周现无数据，禁止确认零采购。
            confirmation_invalidated = latest is not None
        elif latest is None:
            status = "received_unconfirmed"
            needs_reconfirmation = False
            confirmed = False
            confirmation_invalidated = False
        elif latest["data_fingerprint"] == fingerprint:
            status = "confirmed"
            needs_reconfirmation = False
            confirmed = True
            confirmation_invalidated = False
        else:
            status = "needs_reconfirmation"
            needs_reconfirmation = True
            confirmed = False
            confirmation_invalidated = True
        return {
            "week_start": week_start_text,
            "week_end": end.isoformat(),
            "username": username,
            "has_data": bool(owned_orders),
            "received": bool(owned_orders),
            "order_count": len(owned_orders),
            "order_nos": [order["order_no"] for order in owned_orders],
            "status": status,
            "submission_confirmed": confirmed,
            "confirmed": confirmed,
            "needs_reconfirmation": needs_reconfirmation,
            "confirmation_invalidated": confirmation_invalidated,
            "invalidated_reason": (
                "原确认后本周单据已全部调出，当前无采购数据，不代表零采购"
                if (not owned_orders and confirmation_invalidated)
                else None
            ),
            "last_confirmed_at": latest["confirmed_at"] if latest else None,
            "confirmed_at": latest["confirmed_at"] if latest else None,
            "confirmation_count": len(history),
            "confirmation_history": history,
            "current_data_fingerprint": fingerprint,
            "confirmed_data_fingerprint": latest["data_fingerprint"] if latest else None,
        }

    # ---------- 订单聚合与异常 ----------
    def _owner_username(self, order_no: str) -> str | None:
        return self.auth.get_order_owner(order_no) if self.auth is not None else None

    def _display_name(self, username: str | None) -> str:
        if username and self.auth is not None:
            user = self.auth.get_user(username)
            if user:
                return user.get("display_name") or username
        return username or "未归属"

    def _parse_beijing_dt(self, value: str) -> datetime:
        return _parse_dt(value).astimezone(BEIJING_TZ)

    def _assemble_order(
        self,
        order_detail: dict[str, Any],
        confirmation_state: dict[str, Any] | None,
        *,
        cache: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        order_no = order_detail["order_no"]
        if cache is None:
            cache = self._single_order_cache(order_no)
        reweigh_detail = cache["reweigh"]
        if reweigh_detail is None and self.reweigh_store is not None:
            reweigh_detail = self.reweigh_store.get_reweighs(order_no)
        photos = cache["photos"]
        events = cache["events"]
        review_state = self._review_state_from(order_detail, reweigh_detail, photos, events)
        effective = self._effective_order(order_detail, events)
        finance = self._finance_summary_from(
            order_detail,
            cache["ledger_rows"],
            cache["legacy_case"],
            purchased_at=effective.get("purchased_at"),
        )
        effective_reweigh = self._effective_reweigh(effective, reweigh_detail)
        conflict_cases = cache["conflict_cases"]
        owner = cache["owner"]
        display_name = cache["display_name"]
        purchased_dt = self._parse_beijing_dt(effective["purchased_at"])
        received_dt = self._parse_beijing_dt(order_detail["server_received_at"])

        anomalies: list[dict[str, Any]] = []
        missing_items: list[str] = []

        def add_anomaly(atype: str, detail: str, *, line_no: int | None = None) -> None:
            label, priority = ANOMALY_META[atype]
            anomalies.append(
                {
                    "type": atype,
                    "label": label,
                    "priority": priority,
                    "order_no": order_no,
                    "owner_username": owner,
                    "purchaser": order_detail.get("purchaser", ""),
                    "source": order_detail.get("source", ""),
                    "purchased_at": effective.get("purchased_at"),
                    "line_no": line_no,
                    "detail": detail,
                }
            )

        if review_state["voided"]:
            add_anomaly("voided", "采购单已作废（原件与历史保留，不计入有效汇总）")
        else:
            categories = {p.get("category") for p in photos}
            if "receipt" not in categories:
                missing_items.append("缺少小票照片")
                add_anomaly("missing_evidence", "缺少订单级小票照片")
            if "payment" not in categories:
                missing_items.append("缺少付款截图")
                add_anomaly("missing_evidence", "缺少订单级付款截图")

            any_correction = False
            for line in effective_reweigh.get("items", []):
                line_no = line["line_no"]
                name = line["name"]
                line_photos = [p for p in photos if p.get("line_no") == line_no]
                if line.get("current_version", 0) == 0:
                    missing_items.append(f"第{line_no}行「{name}」未复称")
                    add_anomaly(
                        "not_weighed",
                        f"第{line_no}行「{name}」未复称（采购 {line['qty']} {line['unit']}）",
                        line_no=line_no,
                    )
                if not line_photos:
                    missing_items.append(f"第{line_no}行「{name}」缺少明细佐证照片")
                    add_anomaly(
                        "missing_evidence",
                        f"第{line_no}行「{name}」缺少明细佐证照片（实物/秤面）",
                        line_no=line_no,
                    )
                if line.get("current_version", 0) > 0 and not any(
                    p.get("category") == "reweigh"
                    and p.get("reweigh_version") == line["current_version"]
                    for p in line_photos
                ):
                    missing_items.append(
                        f"第{line_no}行「{name}」缺少第{line['current_version']}版复称照"
                    )
                    add_anomaly(
                        "missing_evidence",
                        f"第{line_no}行「{name}」缺少第{line['current_version']}版复称照",
                        line_no=line_no,
                    )
                status = line.get("status")
                if status == STATUS_SHORT:
                    add_anomaly(
                        "short_received",
                        f"第{line_no}行「{name}」短收：采购 {line['qty']} {line['unit']}，"
                        f"最新复称 {line.get('current_received')} {line.get('current_received_unit')}，"
                        f"差异 {line.get('difference')} {line.get('difference_unit') or line['unit']}",
                        line_no=line_no,
                    )
                elif status == STATUS_OVER:
                    add_anomaly(
                        "over_received",
                        f"第{line_no}行「{name}」多收：采购 {line['qty']} {line['unit']}，"
                        f"最新复称 {line.get('current_received')} {line.get('current_received_unit')}，"
                        f"差异 +{line.get('difference')} {line.get('difference_unit') or line['unit']}",
                        line_no=line_no,
                    )
                history = line.get("history", [])
                if len(history) > 1 or any(e.get("reason") for e in history):
                    any_correction = True
                    add_anomaly(
                        "correction",
                        f"第{line_no}行「{name}」复称有更正记录（共 {len(history)} 版，最新第 {line.get('current_version')} 版："
                        f"{line.get('status_label')}）",
                        line_no=line_no,
                    )

            subtotal = _decimal(effective["subtotal_total"], "subtotal_total")
            paid = _decimal(order_detail["paid"], "paid")
            diff = paid - subtotal
            effective_reason = effective.get("difference_reason") or ""
            if diff != 0:
                side = "少付" if diff < 0 else "多付"
                add_anomaly(
                    "amount_difference",
                    f"应计 {_money(subtotal)} 元，实付 {_money(paid)} 元，{side} {_money(abs(diff))} 元"
                    + (f"；说明：{effective_reason}" if effective_reason else "；未填差额说明"),
                )

            delay = received_dt - purchased_dt
            if delay > timedelta(hours=24):
                hours = delay.total_seconds() / 3600
                add_anomaly(
                    "late_upload",
                    f"服务器接收时间比采购时间晚 {hours:.1f} 小时（采购 {purchased_dt.isoformat()}，接收 {received_dt.isoformat()}）",
                )

            if confirmation_state is not None and confirmation_state["status"] != "confirmed":
                state_label = {
                    "not_received": "未收到本周数据（不代表零采购）",
                    "received_unconfirmed": "资料已收到，待采购人确认",
                    "needs_reconfirmation": "数据有新增或更正，需采购人重新确认",
                    "confirmed": "已确认",
                }.get(confirmation_state["status"], confirmation_state["status"])
                add_anomaly(
                    "unconfirmed",
                    f"所属周 {confirmation_state['week_start']}：{state_label}",
                )

            if review_state["status"] == "returned":
                add_anomaly(
                    "review_returned",
                    f"已退回补证，等待采购人回应：{review_state.get('latest_note') or ''}".strip("："),
                )
            elif review_state["status"] == "responded":
                add_anomaly(
                    "review_returned",
                    f"采购人已回应/补件，等待管理员复核：{review_state.get('latest_note') or ''}".strip("："),
                )
            elif review_state["status"] == "needs_rereview":
                add_anomaly("needs_rereview", "此前已核对内容发生变化，需管理员重新核对")
            for row in events:
                if row.action == "admin_correction":
                    any_correction = True
                    row_details = _loads(row.details_json)
                    row_changes = row_details.get("changes") if isinstance(row_details, dict) else {}
                    line_bits: list[str] = []
                    if isinstance(row_changes, dict) and isinstance(row_changes.get("lines"), list):
                        for change in row_changes["lines"]:
                            if not isinstance(change, dict):
                                continue
                            bits = []
                            if "qty" in change:
                                bits.append(f"数量 {change['qty']}")
                            if "price" in change:
                                bits.append(f"单价 {change['price']} 元")
                            if bits:
                                line_bits.append(f"第{change.get('line_no')}行 " + "、".join(bits))
                    if isinstance(row_changes, dict) and isinstance(row_changes.get("purchased_at"), str):
                        try:
                            line_bits.append(
                                "采购时间 " + _beijing_iso(order_detail.get("purchased_at"))
                                + " → " + _beijing_iso(row_changes["purchased_at"])
                            )
                        except (TypeError, ValueError):
                            pass
                    detail_text = (
                        f"采购信息第 {row.version} 版追加更正：{row.reason}"
                        f"（依据：{row.basis}；人员：{row.actor}"
                        + ("；" + "；".join(line_bits) if line_bits else "")
                        + "）"
                    )
                    add_anomaly("correction", detail_text)
            pending_request = review_state.get("pending_correction_request")
            if isinstance(pending_request, dict):
                diff_text = ""
                diff_items = pending_request.get("diff") or []
                if diff_items:
                    parts = []
                    for item in diff_items:
                        if not isinstance(item, dict):
                            continue
                        field_label = {"qty": "数量", "price": "单价", "purchased_at": "采购时间"}.get(
                            str(item.get("field")), str(item.get("field"))
                        )
                        if item.get("field") == "purchased_at":
                            parts.append(
                                f"采购时间 {_beijing_iso(str(item.get('before')))} → {_beijing_iso(str(item.get('after')))}"
                            )
                        else:
                            parts.append(
                                f"第{item.get('line_no')}行{field_label} {item.get('before')} → {item.get('after')}"
                            )
                    diff_text = "；申请变更：" + "，".join(parts)
                add_anomaly(
                    "correction_request",
                    f"采购人第 {pending_request.get('version')} 版更正申请待管理员复核："
                    f"{pending_request.get('reason')}（申请人：{pending_request.get('actor')}；"
                    f"申请时间：{pending_request.get('created_at_beijing')}{diff_text}）",
                )
            if any_correction:
                pass

            open_conflicts = [c for c in conflict_cases if c["status"] == "open"]
            for case in open_conflicts:
                add_anomaly(
                    "conflict",
                    f"同号冲突待追溯处理：{case['summary']}（事项 {case['case_id']}）",
                )
            if finance["legacy_reimbursement"]["status"] == "unresolved":
                add_anomaly(
                    "legacy_reimbursement",
                    f"旧单自报已报销 {finance['legacy_reimbursement']['reported_amount']} 元未处理，"
                    "当前不计入正式余额",
                )
            unreimbursed = _decimal(finance["unreimbursed"], "unreimbursed")
            if unreimbursed != 0:
                add_anomaly(
                    "unsettled",
                    f"未报销余额 {finance['unreimbursed']} 元（尚未结清；复称差异未扣款）",
                )

        anomalies.sort(key=lambda a: (a["priority"], a["order_no"] or "", a.get("line_no") or 0))
        anomaly_types = sorted({a["type"] for a in anomalies})
        priorities = [a["priority"] for a in anomalies if a["type"] != "voided"]
        return {
            "order_no": order_no,
            "owner_username": owner,
            "purchaser": order_detail.get("purchaser", ""),
            "purchaser_display": display_name,
            "source": order_detail.get("source", ""),
            "merchant": effective.get("merchant", order_detail.get("merchant", "")),
            "original_merchant": order_detail.get("merchant", ""),
            "purchased_at": effective.get("purchased_at"),
            "purchased_at_beijing": purchased_dt.isoformat(),
            "original_purchased_at": order_detail.get("purchased_at"),
            "original_purchased_at_beijing": self._parse_beijing_dt(order_detail["purchased_at"]).isoformat(),
            "purchased_at_changed": effective.get("purchased_at") != order_detail.get("purchased_at"),
            "purchase_date_beijing": purchased_dt.date().isoformat(),
            "server_received_at": order_detail.get("server_received_at"),
            "server_received_at_beijing": received_dt.isoformat(),
            "paid": finance["paid"],
            "subtotal_total": effective.get("subtotal_total"),
            "original_subtotal_total": order_detail.get("subtotal_total"),
            "order_refund": finance["order_refund"],
            "subsequent_refund": finance["subsequent_refund"],
            "total_refund": finance["total_refund"],
            "reimbursed": finance["reimbursed"],
            "unreimbursed": finance["unreimbursed"],
            "settled": finance["settled"],
            "order_reported_reimbursed": finance["order_reported_reimbursed"],
            "voided": review_state["voided"],
            "review_status": review_state["status"],
            "review_status_label": review_state["status_label"],
            "review_method": review_state["review_method"],
            "review_method_label": review_state["review_method_label"],
            "review": review_state,
            "pending_correction_request": review_state.get("pending_correction_request"),
            "finance": finance,
            "reweighs": effective_reweigh,
            "original_reweighs": reweigh_detail,
            "photos": photos,
            "order_detail": order_detail,
            "effective_order": effective,
            "conflict_cases": conflict_cases,
            "confirmation": confirmation_state,
            "confirmation_status": confirmation_state["status"] if confirmation_state else "unknown",
            "missing_items": missing_items,
            "missing_count": len(missing_items),
            "anomalies": anomalies,
            "anomaly_types": anomaly_types,
            "anomaly_count": len(anomalies),
            "issue_count": len(anomalies),
            "issue_priority": min(priorities) if priorities else 99,
            "line_count": len(order_detail.get("items", [])),
            "photo_count": len(photos),
        }

    def _assemble_order_with_confirmation(self, order_detail: dict[str, Any]) -> dict[str, Any]:
        owner = self._owner_username(order_detail["order_no"])
        confirmation = None
        if owner:
            effective = self._effective_order(order_detail, self._review_events(order_detail["order_no"]))
            day = self._parse_beijing_dt(effective["purchased_at"]).date()
            week_start = _week_start_of(day)
            confirmation = self.week_confirmation_state(owner, week_start, week_start + timedelta(days=6))
        return self._assemble_order(order_detail, confirmation)

    # ---------- 周报与核对 ----------
    def effective_purchase_time(self, order_no: str) -> datetime:
        detail = self._load_order(order_no)
        effective = self._effective_order(detail, self._review_events(detail["order_no"]))
        return self._parse_beijing_dt(effective["purchased_at"])

    def effective_date_bounds(self) -> tuple[date, date] | None:
        orders = self.store.query_orders()
        if not orders:
            return None
        events = self._batch_events([o["order_no"] for o in orders])
        days = [
            self._parse_beijing_dt(
                self._effective_order(o, events.get(o["order_no"], []))["purchased_at"]
            ).date()
            for o in orders
        ]
        return min(days), max(days)

    def build_report(
        self,
        start_date: date,
        end_date: date,
        *,
        source: str | None = None,
        focus_week_start: date | None = None,
    ) -> dict[str, Any]:
        if start_date > end_date:
            raise Stage3ValidationError("日期区间倒置：start_date 不能晚于 end_date")
        clean_source: str | None = None
        unspecified_only = False
        if source is not None:
            if not isinstance(source, str) or not source.strip():
                raise Stage3ValidationError("source 必须是非空字符串或不传")
            clean_source = source.strip()
            if clean_source == "__unspecified__":
                # 商家选填后的“未指定来源”显式筛选值：只选 source 为空的单据，不与全部来源混用。
                unspecified_only = True
            elif len(clean_source) > 200:
                raise Stage3ValidationError("source 长度不能超过 200 个字符")

        if unspecified_only:
            details = [d for d in self.store.query_orders() if not (d.get("source") or "").strip()]
        else:
            details = self.store.query_orders(source=clean_source)
        # 批量预取复核事件；采购时间更正批准后按当前生效采购时间重新归入自然日/自然周，
        # 原单时间保留在 order_detail。日期过滤仍在 Python 侧按生效采购时间执行，
        # 避免更正跨日后按原单日期下推造成漏单/混单。
        events_map = self._batch_events([d["order_no"] for d in details])
        scoped_details: list[dict[str, Any]] = []
        for detail in details:
            effective = self._effective_order(detail, events_map.get(detail["order_no"], []))
            effective_day = self._parse_beijing_dt(effective["purchased_at"]).date()
            if start_date <= effective_day <= end_date:
                scoped_details.append(detail)
        confirm_cache: dict[tuple[str, str], dict[str, Any]] = {}

        def confirm_for(username: str, week_start: date) -> dict[str, Any]:
            key = (username, week_start.isoformat())
            if key not in confirm_cache:
                confirm_cache[key] = self.week_confirmation_state(
                    username, week_start, week_start + timedelta(days=6)
                )
            return confirm_cache[key]

        caches = self._batch_caches([d["order_no"] for d in scoped_details])
        order_entries: list[dict[str, Any]] = []
        for detail in scoped_details:
            cache = caches[detail["order_no"]]
            owner = cache["owner"]
            effective = self._effective_order(detail, cache["events"])
            week_start = _week_start_of(self._parse_beijing_dt(effective["purchased_at"]).date())
            confirmation = confirm_for(owner, week_start) if owner else None
            entry = self._assemble_order(detail, confirmation, cache=cache)
            order_entries.append(entry)
        order_entries.sort(
            key=lambda item: (
                0 if not item["voided"] else 1,
                item["issue_priority"],
                item["purchased_at"],
                item["order_no"],
            )
        )

        all_order_nos = {item["order_no"] for item in order_entries}
        active_entries = [item for item in order_entries if not item["voided"]]
        voided_entries = [item for item in order_entries if item["voided"]]

        anomalies: list[dict[str, Any]] = []
        for entry in order_entries:
            anomalies.extend(entry["anomalies"])

        # 防御性核对：历史数据中若存在“已作废但仍有生效退款/报销流水”的单据，
        # 不允许这些流水静默消失——单独列示并列为高优先级异常，供管理员核查。
        voided_with_finance: list[dict[str, Any]] = []
        for entry in voided_entries:
            if (
                _decimal(entry["order_refund"], "order_refund") != 0
                or _decimal(entry["subsequent_refund"], "subsequent_refund") != 0
                or _decimal(entry["reimbursed"], "reimbursed") != 0
            ):
                voided_with_finance.append(
                    {
                        "order_no": entry["order_no"],
                        "purchaser": entry["purchaser_display"],
                        "paid": entry["paid"],
                        "order_refund": entry["order_refund"],
                        "subsequent_refund": entry["subsequent_refund"],
                        "total_refund": entry["total_refund"],
                        "reimbursed": entry["reimbursed"],
                        "unreimbursed": entry["unreimbursed"],
                    }
                )
                anomalies.append(
                    {
                        "type": "voided_with_finance",
                        "label": ANOMALY_META["voided_with_finance"][0],
                        "priority": ANOMALY_META["voided_with_finance"][1],
                        "order_no": entry["order_no"],
                        "owner_username": entry["owner_username"],
                        "purchaser": entry["purchaser"],
                        "source": entry["source"],
                        "purchased_at": entry["purchased_at"],
                        "line_no": None,
                        "detail": (
                            f"历史作废单仍有生效流水：原单退款 {entry['order_refund']} 元、"
                            f"后续退款 {entry['subsequent_refund']} 元、报销 {entry['reimbursed']} 元、"
                            f"未报销 {entry['unreimbursed']} 元；未计入有效单据合计，请管理员核查原单与流水"
                        ),
                    }
                )

        # 采购人 × 自然周确认状态：枚举与查询区间相交的每个自然周，按采购人独立判断。
        # 整周收件/确认状态按全部来源 + 采购人计算；received_in_scope 只反映当前日期/来源范围命中。
        if focus_week_start is None:
            focus_week_start = _week_start_of(start_date)
        focus_end = focus_week_start + timedelta(days=6)
        intersect_weeks = _intersecting_weeks(start_date, end_date)
        purchaser_rows: list[dict[str, Any]] = []
        unreceived_weeks: list[dict[str, Any]] = []
        if self.auth is not None:
            for user in self.auth.list_active_purchasers():
                username = user["username"]
                display_name = user.get("display_name") or username
                user_entries = [e for e in order_entries if e["owner_username"] == username]
                entries_by_week: dict[str, list[dict[str, Any]]] = {}
                for entry in user_entries:
                    entry_ws = _week_start_of(
                        self._parse_beijing_dt(entry["purchased_at"]).date()
                    ).isoformat()
                    entries_by_week.setdefault(entry_ws, []).append(entry)

                week_states: list[dict[str, Any]] = []
                for week_start, week_end in intersect_weeks:
                    ws_text = week_start.isoformat()
                    state = confirm_for(username, week_start)
                    in_scope_entries = entries_by_week.get(ws_text, [])
                    in_scope = bool(in_scope_entries)
                    source_filtered = clean_source is not None
                    # 来源筛选下当前来源无命中、但其他来源整周已交：只标“筛选无匹配”，不算整周未交。
                    if source_filtered and not in_scope and state["has_data"]:
                        week_kind = "scope_no_match"
                    else:
                        week_kind = state["status"]
                    week_states.append(
                        {
                            "week_start": ws_text,
                            "week_end": week_end.isoformat(),
                            "status": state["status"],
                            "status_label": _week_status_label(state["status"]),
                            "week_kind": week_kind,
                            "has_data": bool(state["has_data"]),
                            "received": bool(state["received"]),
                            "received_in_scope": in_scope,
                            "submission_confirmed": state["submission_confirmed"],
                            "confirmed": state["confirmed"],
                            "needs_reconfirmation": state["needs_reconfirmation"],
                            "order_count": len(in_scope_entries),
                            "order_nos": [e["order_no"] for e in in_scope_entries],
                        }
                    )
                    if week_kind == "not_received" and clean_source is None:
                        unreceived_detail = (
                            f"采购人 {display_name}（{username}）{ws_text} 至 "
                            f"{week_end.isoformat()} 未收到采购资料（不代表零采购）"
                        )
                        label, priority = ANOMALY_META["unreceived"]
                        anomalies.append(
                            {
                                "type": "unreceived",
                                "label": label,
                                "priority": priority,
                                "order_no": None,
                                "owner_username": username,
                                "purchaser": display_name,
                                "source": clean_source or "",
                                "purchased_at": None,
                                "line_no": None,
                                "detail": unreceived_detail,
                                "week_start": ws_text,
                                "week_end": week_end.isoformat(),
                            }
                        )
                        unreceived_weeks.append(
                            {
                                "username": username,
                                "display_name": display_name,
                                "week_start": ws_text,
                                "week_end": week_end.isoformat(),
                                "status": state["status"],
                                "status_label": _week_status_label(state["status"]),
                            }
                        )

                # 展示周（focus week）沿用既有口径，供旧字段/旧客户端与单周预检使用。
                focus_state = next(
                    (w for w in week_states if w["week_start"] == focus_week_start.isoformat()),
                    week_states[0] if week_states else None,
                )
                if focus_state is None:
                    continue
                focus_back = confirm_for(username, focus_week_start)
                user_missing: list[str] = []
                for entry in user_entries:
                    user_missing.extend(
                        f"{entry['order_no']}：{item}" for item in entry["missing_items"]
                    )
                week_has_data = bool(focus_back["has_data"])
                received_in_scope = bool(user_entries)
                is_unreceived = focus_state["status"] == "not_received"
                if is_unreceived:
                    scope_message = (
                        f"本周尚未收到{display_name}的资料。未收到不等于没有采购。"
                    )
                elif not received_in_scope:
                    if clean_source is not None:
                        scope_message = "所选期间该来源没有采购单。"
                    elif focus_back["submission_confirmed"]:
                        scope_message = (
                            "所选日期没有符合条件的采购单。本周资料已收到，采购人已确认。"
                        )
                    else:
                        scope_message = (
                            "所选日期没有符合条件的采购单。本周资料已收到，待采购人确认。"
                        )
                else:
                    scope_message = None
                row = {
                    "username": username,
                    "display_name": display_name,
                    "week_start": focus_week_start.isoformat(),
                    "week_end": focus_end.isoformat(),
                    "status": focus_state["status"],
                    "status_label": focus_state["status_label"],
                    "received": focus_back["received"],
                    "has_data": week_has_data,
                    "received_in_scope": received_in_scope,
                    "week_submitted": focus_back["has_data"],
                    "submission_confirmed": focus_back["submission_confirmed"],
                    "confirmed": focus_back["confirmed"],
                    "needs_reconfirmation": focus_back["needs_reconfirmation"],
                    "last_confirmed_at": focus_back["last_confirmed_at"],
                    "confirmed_at": focus_back["confirmed_at"],
                    "confirmation_count": focus_back["confirmation_count"],
                    "confirmation_history": focus_back["confirmation_history"],
                    "latest_confirmation_type": (
                        focus_back["confirmation_history"][0].get("confirmation_type")
                        if focus_back["confirmation_history"]
                        else None
                    ),
                    "order_count": len(user_entries),
                    "order_nos": [e["order_no"] for e in user_entries],
                    "missing_items": user_missing,
                    "complete": (
                        focus_back["submission_confirmed"]
                        and not user_missing
                        and week_has_data
                    ),
                    "not_received_is_not_zero": is_unreceived,
                    "scope_message": scope_message,
                    "weeks": week_states,
                }
                purchaser_rows.append(row)

        anomalies.sort(
            key=lambda a: (
                a["priority"],
                a.get("order_no") or "",
                a.get("line_no") or 0,
                a.get("owner_username") or "",
            )
        )

        # 跨周流水（entry_date 在范围内但采购单不在范围内）
        cross_week_entries: list[dict[str, Any]] = []
        with self._sf() as session:
            period_rows = session.scalars(
                select(FinanceEntry).where(
                    FinanceEntry.entry_date >= start_date.isoformat(),
                    FinanceEntry.entry_date <= end_date.isoformat(),
                ).order_by(FinanceEntry.entry_date.asc(), FinanceEntry.created_at.asc())
            ).all()
        for row in period_rows:
            if row.order_no in all_order_nos:
                continue
            item = self._entry_dict(row)
            try:
                detail = self.store.get_order(row.order_no)
            except StoreValidationError:
                detail = None
            if detail is not None:
                order_source = (detail.get("source") or "").strip()
                if clean_source is not None:
                    if unspecified_only:
                        if order_source:
                            continue
                    elif order_source != clean_source:
                        continue
                finance = self.finance_summary(row.order_no, detail)
                item["cross_week"] = True
                item["order_purchaser"] = detail.get("purchaser", "")
                item["order_source"] = order_source
                item["order_purchased_at_beijing"] = _beijing_iso(detail["purchased_at"])
                item["order_total_refund"] = finance["total_refund"]
                item["order_reimbursed"] = finance["reimbursed"]
                item["order_unreimbursed_after"] = finance["unreimbursed"]
                item["order_settled_after"] = finance["settled"]
                cross_week_entries.append(item)

        # 汇总（仅有效单据；作废单列）
        subtotal_total = sum((_decimal(e["subtotal_total"], "subtotal") for e in active_entries), Decimal("0"))
        paid_total = sum((_decimal(e["paid"], "paid") for e in active_entries), Decimal("0"))
        order_refund_total = sum((_decimal(e["order_refund"], "refund") for e in active_entries), Decimal("0"))
        subsequent_refund_total = sum((_decimal(e["subsequent_refund"], "refund") for e in active_entries), Decimal("0"))
        total_refund_total = sum((_decimal(e["total_refund"], "refund") for e in active_entries), Decimal("0"))
        reimbursed_total = sum((_decimal(e["reimbursed"], "reimbursed") for e in active_entries), Decimal("0"))
        unreimbursed_total = sum((_decimal(e["unreimbursed"], "unreimbursed") for e in active_entries), Decimal("0"))
        unsettled_orders = [
            {
                "order_no": e["order_no"],
                "purchaser": e["purchaser_display"],
                "source": e["source"],
                "purchased_at_beijing": e["purchased_at_beijing"],
                "paid": e["paid"],
                "total_refund": e["total_refund"],
                "reimbursed": e["reimbursed"],
                "unreimbursed": e["unreimbursed"],
            }
            for e in active_entries
            if not e["settled"]
        ]
        unsettled_total = sum((_decimal(e["unreimbursed"], "unreimbursed") for e in unsettled_orders), Decimal("0"))
        missing_items: list[str] = []
        for e in active_entries:
            missing_items.extend(f"{e['order_no']}：{m}" for m in e["missing_items"])
        anomaly_counter = Counter(a["type"] for a in anomalies)
        summary = {
            "order_count": len(order_entries),
            "active_order_count": len(active_entries),
            "voided_order_count": len(voided_entries),
            "voided_with_finance_order_count": len(voided_with_finance),
            "voided_with_finance_refund_total": _money(
                sum((_decimal(v["total_refund"], "refund") for v in voided_with_finance), Decimal("0"))
            ),
            "voided_with_finance_reimbursed_total": _money(
                sum((_decimal(v["reimbursed"], "reimbursed") for v in voided_with_finance), Decimal("0"))
            ),
            "voided_with_finance_unreimbursed_total": _money(
                sum((_decimal(v["unreimbursed"], "unreimbursed") for v in voided_with_finance), Decimal("0"))
            ),
            "voided_with_finance_orders": voided_with_finance,
            "line_count": sum(e["line_count"] for e in active_entries),
            "photo_count": sum(e["photo_count"] for e in active_entries),
            "subtotal_total": _money(subtotal_total),
            "paid_total": _money(paid_total),
            "order_refund_total": _money(order_refund_total),
            "subsequent_refund_total": _money(subsequent_refund_total),
            "total_refund_total": _money(total_refund_total),
            "reimbursed_total": _money(reimbursed_total),
            "unreimbursed_total": _money(unreimbursed_total),
            "settled_count": sum(1 for e in active_entries if e["settled"]),
            "unsettled_count": len(unsettled_orders),
            "unsettled_total": _money(unsettled_total),
            "anomaly_count": len(anomalies),
            "anomaly_counts": dict(sorted(anomaly_counter.items())),
            "missing_count": len(missing_items),
            "missing_items": missing_items,
            "purchaser_count": len(purchaser_rows),
            "unconfirmed_purchasers": [p["username"] for p in purchaser_rows if not p["confirmed"]],
            "unreceived_purchasers": [
                p["username"] for p in purchaser_rows if p["status"] == "not_received"
            ],
            "unreceived_weeks": unreceived_weeks,
            "week_count": len(intersect_weeks),
            "week_ranges": [
                {"week_start": ws.isoformat(), "week_end": we.isoformat()}
                for ws, we in intersect_weeks
            ],
            "min_issue_priority": min((e["issue_priority"] for e in active_entries), default=99),
        }
        return {
            "generated_at": _utcnow().isoformat(),
            "filters": {
                "start_date": start_date.isoformat(),
                "end_date": end_date.isoformat(),
                "source": clean_source,
                "focus_week_start": focus_week_start.isoformat(),
                "focus_week_end": focus_end.isoformat(),
            },
            "scope_note": (
                "日期按北京时间（UTC+8）自然日筛选；采购人周确认按周一至周日自然周；"
                "未收到资料不代表零采购；复称差异不自动扣款；作废单据保留原件但不计入有效汇总。"
            ),
            "purchasers": purchaser_rows,
            "orders": order_entries,
            "anomalies": anomalies,
            "summary": summary,
            "unsettled_orders": unsettled_orders,
            "cross_week_entries": cross_week_entries,
            "missing_items": missing_items,
            "basis": {
                "date": "北京时间（UTC+8）自然日；自然周为周一至周日",
                "money": "十进制精确计算到分；整单金额只计一次；未报销=实付-原单退款-后续退款-累计报销；复称差异不自动扣款",
                "voided": "作废仅追加记录并保留原件；有效汇总与未结清单不计入已作废单",
                "not_received": "未收到采购资料不代表零采购，不能当作零金额",
                "review": "采购人自报复称、资料核对、本人现场抽查三类严格区分；已核对后内容变化需重新核对",
            },
        }

    def dashboard(
        self,
        *,
        week_start: str | None = None,
        start_date: str | None = None,
        end_date: str | None = None,
        source: str | None = None,
    ) -> dict[str, Any]:
        if week_start is not None and (start_date is not None or end_date is not None):
            raise Stage3ValidationError("week_start 与 start_date/end_date 不能同时使用")
        if week_start is not None:
            start, end = _parse_week_start(week_start)
            focus = start
        else:
            if start_date is None and end_date is None:
                today = datetime.now(BEIJING_TZ).date()
                start = _week_start_of(today)
                end = start + timedelta(days=6)
                focus = start
            else:
                if start_date is None or end_date is None:
                    raise Stage3ValidationError("日期范围查询必须同时提供 start_date 和 end_date")
                start = _parse_date(start_date, "start_date")
                end = _parse_date(end_date, "end_date")
                focus = _week_start_of(start)
        report = self.build_report(start, end, source=source, focus_week_start=focus)
        all_orders = self.store.query_orders()
        options = {o["source"] for o in all_orders if (o.get("source") or "").strip()}
        if any(not (o.get("source") or "").strip() for o in all_orders):
            options.add("__unspecified__")
        report["source_options"] = sorted(options)
        return report

    def admin_order_detail(self, order_no: str) -> dict[str, Any]:
        key = _order_no(order_no)
        detail = self._load_order(key)
        entry = self._assemble_order_with_confirmation(detail)
        entry["cases"] = self.list_cases(order_no=key)
        return entry

    # ---------- 封账 ----------
    def precheck_closing(self, week_start: str, *, source: str | None = None) -> dict[str, Any]:
        start, end = _parse_week_start(week_start)
        clean_source = source.strip() if isinstance(source, str) and source.strip() else None
        report = self.build_report(start, end, source=clean_source, focus_week_start=start)
        summary = report["summary"]
        blockers: list[str] = []
        warnings: list[str] = []
        if summary["active_order_count"] == 0:
            blockers.append("所选周/来源没有有效采购单，不能封账；无数据不代表零采购")
        # 采购人周确认：周报内有效单据的采购人必须已确认所属周
        active_entries = [e for e in report["orders"] if not e["voided"]]
        seen_users: set[str] = set()
        unconfirmed: list[dict[str, Any]] = []
        for entry in active_entries:
            owner = entry.get("owner_username")
            if not owner or owner in seen_users:
                continue
            seen_users.add(owner)
            state = entry.get("confirmation")
            if state is None or state["status"] != "confirmed":
                unconfirmed.append(
                    {
                        "username": owner,
                        "purchaser": entry["purchaser_display"],
                        "status": state["status"] if state else "not_received",
                        "week_start": state["week_start"] if state else start.isoformat(),
                    }
                )
        for row in unconfirmed:
            blockers.append(
                f"采购人 {row['purchaser']}（{row['username']}）所属周资料状态为 "
                f"{_week_status_label(row['status'])}，"
                "须采购人明确确认且数据未再变化后才能封账"
            )
        unreceived = [
            {"username": p["username"], "display_name": p["display_name"]}
            for p in report["purchasers"]
            if p["status"] == "not_received"
        ]
        if unreceived and clean_source is None:
            for p in unreceived:
                warnings.append(
                    f"采购人 {p['display_name']}（{p['username']}）本周未收到采购资料（不代表零采购），须明确确认"
                )
        if summary["missing_items"]:
            warnings.append(f"存在 {len(summary['missing_items'])} 项缺项（缺复称/缺照片等），封账快照将记录缺项清单")
        if report["anomalies"]:
            warnings.append(f"存在 {len(report['anomalies'])} 条异常/更正/未结提示，封账快照将固定当时状态")
        if report["unsettled_orders"]:
            warnings.append(f"存在 {len(report['unsettled_orders'])} 单未结清（未结清单将写入封账快照）")
        if report["cross_week_entries"]:
            warnings.append(f"本周含 {len(report['cross_week_entries'])} 条跨周流水")
        requires_issues_ack = bool(
            report["anomalies"]
            or summary["missing_items"]
            or report["unsettled_orders"]
            or report["cross_week_entries"]
        )
        requires_unreceived_ack = bool(unreceived and clean_source is None)
        return {
            "week_start": start.isoformat(),
            "week_end": end.isoformat(),
            "source": clean_source,
            "generated_at": _utcnow().isoformat(),
            "can_close": not blockers,
            "blockers": blockers,
            "warnings": warnings,
            "unconfirmed_purchasers": unconfirmed,
            "unreceived_purchasers": unreceived,
            "missing_items": summary["missing_items"],
            "unsettled_orders": report["unsettled_orders"],
            "anomalies": report["anomalies"],
            "cross_week_entries": report["cross_week_entries"],
            "purchasers": report["purchasers"],
            "summary": summary,
            "requires_issues_ack": requires_issues_ack,
            "requires_unreceived_ack": requires_unreceived_ack,
            "required_acknowledgements": (
                (["issues"] if requires_issues_ack else [])
                + (["unreceived"] if requires_unreceived_ack else [])
            ),
            "notice": "未收到资料不代表零采购；缺项、未结与异常须明确确认后固定进封账快照",
        }

    def create_closing(
        self,
        week_start: str,
        *,
        source: str | None = None,
        note: str = "",
        acknowledge_issues: bool = False,
        acknowledge_unreceived: bool = False,
        actor: str,
        role: str = "admin",
    ) -> dict[str, Any]:
        if role != "admin":
            raise Stage3ValidationError("仅管理员可封账；采购人不能封账")
        start, end = _parse_week_start(week_start)
        clean_source = source.strip() if isinstance(source, str) and source.strip() else ""
        clean_note = _clean_text(note, "note", required=False, max_len=1000)
        with self._close_lock:
            precheck = self.precheck_closing(start.isoformat(), source=clean_source or None)
            if not precheck["can_close"]:
                raise Stage3ConflictError("封账前检查未通过：" + "；".join(precheck["blockers"]))
            if precheck["requires_issues_ack"] and not acknowledge_issues:
                raise Stage3ConflictError(
                    "封账前仍有缺项、未结或异常，必须明确确认 acknowledge_issues=true 后才能封账"
                )
            if precheck["requires_unreceived_ack"] and not acknowledge_unreceived:
                raise Stage3ConflictError(
                    "存在未收到本周采购资料的采购人（不代表零采购），必须明确确认 acknowledge_unreceived=true 后才能封账"
                )
            # 预检后不得直接信任旧结果：订单提交、复核、退款/报销与封账提交共用同一互斥门。
            # 重新校验通过与读报告、写快照在锁内完成，避免预检后补传新单仍被封进过期快照。
            with self._mutation_lock:
                fresh = self.precheck_closing(start.isoformat(), source=clean_source or None)
                if not fresh["can_close"]:
                    raise Stage3ConflictError(
                        "封账前数据已变化，本次封账未写入；请重新核对最新资料并确认后再提交："
                        + "；".join(fresh["blockers"])
                    )
                if fresh["requires_issues_ack"] and not acknowledge_issues:
                    raise Stage3ConflictError(
                        "封账前数据已变化且仍有缺项、未结或异常，请重新核对并明确确认 acknowledge_issues=true 后再封账"
                    )
                if fresh["requires_unreceived_ack"] and not acknowledge_unreceived:
                    raise Stage3ConflictError(
                        "封账前采购人资料已变化，请重新核对未收到资料名单并明确确认 acknowledge_unreceived=true 后再封账"
                    )
                precheck = fresh
                return self._create_closing_locked(
                    start=start,
                    end=end,
                    clean_source=clean_source,
                    clean_note=clean_note,
                    actor=actor,
                    precheck=precheck,
                    acknowledge_issues=acknowledge_issues,
                    acknowledge_unreceived=acknowledge_unreceived,
                )

    def _create_closing_locked(
        self,
        *,
        start: date,
        end: date,
        clean_source: str,
        clean_note: str,
        actor: str,
        precheck: dict[str, Any],
        acknowledge_issues: bool,
        acknowledge_unreceived: bool,
    ) -> dict[str, Any]:
        report = self.build_report(
            start, end, source=clean_source or None, focus_week_start=start
        )
        with self._sf() as session:
            max_version = session.scalar(
                select(func.max(WeeklyClosing.version)).where(
                    WeeklyClosing.week_start == start.isoformat(),
                    WeeklyClosing.scope_source == clean_source,
                )
            )
            version = int(max_version or 0) + 1
            scope_key = "ALL" if not clean_source else "SRC-" + _sha256_text(clean_source)[:8]
            closing_id = f"CLOSE-{start.isoformat()}-{scope_key}-v{version}"
            closed_at = _utcnow()
            snapshot = {
                "schema_version": "stage3-closing-v1",
                "closing_id": closing_id,
                "week_start": start.isoformat(),
                "week_end": end.isoformat(),
                "version": version,
                "scope": {
                    "source": clean_source or None,
                    "label": _source_scope_label(clean_source),
                },
                "closed_at": closed_at.isoformat(),
                "closed_at_beijing": closed_at.astimezone(BEIJING_TZ).isoformat(),
                "closed_by": actor,
                "note": clean_note,
                "acknowledged": {
                    "issues": bool(acknowledge_issues),
                    "unreceived": bool(acknowledge_unreceived),
                },
                "precheck_warnings": precheck["warnings"],
                "report": report,
                "summary": report["summary"],
                "purchasers": report["purchasers"],
                "anomalies": report["anomalies"],
                "missing_items": report["missing_items"],
                "unsettled_orders": report["unsettled_orders"],
                "cross_week_entries": report["cross_week_entries"],
            }
            snapshot_json = json.dumps(snapshot, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
            snapshot_sha = _sha256_text(snapshot_json)
            closings_dir = (self.data_dir or Path("./stage3_data")) / "closings"
            closings_dir.mkdir(parents=True, exist_ok=True)
            snapshot_path = (closings_dir / f"{closing_id}.json").resolve()
            tmp = snapshot_path.with_suffix(".json.tmp")
            tmp.write_text(snapshot_json, encoding="utf-8")
            tmp.replace(snapshot_path)
            row = WeeklyClosing(
                closing_id=closing_id,
                week_start=start.isoformat(),
                week_end=end.isoformat(),
                scope_source=clean_source,
                version=version,
                closed_at=closed_at,
                closed_by=actor,
                note=clean_note,
                acknowledge_issues=bool(acknowledge_issues),
                acknowledge_unreceived=bool(acknowledge_unreceived),
                snapshot_json=snapshot_json,
                snapshot_path=str(snapshot_path),
                snapshot_sha256=snapshot_sha,
            )
            session.add(row)
            try:
                session.commit()
            except IntegrityError as exc:
                session.rollback()
                raise Stage3ConflictError("封账版本并发冲突，请重试") from exc
            session.refresh(row)
            return self._closing_summary(row) | {"precheck": precheck}

    @staticmethod
    def _closing_summary(row: WeeklyClosing) -> dict[str, Any]:
        snapshot = _loads(row.snapshot_json)
        return {
            "closing_id": row.closing_id,
            "week_start": row.week_start,
            "week_end": row.week_end,
            "scope_source": row.scope_source or None,
            "source": row.scope_source or None,
            "scope_label": _source_scope_label(row.scope_source or None),
            "version": row.version,
            "closed_at": _iso(row.closed_at),
            "closed_at_beijing": _beijing_iso(row.closed_at) if row.closed_at else None,
            "closed_by": row.closed_by,
            "note": row.note,
            "acknowledge_issues": bool(row.acknowledge_issues),
            "acknowledge_unreceived": bool(row.acknowledge_unreceived),
            "snapshot_sha256": row.snapshot_sha256,
            "snapshot_path": row.snapshot_path,
            "summary": snapshot.get("summary", {}),
            "unsettled_orders": snapshot.get("unsettled_orders", []),
            "missing_items": snapshot.get("missing_items", []),
            "anomaly_count": len(snapshot.get("anomalies", [])),
            "purchasers": snapshot.get("purchasers", []),
        }

    def list_closings(self, week_start: str | None = None) -> list[dict[str, Any]]:
        stmt = select(WeeklyClosing)
        if week_start:
            start, _ = _parse_week_start(week_start)
            stmt = stmt.where(WeeklyClosing.week_start == start.isoformat())
        stmt = stmt.order_by(WeeklyClosing.closed_at.desc(), WeeklyClosing.version.desc())
        with self._sf() as session:
            return [self._closing_summary(row) for row in session.scalars(stmt).all()]

    def get_closing_snapshot(self, closing_id: str) -> dict[str, Any]:
        clean = _clean_text(closing_id, "closing_id", required=True, max_len=120)
        with self._sf() as session:
            row = session.scalars(
                select(WeeklyClosing).where(WeeklyClosing.closing_id == clean)
            ).first()
            if row is None:
                raise Stage3NotFoundError(f"封账版本不存在：{clean}")
            snapshot = _loads(row.snapshot_json)
            if not isinstance(snapshot, dict):
                raise Stage3ConflictError("封账快照内容损坏")
            snapshot["snapshot_sha256"] = row.snapshot_sha256
            snapshot["snapshot_path"] = row.snapshot_path
            return snapshot

    # ---------- 导出（委托 purchase_export） ----------
    def _resolve_live_range(
        self,
        *,
        month: str | None,
        week_start: str | None,
        start_date: str | None,
        end_date: str | None,
        source: str | None,
    ) -> tuple[date, date, str]:
        provided = [v is not None for v in (month, week_start, start_date, end_date)]
        if month is not None:
            if week_start is not None or start_date is not None or end_date is not None:
                raise Stage3ValidationError("month、week_start、start_date/end_date 只能选择一种范围方式")
            if not isinstance(month, str) or _MONTH_PATTERN.fullmatch(month.strip()) is None:
                raise Stage3ValidationError("month 格式必须为 YYYY-MM")
            year, mon = (int(x) for x in month.strip().split("-"))
            import calendar

            start = date(year, mon, 1)
            end = date(year, mon, calendar.monthrange(year, mon)[1])
            label = f"{month.strip()}"
        elif week_start is not None:
            if start_date is not None or end_date is not None:
                raise Stage3ValidationError("week_start 与 start_date/end_date 不能同时使用")
            start, end = _parse_week_start(week_start)
            label = f"周{start.isoformat()}_{end.isoformat()}"
        elif start_date is not None or end_date is not None:
            if start_date is None or end_date is None:
                raise Stage3ValidationError("日期范围导出必须同时提供 start_date 和 end_date")
            start = _parse_date(start_date, "start_date")
            end = _parse_date(end_date, "end_date")
            if start > end:
                raise Stage3ValidationError("日期区间倒置：start_date 不能晚于 end_date")
            label = f"{start.isoformat()}_{end.isoformat()}"
        else:
            if not any(provided):
                raise Stage3ValidationError("导出必须提供 month、week_start、start_date/end_date 或 closing_id")
            raise Stage3ValidationError("导出范围参数不完整")
        clean_source = None
        if source is not None:
            if not isinstance(source, str) or not source.strip():
                raise Stage3ValidationError("source 必须是非空字符串或不传")
            clean_source = source.strip()
            if len(clean_source) > 200:
                raise Stage3ValidationError("source 长度不能超过 200 个字符")
        return start, end, label

    def _prepare_export(
        self,
        *,
        month: str | None = None,
        week_start: str | None = None,
        start_date: str | None = None,
        end_date: str | None = None,
        source: str | None = None,
        closing_id: str | None = None,
    ) -> dict[str, Any]:
        generated_at = None
        generated_at_beijing = None
        if closing_id is not None:
            if any(v is not None for v in (month, week_start, start_date, end_date, source)):
                raise Stage3ValidationError("指定封账版导出不能同时传入 month/week_start/start_date/end_date/source")
            snapshot = self.get_closing_snapshot(closing_id)
            report = snapshot.get("report")
            if not isinstance(report, dict):
                raise Stage3ConflictError("封账快照缺少报告内容")
            generated_at = snapshot.get("closed_at") or _utcnow().isoformat()
            generated_at_beijing = snapshot.get("closed_at_beijing") or _beijing_iso(generated_at)
            scope_label = snapshot.get("scope", {}).get("label") or "全部来源"
            scope_source = snapshot.get("scope", {}).get("source")
            start_text = snapshot.get("week_start")
            end_text = snapshot.get("week_end")
            version = snapshot.get("closing_id") or closing_id
            mode = "closed"
            mode_label = "封账版"
            closing_meta = {
                "closing_id": snapshot.get("closing_id") or closing_id,
                "version": snapshot.get("version"),
                "closed_at": snapshot.get("closed_at"),
                "closed_at_beijing": snapshot.get("closed_at_beijing"),
                "closed_by": snapshot.get("closed_by"),
                "note": snapshot.get("note", ""),
                "snapshot_sha256": snapshot.get("snapshot_sha256"),
                "unsettled_orders": snapshot.get("unsettled_orders", []),
                "missing_items": snapshot.get("missing_items", []),
            }
            filters_text = [
                f"封账版本：{version}（第 {snapshot.get('version')} 版）",
                f"所属周：{start_text} 至 {end_text}（北京时间，周一至周日）",
                f"范围：{scope_label}",
            ]
            filename_label = f"封账版v{snapshot.get('version')}_{snapshot.get('closing_id')}"
            source_scope = scope_source
        else:
            start, end, label = self._resolve_live_range(
                month=month,
                week_start=week_start,
                start_date=start_date,
                end_date=end_date,
                source=source,
            )
            clean_source = source.strip() if isinstance(source, str) and source.strip() else None
            report = self.build_report(start, end, source=clean_source, focus_week_start=_week_start_of(start))
            start_text, end_text = start.isoformat(), end.isoformat()
            scope_label = _source_scope_label(clean_source)
            source_scope = clean_source
            version = "LIVE-" + _utcnow().strftime("%Y%m%dT%H%M%SZ")
            mode = "live"
            mode_label = "未封账当前数据"
            closing_meta = None
            filters_text = [
                f"导出状态：未封账（实时数据，导出编号 {version}）",
                f"日期范围：{start_text} 至 {end_text}（北京时间自然日，含首尾）",
                f"来源范围：{scope_label}",
            ]
            filename_label = label + ("_" + _sha256_text(clean_source)[:6] if clean_source else "")
        # 缺项说明：封账版取快照；实时取报告
        missing_items = (
            closing_meta["missing_items"] if closing_meta is not None else report.get("missing_items", [])
        )
        unsettled_orders = (
            closing_meta["unsettled_orders"] if closing_meta is not None else report.get("unsettled_orders", [])
        )
        if generated_at is None:
            generated_at = _utcnow().isoformat()
        if generated_at_beijing is None:
            generated_at_beijing = _utcnow().astimezone(BEIJING_TZ).isoformat()
        export_info = {
            "mode": mode,
            "mode_label": mode_label,
            "version": version,
            "scope_label": scope_label,
            "source_scope": source_scope,
            "start_date": start_text,
            "end_date": end_text,
            "filters_text": filters_text,
            "closing": closing_meta,
            "missing_items": missing_items,
            "unsettled_orders": unsettled_orders,
            "filename_label": filename_label,
            "generated_at": generated_at,
            "generated_at_beijing": generated_at_beijing,
            "basis_lines": [
                "日期与周：北京时间（UTC+8）自然日；自然周为周一至周日；跨月周按采购日期所属自然日归入对应月份，不重复归档。",
                "金额：十进制精确计算，逐项四舍五入到分；整单实付/退款/报销只计一次，多行不重复计算整单金额。",
                "未报销余额 = 实付 - 原单退款 - 后续退款 - 累计报销；复称差异不自动扣款。",
                "作废单据保留原件与历史，但不计入有效汇总；封账版只读取封账时快照，迟到资料与更正留新版本。",
                "未收到采购资料不代表零采购；缺项与未结清单以当时快照为准。",
                "采购人自报复称、资料核对与本人现场抽查严格区分；采购人不能确认报销、核对或封账。",
            ],
        }
        return {"report": report, "export_info": export_info}

    def export_excel(
        self,
        *,
        month: str | None = None,
        week_start: str | None = None,
        start_date: str | None = None,
        end_date: str | None = None,
        source: str | None = None,
        closing_id: str | None = None,
    ) -> dict[str, Any]:
        from purchase_export import build_excel_workbook

        prepared = self._prepare_export(
            month=month,
            week_start=week_start,
            start_date=start_date,
            end_date=end_date,
            source=source,
            closing_id=closing_id,
        )
        info = prepared["export_info"]
        content = build_excel_workbook(prepared["report"], info)
        filename = f"食堂采购账目_{info['filename_label']}_{_safe_slug(info['scope_label'])}.xlsx"
        return {
            "content": content,
            "filename": filename,
            "media_type": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "info": info,
        }

    def export_photos_zip(
        self,
        *,
        month: str | None = None,
        week_start: str | None = None,
        start_date: str | None = None,
        end_date: str | None = None,
        source: str | None = None,
        closing_id: str | None = None,
    ) -> dict[str, Any]:
        from purchase_export import build_photos_zip

        if self.evidence is None:
            raise Stage3ConflictError("服务端未配置佐证照片目录，无法导出照片 ZIP")
        prepared = self._prepare_export(
            month=month,
            week_start=week_start,
            start_date=start_date,
            end_date=end_date,
            source=source,
            closing_id=closing_id,
        )
        info = prepared["export_info"]
        content, zip_meta = build_photos_zip(prepared["report"], info, self.evidence)
        filename = f"食堂采购照片_{info['filename_label']}_{_safe_slug(info['scope_label'])}.zip"
        info["zip_meta"] = zip_meta
        return {
            "content": content,
            "filename": filename,
            "media_type": "application/zip",
            "info": info,
            "zip_meta": zip_meta,
        }

    # ---------- 给 purchase_api 复用的校验/序列化函数 ----------
    @staticmethod
    def format_money(value: Decimal) -> str:
        return _money(value)


def _safe_slug(text: str) -> str:
    cleaned = re.sub(r"[^0-9A-Za-z\u4e00-\u9fff._-]+", "_", text).strip("_")
    return (cleaned or "全部来源")[:60]