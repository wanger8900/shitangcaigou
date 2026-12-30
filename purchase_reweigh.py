"""食堂采购单复称记录与更正留痕（Python 3.12 + FastAPI + 002 数据模型）。

本轮在现有 FastAPI 服务之上增加独立的复称历史表与接口，只追加复称记录，
不改写原采购单、原始明细和已有复称历史，不改变采购金额或重复记账。

对外主要接口：
    store = PurchaseReweighStore(purchase_store)
    store.create_tables()
    response = store.submit_reweigh(order_no, payload)
    result = store.get_reweighs(order_no)

设计要点：
    - 复称历史表 purchase_reweigh_events 使用独立的 SQLAlchemy metadata，
      不污染 002 PurchaseStore 的两张原始表，也不修改 purchase_store.py。
    - 表的唯一约束 (order_no, line_no, version) 保证同一行同一版本只成功一次；
      (order_no, event_id) 保证同一订单内客户端事件编号唯一，支持断网重传。
    - 校验、单位换算、差异与状态计算复用 purchase.calculate（001）和
      purchase_store（002）的时间校验与原始单模型；数据库连接复用
      purchase_store.engine，不另建数据库连接池。
    - 操作人固定取原采购单的 purchaser（采购人自报，不代表管理员核对）。
    - 所有复称数量/单位/时间只保存原始事件数据，派生的差异与状态在读取时
      重新调用 calculate 计算；历史行只插入，不更新、不删除。
"""

from __future__ import annotations

import re
import time
from collections.abc import Iterable, Mapping
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
from typing import Any

from sqlalchemy import (
    DateTime,
    Index,
    Integer,
    String,
    Text,
    UniqueConstraint,
    select,
)
from sqlalchemy.exc import IntegrityError, OperationalError
from sqlalchemy.orm import DeclarativeBase, Mapped, Session, mapped_column, sessionmaker

from purchase import (
    STATUS_INCOMPARABLE_UNIT,
    PurchaseValidationError,
    calculate,
)
from purchase_store import (
    PurchaseOrder,
    PurchaseOrderItem,
    PurchaseStore,
    PurchaseStoreError,
    StoreValidationError,
    _ensure_utc,
    _format_utc,
    _parse_purchased_at,
)

__all__ = [
    "ReweighBase",
    "PurchaseReweighEvent",
    "PurchaseReweighStore",
    "ReweighError",
    "ReweighNotFoundError",
    "ReweighConflictError",
    "create_reweigh_tables",
]

_MAX_ORDER_NO_LENGTH = 128
_MAX_EVENT_ID_LENGTH = 128
_MAX_UNIT_LENGTH = 50
_MAX_REASON_LENGTH = 1000
_ALLOWED_EVENT_FIELDS = frozenset(
    {
        "event_id",
        "line_no",
        "received",
        "received_unit",
        "weighed_at",
        "expected_version",
        "reason",
    }
)

_ORDER_NO_PATTERN = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_DECIMAL_PATTERN = re.compile(r"^[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)$")


class ReweighError(PurchaseStoreError):
    """复称记录业务异常基类。"""


class ReweighNotFoundError(ReweighError):
    """复称目标采购单或原采购明细行不存在。"""


class ReweighConflictError(ReweighError):
    """复称事件编号内容冲突或行版本冲突。"""


class ReweighBase(DeclarativeBase):
    """复称历史表独立 metadata，避免影响 002 PurchaseStore 的表集合。"""


class PurchaseReweighEvent(ReweighBase):
    """复称历史事件：只插入，不更新、不删除。"""

    __tablename__ = "purchase_reweigh_events"
    __table_args__ = (
        UniqueConstraint(
            "order_no",
            "event_id",
            name="uq_purchase_reweigh_events_order_event",
        ),
        UniqueConstraint(
            "order_no",
            "line_no",
            "version",
            name="uq_purchase_reweigh_events_order_line_version",
        ),
        Index("ix_purchase_reweigh_events_order_no", "order_no"),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    order_no: Mapped[str] = mapped_column(String(_MAX_ORDER_NO_LENGTH), nullable=False)
    line_no: Mapped[int] = mapped_column(Integer, nullable=False)
    event_id: Mapped[str] = mapped_column(String(_MAX_EVENT_ID_LENGTH), nullable=False)
    version: Mapped[int] = mapped_column(Integer, nullable=False)
    expected_version: Mapped[int] = mapped_column(Integer, nullable=False)
    received: Mapped[str] = mapped_column(Text, nullable=False)
    received_unit: Mapped[str] = mapped_column(String(_MAX_UNIT_LENGTH), nullable=False)
    weighed_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False
    )
    server_received_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False
    )
    reason: Mapped[str | None] = mapped_column(Text, nullable=True)
    operator: Mapped[str] = mapped_column(String(200), nullable=False)


