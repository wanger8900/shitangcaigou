"""食堂采购单 FastAPI 接口（002 存储层 + 004 复称 + 第二阶段 008～010）。

- 默认入口 `purchase_api:app` 与 `create_app()` 均要求登录（Bearer 会话令牌）。
- 采购人只能提交/查询自己的采购单、复称与照片；管理员只读查询与核验。
- `create_test_app(database_url)` 仅作旧隔离测试工厂，不用于实际启动入口。
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import re
import secrets
from contextlib import asynccontextmanager, nullcontext
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from pathlib import Path
from typing import Any
from urllib.parse import quote

from fastapi import Body, FastAPI, File, Form, HTTPException, Query, Request, Response, UploadFile
from fastapi.exceptions import RequestValidationError
from fastapi.responses import FileResponse, JSONResponse, RedirectResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, ConfigDict, Field, field_validator

from purchase_auth import (
    AuthContext,
    AuthConflictError,
    AuthenticationError,
    AuthService,
    AuthorizationError,
    OwnershipError,
)
from purchase_evidence import (
    CrossOrderDuplicateError,
    EvidenceConflictError,
    EvidenceNotFoundError,
    EvidenceService,
    EvidenceValidationError,
)
from purchase_reweigh import (
    PurchaseReweighStore,
    ReweighConflictError,
    ReweighNotFoundError,
)
from purchase_store import (
    OrderConflictError,
    PurchaseStore,
    StoreValidationError,
    _parse_purchased_at,
)
from purchase_stage3 import (
    Stage3ConflictError,
    Stage3NotFoundError,
    Stage3Service,
    Stage3ValidationError,
)
from purchase_workbench import register_workbench
from purchase_workbench_store import WorkbenchStore

__all__ = [
    "DATABASE_URL_ENV",
    "DEFAULT_DATABASE_URL",
    "app",
    "create_app",
    "create_test_app",
]

DATABASE_URL_ENV = "PURCHASE_DB_URL"
EVIDENCE_DIR_ENV = "PURCHASE_EVIDENCE_DIR"
SESSION_SECRET_ENV = "PURCHASE_SESSION_SECRET"
STAGE3_DIR_ENV = "PURCHASE_STAGE3_DIR"
DEFAULT_DATABASE_URL = "sqlite+pysqlite:///./purchase_orders.db"
DEFAULT_EVIDENCE_DIR = "./purchase_evidence"
WEB_DIR = Path(__file__).resolve().parent / "web"
_WEB_DIR = WEB_DIR

_audit_logger = logging.getLogger("canteen.audit")
_audit_write_failures: dict[str, int] = {"count": 0}


def get_audit_write_failures() -> int:
    """累计审计日志写入失败次数（供测试与监控读取；主业务不受影响）。"""
    return _audit_write_failures["count"]

_ORDER_NO_PATTERN = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_ORDER_NO_ERROR = "order_no 只能包含 1 至 128 位英文字母、数字、短横线、下划线"
_ALLOWED_LIST_QUERY_PARAMS = frozenset({"start_date", "end_date", "source"})
_ALLOWED_ADMIN_QUERY_PARAMS = frozenset({"week_start"})
_ALLOWED_CONFIRM_QUERY_PARAMS = frozenset({"week_start"})
_ALLOWED_LOG_QUERY_PARAMS = frozenset({"limit", "actor", "action"})
_ALLOWED_VERIFY_QUERY_PARAMS = frozenset({"order_no"})
_ALLOWED_STAGE3_DASHBOARD_PARAMS = frozenset({"week_start", "start_date", "end_date", "source"})
_ALLOWED_STAGE3_CASE_PARAMS = frozenset({"case_type", "status", "order_no"})
_ALLOWED_STAGE3_CLOSING_PARAMS = frozenset({"week_start"})
_ALLOWED_STAGE3_PRECHECK_PARAMS = frozenset({"week_start", "source"})
_ALLOWED_STAGE3_EXPORT_PARAMS = frozenset(
    {"month", "week_start", "start_date", "end_date", "source", "closing_id"}
)
_INTERNAL_ERROR_DETAIL = "服务器内部错误"
_BEIJING_TZ = timezone(timedelta(hours=8))
_DATE_PATTERN = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")

# R6 A3：新版本客户端（>=1.9.7）新正式提交商家必填；旧版本/旧单/幂等重放兼容保留原值。
_NEW_CLIENT_MIN_VERSION = (1, 9, 7)


def _parse_version_tuple(text: str | None) -> tuple[int, ...]:
    if not text:
        return ()
    parts: list[int] = []
    for chunk in str(text).split("."):
        digits = "".join(ch for ch in chunk if ch.isdigit())
        parts.append(int(digits) if digits else 0)
    return tuple(parts)


def _is_new_client(version: str | None) -> bool:
    return _parse_version_tuple(version) >= _NEW_CLIENT_MIN_VERSION


class HealthResponse(BaseModel):
    status: str


class PurchaseOrderItemRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    line_no: int | None = Field(
        default=None,
        ge=1,
        le=9999,
        description="客户端稳定明细行号；携带时原样保留（删行不重排），不携带时兼容旧接口按 1..n 顺排",
    )
    name: str = Field(description="品名")
    qty: str = Field(description="采购数量，十进制字符串")
    unit: str = Field(description="采购单位")
    price: str = Field(description="每采购单位元价，十进制字符串")
    received: str | None = Field(
        default=None,
        description='复称数量，十进制字符串；省略或 null 表示未复称，"0" 表示显式零复称',
    )
    received_unit: str | None = Field(default=None, description="复称单位；填写 received 时必填")
    category: str | None = Field(
        default=None,
        max_length=20,
        description="物品分类（可选）；非空时由服务端做 trim 与长度校验，允许自定义分类",
    )


class PurchaseOrderRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    order_no: str = Field(description="客户端稳定单号：1 至 128 位英文字母、数字、短横线、下划线")
    purchaser: str = Field(description="采购人显示名称")
    source: str = Field(default="", max_length=200, description="来源；商家选填时可为空，表示未指定来源")
    purchased_at: str = Field(description="带时区的 ISO 8601 采购时间字符串")
    payment_method: str = Field(description="付款方式")
    receipt_status: str = Field(description="票据状态")
    items: list[PurchaseOrderItemRequest] = Field(description="采购明细，至少一项")
    paid: str = Field(description="实付/实际垫付，十进制字符串")
    refund: str = Field(default="0", description="退款，十进制字符串，缺省 0")
    reimbursed: str = Field(default="0", description="已报销，十进制字符串，缺省 0")
    merchant: str = Field(default="", max_length=200, description="商家名称（可选；新版本客户端新单必填）")
    difference_reason: str = Field(default="", max_length=500, description="实付与应计差额说明（可选）")
    client_version: str | None = Field(
        default=None,
        max_length=20,
        description="提交端版本号（如 1.9.8）；省略表示旧版本客户端，按兼容口径保留空商家",
    )
    # R7：升级前已正式保存、离线从未上传的旧记录兼容标记。
    # 仅用于放宽“新单商家必填”这一录入规则，不放宽归属、金额、明细行号与严格字段校验；
    # 旧草稿转正式、新客户端新建单不得使用该标记。
    legacy_record: bool = Field(
        default=False,
        description="本机升级前已正式保存的旧记录；仅用于空商家兼容，不代表新单",
    )

    @field_validator("order_no")
    @classmethod
    def _validate_order_no(cls, value: str) -> str:
        return _validate_order_no_text(value)


class PurchaseOrderItemDetail(BaseModel):
    line_no: int
    name: str
    qty: str
    unit: str
    price: str
    received: str | None
    received_unit: str | None
    subtotal: str
    received_in_purchase_unit: str | None
    difference: str | None
    difference_unit: str | None
    status: str
    status_label: str
    difference_reason: str | None


class PurchaseOrderDetail(BaseModel):
    order_no: str
    purchaser: str
    source: str
    purchased_at: str
    server_received_at: str
    payment_method: str
    receipt_status: str
    merchant: str = ""
    difference_reason: str = ""
    items: list[PurchaseOrderItemDetail]
    subtotal_total: str
    paid: str
    refund: str
    reimbursed: str
    unreimbursed: str
    warnings: list[str]
    # R2：原单字段保持原值，另附按权限读取的有效版本、复称差异与审核结论。
    original_subtotal_total: str | None = None
    effective_subtotal_total: str | None = None
    effective_order: dict[str, Any] | None = None
    effective_reweighs: dict[str, Any] | None = None
    original_reweighs: dict[str, Any] | None = None
    review: dict[str, Any] | None = None
    effective_version: int = 0
    effective_version_label: str | None = None
    week_start: str | None = None
    week_end: str | None = None
    weekly_confirmation: dict[str, Any] | None = None


def _order_detail_with_review_view(detail: dict[str, Any], state: dict[str, Any] | None) -> dict[str, Any]:
    """R2：原单字段保持原值，附加审核结果、当前生效版本与所属周信息。

    提交订单与查询详情共用同一视图，保证同一单据在未发生更正/复称时两接口返回结构一致。
    """
    if not state:
        return detail
    view = dict(detail)
    effective = state.get("effective_order") or {}
    view.update(
        {
            "original_subtotal_total": detail.get("subtotal_total"),
            "effective_subtotal_total": effective.get("subtotal_total"),
            "effective_order": effective,
            "effective_reweighs": state.get("effective_reweighs"),
            "original_reweighs": state.get("original_reweighs"),
            "review": state,
            "effective_version": state.get("effective_version", 0),
            "effective_version_label": state.get("effective_version_label"),
            "week_start": state.get("week_start"),
            "week_end": state.get("week_end"),
            "weekly_confirmation": state.get("weekly_confirmation"),
        }
    )
    return view


class PurchaseReweighRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    event_id: str = Field(description="客户端稳定复称事件编号，同订单内唯一")
    line_no: int = Field(ge=1, description="原采购单明细行号，按原 items 顺序从 1 开始")
    received: str = Field(description='复称数量，非负十进制字符串；零写 "0"')
    received_unit: str = Field(description="复称单位，须与采购单位可比较")
    weighed_at: str = Field(description="带时区的实测时间 ISO 8601 字符串")
    expected_version: int = Field(ge=0, description="期望的行当前复称版本")
    reason: str | None = Field(default=None, description="更正原因；已有复称时必填")


class ReweighEventDetail(BaseModel):
    order_no: str
    line_no: int
    event_id: str
    version: int
    expected_version: int
    received: str
    received_unit: str
    received_in_purchase_unit: str
    difference: str
    difference_unit: str
    status: str
    status_label: str
    difference_reason: str | None
    weighed_at: str
    server_received_at: str
    reason: str | None
    operator: str


class ReweighSubmitResponse(ReweighEventDetail):
    record: ReweighEventDetail


class ReweighLineDetail(BaseModel):
    line_no: int
    name: str
    qty: str
    unit: str
    price: str
    original_received: str | None
    original_received_unit: str | None
    original_received_in_purchase_unit: str | None
    original_difference: str | None
    original_difference_unit: str | None
    original_status: str
    original_status_label: str
    original_difference_reason: str | None
    current_version: int
    current_received: str | None
    current_received_unit: str | None
    received_in_purchase_unit: str | None
    difference: str | None
    difference_unit: str | None
    status: str
    status_label: str
    difference_reason: str | None
    history: list[ReweighEventDetail]


class ReweighOrderDetail(BaseModel):
    order_no: str
    purchaser: str
    source: str
    purchased_at: str
    items: list[ReweighLineDetail]
    # R2：复称原始记录保留在 items，同时返回与当前生效采购数量比较后的有效结果。
    effective_reweighs: dict[str, Any] | None = None
    effective_order: dict[str, Any] | None = None
    original_reweighs: dict[str, Any] | None = None
    review: dict[str, Any] | None = None
    effective_version: int = 0
    effective_version_label: str | None = None


class LoginRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    username: str = Field(description="账号用户名")
    password: str = Field(description="密码；只用于本次登录校验，不落库不落日志")


class LoginResponse(BaseModel):
    token: str
    token_type: str
    expires_at: str
    user: dict[str, Any]


class WeeklyConfirmationRequest(BaseModel):
    expected_fingerprint: str | None = Field(default=None, max_length=64)
    model_config = ConfigDict(extra="forbid", strict=True)

    week_start: str | None = Field(
        default=None,
        description="要确认的北京时间自然周周一（YYYY-MM-DD）；省略表示当前周；"
        "历史周仅在已有数据且跨周补证后允许明确重确认并留痕",
    )
    reason: str | None = Field(
        default=None,
        max_length=500,
        description="可选，确认/跨周重确认备注（用于留痕）",
    )


class ReviewStatesBatchRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    cursor: str | None = Field(default=None, description="上一页返回的 next_cursor；首页省略")
    limit: int = Field(default=50, ge=1, le=200, description="本页条数，1 至 200")
    order_nos: list[str] | None = Field(
        default=None, description="补漏：显式指定要拉取的单号；省略时按游标全量分页"
    )


class CreateAccountRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    username: str = Field(description="登录用户名，3 至 64 位字母/数字/点/短横线/下划线")
    password: str = Field(description="初始密码，至少 8 位；不落库明文，不回显")
    display_name: str = Field(description="显示名，1 至 200 个字符")
    role: str = Field(default="purchaser", description="角色：purchaser 或 admin")


class UpdateAccountRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    display_name: str | None = Field(default=None, description="新的显示名")
    is_active: bool | None = Field(default=None, description="启用/停用；最后一个可用管理员受保护")


class ResetPasswordRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    new_password: str = Field(description="新密码，至少 8 位；重置后目标账号既有会话全部失效")


def _validate_order_no_text(value: str) -> str:
    if _ORDER_NO_PATTERN.fullmatch(value) is None:
        raise ValueError(_ORDER_NO_ERROR)
    return value


def _internal_error_response() -> JSONResponse:
    return JSONResponse(status_code=500, content={"detail": _INTERNAL_ERROR_DETAIL})


def _get_store(request: Request) -> PurchaseStore | None:
    return getattr(request.app.state, "store", None)


def _get_reweigh_store(request: Request) -> PurchaseReweighStore | None:
    return getattr(request.app.state, "reweigh_store", None)


def _get_auth(request: Request) -> AuthService | None:
    return getattr(request.app.state, "auth_service", None)


def _get_evidence(request: Request) -> EvidenceService | None:
    return getattr(request.app.state, "evidence_service", None)


def _get_stage3(request: Request) -> Stage3Service | None:
    return getattr(request.app.state, "stage3_service", None)


def _stage3_status(exc: Exception) -> int:
    if isinstance(exc, Stage3ValidationError):
        return 422
    if isinstance(exc, Stage3NotFoundError):
        return 404
    if isinstance(exc, Stage3ConflictError):
        return 409
    return 500


def _auth_required(request: Request) -> bool:
    return bool(getattr(request.app.state, "require_auth", True))


def _extract_bearer(request: Request) -> str | None:
    header = request.headers.get("authorization")
    if not header:
        return None
    scheme, _, token = header.partition(" ")
    if scheme.lower() != "bearer" or not token.strip():
        return None
    return token.strip()


def _require_user(request: Request) -> AuthContext | None:
    """受保护模式下返回当前登录用户；旧隔离测试工厂返回 None 代表测试免登录。"""
    if not _auth_required(request):
        return None
    token = _extract_bearer(request)
    if token is None:
        raise HTTPException(
            status_code=401,
            detail="需要登录后访问",
            headers={"WWW-Authenticate": "Bearer"},
        )
    auth = _get_auth(request)
    if auth is None:
        raise HTTPException(status_code=500, detail=_INTERNAL_ERROR_DETAIL)
    try:
        return auth.authenticate_token(token)
    except AuthenticationError as exc:
        raise HTTPException(
            status_code=401,
            detail=str(exc),
            headers={"WWW-Authenticate": "Bearer"},
        ) from exc


def _require_admin(request: Request) -> AuthContext | None:
    ctx = _require_user(request)
    if ctx is None and not _auth_required(request):
        return None
    if ctx is None or not ctx.is_admin:
        raise HTTPException(status_code=403, detail="需要管理员权限")
    return ctx


def _require_purchaser_write(request: Request) -> AuthContext | None:
    ctx = _require_user(request)
    if ctx is None and not _auth_required(request):
        return None
    if ctx is None:
        raise HTTPException(status_code=401, detail="需要登录后访问")
    if not ctx.is_purchaser:
        raise HTTPException(status_code=403, detail="管理员为只读角色，不能提交或修改采购数据")
    return ctx


def _log(
    request: Request,
    ctx: AuthContext | None,
    action: str,
    *,
    target: str = "",
    result: str = "success",
    detail: str = "",
) -> None:
    auth = _get_auth(request)
    if auth is None:
        return
    try:
        auth.record_operation(
            ctx.username if ctx else "legacy-test",
            ctx.role if ctx else "purchaser",
            action,
            target=target,
            result=result,
            detail=detail,
        )
    except Exception as exc:  # 审计留痕失败不能阻断主业务；结构化记录并计数。
        _audit_write_failures["count"] += 1
        _audit_logger.error(
            "审计日志写入失败 action=%s target=%s result=%s: %s",
            action,
            target,
            result,
            exc,
            exc_info=True,
        )


def _load_order_for_access(
    request: Request, ctx: AuthContext | None, order_no: str, *, write: bool
) -> dict[str, Any] | None:
    """按角色/归属读取采购单；返回 None 表示已设置错误响应。"""
    store = _get_store(request)
    if store is None:
        return None
    try:
        detail = store.get_order(order_no)
    except StoreValidationError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    except Exception as exc:
        raise HTTPException(status_code=500, detail=_INTERNAL_ERROR_DETAIL) from exc
    if detail is None:
        raise HTTPException(status_code=404, detail="采购单不存在")
    if ctx is None:
        return detail
    if ctx.is_admin:
        if write:
            raise HTTPException(status_code=403, detail="管理员为只读角色，不能提交或修改采购数据")
        return detail
    auth = _get_auth(request)
    owner = auth.get_order_owner(order_no) if auth else None
    if owner != ctx.username:
        raise HTTPException(status_code=403, detail="无权访问其他采购人的采购单")
    return detail


def _validate_query_keys(request: Request, allowed: frozenset[str], message: str) -> None:
    unknown = sorted({key for key in request.query_params.keys() if key not in allowed})
    if unknown:
        raise HTTPException(
            status_code=422,
            detail=f"{message}：{', '.join(unknown)}",
        )


def _validation_error_detail(exc: RequestValidationError) -> str:
    parts: list[str] = []
    for error in exc.errors():
        loc = list(error.get("loc", ()))
        source = str(loc[0]) if loc else ""
        names = [str(part) for part in loc[1:]] if loc else []
        if source == "body":
            location = "请求体" + ("." + ".".join(names) if names else "")
        elif source == "query":
            location = "查询参数" + ("." + ".".join(names) if names else "")
        elif source == "path":
            location = "路径参数" + ("." + ".".join(names) if names else "")
        else:
            location = ".".join([str(part) for part in loc]) or "请求"
        message = str(error.get("msg", "参数不合法"))
        parts.append(f"{location}: {message}")
    if not parts:
        return "请求校验失败"
    return "请求校验失败：" + "；".join(parts)


def _parse_optional_int(value: str | None, field: str) -> int | None:
    if value is None:
        return None
    text = value.strip()
    if text == "" or text.lower() == "null":
        return None
    try:
        return int(text)
    except ValueError as exc:
        raise EvidenceValidationError(f"{field} 必须为整数") from exc


def _photo_urls(record: dict[str, Any]) -> dict[str, Any]:
    # v1 单图协议只有最终成品一份，直接返回既有 final_url；旧双图保留 original/watermarked 两个变体。
    if record.get("schema_version") == "r9-single-v1":
        return dict(record)
    base = f"/api/v1/orders/{record['order_no']}/photos/{record['photo_id']}"
    return {
        **record,
        "original_url": f"{base}/original",
        "watermarked_url": f"{base}/watermarked",
    }


def _week_bounds(week_start_text: str | None) -> tuple[date, date]:
    if week_start_text is None or not week_start_text.strip():
        today = datetime.now(_BEIJING_TZ).date()
        start = today - timedelta(days=today.weekday())
    else:
        text = week_start_text.strip()
        if _DATE_PATTERN.fullmatch(text) is None:
            raise StoreValidationError("week_start 必须是 YYYY-MM-DD 格式的有效日期")
        try:
            start = date.fromisoformat(text)
        except ValueError as exc:
            raise StoreValidationError(f"week_start 不是有效日期：{week_start_text!r}") from exc
        if start.weekday() != 0:
            raise StoreValidationError("week_start 必须为周一（北京时间自然周）")
    try:
        end = start + timedelta(days=6)
    except OverflowError as exc:
        raise StoreValidationError("week_start 超出可计算范围") from exc
    return start, end


def _current_beijing_week_start() -> date:
    today = datetime.now(_BEIJING_TZ).date()
    return today - timedelta(days=today.weekday())


def _now_utc() -> datetime:
    """模块级可打补丁的当前 UTC 时刻，便于时钟固定类测试复用。"""
    return datetime.now(timezone.utc)


def _reimbursed_is_nonzero(value: str) -> bool:
    """非法数字交由存储层报 422；只有明确非零的已报销才触发采购人权限拦截。"""
    try:
        return Decimal(str(value).strip()) != 0
    except (InvalidOperation, ValueError):
        return False


_FUTURE_PURCHASE_TOLERANCE = timedelta(minutes=5)


def _ensure_purchased_at_not_future(value: object) -> None:
    """提交接口拒绝明显晚于当前时刻的采购时间；预留 5 分钟设备时钟偏差容差。

    先复用存储层严格解析：格式/时区非法不在此判断，交由存储层既有校验先行报错。
    """
    if not isinstance(value, str) or not value.strip():
        return
    try:
        parsed = _parse_purchased_at(value)
    except StoreValidationError:
        return
    future_limit = _now_utc() + _FUTURE_PURCHASE_TOLERANCE
    if parsed > future_limit:
        raise HTTPException(
            status_code=422,
            detail="purchased_at 采购时间不能晚于当前时刻（允许 5 分钟录入容差），请核对小票时间",
        )


def _weekly_snapshot(
    store: PurchaseStore,
    reweigh_store: PurchaseRweighStore,
    evidence: EvidenceService,
    auth: AuthService,
    username: str,
    start: date,
    end: date,
) -> tuple[list[dict[str, Any]], str]:
    """返回某采购人在该周的已同步订单与该周全部已同步数据的稳定指纹。"""
    owned_orders: list[dict[str, Any]] = []
    for order in store.query_orders(start_date=start.isoformat(), end_date=end.isoformat()):
        if auth.get_order_owner(order["order_no"]) == username:
            owned_orders.append(order)
    owned_orders.sort(key=lambda item: item["order_no"])
    snapshot: list[dict[str, Any]] = []
    for order in owned_orders:
        order_no = order["order_no"]
        snapshot.append(
            {
                "type": "order",
                "order_no": order_no,
                "server_received_at": order["server_received_at"],
            }
        )
        reweigh_detail = reweigh_store.get_reweighs(order_no)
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
        for photo in sorted(evidence.list_photos(order_no), key=lambda item: item["photo_id"]):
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
    canonical = json.dumps(snapshot, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
    return owned_orders, hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _weekly_confirmation_state(
    store: PurchaseStore,
    reweigh_store: PurchaseRweighStore,
    evidence: EvidenceService,
    auth: AuthService,
    username: str,
    start: date,
    end: date,
    stage3: Stage3Service | None = None,
) -> dict[str, Any]:
    # 与 Stage3Service.week_confirmation_state 共用同一份快照口径：
    # 快照除订单、复称、照片外，还包含管理员更正版本与作废事件，避免两套指纹不一致。
    if stage3 is not None:
        owned_orders, fingerprint = stage3._weekly_snapshot(username, start, end)
    else:
        owned_orders, fingerprint = _weekly_snapshot(store, reweigh_store, evidence, auth, username, start, end)
    week_start_text = start.isoformat()
    order_nos = [order["order_no"] for order in owned_orders]
    history = auth.weekly_confirmation_history(username, week_start_text)
    latest = history[0] if history else None
    if not owned_orders:
        status = "not_received"
        needs_reconfirmation = False
        confirmed = False
        # 原确认后单据被全部更正调出：撤下旧成功，但无数据不代表零采购，不能再次确认。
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
        "order_nos": order_nos,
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


def create_app(
    database_url: str,
    *,
    require_auth: bool = True,
    evidence_dir: str | None = None,
    session_secret: str | None = None,
    session_ttl_seconds: int = 8 * 3600,
    max_upload_bytes: int = 10 * 1024 * 1024,
) -> FastAPI:
    """创建采购应用。require_auth 默认 True；旧测试可使用 create_test_app。"""

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        store = PurchaseStore(database_url)
        try:
            store.create_tables()
            reweigh_store = PurchaseReweighStore(store)
            reweigh_store.create_tables()
            auth_service = None
            evidence_service = None
            if require_auth:
                auth_service = AuthService(
                    store,
                    secret_key=session_secret or os.environ.get(SESSION_SECRET_ENV),
                    session_ttl_seconds=session_ttl_seconds,
                )
                auth_service.create_tables()
                root = evidence_dir or os.environ.get(EVIDENCE_DIR_ENV) or DEFAULT_EVIDENCE_DIR
                evidence_service = EvidenceService(
                    store,
                    root,
                    reweigh_store=reweigh_store,
                    max_file_bytes=max_upload_bytes,
                )
                evidence_service.create_tables()
            stage3_root = os.environ.get(STAGE3_DIR_ENV)
            if not stage3_root:
                base = Path(evidence_dir or os.environ.get(EVIDENCE_DIR_ENV) or DEFAULT_EVIDENCE_DIR)
                stage3_root = str(base.resolve().parent / "stage3_data")
            stage3_service = Stage3Service(
                store,
                reweigh_store,
                evidence_service,
                auth_service,
                data_dir=stage3_root,
            )
            stage3_service.create_tables()
            evidence_root = Path(evidence_dir or os.environ.get(EVIDENCE_DIR_ENV) or DEFAULT_EVIDENCE_DIR)
            workbench_store = WorkbenchStore(
                store,
                evidence_root=evidence_root,
                exports_root=evidence_root.parent / "exports",
            )
            workbench_store.create_tables()
        except Exception:
            store.close()
            raise
        app.state.store = store
        app.state.reweigh_store = reweigh_store
        app.state.auth_service = auth_service
        app.state.evidence_service = evidence_service
        app.state.stage3_service = stage3_service
        app.state.workbench_store = workbench_store
        app.state.require_auth = require_auth
        try:
            yield
        finally:
            app.state.stage3_service = None
            app.state.evidence_service = None
            app.state.auth_service = None
            app.state.reweigh_store = None
            app.state.workbench_store = None
            app.state.store = None
            store.close()

    app = FastAPI(
        title="食堂采购单 API",
        version="2.0.0",
        description=(
            "采购单、复称、账号分权、操作记录、佐证照片上传与管理员核验。"
            "所有业务路径默认要求 Bearer 登录令牌；采购人仅能写/查自己的数据，管理员只读。"
        ),
        lifespan=lifespan,
    )
    app.state.store = None
    app.state.reweigh_store = None
    app.state.auth_service = None
    app.state.evidence_service = None
    app.state.stage3_service = None
    app.state.workbench_store = None
    app.state.require_auth = require_auth

    @app.exception_handler(RequestValidationError)
    async def request_validation_exception_handler(
        request: Request, exc: RequestValidationError
    ) -> JSONResponse:
        return JSONResponse(status_code=422, content={"detail": _validation_error_detail(exc)})

    @app.get("/health", response_model=HealthResponse, tags=["health"], summary="健康检查")
    def health() -> dict[str, str]:
        return {"status": "ok"}

    # ---------- 管理网页（电脑/手机响应式，静态托管；数据仍走 Bearer API） ----------
    if _WEB_DIR.is_dir():
        app.mount("/admin-assets", StaticFiles(directory=str(_WEB_DIR)), name="admin-assets")

    @app.get("/", include_in_schema=False)
    def root_redirect() -> RedirectResponse:
        return RedirectResponse(url="/admin")

    @app.get("/admin", include_in_schema=False)
    def admin_page() -> Response:
        index = _WEB_DIR / "index.html"
        if not index.is_file():
            raise HTTPException(status_code=404, detail="管理网页尚未部署")
        return FileResponse(index, media_type="text/html; charset=utf-8")

    # 管理后台 20261228 改版聚合接口（核对单据 / 账目 / 导出 / 账号）
    register_workbench(app)

    # ---------- 账号与会话 ----------
    @app.post(
        "/api/v1/auth/login",
        response_model=LoginResponse,
        tags=["auth"],
        summary="采购人/管理员登录（bcrypt 校验，签发有期限会话）",
    )
    def login(request: Request, payload: LoginRequest) -> Any:
        auth = _get_auth(request)
        if auth is None:
            return _internal_error_response()
        try:
            return auth.login(payload.username, payload.password)
        except AuthenticationError as exc:
            raise HTTPException(status_code=401, detail=str(exc)) from exc
        except Exception:
            _log(request, None, "auth.login", target=payload.username[:64], result="failure", detail="登录内部错误")
            return _internal_error_response()

    @app.get("/api/v1/auth/me", tags=["auth"], summary="查看当前登录身份")
    def auth_me(request: Request) -> Any:
        ctx = _require_user(request)
        if ctx is None:
            return {"username": "legacy-test", "display_name": "旧测试模式", "role": "purchaser"}
        return {"username": ctx.username, "display_name": ctx.display_name, "role": ctx.role}

    @app.post("/api/v1/auth/logout", tags=["auth"], summary="退出登录并撤销当前会话")
    def auth_logout(request: Request) -> Any:
        _require_user(request)
        token = _extract_bearer(request)
        auth = _get_auth(request)
        if not _auth_required(request):
            return {"ok": True, "message": "旧测试模式无需退出"}
        if token is None or auth is None:
            raise HTTPException(status_code=401, detail="需要登录后访问")
        try:
            return auth.logout(token)
        except AuthenticationError as exc:
            raise HTTPException(status_code=401, detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    # ---------- 采购单 ----------
    @app.post(
        "/api/v1/orders",
        response_model=PurchaseOrderDetail,
        status_code=200,
        tags=["orders"],
        summary="提交采购单（同号同内容安全重试；采购人仅写自己的单据）",
    )
    def submit_order(request: Request, payload: PurchaseOrderRequest) -> Any:
        ctx = _require_purchaser_write(request)
        store = _get_store(request)
        if store is None:
            return _internal_error_response()
        auth = _get_auth(request)
        order_no = payload.order_no
        try:
            _ensure_purchased_at_not_future(payload.purchased_at)
            if _auth_required(request) and _reimbursed_is_nonzero(payload.reimbursed):
                _log(
                    request,
                    ctx,
                    "order.submit",
                    target=order_no,
                    result="failure",
                    detail="采购人不能确认或上报已报销金额",
                )
                raise HTTPException(
                    status_code=422,
                    detail=(
                        "采购人不能确认或上报已报销金额；请将 reimbursed 填 0 后重试，"
                        "报销金额只能由管理员在后续管理端核对"
                    ),
                )
            stage3 = _get_stage3(request)
            mutation_lock = stage3._mutation_lock if stage3 is not None else nullcontext()
            with mutation_lock:
                existing = store.get_order(order_no)
                if ctx is not None and existing is not None:
                    owner = auth.get_order_owner(order_no) if auth else None
                    if owner is not None and owner != ctx.username:
                        _log(request, ctx, "order.submit", target=order_no, result="failure", detail="采购单归属其他采购人")
                        raise HTTPException(status_code=403, detail="该采购单已归属其他采购人，不能代写")
                    if owner is None:
                        _log(request, ctx, "order.submit", target=order_no, result="failure", detail="历史采购单归属不明")
                        raise HTTPException(status_code=409, detail="历史采购单归属不明，拒绝写入")
                # R6 A3：仅拦截新版本客户端的新正式提交；旧版本、旧单幂等重放不强制补商家。
                # R7：升级前已正式保存且从未上传的旧记录（legacy_record=true）按升级时已有记录兼容，
                # 不把当前发送版本当成创建版本；新单、草稿转正式仍必须填商家。
                if existing is None and not payload.legacy_record and _is_new_client(payload.client_version):
                    if not (payload.merchant or "").strip():
                        _log(
                            request, ctx, "order.submit", target=order_no,
                            result="failure", detail="新版本新单缺少商家",
                        )
                        raise HTTPException(status_code=422, detail="请填写商家")

                def check_ownership(session, created):
                    if ctx is not None and auth is not None:
                        auth.claim_order(order_no, ctx.username, transaction=session, allow_new=created)

                detail = store.submit_order(payload.model_dump(), check_ownership=check_ownership)
                if stage3 is not None:
                    try:
                        state = stage3.review_state(order_no)
                        detail = _order_detail_with_review_view(detail, state)
                    except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError):
                        pass
            _log(request, ctx, "order.submit", target=order_no, detail="采购单同步成功")
            return detail
        except HTTPException:
            raise
        except StoreValidationError as exc:
            _log(request, ctx, "order.submit", target=order_no, result="failure", detail=str(exc))
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except OrderConflictError as exc:
            stage3 = _get_stage3(request)
            if stage3 is not None:
                try:
                    stage3.record_conflict(
                        order_no,
                        ctx.username if ctx is not None else "legacy-test",
                        payload.model_dump(),
                    )
                except Exception:
                    pass
            _log(request, ctx, "order.submit", target=order_no, result="failure", detail=str(exc))
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except OwnershipError as exc:
            _log(request, ctx, "order.submit", target=order_no, result="failure", detail=str(exc))
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except Exception:
            _log(request, ctx, "order.submit", target=order_no, result="failure", detail="服务器内部错误")
            return _internal_error_response()

    @app.get(
        "/api/v1/orders",
        response_model=list[PurchaseOrderDetail],
        status_code=200,
        tags=["orders"],
        summary="查询采购单（采购人仅见自己的，管理员可见全部）",
    )
    def list_orders(
        request: Request,
        start_date: str | None = Query(default=None),
        end_date: str | None = Query(default=None),
        source: str | None = Query(default=None),
    ) -> Any:
        _validate_query_keys(
            request,
            _ALLOWED_LIST_QUERY_PARAMS,
            "不支持的查询参数；仅支持 start_date、end_date、source",
        )
        ctx = _require_user(request)
        store = _get_store(request)
        auth = _get_auth(request)
        if store is None:
            return _internal_error_response()
        try:
            details = store.query_orders(start_date=start_date, end_date=end_date, source=source)
            if ctx is not None and ctx.is_purchaser and auth is not None:
                owned = auth.owned_order_numbers(ctx.username)
                details = [item for item in details if item["order_no"] in owned]
            return details
        except StoreValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except HTTPException:
            raise
        except Exception:
            return _internal_error_response()

    @app.get(
        "/api/v1/orders/{order_no}",
        response_model=PurchaseOrderDetail,
        tags=["orders"],
        summary="按单号查询采购单详情（采购人仅本人，管理员只读）",
    )
    def get_order(order_no: str, request: Request) -> Any:
        try:
            _validate_order_no_text(order_no)
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        ctx = _require_user(request)
        detail = _load_order_for_access(request, ctx, order_no, write=False)
        if detail is None:
            return _internal_error_response()
        stage3 = _get_stage3(request)
        if stage3 is None:
            return detail
        try:
            state = stage3.review_state(order_no)
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        view = _order_detail_with_review_view(detail, state)
        return view

    # ---------- 复称 ----------
    @app.post(
        "/api/v1/orders/{order_no}/reweighs",
        response_model=ReweighSubmitResponse,
        status_code=200,
        tags=["reweighs"],
        summary="补录或更正一项复称记录（采购人仅本人）",
    )
    def submit_reweigh(order_no: str, payload: PurchaseReweighRequest, request: Request) -> Any:
        try:
            _validate_order_no_text(order_no)
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        ctx = _require_purchaser_write(request)
        _load_order_for_access(request, ctx, order_no, write=True)
        reweigh_store = _get_reweigh_store(request)
        if reweigh_store is None:
            return _internal_error_response()
        try:
            result = reweigh_store.submit_reweigh(order_no, payload.model_dump())
            _log(request, ctx, "reweigh.submit", target=order_no, detail=f"第{payload.line_no}行第{result.get('version')}版")
            return result
        except ReweighNotFoundError as exc:
            _log(request, ctx, "reweigh.submit", target=order_no, result="failure", detail=str(exc))
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except ReweighConflictError as exc:
            _log(request, ctx, "reweigh.submit", target=order_no, result="failure", detail=str(exc))
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except StoreValidationError as exc:
            _log(request, ctx, "reweigh.submit", target=order_no, result="failure", detail=str(exc))
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except Exception:
            _log(request, ctx, "reweigh.submit", target=order_no, result="failure", detail="服务器内部错误")
            return _internal_error_response()

    @app.get(
        "/api/v1/orders/{order_no}/reweighs",
        response_model=ReweighOrderDetail,
        status_code=200,
        tags=["reweighs"],
        summary="查看复称当前结果与历史（采购人仅本人，管理员只读）",
    )
    def get_reweighs(order_no: str, request: Request) -> Any:
        try:
            _validate_order_no_text(order_no)
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        ctx = _require_user(request)
        _load_order_for_access(request, ctx, order_no, write=False)
        reweigh_store = _get_reweigh_store(request)
        if reweigh_store is None:
            return _internal_error_response()
        try:
            original = reweigh_store.get_reweighs(order_no)
            stage3 = _get_stage3(request)
            if stage3 is None:
                return original
            state = stage3.review_state(order_no)
            view = dict(original)
            view.update(
                {
                    "effective_reweighs": state.get("effective_reweighs"),
                    "effective_order": state.get("effective_order"),
                    "original_reweighs": state.get("original_reweighs", original),
                    "review": state,
                    "effective_version": state.get("effective_version", 0),
                    "effective_version_label": state.get("effective_version_label"),
                }
            )
            return view
        except ReweighNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except StoreValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    # ---------- 佐证照片 ----------
    @app.post(
        "/api/v1/orders/{order_no}/photos",
        tags=["photos"],
        summary="上传原图+水印图（同一 photo_id 幂等重传，冲突与跨单重复拒绝）",
    )
    async def upload_photo(
        order_no: str,
        request: Request,
        response: Response,
        photo_id: str = Form(...),
        category: str = Form(...),
        source: str = Form(...),
        taken_at: str = Form(...),
        line_no: str | None = Form(default=None),
        reweigh_version: str | None = Form(default=None),
        original: UploadFile = File(...),
        watermarked: UploadFile = File(...),
    ) -> Any:
        try:
            _validate_order_no_text(order_no)
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        ctx = _require_purchaser_write(request)
        _load_order_for_access(request, ctx, order_no, write=True)
        evidence = _get_evidence(request)
        if evidence is None:
            return _internal_error_response()
        max_bytes = evidence.max_file_bytes
        try:
            line_no_value = _parse_optional_int(line_no, "line_no")
            version_value = _parse_optional_int(reweigh_version, "reweigh_version")
            try:
                original_bytes = await original.read(max_bytes + 1)
                watermarked_bytes = await watermarked.read(max_bytes + 1)
            finally:
                await original.close()
                await watermarked.close()
            record, created = evidence.upload(
                order_no=order_no,
                photo_id=photo_id,
                line_no=line_no_value,
                reweigh_version=version_value,
                category=category,
                source=source,
                taken_at=taken_at,
                original=original_bytes,
                watermarked=watermarked_bytes,
                uploaded_by=ctx.username if ctx else "legacy-test",
            )
            response.status_code = 201 if created else 200
            _log(request, ctx, "photo.upload", target=f"{order_no}/{photo_id}", detail=f"{category}/{source}/{'新建' if created else '幂等重传'}")
            return {**_photo_urls(record), "created": created}
        except EvidenceValidationError as exc:
            _log(request, ctx, "photo.upload", target=f"{order_no}/{photo_id}", result="failure", detail=str(exc))
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except CrossOrderDuplicateError as exc:
            _log(request, ctx, "photo.upload", target=f"{order_no}/{photo_id}", result="failure", detail=str(exc))
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except EvidenceConflictError as exc:
            _log(request, ctx, "photo.upload", target=f"{order_no}/{photo_id}", result="failure", detail=str(exc))
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except EvidenceNotFoundError as exc:
            _log(request, ctx, "photo.upload", target=f"{order_no}/{photo_id}", result="failure", detail=str(exc))
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except HTTPException:
            raise
        except Exception:
            _log(request, ctx, "photo.upload", target=f"{order_no}/{photo_id}", result="failure", detail="服务器内部错误")
            return _internal_error_response()

    @app.post(
        "/api/v1/orders/{order_no}/photos/v1",
        tags=["photos"],
        summary="R9 §2 单图上传（成品 JPEG，client_photo_id 幂等重传，跨单串用拒绝）",
    )
    async def upload_photo_v1(
        order_no: str,
        request: Request,
        response: Response,
        client_photo_id: str = Form(...),
        draft_id: str | None = Form(default=None),
        line_no: str | None = Form(default=None),
        client_line_id: str | None = Form(default=None),
        photo_role: str = Form(...),
        category: str | None = Form(default=None),
        source: str = Form(...),
        captured_at: str = Form(...),
        imported_at: str | None = Form(default=None),
        item_name: str | None = Form(default=None),
        spec: str | None = Form(default=None),
        unit: str | None = Form(default=None),
        portion_label: str | None = Form(default=None),
        reweigh_event_id: str | None = Form(default=None),
        reweigh_version: str | None = Form(default=None),
        photo_sha256: str | None = Form(default=None),
        width: str | None = Form(default=None),
        height: str | None = Form(default=None),
        watermark_version: str | None = Form(default=None),
        photo: UploadFile = File(...),
    ) -> Any:
        try:
            _validate_order_no_text(order_no)
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        ctx = _require_purchaser_write(request)
        _load_order_for_access(request, ctx, order_no, write=True)
        evidence = _get_evidence(request)
        if evidence is None:
            return _internal_error_response()
        max_bytes = evidence.max_file_bytes
        try:
            line_no_value = _parse_optional_int(line_no, "line_no")
            version_value = _parse_optional_int(reweigh_version, "reweigh_version")
            width_value = _parse_optional_int(width, "width")
            height_value = _parse_optional_int(height, "height")
            data = await photo.read(max_bytes + 1)
            try:
                await photo.close()
            except Exception:
                pass
            if len(data) > max_bytes:
                raise EvidenceValidationError(f"单张图片不能超过 {max_bytes} 字节")
            record, duplicate = evidence.upload_v1(
                client_photo_id=client_photo_id,
                order_no=order_no,
                draft_id=draft_id,
                line_no=line_no_value,
                client_line_id=client_line_id,
                photo_role=photo_role,
                category=category,
                source=source,
                captured_at=captured_at,
                imported_at=imported_at,
                item_name=item_name,
                spec=spec,
                unit=unit,
                portion_label=portion_label,
                reweigh_event_id=reweigh_event_id,
                reweigh_version=version_value,
                photo_sha256=photo_sha256,
                width=width_value,
                height=height_value,
                watermark_version=watermark_version,
                data=data,
                uploaded_by=ctx.username if ctx else "legacy-test",
            )
            response.status_code = 200 if duplicate else 201
            _log(
                request, ctx, "photo.upload",
                target=f"{order_no}/{record['photo_id']}",
                detail=f"v1/{photo_role}/{source}/{'幂等重传' if duplicate else '新建'}",
            )
            return {"ok": True, **record}
        except EvidenceValidationError as exc:
            _log(request, ctx, "photo.upload", target=order_no, result="failure", detail=str(exc))
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except CrossOrderDuplicateError as exc:
            _log(request, ctx, "photo.upload", target=order_no, result="failure", detail=str(exc))
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except EvidenceConflictError as exc:
            _log(request, ctx, "photo.upload", target=order_no, result="failure", detail=str(exc))
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except EvidenceNotFoundError as exc:
            _log(request, ctx, "photo.upload", target=order_no, result="failure", detail=str(exc))
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except HTTPException:
            raise
        except Exception:
            _log(request, ctx, "photo.upload", target=order_no, result="failure", detail="服务器内部错误")
            return _internal_error_response()

    @app.get(
        "/api/v1/orders/{order_no}/photos",
        tags=["photos"],
        summary="查询采购单佐证照片元数据（采购人仅本人，管理员只读）",
    )
    def list_photos(order_no: str, request: Request) -> Any:
        try:
            _validate_order_no_text(order_no)
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        ctx = _require_user(request)
        _load_order_for_access(request, ctx, order_no, write=False)
        evidence = _get_evidence(request)
        if evidence is None:
            return _internal_error_response()
        return [_photo_urls(item) for item in evidence.list_photos(order_no)]

    @app.get(
        "/api/v1/orders/{order_no}/photos/{photo_id}/{variant}",
        tags=["photos"],
        summary="读取受控目录中的原图或水印图（有权限才可读取）",
    )
    def download_photo(order_no: str, photo_id: str, variant: str, request: Request) -> Any:
        try:
            _validate_order_no_text(order_no)
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        ctx = _require_user(request)
        _load_order_for_access(request, ctx, order_no, write=False)
        evidence = _get_evidence(request)
        if evidence is None:
            return _internal_error_response()
        try:
            record = evidence.get_photo(photo_id)
            if record is None or record["order_no"] != order_no:
                raise HTTPException(status_code=404, detail="照片不存在")
            if variant == "final":
                found = evidence.file_for_final(photo_id)
            else:
                found = evidence.file_for(photo_id, variant)
            if found is None:
                raise HTTPException(status_code=404, detail="照片不存在")
            path, filename, media_type = found
            if not path.is_file():
                raise HTTPException(status_code=404, detail="照片文件不存在")
            return FileResponse(path, media_type=media_type, filename=filename)
        except EvidenceValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc

    # ---------- 采购人周确认 ----------
    @app.get(
        "/api/v1/weekly-confirmations/status",
        tags=["weekly-confirmations"],
        summary="采购人查看本周确认状态（未收到/已收到未确认/已确认/需重新确认）",
    )
    def weekly_confirmation_status(
        request: Request,
        week_start: str | None = Query(default=None),
    ) -> Any:
        _validate_query_keys(
            request,
            _ALLOWED_CONFIRM_QUERY_PARAMS,
            "不支持的查询参数；仅支持 week_start",
        )
        ctx = _require_user(request)
        store = _get_store(request)
        auth = _get_auth(request)
        reweigh_store = _get_reweigh_store(request)
        evidence = _get_evidence(request)
        if ctx is None or auth is None:
            return _internal_error_response()
        if not ctx.is_purchaser:
            raise HTTPException(status_code=403, detail="仅采购人可查看或确认本周采购资料")
        if store is None or reweigh_store is None or evidence is None:
            return _internal_error_response()
        try:
            start, end = _week_bounds(week_start)
            state = _weekly_confirmation_state(
                store, reweigh_store, evidence, auth, ctx.username, start, end, _get_stage3(request)
            )
            state["generated_at"] = datetime.now(timezone.utc).isoformat()
            state["note"] = "收到数据不等于采购人已确认；无数据不代表零采购"
            return state
        except StoreValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.post(
        "/api/v1/weekly-confirmations",
        tags=["weekly-confirmations"],
        summary="采购人显式确认本周资料；跨周补证后可按所属周明确重确认并留痕",
    )
    def confirm_weekly(
        request: Request,
        payload: WeeklyConfirmationRequest,
    ) -> Any:
        ctx = _require_purchaser_write(request)
        store = _get_store(request)
        auth = _get_auth(request)
        reweigh_store = _get_reweigh_store(request)
        evidence = _get_evidence(request)
        if ctx is None or not _auth_required(request):
            raise HTTPException(status_code=403, detail="仅登录后的采购人可确认本周资料")
        if auth is None:
            return _internal_error_response()
        if store is None or reweigh_store is None or evidence is None:
            return _internal_error_response()
        try:
            start, end = _week_bounds(payload.week_start)
            current_start = _current_beijing_week_start()
            state = _weekly_confirmation_state(
                store, reweigh_store, evidence, auth, ctx.username, start, end, _get_stage3(request)
            )
            confirmation_type = "current_week"
            if start > current_start:
                raise HTTPException(
                    status_code=422,
                    detail=(
                        "不能确认将来周；当前北京时间自然周周一为 "
                        f"{current_start.isoformat()}"
                    ),
                )
            if start < current_start:
                if not state["has_data"]:
                    # 兼容 R1 约定：历史周没有数据时不是“零采购确认”，仍返回 422
                    raise HTTPException(
                        status_code=422,
                        detail=(
                            "历史周没有已同步采购数据，不能跨周确认；"
                            "只有已有数据且跨周补证/更正后的所属周才可明确重确认留痕"
                        ),
                    )
                confirmation_type = "cross_week_reconfirmation"
            if not state["has_data"]:
                _log(
                    request,
                    ctx,
                    "weekly.confirm",
                    target=state["week_start"],
                    result="failure",
                    detail="本周尚无已同步采购数据，不能确认零采购",
                )
                raise HTTPException(
                    status_code=409,
                    detail="本周尚无已同步采购数据，不能确认；无数据不等于零采购",
                )
            if payload.expected_fingerprint != state["current_data_fingerprint"]:
                raise HTTPException(
                    status_code=409,
                    detail="周资料已变化或缺少核对版本，请刷新并重新核对后确认。旧版客户端请升级。",
                )
            reason = payload.reason
            if confirmation_type == "cross_week_reconfirmation" and not (reason and reason.strip()):
                reason = "跨周补证/更正后，按所属周明确重确认"
            confirmation, created = auth.record_weekly_confirmation(
                ctx.username,
                state["week_start"],
                state["current_data_fingerprint"],
                state["order_nos"],
                confirmation_type=confirmation_type,
                reason=reason,
            )
            if created:
                _log(
                    request,
                    ctx,
                    "weekly.confirm",
                    target=state["week_start"],
                    detail=(
                        f"显式确认所属周资料，共{state['order_count']}单；类型={confirmation_type}"
                        + (f"；备注={reason}" if reason else "")
                    ),
                )
            refreshed = _weekly_confirmation_state(
                store, reweigh_store, evidence, auth, ctx.username, start, end, _get_stage3(request)
            )
            refreshed["created"] = created
            refreshed["confirmation"] = confirmation
            refreshed["confirmation_type"] = confirmation_type
            refreshed["generated_at"] = datetime.now(timezone.utc).isoformat()
            refreshed["note"] = "收到数据不等于采购人已确认；无数据不代表零采购；跨周重确认按所属周留痕"
            return refreshed
        except HTTPException:
            raise
        except StoreValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except Exception:
            _log(
                request,
                ctx,
                "weekly.confirm",
                result="failure",
                detail="服务器内部错误",
            )
            return _internal_error_response()

    # ---------- 管理员只读接口 ----------
    @app.get(
        "/api/v1/admin/operation-logs",
        tags=["admin"],
        summary="管理员查看操作记录（不含口令与令牌）",
    )
    def admin_operation_logs(
        request: Request,
        limit: int = Query(default=100, ge=1, le=500),
        actor: str | None = Query(default=None),
        action: str | None = Query(default=None),
    ) -> Any:
        _validate_query_keys(request, _ALLOWED_LOG_QUERY_PARAMS, "不支持的查询参数；仅支持 limit、actor、action")
        _require_admin(request)
        auth = _get_auth(request)
        if auth is None:
            return _internal_error_response()
        return {"logs": auth.list_operations(limit=limit, actor=actor, action=action)}

    # ---------- R6 账号管理（管理员；服务端授权、最后管理员保护、审计留痕） ----------
    @app.get(
        "/api/v1/admin/accounts",
        tags=["admin"],
        summary="账号列表，支持姓名/角色/状态筛选",
    )
    def admin_accounts(
        request: Request,
        role: str | None = Query(default=None),
        status: str | None = Query(default=None),
        q: str | None = Query(default=None),
    ) -> Any:
        ctx = _require_admin(request)
        auth = _get_auth(request)
        if auth is None:
            return _internal_error_response()
        if role is not None and role not in ("purchaser", "admin"):
            raise HTTPException(status_code=422, detail="role 只能是 purchaser 或 admin")
        if status is not None and status not in ("active", "disabled"):
            raise HTTPException(status_code=422, detail="status 只能是 active 或 disabled")
        return {"accounts": auth.list_users(role=role, status=status, name_query=q)}

    @app.get(
        "/api/v1/admin/accounts/{username}",
        tags=["admin"],
        summary="账号详情（不含密码哈希与明文）",
    )
    def admin_account_detail(request: Request, username: str) -> Any:
        _require_admin(request)
        auth = _get_auth(request)
        if auth is None:
            return _internal_error_response()
        detail = auth.get_account_detail(username)
        if detail is None:
            raise HTTPException(status_code=404, detail="账号不存在")
        detail["recent_operations"] = auth.list_operations(actor=username, limit=50)
        return detail

    @app.post(
        "/api/v1/admin/accounts",
        tags=["admin"],
        summary="新增采购人（或管理员）账号；不回显密码",
    )
    def admin_account_create(request: Request, payload: CreateAccountRequest) -> Any:
        actor = _require_admin(request)
        auth = _get_auth(request)
        if auth is None:
            return _internal_error_response()
        try:
            account = auth.create_user(
                payload.username,
                payload.password,
                payload.role,
                display_name=payload.display_name,
            )
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except AuthConflictError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        _log(
            request, actor, "account.create", target=payload.username,
            detail=f"新增账号，角色={payload.role}",
        )
        return {"account": account}

    @app.patch(
        "/api/v1/admin/accounts/{username}",
        tags=["admin"],
        summary="修改显示名或启用/停用账号；停用同时撤销该账号会话",
    )
    def admin_account_update(
        request: Request,
        username: str,
        payload: UpdateAccountRequest,
    ) -> Any:
        actor = _require_admin(request)
        auth = _get_auth(request)
        if auth is None:
            return _internal_error_response()
        try:
            if payload.display_name is not None:
                auth.update_display_name(username, payload.display_name)
            if payload.is_active is not None:
                auth.set_active(
                    username, payload.is_active, actor_username=actor.username
                )
        except AuthenticationError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except AuthConflictError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        _log(
            request, actor, "account.update", target=username,
            detail=(
                f"显示名={'已更新' if payload.display_name is not None else '未改'}"
                f"；状态={'启用' if payload.is_active else '停用' if payload.is_active is False else '未改'}"
            ),
        )
        return {"account": auth.get_account_detail(username)}

    @app.post(
        "/api/v1/admin/accounts/{username}/reset-password",
        tags=["admin"],
        summary="重置密码并撤销该账号全部既有会话；不回显旧密码",
    )
    def admin_account_reset_password(
        request: Request,
        username: str,
        payload: ResetPasswordRequest,
    ) -> Any:
        actor = _require_admin(request)
        auth = _get_auth(request)
        if auth is None:
            return _internal_error_response()
        try:
            account = auth.reset_password(username, payload.new_password)
        except AuthenticationError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        _log(
            request, actor, "account.reset_password", target=username,
            detail="重置密码并撤销该账号既有会话，需本人重新登录",
        )
        return {"account": account}

    @app.post(
        "/api/v1/admin/accounts/{username}/revoke-sessions",
        tags=["admin"],
        summary="撤销该账号全部有效会话",
    )
    def admin_account_revoke_sessions(request: Request, username: str) -> Any:
        actor = _require_admin(request)
        auth = _get_auth(request)
        if auth is None:
            return _internal_error_response()
        try:
            account = auth.revoke_sessions(username)
        except AuthenticationError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        _log(request, actor, "account.revoke_sessions", target=username, detail="撤销该账号全部有效会话")
        return {"account": account}

    @app.get(
        "/api/v1/admin/accounts/{username}/operations",
        tags=["admin"],
        summary="指定账号的操作审计记录",
    )
    def admin_account_operations(
        request: Request,
        username: str,
        limit: int = Query(default=50, ge=1, le=500),
    ) -> Any:
        _require_admin(request)
        auth = _get_auth(request)
        if auth is None:
            return _internal_error_response()
        return {"operations": auth.list_operations(actor=username, limit=limit)}

    @app.get(
        "/api/v1/admin/evidence/verify",
        tags=["admin"],
        summary="管理员核验佐证照片数量、文件存在与 SHA-256 内容",
    )
    def admin_verify_evidence(
        request: Request, order_no: str | None = Query(default=None)
    ) -> Any:
        _validate_query_keys(request, _ALLOWED_VERIFY_QUERY_PARAMS, "不支持的查询参数；仅支持 order_no")
        _require_admin(request)
        store = _get_store(request)
        evidence = _get_evidence(request)
        if store is None or evidence is None:
            return _internal_error_response()
        try:
            if order_no is not None:
                _validate_order_no_text(order_no)
                if store.get_order(order_no) is None:
                    raise HTTPException(status_code=404, detail="采购单不存在")
                return evidence.verify_order(order_no)
            orders = store.query_orders()
            results = [evidence.verify_order(order["order_no"]) for order in orders]
            return {
                "order_count": len(results),
                "photo_count": sum(item["photo_count"] for item in results),
                "all_valid": all(item["valid"] for item in results),
                "orders": results,
            }
        except HTTPException:
            raise
        except StoreValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get(
        "/api/v1/admin/weekly-summary",
        tags=["admin"],
        summary="管理员查看最近成功同步时间、周提交确认与缺项（未收到数据不视为零采购）",
    )
    def admin_weekly_summary(
        request: Request, week_start: str | None = Query(default=None)
    ) -> Any:
        _validate_query_keys(request, _ALLOWED_ADMIN_QUERY_PARAMS, "不支持的查询参数；仅支持 week_start")
        _require_admin(request)
        store = _get_store(request)
        auth = _get_auth(request)
        reweigh_store = _get_reweigh_store(request)
        evidence = _get_evidence(request)
        if store is None or auth is None or reweigh_store is None or evidence is None:
            return _internal_error_response()
        try:
            start, end = _week_bounds(week_start)
            week_start_text = start.isoformat()
            week_end_text = end.isoformat()
            orders = store.query_orders(start_date=week_start_text, end_date=week_end_text)
            orders_by_owner: dict[str, list[dict[str, Any]]] = {}
            unowned: list[str] = []
            for order in orders:
                owner = auth.get_order_owner(order["order_no"])
                if owner is None:
                    unowned.append(order["order_no"])
                else:
                    orders_by_owner.setdefault(owner, []).append(order)
            purchaser_rows: list[dict[str, Any]] = []
            for user in auth.list_active_purchasers():
                username = user["username"]
                user_orders = orders_by_owner.get(username, [])
                missing: list[str] = []
                if not user_orders:
                    missing.append("本周未收到采购数据（不代表零采购）")
                for order in user_orders:
                    order_no = order["order_no"]
                    photos = evidence.list_photos(order_no)
                    categories = {photo["category"] for photo in photos}
                    if "receipt" not in categories:
                        missing.append(f"采购单 {order_no} 缺少小票照片")
                    if "payment" not in categories:
                        missing.append(f"采购单 {order_no} 缺少付款截图")
                    reweighs = reweigh_store.get_reweighs(order_no)
                    for item in reweighs["items"]:
                        line_no = item["line_no"]
                        name = item["name"]
                        if item["current_version"] == 0:
                            missing.append(f"采购单 {order_no} 第{line_no}行「{name}」未复称")
                        line_photos = [p for p in photos if p["line_no"] == line_no]
                        if not line_photos:
                            missing.append(f"采购单 {order_no} 第{line_no}行「{name}」缺少明细佐证照片")
                        if item["current_version"] > 0 and not any(
                            p["category"] == "reweigh"
                            and p["reweigh_version"] == item["current_version"]
                            for p in line_photos
                        ):
                            missing.append(
                                f"采购单 {order_no} 第{line_no}行「{name}」缺少第{item['current_version']}版复称照"
                            )
                submitted = len(user_orders) > 0
                confirmation_state = _weekly_confirmation_state(
                    store, reweigh_store, evidence, auth, username, start, end, _get_stage3(request)
                )
                confirmation_status = confirmation_state["status"]
                confirmed = confirmation_state["submission_confirmed"]
                needs_reconfirmation = confirmation_state["needs_reconfirmation"]
                purchaser_rows.append(
                    {
                        "username": username,
                        "display_name": user["display_name"],
                        "status": confirmation_status,
                        "received": submitted,
                        "week_submitted": submitted,
                        "submission_confirmed": confirmed,
                        "confirmed": confirmed,
                        "needs_reconfirmation": needs_reconfirmation,
                        "last_confirmed_at": confirmation_state["last_confirmed_at"],
                        "confirmed_at": confirmation_state["confirmed_at"],
                        "confirmation_count": confirmation_state["confirmation_count"],
                        "confirmation_history": confirmation_state["confirmation_history"],
                        "order_count": len(user_orders),
                        "order_nos": [order["order_no"] for order in user_orders],
                        "last_successful_sync_at": auth.last_successful_sync_at(username),
                        "missing_items": missing,
                        "complete": confirmed and not missing,
                    }
                )
            return {
                "week_start": week_start_text,
                "week_end": week_end_text,
                "generated_at": datetime.now(timezone.utc).isoformat(),
                "last_successful_sync_at": auth.last_successful_sync_at(),
                "not_received_is_not_zero": True,
                "statuses": {
                    "not_received": "未收到本周采购数据（不代表零采购）",
                    "received_unconfirmed": "已收到数据，采购人尚未显式确认",
                    "needs_reconfirmation": "采购人曾确认，但本周数据有新增或更正，需重新确认",
                    "confirmed": "采购人已显式确认当前已同步数据；缺项仍需补齐",
                },
                "note": (
                    "未收到采购数据只表示服务端尚未收到该采购人本周资料，不代表其本周采购金额为零；"
                    "收到首单不等于采购人已确认，只有采购人显式确认且数据未再变更才为 confirmed"
                ),
                "purchasers": purchaser_rows,
                "unowned_orders": unowned,
            }
        except StoreValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    # ---------- 第三阶段（011～015）：周核对、复核补证、流水、封账、导出 ----------
    def _stage3_or_error(request: Request) -> Stage3Service:
        service = _get_stage3(request)
        if service is None:
            raise HTTPException(status_code=500, detail=_INTERNAL_ERROR_DETAIL)
        return service

    def _stage3_actor(request: Request, ctx: AuthContext | None) -> tuple[str, str]:
        if ctx is None:
            if _auth_required(request):
                raise HTTPException(status_code=401, detail="需要登录后访问")
            return "legacy-test", "admin"
        return ctx.username, ctx.role

    def _stage3_order_no(order_no: str) -> str:
        if _ORDER_NO_PATTERN.fullmatch(order_no) is None:
            raise HTTPException(status_code=422, detail=_ORDER_NO_ERROR)
        return order_no

    @app.get(
        "/api/v1/admin/dashboard",
        tags=["stage3"],
        summary="管理员周核对看板：先列未收、未确认、漏称、短多收、缺证、金额差异、迟传、更正等异常",
    )
    def stage3_admin_dashboard(
        request: Request,
        week_start: str | None = Query(default=None),
        start_date: str | None = Query(default=None),
        end_date: str | None = Query(default=None),
        source: str | None = Query(default=None),
    ) -> Any:
        _validate_query_keys(
            request,
            _ALLOWED_STAGE3_DASHBOARD_PARAMS,
            "不支持的查询参数；仅支持 week_start、start_date、end_date、source",
        )
        _require_admin(request)
        service = _stage3_or_error(request)
        try:
            return service.dashboard(
                week_start=week_start,
                start_date=start_date,
                end_date=end_date,
                source=source,
            )
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get(
        "/api/v1/admin/orders/{order_no}/detail",
        tags=["stage3"],
        summary="管理员订单聚合详情：原件、复称历史、原图/水印、核对意见、流水与异常",
    )
    def stage3_admin_order_detail(request: Request, order_no: str) -> Any:
        _require_admin(request)
        key = _stage3_order_no(order_no)
        service = _stage3_or_error(request)
        try:
            return service.admin_order_detail(key)
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get("/api/v1/admin/orders/{order_no}/review", tags=["stage3"])
    def stage3_admin_review(request: Request, order_no: str) -> Any:
        _require_admin(request)
        key = _stage3_order_no(order_no)
        service = _stage3_or_error(request)
        try:
            return service.review_state(key)
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.post("/api/v1/admin/orders/{order_no}/review-events", tags=["stage3"])
    def stage3_admin_review_event(
        request: Request,
        order_no: str,
        payload: dict[str, Any] = Body(...),
    ) -> Any:
        ctx = _require_admin(request)
        key = _stage3_order_no(order_no)
        actor, role = _stage3_actor(request, ctx)
        service = _stage3_or_error(request)
        try:
            result = service.add_review_event(key, payload, actor=actor, role=role)
            _log(
                request,
                ctx,
                "review.event",
                target=key,
                detail=(
                    f"动作={payload.get('action')} 版本={(result.get('latest_event') or result.get('event') or {}).get('version')} "
                    f"新状态={result.get('status')} 创建={result.get('created')}"
                ),
            )
            return result
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            _log(request, ctx, "review.event", target=key, result="failure", detail=str(exc))
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get("/api/v1/admin/orders/{order_no}/finance", tags=["stage3"])
    def stage3_admin_finance(request: Request, order_no: str) -> Any:
        _require_admin(request)
        key = _stage3_order_no(order_no)
        service = _stage3_or_error(request)
        try:
            return service.finance_summary(key)
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.post("/api/v1/admin/orders/{order_no}/finance/entries", tags=["stage3"])
    def stage3_admin_finance_entry(
        request: Request,
        order_no: str,
        payload: dict[str, Any] = Body(...),
    ) -> Any:
        ctx = _require_admin(request)
        key = _stage3_order_no(order_no)
        actor, role = _stage3_actor(request, ctx)
        service = _stage3_or_error(request)
        try:
            result = service.add_finance_entry(key, payload, actor=actor, role=role)
            _log(
                request,
                ctx,
                "finance.entry",
                target=key,
                detail=(
                    f"流水={payload.get('entry_id')} 类型={payload.get('entry_type')} "
                    f"金额={payload.get('amount')} 创建={result.get('created')}"
                ),
            )
            return result
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            _log(request, ctx, "finance.entry", target=key, result="failure", detail=str(exc))
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.post("/api/v1/admin/orders/{order_no}/legacy-reimbursement", tags=["stage3"])
    def stage3_admin_legacy_reimbursement(
        request: Request,
        order_no: str,
        payload: dict[str, Any] = Body(...),
    ) -> Any:
        ctx = _require_admin(request)
        key = _stage3_order_no(order_no)
        actor, role = _stage3_actor(request, ctx)
        service = _stage3_or_error(request)
        try:
            result = service.resolve_legacy_reimbursement(key, payload, actor=actor, role=role)
            _log(
                request,
                ctx,
                "finance.legacy",
                target=key,
                detail=(
                    f"动作={payload.get('action')} 事件={payload.get('event_id')} "
                    f"创建={result.get('created')}"
                ),
            )
            return result
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            _log(request, ctx, "finance.legacy", target=key, result="failure", detail=str(exc))
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get("/api/v1/admin/cases", tags=["stage3"])
    def stage3_admin_cases(
        request: Request,
        case_type: str | None = Query(default=None),
        status: str | None = Query(default=None),
        order_no: str | None = Query(default=None),
    ) -> Any:
        _validate_query_keys(request, _ALLOWED_STAGE3_CASE_PARAMS, "仅支持 case_type、status、order_no")
        _require_admin(request)
        service = _stage3_or_error(request)
        try:
            key = _stage3_order_no(order_no) if order_no else None
            return {"cases": service.list_cases(case_type=case_type, status=status, order_no=key)}
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.post("/api/v1/admin/cases/{case_id}/resolve", tags=["stage3"])
    def stage3_admin_resolve_case(
        request: Request,
        case_id: str,
        payload: dict[str, Any] = Body(...),
    ) -> Any:
        ctx = _require_admin(request)
        actor, role = _stage3_actor(request, ctx)
        service = _stage3_or_error(request)
        try:
            result = service.resolve_case(case_id, payload, actor=actor, role=role)
            _log(
                request,
                ctx,
                "conflict.resolve",
                target=result.get("order_no", ""),
                detail=f"事项={case_id} 动作={payload.get('action')}",
            )
            return result
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            _log(request, ctx, "conflict.resolve", target=case_id[:64], result="failure", detail=str(exc))
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get("/api/v1/admin/weekly-closings/precheck", tags=["stage3"])
    def stage3_admin_closing_precheck(
        request: Request,
        week_start: str = Query(...),
        source: str | None = Query(default=None),
    ) -> Any:
        _validate_query_keys(request, _ALLOWED_STAGE3_PRECHECK_PARAMS, "仅支持 week_start、source")
        _require_admin(request)
        service = _stage3_or_error(request)
        try:
            return service.precheck_closing(week_start, source=source)
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get("/api/v1/admin/weekly-closings", tags=["stage3"])
    def stage3_admin_list_closings(
        request: Request,
        week_start: str | None = Query(default=None),
    ) -> Any:
        _validate_query_keys(request, _ALLOWED_STAGE3_CLOSING_PARAMS, "仅支持 week_start")
        _require_admin(request)
        service = _stage3_or_error(request)
        try:
            return {"closings": service.list_closings(week_start=week_start)}
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.post("/api/v1/admin/weekly-closings", tags=["stage3"])
    def stage3_admin_create_closing(
        request: Request,
        payload: dict[str, Any] = Body(...),
    ) -> Any:
        ctx = _require_admin(request)
        actor, role = _stage3_actor(request, ctx)
        service = _stage3_or_error(request)
        try:
            week_start = payload.get("week_start")
            if not isinstance(week_start, str):
                raise Stage3ValidationError("week_start 必须为 YYYY-MM-DD 字符串（周一）")
            source = payload.get("source")
            if source is not None and not isinstance(source, str):
                raise Stage3ValidationError("source 必须为字符串或不传")
            note = payload.get("note", "")
            if not isinstance(note, str):
                raise Stage3ValidationError("note 必须为字符串")
            ack_issues = payload.get("acknowledge_issues", False)
            ack_unreceived = payload.get("acknowledge_unreceived", False)
            if not isinstance(ack_issues, bool) or not isinstance(ack_unreceived, bool):
                raise Stage3ValidationError("acknowledge_issues 与 acknowledge_unreceived 必须为布尔值")
            extra = set(payload) - {
                "week_start", "source", "note", "acknowledge_issues", "acknowledge_unreceived"
            }
            if extra:
                raise Stage3ValidationError("不支持的请求字段：" + "、".join(sorted(extra)))
            result = service.create_closing(
                week_start,
                source=source,
                note=note,
                acknowledge_issues=ack_issues,
                acknowledge_unreceived=ack_unreceived,
                actor=actor,
                role=role,
            )
            _log(
                request,
                ctx,
                "weekly.close",
                target=result.get("week_start", ""),
                detail=(
                    f"封账版本={result.get('closing_id')} 缺项确认={ack_issues} "
                    f"未收确认={ack_unreceived} 快照={result.get('snapshot_sha256')}"
                ),
            )
            return result
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            _log(request, ctx, "weekly.close", result="failure", detail=str(exc))
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get("/api/v1/admin/weekly-closings/{closing_id}", tags=["stage3"])
    def stage3_admin_closing_detail(request: Request, closing_id: str) -> Any:
        _require_admin(request)
        service = _stage3_or_error(request)
        try:
            return service.get_closing_snapshot(closing_id)
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    def _export_response(request: Request, kind: str) -> Response:
        _validate_query_keys(
            request,
            _ALLOWED_STAGE3_EXPORT_PARAMS,
            "仅支持 month、week_start、start_date、end_date、source、closing_id",
        )
        ctx = _require_admin(request)
        service = _stage3_or_error(request)
        params = {
            "month": request.query_params.get("month"),
            "week_start": request.query_params.get("week_start"),
            "start_date": request.query_params.get("start_date"),
            "end_date": request.query_params.get("end_date"),
            "source": request.query_params.get("source"),
            "closing_id": request.query_params.get("closing_id"),
        }
        try:
            if kind == "excel":
                result = service.export_excel(**params)
                missing_count = len(result["info"].get("missing_items") or [])
            else:
                result = service.export_photos_zip(**params)
                missing_count = int(result["zip_meta"].get("missing_files", 0))
            info = result["info"]
            filename = result["filename"]
            ascii_name = "canteen-export.xlsx" if kind == "excel" else "canteen-photos.zip"
            headers = {
                "Content-Disposition": (
                    f"attachment; filename=\"{ascii_name}\"; filename*=UTF-8''{quote(filename)}"
                ),
                "X-Export-Version": info.get("version", ""),
                "X-Export-Mode": info.get("mode", ""),
                "X-Export-Missing-Count": str(missing_count),
                "X-Export-Scope": quote(info.get("scope_label", "")),
                "Cache-Control": "no-store",
            }
            _log(
                request,
                ctx,
                "export." + kind,
                target=info.get("version", ""),
                detail=f"范围={info.get('scope_label')} 缺项={missing_count}",
            )
            return Response(content=result["content"], media_type=result["media_type"], headers=headers)
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get("/api/v1/admin/exports/excel", tags=["stage3"])
    def stage3_admin_export_excel(request: Request) -> Response:
        return _export_response(request, "excel")

    @app.get("/api/v1/admin/exports/photos.zip", tags=["stage3"])
    def stage3_admin_export_photos(request: Request) -> Response:
        return _export_response(request, "photos")

    # 采购人只读/回应接口
    @app.get("/api/v1/purchaser/review-tasks", tags=["stage3"])
    def stage3_purchaser_review_tasks(request: Request) -> Any:
        ctx = _require_user(request)
        if ctx is not None and not ctx.is_purchaser:
            raise HTTPException(status_code=403, detail="仅采购人可查看本人复核任务")
        service = _stage3_or_error(request)
        try:
            username = ctx.username if ctx is not None else "legacy-test"
            return {"tasks": service.list_purchaser_review_tasks(username)}
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.post(
        "/api/v1/review-states/batch",
        tags=["stage3"],
        summary="批量拉取审核状态：游标分页 + 单号补漏；采购人仅见本人，管理员见全部",
    )
    def review_states_batch(request: Request, payload: ReviewStatesBatchRequest) -> Any:
        ctx = _require_user(request)
        service = _stage3_or_error(request)
        if ctx is None and not _auth_required(request):
            usernames = None
        elif ctx is None:
            return _internal_error_response()
        else:
            usernames = None if ctx.is_admin else [ctx.username]
        try:
            result = service.batch_review_states(
                usernames=usernames,
                order_nos=payload.order_nos,
                cursor=payload.cursor,
                limit=payload.limit,
            )
            result["server_time"] = datetime.now(timezone.utc).isoformat()
            return result
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get("/api/v1/orders/{order_no}/review", tags=["stage3"])
    def stage3_purchaser_order_review(request: Request, order_no: str) -> Any:
        ctx = _require_user(request)
        key = _stage3_order_no(order_no)
        _load_order_for_access(request, ctx, key, write=False)
        service = _stage3_or_error(request)
        try:
            return service.review_state(key)
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.post("/api/v1/orders/{order_no}/review-events", tags=["stage3"])
    def stage3_purchaser_review_event(
        request: Request,
        order_no: str,
        payload: dict[str, Any] = Body(...),
    ) -> Any:
        ctx = _require_purchaser_write(request)
        key = _stage3_order_no(order_no)
        _load_order_for_access(request, ctx, key, write=True)
        actor, role = _stage3_actor(request, ctx)
        service = _stage3_or_error(request)
        try:
            result = service.add_review_event(key, payload, actor=actor, role="purchaser")
            _log(
                request,
                ctx,
                "review.response",
                target=key,
                detail=f"采购人回应/补件说明，版本={(result.get('latest_event') or result.get('event') or {}).get('version')}",
            )
            return result
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            _log(request, ctx, "review.response", target=key, result="failure", detail=str(exc))
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    @app.get("/api/v1/orders/{order_no}/finance", tags=["stage3"])
    def stage3_order_finance_readonly(request: Request, order_no: str) -> Any:
        ctx = _require_user(request)
        key = _stage3_order_no(order_no)
        _load_order_for_access(request, ctx, key, write=False)
        service = _stage3_or_error(request)
        try:
            return service.finance_summary(key)
        except (Stage3ValidationError, Stage3NotFoundError, Stage3ConflictError) as exc:
            raise HTTPException(status_code=_stage3_status(exc), detail=str(exc)) from exc
        except Exception:
            return _internal_error_response()

    return app


def create_test_app(
    database_url: str,
    *,
    evidence_dir: str | None = None,
    max_upload_bytes: int = 10 * 1024 * 1024,
) -> FastAPI:
    """旧 001～004 隔离测试专用工厂：显式关闭登录要求，不代表实际启动入口。"""
    return create_app(
        database_url,
        require_auth=False,
        evidence_dir=evidence_dir,
        session_secret="legacy-test-secret-not-for-production",
        max_upload_bytes=max_upload_bytes,
    )


app = create_app(os.environ.get(DATABASE_URL_ENV, DEFAULT_DATABASE_URL))