def create_reweigh_tables(engine: Any) -> None:
    """在给定数据库引擎上创建复称历史表；可重复调用。"""
    ReweighBase.metadata.create_all(engine)


def _normalize_order_no(value: object) -> str:
    if not isinstance(value, str) or _ORDER_NO_PATTERN.fullmatch(value) is None:
        raise StoreValidationError(
            "order_no 只能包含 1 至 128 位英文字母、数字、短横线、下划线"
        )
    return value


def _format_quantity(value: Decimal) -> str:
    """数量规范十进制字符串：不用科学计数法，去掉小数末尾的零。"""
    text = format(value, "f")
    if "." in text:
        text = text.rstrip("0").rstrip(".")
    if text in ("", "-0", "+0"):
        return "0"
    return text


def _normalize_event_id(value: object) -> str:
    if not isinstance(value, str) or not value.strip():
        raise StoreValidationError("event_id 必须是非空字符串")
    text = value.strip()
    if len(text) > _MAX_EVENT_ID_LENGTH:
        raise StoreValidationError(
            f"event_id 长度不能超过 {_MAX_EVENT_ID_LENGTH} 个字符"
        )
    return text


def _normalize_line_no(value: object) -> int:
    if isinstance(value, bool) or not isinstance(value, int):
        raise StoreValidationError("line_no 必须是整数")
    if value < 1:
        raise StoreValidationError("line_no 必须是从 1 开始的明细行号")
    return value


def _normalize_expected_version(value: object) -> int:
    if isinstance(value, bool) or not isinstance(value, int):
        raise StoreValidationError("expected_version 必须是整数")
    if value < 0:
        raise StoreValidationError("expected_version 必须是非负整数")
    return value


def _normalize_received(value: object) -> str:
    if not isinstance(value, str):
        raise StoreValidationError("received 必须是十进制字符串")
    text = value.strip()
    if not text:
        raise StoreValidationError("received 不能为空")
    if _DECIMAL_PATTERN.fullmatch(text) is None:
        raise StoreValidationError(f"received 不是合法的十进制字符串：{value!r}")
    try:
        number = Decimal(text)
    except InvalidOperation as exc:  # 正则已拦截，保留防御性检查
        raise StoreValidationError(
            f"received 不是合法的十进制字符串：{value!r}"
        ) from exc
    if not number.is_finite():
        raise StoreValidationError(f"received 必须是有限数：{value!r}")
    if number < 0:
        raise StoreValidationError(f"received 不能为负数：{value!r}")
    return _format_quantity(number)


def _normalize_unit(value: object) -> str:
    if not isinstance(value, str) or not value.strip():
        raise StoreValidationError("received_unit 必须是非空字符串")
    text = value.strip()
    if len(text) > _MAX_UNIT_LENGTH:
        raise StoreValidationError(
            f"received_unit 长度不能超过 {_MAX_UNIT_LENGTH} 个字符"
        )
    return text


def _normalize_reason(value: object) -> str | None:
    if value is None:
        return None
    if not isinstance(value, str):
        raise StoreValidationError("reason 必须是字符串或 null")
    text = value.strip()
    if not text:
        return None
    if len(text) > _MAX_REASON_LENGTH:
        raise StoreValidationError(
            f"reason 长度不能超过 {_MAX_REASON_LENGTH} 个字符"
        )
    return text


def _parse_weighed_at(value: object) -> datetime:
    """沿用 002 的带时区 ISO 时间校验，并以 weighed_at 字段名报错。"""
    if not isinstance(value, str):
        raise StoreValidationError(
            "weighed_at 必须是带时区的 ISO 8601 时间字符串"
        )
    if not value.strip():
        raise StoreValidationError("weighed_at 不能为空")
    try:
        return _parse_purchased_at(value)
    except StoreValidationError as exc:
        message = str(exc).replace("purchased_at", "weighed_at")
        if "weighed_at" not in message:
            message = f"weighed_at 校验失败：{message}"
        raise StoreValidationError(message) from exc


def _normalize_payload(payload: object) -> dict[str, Any]:
    if not isinstance(payload, Mapping):
        raise StoreValidationError(
            "复称请求必须是包含 event_id、line_no、received、"
            "received_unit、weighed_at、expected_version、reason 的对象"
        )
    extra_fields = sorted(
        str(key) for key in payload.keys() if key not in _ALLOWED_EVENT_FIELDS
    )
    if extra_fields:
        raise StoreValidationError(
            f"不支持的字段：{', '.join(extra_fields)}；"
            "只接受 event_id、line_no、received、received_unit、"
            "weighed_at、expected_version、reason"
        )

    return {
        "event_id": _normalize_event_id(payload.get("event_id")),
        "line_no": _normalize_line_no(payload.get("line_no")),
        "received": _normalize_received(payload.get("received")),
        "received_unit": _normalize_unit(payload.get("received_unit")),
        "weighed_at": _parse_weighed_at(payload.get("weighed_at")),
        "expected_version": _normalize_expected_version(
            payload.get("expected_version")
        ),
        "reason": _normalize_reason(payload.get("reason")),
    }


def _calculate_line_accounting(
    item: PurchaseOrderItem,
    received: object,
    received_unit: object,
    *,
    write: bool,
) -> dict[str, Any]:
    """调用 001 calculate 计算某条原明细在指定复称值下的差异与状态。"""
    raw_item = {
        "name": item.name,
        "qty": item.qty,
        "unit": item.unit,
        "price": item.price,
        "received": received,
        "received_unit": received_unit,
    }
    try:
        result = calculate([raw_item], "0", refund="0", reimbursed="0")
    except PurchaseValidationError as exc:
        if write:
            raise StoreValidationError(f"复称核算校验失败：{exc}") from exc
        raise PurchaseStoreError(f"已保存复称记录无法核算：{exc}") from exc

    accounting = result["items"][0]
    # 原采购单允许记录单位不可比的实收，保留该状态供查看和更正。
    if write and accounting["status"] == STATUS_INCOMPARABLE_UNIT:
        raise StoreValidationError(
            f"复称单位 {received_unit!r} 与采购单位 {item.unit!r} 不可比较"
        )
    return accounting


def _event_content_matches(
    event: PurchaseReweighEvent, candidate: dict[str, Any]
) -> bool:
    """比较同 event_id 的重传内容（规范数值、UTC 时刻、去空白文本）。"""
    return (
        event.line_no == candidate["line_no"]
        and event.expected_version == candidate["expected_version"]
        and event.received == candidate["received"]
        and event.received_unit == candidate["received_unit"]
        and _ensure_utc(event.weighed_at) == candidate["weighed_at"]
        and event.reason == candidate["reason"]
    )


def _build_event_detail(
    event: PurchaseReweighEvent, item: PurchaseOrderItem
) -> dict[str, Any]:
    accounting = _calculate_line_accounting(
        item,
        event.received,
        event.received_unit,
        write=False,
    )
    return {
        "order_no": event.order_no,
        "line_no": event.line_no,
        "event_id": event.event_id,
        "version": event.version,
        "expected_version": event.expected_version,
        "received": event.received,
        "received_unit": event.received_unit,
        "received_in_purchase_unit": accounting["received_in_purchase_unit"],
        "difference": accounting["difference"],
        "difference_unit": accounting["difference_unit"],
        "status": accounting["status"],
        "status_label": accounting["status_label"],
        "difference_reason": accounting["difference_reason"],
        "weighed_at": _format_utc(event.weighed_at),
        "server_received_at": _format_utc(event.server_received_at),
        "reason": event.reason,
        "operator": event.operator,
    }


def _build_submit_response(
    event: PurchaseReweighEvent, item: PurchaseOrderItem
) -> dict[str, Any]:
    record = _build_event_detail(event, item)
    response = dict(record)
    response["record"] = dict(record)
    return response


def _find_event_by_id(
    session: Session, order_no: str, event_id: str
) -> PurchaseReweighEvent | None:
    return session.scalars(
        select(PurchaseReweighEvent).where(
            PurchaseReweighEvent.order_no == order_no,
            PurchaseReweighEvent.event_id == event_id,
        )
    ).one_or_none()


def _replay_or_conflict(
    event: PurchaseReweighEvent,
    candidate: dict[str, Any],
    items_by_line: dict[int, PurchaseOrderItem],
) -> dict[str, Any]:
    if not _event_content_matches(event, candidate):
        raise ReweighConflictError(
            f"复称事件编号 {candidate['event_id']!r} 已存在且内容不同，"
            "拒绝覆盖原记录"
        )
    item = items_by_line.get(event.line_no)
    if item is None:
        raise PurchaseStoreError(
            f"已保存复称记录对应的原明细第 {event.line_no} 行不存在"
        )
    return _build_submit_response(event, item)


def _is_sqlite_locked(exc: OperationalError) -> bool:
    text = str(exc).lower()
    return "locked" in text or "busy" in text


class PurchaseReweighStore:
    """复称记录服务；复用 002 PurchaseStore 的 engine 与数据模型。"""

    def __init__(self, purchase_store: PurchaseStore) -> None:
        self.purchase_store = purchase_store
        self.engine = purchase_store.engine
        self._session_factory = sessionmaker(
            bind=self.engine,
            expire_on_commit=False,
        )

    def create_tables(self) -> None:
        """创建复称历史表；可重复调用。"""
        create_reweigh_tables(self.engine)

    def submit_reweigh(
        self, order_no: str, payload: Mapping[str, Any]
    ) -> dict[str, Any]:
        """提交一行复称（首次记录或更正），同 event_id 同内容安全重传。"""
        order_key = _normalize_order_no(order_no)
        candidate = _normalize_payload(payload)

        # SQLite 在极小概率的读写锁竞争下抛 database is locked；
        # 重试整个幂等流程，让新状态通过 event_id/version 判定落到 200 或 409。
        attempts = 5
        for attempt in range(attempts):
            try:
                return self._submit_once(order_key, candidate)
            except OperationalError as exc:
                if not _is_sqlite_locked(exc) or attempt == attempts - 1:
                    raise
                time.sleep(0.02 * (attempt + 1))
        raise PurchaseStoreError("复称提交重试耗尽")

    def _submit_once(
        self, order_no: str, candidate: dict[str, Any]
    ) -> dict[str, Any]:
        try:
            with self._session_factory() as session:
                header = session.scalars(
                    select(PurchaseOrder).where(PurchaseOrder.order_no == order_no)
                ).one_or_none()
                if header is None:
                    raise ReweighNotFoundError("采购单不存在")

                items_by_line = {item.line_no: item for item in header.items}

                # 先识别同订单 event_id 重传，再做行/版本/原因检查。
                existing_event = _find_event_by_id(
                    session, order_no, candidate["event_id"]
                )
                if existing_event is not None:
                    return _replay_or_conflict(
                        existing_event, candidate, items_by_line
                    )

                item = items_by_line.get(candidate["line_no"])
                if item is None:
                    raise ReweighNotFoundError(
                        f"采购单 {order_no!r} 不存在第 {candidate['line_no']} 行明细"
                    )

                if candidate["weighed_at"] < _ensure_utc(header.purchased_at):
                    raise StoreValidationError(
                        "weighed_at 不能早于原采购单的 purchased_at"
                    )

                _calculate_line_accounting(
                    item,
                    candidate["received"],
                    candidate["received_unit"],
                    write=True,
                )

                latest = session.scalars(
                    select(PurchaseReweighEvent)
                    .where(
                        PurchaseReweighEvent.order_no == order_no,
                        PurchaseReweighEvent.line_no == candidate["line_no"],
                    )
                    .order_by(PurchaseReweighEvent.version.desc())
                    .limit(1)
                ).first()
                current_version = latest.version if latest is not None else 0
                if candidate["expected_version"] != current_version:
                    # SQLite 读语句可能不在同一快照中：并发提交可能在 event_id
                    # 查询之后、版本查询之前落库，这里再查一次重传，避免同内容
                    # 并发重试被误判为版本冲突。
                    replay_event = _find_event_by_id(
                        session, order_no, candidate["event_id"]
                    )
                    if replay_event is not None:
                        return _replay_or_conflict(
                            replay_event, candidate, items_by_line
                        )
                    raise ReweighConflictError(
                        f"第 {candidate['line_no']} 行复称版本冲突："
                        f"期望版本 {candidate['expected_version']}，"
                        f"当前版本 {current_version}，拒绝覆盖"
                    )

                original_has_received = (
                    item.received is not None and str(item.received).strip() != ""
                )
                if (
                    (latest is not None or original_has_received)
                    and candidate["reason"] is None
                ):
                    raise StoreValidationError(
                        "该行已有复称记录（含原单实收），更正必须填写非空 reason"
                    )

                event = PurchaseReweighEvent(
                    order_no=order_no,
                    line_no=candidate["line_no"],
                    event_id=candidate["event_id"],
                    version=current_version + 1,
                    expected_version=candidate["expected_version"],
                    received=candidate["received"],
                    received_unit=candidate["received_unit"],
                    weighed_at=candidate["weighed_at"],
                    server_received_at=datetime.now(timezone.utc),
                    reason=candidate["reason"],
                    operator=header.purchaser,
                )
                session.add(event)
                session.commit()
                return _build_submit_response(event, item)
        except IntegrityError:
            return self._resolve_integrity_error(order_no, candidate)

    def _resolve_integrity_error(
        self, order_no: str, candidate: dict[str, Any]
    ) -> dict[str, Any]:
        """唯一约束冲突后重新读取，返回首次响应或抛出 409 冲突。"""
        with self._session_factory() as session:
            header = session.scalars(
                select(PurchaseOrder).where(PurchaseOrder.order_no == order_no)
            ).one_or_none()
            if header is None:
                raise ReweighNotFoundError("采购单不存在")
            items_by_line = {item.line_no: item for item in header.items}

            existing_event = _find_event_by_id(
                session, order_no, candidate["event_id"]
            )
            if existing_event is not None:
                return _replay_or_conflict(
                    existing_event, candidate, items_by_line
                )

            item = items_by_line.get(candidate["line_no"])
            if item is None:
                raise ReweighNotFoundError(
                    f"采购单 {order_no!r} 不存在第 {candidate['line_no']} 行明细"
                )
            latest = session.scalars(
                select(PurchaseReweighEvent)
                .where(
                    PurchaseReweighEvent.order_no == order_no,
                    PurchaseReweighEvent.line_no == candidate["line_no"],
                )
                .order_by(PurchaseReweighEvent.version.desc())
                .limit(1)
            ).first()
            current_version = latest.version if latest is not None else 0
            if candidate["expected_version"] != current_version:
                replay_event = _find_event_by_id(
                    session, order_no, candidate["event_id"]
                )
                if replay_event is not None:
                    return _replay_or_conflict(
                        replay_event, candidate, items_by_line
                    )
                raise ReweighConflictError(
                    f"第 {candidate['line_no']} 行复称版本冲突："
                    f"期望版本 {candidate['expected_version']}，"
                    f"当前版本 {current_version}，拒绝覆盖"
                )
            replay_event = _find_event_by_id(
                session, order_no, candidate["event_id"]
            )
            if replay_event is not None:
                return _replay_or_conflict(
                    replay_event, candidate, items_by_line
                )
            raise ReweighConflictError("复称并发写入冲突，拒绝覆盖，请重试")

    def get_reweighs(self, order_no: str) -> dict[str, Any]:
        """返回每行原始采购信息、当前复称状态和按版本升序的历史。"""
        order_key = _normalize_order_no(order_no)
        with self._session_factory() as session:
            header = session.scalars(
                select(PurchaseOrder).where(PurchaseOrder.order_no == order_key)
            ).one_or_none()
            if header is None:
                raise ReweighNotFoundError("采购单不存在")

            events = session.scalars(
                select(PurchaseReweighEvent)
                .where(PurchaseReweighEvent.order_no == order_key)
                .order_by(
                    PurchaseReweighEvent.line_no.asc(),
                    PurchaseReweighEvent.version.asc(),
                )
            ).all()
        return self._build_detail(header, events)

    def get_reweighs_for_orders(self, order_nos: Iterable[str]) -> dict[str, dict[str, Any]]:
        """按单号批量取复称明细，返回 {order_no: detail}；缺失单据不在映射中。"""
        keys = [n.strip() for n in order_nos if isinstance(n, str) and n.strip()]
        if not keys:
            return {}
        with self._session_factory() as session:
            headers = session.scalars(
                select(PurchaseOrder).where(PurchaseOrder.order_no.in_(keys))
            ).all()
            events = session.scalars(
                select(PurchaseReweighEvent)
                .where(PurchaseReweighEvent.order_no.in_(keys))
                .order_by(
                    PurchaseReweighEvent.order_no.asc(),
                    PurchaseReweighEvent.line_no.asc(),
                    PurchaseReweighEvent.version.asc(),
                )
            ).all()
        events_by_order: dict[str, list[PurchaseReweighEvent]] = {}
        for event in events:
            events_by_order.setdefault(event.order_no, []).append(event)
        return {
            header.order_no: self._build_detail(header, events_by_order.get(header.order_no, []))
            for header in headers
        }

    @staticmethod
    def _build_detail(header: PurchaseOrder, events: list[PurchaseReweighEvent]) -> dict[str, Any]:
        events_by_line: dict[int, list[PurchaseReweighEvent]] = {}
        for event in events:
            events_by_line.setdefault(event.line_no, []).append(event)

        items_out: list[dict[str, Any]] = []
        for item in sorted(header.items, key=lambda row: row.line_no):
            original_accounting = _calculate_line_accounting(
                item,
                item.received,
                item.received_unit,
                write=False,
            )
            line_events = sorted(
                events_by_line.get(item.line_no, []),
                key=lambda row: row.version,
            )
            if line_events:
                latest = line_events[-1]
                current_accounting = _calculate_line_accounting(
                    item,
                    latest.received,
                    latest.received_unit,
                    write=False,
                )
                current_version = latest.version
                current_received = current_accounting["received"]
                current_received_unit = current_accounting["received_unit"]
            else:
                current_accounting = original_accounting
                current_version = 0
                current_received = original_accounting["received"]
                current_received_unit = original_accounting["received_unit"]

            history = [
                _build_event_detail(event, item) for event in line_events
            ]
            items_out.append(
                {
                    "line_no": item.line_no,
                    "name": item.name,
                    "qty": item.qty,
                    "unit": item.unit,
                    "price": item.price,
                    "original_received": original_accounting["received"],
                    "original_received_unit": original_accounting[
                        "received_unit"
                    ],
                    "original_received_in_purchase_unit": (
                        original_accounting["received_in_purchase_unit"]
                    ),
                    "original_difference": original_accounting["difference"],
                    "original_difference_unit": original_accounting[
                        "difference_unit"
                    ],
                    "original_status": original_accounting["status"],
                    "original_status_label": original_accounting["status_label"],
                    "original_difference_reason": original_accounting[
                        "difference_reason"
                    ],
                    "current_version": current_version,
                    "current_received": current_received,
                    "current_received_unit": current_received_unit,
                    "received_in_purchase_unit": current_accounting[
                        "received_in_purchase_unit"
                    ],
                    "difference": current_accounting["difference"],
                    "difference_unit": current_accounting["difference_unit"],
                    "status": current_accounting["status"],
                    "status_label": current_accounting["status_label"],
                    "difference_reason": current_accounting[
                        "difference_reason"
                    ],
                    "history": history,
                }
            )

        return {
            "order_no": header.order_no,
            "purchaser": header.purchaser,
            "source": header.source,
            "purchased_at": _format_utc(header.purchased_at),
            "items": items_out,
        }
