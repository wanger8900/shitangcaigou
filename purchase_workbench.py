"""管理后台 20261228 改版：管理员侧聚合接口（核对单据 / 账目 / 导出 / 账号）。

- 只读聚合现有 store / evidence / stage3 / auth 能力，不重写采购、复称、照片、周确认逻辑。
- 复核备注与备注照片、导出任务落在独立的 WorkbenchStore 表。
- 前缀：/api/v1/admin/workbench（账号改密/停用/删除挂既有 /api/v1/admin/accounts 前缀）。
"""

from __future__ import annotations

import io
import uuid
import re
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal
from pathlib import Path
from typing import Any

from fastapi import Body, FastAPI, File, Form, HTTPException, Query, Request, Response, UploadFile
from fastapi.responses import FileResponse, JSONResponse
from openpyxl import Workbook
from openpyxl.styles import Alignment, Font, PatternFill
from openpyxl.utils import get_column_letter

from purchase_stage3 import (
    BEIJING_TZ, Stage3ConflictError, Stage3NotFoundError, Stage3ValidationError, _week_start_of,
)
from purchase_workbench_store import (
    WorkbenchConflictError,
    WorkbenchNotFoundError,
    WorkbenchValidationError,
)
from item_categories import normalize_name

__all__ = [
    "register_workbench",
    "HIDDEN_WORKBENCH_ISSUE_TYPES",
    "filter_workbench_anomalies",
    "CONTRACT_ISSUE_TYPES",
]

#: 契约 v1 3.2 异常分类（后台可筛）。
CONTRACT_ISSUE_TYPES = (
    "reweigh_diff",
    "pending_reweigh",
    "missing_evidence",
    "supplement_request",
    "sync_or_review",
)
#: 现有展示层异常类型 → 契约异常分类映射。
_ANOMALY_TO_ISSUE = {
    "short_received": "reweigh_diff",
    "over_received": "reweigh_diff",
    "not_weighed": "pending_reweigh",
    "missing_evidence": "missing_evidence",
}
#: 导出任务状态归一（契约 v1 §4）：旧 pending/packing → running，done → succeeded。
_LEGACY_STATUS_MAP = {
    "pending": "running",
    "packing": "running",
    "queued": "queued",
    "running": "running",
    "done": "succeeded",
    "succeeded": "succeeded",
    "failed": "failed",
}


def _norm_name(value: Any) -> str:
    return normalize_name(value)


def _money2(value: Any) -> str:
    try:
        return f"{Decimal(str(value)):.2f}"
    except Exception:
        return str(value if value is not None else "")


def _visible_anomalies(entry: dict[str, Any]) -> list[dict[str, Any]]:
    return filter_workbench_anomalies(entry.get("anomalies", []))


def _issue_types_for(entry: dict[str, Any]) -> list[str]:
    """汇总该单命中的契约异常分类（按单去重，保留各原因）。"""
    types: set[str] = set()
    for anomaly in _visible_anomalies(entry):
        mapped = _ANOMALY_TO_ISSUE.get(anomaly.get("type"))
        if mapped:
            types.add(mapped)
    pending_statuses = {"pending_review", "returned", "responded", "needs_rereview"}
    if entry.get("review_status") in pending_statuses or entry.get("pending_correction_request"):
        types.add("sync_or_review")
    return sorted(types)


def _status_normalized(raw: str | None) -> str:
    return _LEGACY_STATUS_MAP.get((raw or "").strip(), (raw or "").strip())

_DATE_PATTERN = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
_CATEGORY_LABELS = {
    "receipt": "票据",
    "payment": "付款截图",
    "goods": "物品照片",
    "scale": "秤面",
    "reweigh": "复称秤面",
    "supplement": "补件",
}
# 账目树佐证列：复称秤面归入秤面口径，与设计稿一致。
_LEDGER_EVIDENCE_MAP = {
    "receipt": "receipt",
    "payment": "payment",
    "goods": "goods",
    "scale": "scale",
    "reweigh": "scale",
}
_REVIEW_STATUS_MAP = {
    "reviewed": "approved",
    "pending_review": "pending",
    "returned": "rejected",
    "responded": "pending",
    "needs_rereview": "pending",
    "voided": "none",
}

# 管理工作台只展示核对/佐证/复称类提示；作废与垫付、退款、报销结清类财务异常
# 仍由 purchase_stage3 共享逻辑、导出和报销模块保留，仅在此展示层隐藏。
HIDDEN_WORKBENCH_ISSUE_TYPES = frozenset({
    "voided",
    "voided_with_finance",
    "unsettled",
    "legacy_reimbursement",
})


def filter_workbench_anomalies(anomalies: list[dict[str, Any]] | None) -> list[dict[str, Any]]:
    return [
        a for a in (anomalies or [])
        if isinstance(a, dict) and a.get("type") not in HIDDEN_WORKBENCH_ISSUE_TYPES
    ]


def _parse_date_text(value: str | None, field: str) -> date | None:
    if value is None:
        return None
    text = value.strip()
    if not text:
        return None
    if _DATE_PATTERN.fullmatch(text) is None:
        raise HTTPException(status_code=422, detail=f"{field} 必须是 YYYY-MM-DD 格式")
    try:
        return date.fromisoformat(text)
    except ValueError as exc:
        raise HTTPException(status_code=422, detail=f"{field} 不是有效日期") from exc


def _beijing_date(iso_text: str | None) -> date | None:
    if not iso_text:
        return None
    try:
        dt = datetime.fromisoformat(iso_text.replace("Z", "+00:00"))
        return dt.astimezone(BEIJING_TZ).date()
    except ValueError:
        return None


def _review_status(entry: dict[str, Any], note: dict[str, Any] | None) -> str:
    if entry.get("voided"):
        return "none"
    if (entry.get("review") or {}).get("latest_event"):
        return _REVIEW_STATUS_MAP.get(entry.get("review_status"), "pending")
    if note is not None:
        return note["conclusion"]
    return _REVIEW_STATUS_MAP.get(entry.get("review_status") or "", "pending")


def _reweigh_state(entry: dict[str, Any]) -> str:
    reweighs = entry.get("reweighs") or {}
    items = reweighs.get("items") or []
    if not items:
        return "none"
    versions = [int(line.get("current_version", 0) or 0) for line in items]
    weighed = [v for v in versions if v > 0]
    if len(weighed) == len(versions):
        return "done"
    if not weighed:
        return "none"
    return "partial"


def _line_reweigh_text(line: dict[str, Any]) -> str | None:
    if int(line.get("current_version", 0) or 0) == 0:
        return None
    received = line.get("current_received")
    unit = line.get("current_received_unit") or line.get("received_unit") or ""
    diff = line.get("difference")
    diff_unit = line.get("difference_unit") or line.get("unit") or ""
    if received is None:
        return None
    parts = [f"{received}{unit}"]
    if diff not in (None, "", "0"):
        parts.append(f"差{diff}{diff_unit}")
    return " ".join(parts)


def _photo_view(photo: dict[str, Any], order_no: str) -> dict[str, Any]:
    base = f"/api/v1/orders/{order_no}/photos/{photo['photo_id']}"
    category = photo.get("category") or ""
    version = photo.get("reweigh_version")
    label = _CATEGORY_LABELS.get(category, category or "照片")
    if category == "reweigh" and version is not None:
        label = f"第{photo.get('line_no')}行 · 复称秤面（第{version}版）"
    return {
        "photo_id": photo["photo_id"],
        "category": category,
        "category_label": label,
        "version": version,
        "line_no": photo.get("line_no"),
        "url": photo.get("final_url") or f"{base}/watermarked",
        "original_url": photo.get("final_url") or f"{base}/original",
        "watermarked_url": photo.get("final_url") or f"{base}/watermarked",
        "taken_at": photo.get("taken_at"),
        "uploaded_by": photo.get("uploaded_by"),
    }


def _note_view(note: dict[str, Any], deleted_usernames: set[str]) -> dict[str, Any]:
    author = note["actor_username"]
    author_deleted = author in deleted_usernames
    return {
        "note_id": note["note_id"],
        "author_name": "账号已删除" if author_deleted else (note.get("actor_display_name") or author),
        "author_username": author,
        "author_deleted": author_deleted,
        "created_at": note["created_at"],
        "text": note["text"],
        "conclusion": note["conclusion"],
        "photos": [
            {
                "photo_id": p["photo_id"],
                "url": f"/api/v1/admin/workbench/review-notes/{note['note_id']}/photos/{p['photo_id']}/watermarked",
                "original_url": f"/api/v1/admin/workbench/review-notes/{note['note_id']}/photos/{p['photo_id']}/original",
            }
            for p in note.get("photos", [])
        ],
    }


def _entry_summary(entry: dict[str, Any]) -> str:
    effective = entry.get("effective_order") or entry.get("order_detail") or {}
    parts = []
    for item in effective.get("items", []):
        parts.append(f"{item.get('name', '')} {item.get('qty', '')}{item.get('unit', '')}")
    return "、".join(parts)


def _entry_amount(entry: dict[str, Any]) -> str:
    return entry.get("paid") or "0.00"


def _job_view(job: dict[str, Any]) -> dict[str, Any]:
    """导出任务 DTO（契约 v1 §4）：`status` 保留旧值兼容旧客户端，
    规范状态放在 `status_normalized`；旧字段全部保留，只做加法。"""
    raw = job.get("status") or ""
    normalized = _status_normalized(raw)
    view = dict(job)
    view["status_raw"] = raw
    view["status_normalized"] = normalized
    view["task_id"] = job.get("job_id")
    view["error_message"] = job.get("error") or ""
    view["updated_at"] = job.get("created_at")
    if normalized == "succeeded":
        view["download_url"] = f"/api/v1/admin/workbench/exports/{job['job_id']}/download"
    else:
        view["download_url"] = ""
    return view


def _purchaser_name(entry: dict[str, Any], deleted: set[str]) -> str:
    if entry.get("owner_username") in deleted:
        return "账号已删除"
    return entry.get("purchaser_display") or entry.get("purchaser") or ""


def register_workbench(app: FastAPI) -> None:
    """在 create_app 内注册管理工作台路由；依赖 app.state 上已初始化的服务。"""

    def _wb(request: Request):
        store = getattr(request.app.state, "workbench_store", None)
        if store is None:
            raise HTTPException(status_code=500, detail="工作台未初始化")
        return store

    def _require_admin(request: Request):
        auth = getattr(request.app.state, "auth_service", None)
        if auth is None:
            raise HTTPException(status_code=500, detail="鉴权服务未初始化")
        token = request.headers.get("authorization")
        if not token:
            raise HTTPException(status_code=401, detail="需要登录后访问", headers={"WWW-Authenticate": "Bearer"})
        scheme, _, raw = token.partition(" ")
        if scheme.lower() != "bearer" or not raw.strip():
            raise HTTPException(status_code=401, detail="需要登录后访问", headers={"WWW-Authenticate": "Bearer"})
        try:
            ctx = auth.authenticate_token(raw.strip())
        except Exception as exc:
            raise HTTPException(status_code=401, detail=str(exc), headers={"WWW-Authenticate": "Bearer"}) from exc
        if not ctx.is_admin:
            raise HTTPException(status_code=403, detail="需要管理员权限")
        return ctx

    def _stage3(request: Request):
        service = getattr(request.app.state, "stage3_service", None)
        if service is None:
            raise HTTPException(status_code=500, detail="核对服务未初始化")
        return service

    def _deleted_usernames(request: Request) -> set[str]:
        auth = getattr(request.app.state, "auth_service", None)
        if auth is None:
            return set()
        return {u["username"] for u in auth.list_users() if u.get("is_deleted")}

    def _filtered_entries(
        request: Request,
        *,
        start_date: str | None = None,
        end_date: str | None = None,
        q: str | None = None,
        abnormal: bool = False,
        issue_type: str | None = None,
    ) -> list[dict[str, Any]]:
        start = _parse_date_text(start_date, "start_date")
        end = _parse_date_text(end_date, "end_date")
        if start is not None and end is not None and start > end:
            raise HTTPException(status_code=422, detail="日期区间倒置：start_date 不能晚于 end_date")
        if issue_type is not None and issue_type not in CONTRACT_ISSUE_TYPES:
            raise HTTPException(status_code=422, detail="issue_type 取值不合法")
        if start is None or end is None:
            bounds = _stage3(request).effective_date_bounds()
            if not bounds:
                return []
            start, end = start or bounds[0], end or bounds[1]
            if start > end:
                return []
        report = _stage3(request).build_report(start, end)
        entries = report.get("orders") or []
        keyword = (q or "").strip().lower()
        result: list[dict[str, Any]] = []
        for entry in entries:
            if abnormal:
                issues = _visible_anomalies(entry)
                if not issues:
                    continue
                if issue_type is not None:
                    # 补件请求并入缺证桶；其余按映射后的契约分类匹配。
                    matched = set(_issue_types_for(entry))
                    if issue_type == "supplement_request":
                        matched.add("missing_evidence")
                    if issue_type not in matched:
                        continue
            if keyword:
                hay = (entry.get("merchant") or "").lower()
                effective = entry.get("effective_order") or entry.get("order_detail") or {}
                hay += " " + " ".join(i.get("name", "") for i in effective.get("items", []))
                if keyword not in hay:
                    continue
            result.append(entry)
        result.sort(key=lambda e: (e.get("purchased_at") or "", e.get("order_no") or ""), reverse=True)
        return result

    # ---------- 3.1 单据列表 ----------
    @app.get("/api/v1/admin/workbench/review-orders", tags=["workbench"])
    def review_orders(
        request: Request,
        start_date: str | None = Query(default=None),
        end_date: str | None = Query(default=None),
        q: str | None = Query(default=None),
        abnormal: str | None = Query(default=None),
        abnormal_only: str | None = Query(default=None),
        issue_type: str | None = Query(default=None),
    ) -> Any:
        _require_admin(request)
        abnormal_flag = abnormal == "1" or abnormal_only == "true" or abnormal_only == "1"
        entries = _filtered_entries(
            request,
            start_date=start_date,
            end_date=end_date,
            q=q,
            abnormal=abnormal_flag,
            issue_type=issue_type,
        )
        deleted = _deleted_usernames(request)
        wb = _wb(request)
        items = []
        for entry in entries:
            note = wb.list_notes_for_order(entry["order_no"])[-1] if wb.list_notes_for_order(entry["order_no"]) else None
            owner = entry.get("owner_username")
            reasons = [a.get("detail", "") for a in _visible_anomalies(entry) if a.get("detail")]
            items.append({
                "order_no": entry["order_no"],
                "purchased_at": entry.get("purchased_at"),
                "merchant": entry.get("merchant") or "",
                "summary": _entry_summary(entry),
                "total_amount": _entry_amount(entry),
                "reweigh_state": _reweigh_state(entry),
                "has_issue": bool(_visible_anomalies(entry)),
                "issue_types": _issue_types_for(entry),
                "reasons": reasons,
                "review_status": _review_status(entry, note),
                "has_pending_correction": bool(entry.get("pending_correction_request") and not entry.get("voided")),
                "purchaser_name": _purchaser_name(entry, deleted),
                "purchaser_deleted": owner in deleted,
            })
        return {"items": items, "total": len(items)}

    def _order_time(request: Request, order_no: str) -> datetime:
        try:
            return _stage3(request).effective_purchase_time(order_no)
        except Stage3NotFoundError as exc:
            raise HTTPException(status_code=404, detail="采购单不存在") from exc
        except Stage3ValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc

    # ---------- 3.2 单据详情 ----------
    @app.get("/api/v1/admin/workbench/review-orders/{order_no}", tags=["workbench"])
    def review_order_detail(
        request: Request,
        order_no: str,
        locate: bool = Query(default=False),
        start_date: str | None = Query(default=None),
        end_date: str | None = Query(default=None),
        q: str | None = Query(default=None),
        abnormal: str | None = Query(default=None),
        abnormal_only: str | None = Query(default=None),
        issue_type: str | None = Query(default=None),
    ) -> Any:
        _require_admin(request)
        if locate:
            # 从账目或账号活动按单号直达，前后单和左侧列表统一定位到生效日期。
            start_date = end_date = _order_time(request, order_no).date().isoformat()
            q = abnormal = abnormal_only = issue_type = None
        abnormal_flag = abnormal == "1" or abnormal_only == "true" or abnormal_only == "1"
        entries = _filtered_entries(
            request,
            start_date=start_date,
            end_date=end_date,
            q=q,
            abnormal=abnormal_flag,
            issue_type=issue_type,
        )
        index = next((i for i, e in enumerate(entries) if e["order_no"] == order_no), None)
        if index is None:
            raise HTTPException(status_code=404, detail="采购单不存在")
        entry = entries[index]
        wb = _wb(request)
        notes = wb.list_notes_for_order(order_no)
        note = notes[-1] if notes else None
        deleted = _deleted_usernames(request)

        effective = entry.get("effective_order") or entry.get("order_detail") or {}
        reweighs = entry.get("reweighs") or {}
        reweigh_by_line = {l["line_no"]: l for l in reweighs.get("items", [])}
        lines = []
        for item in effective.get("items", []):
            line_no = item.get("line_no")
            rw = reweigh_by_line.get(line_no, {})
            lines.append({
                "name": item.get("name", ""),
                "quantity": item.get("qty", ""),
                "unit": item.get("unit", ""),
                "unit_price": item.get("price", ""),
                "amount": item.get("subtotal", ""),
                "spec": "",
                "spec_verified": False,
                "category": item.get("category") or "",
                "received": rw.get("current_received"),
                "received_unit": rw.get("current_received_unit"),
                "reweigh_text": _line_reweigh_text(rw),
            })

        photos = [_photo_view(p, order_no) for p in entry.get("photos", [])]
        issues = [
            a.get("detail", "")
            for a in _visible_anomalies(entry)
            if a.get("detail")
        ]
        badges: list[dict[str, str]] = []
        if issues:
            badges.append({"tone": "amber", "text": "复称差异" if any(a.get("type") in {"short_received", "over_received"} for a in entry["anomalies"]) else "待处理"})
        status = _review_status(entry, note)
        if entry.get("voided"):
            badges.append({"tone": "red", "text": "已作废"})
        elif entry.get("pending_correction_request"):
            badges.append({"tone": "amber", "text": "更正待审"})
        if status == "pending":
            badges.append({"tone": "blue", "text": "待复核"})
        elif status == "approved":
            badges.append({"tone": "green", "text": "复核通过"})
        elif status == "rejected":
            badges.append({"tone": "red", "text": "复核不通过"})

        prev_no = entries[index - 1]["order_no"] if index > 0 else None
        next_no = entries[index + 1]["order_no"] if index + 1 < len(entries) else None

        return {
            "order_no": order_no,
            "purchased_at": entry.get("purchased_at"),
            "merchant": entry.get("merchant") or "",
            "payment_method_label": entry.get("order_detail", {}).get("payment_method") or "",
            "total_amount": _entry_amount(entry),
            "purchaser_name": _purchaser_name(entry, deleted),
            "purchaser_deleted": entry.get("owner_username") in deleted,
            "badges": badges,
            "voided": entry["voided"],
            "pending_correction": entry.get("pending_correction_request"),
            "correction_status": entry["review"].get("correction_status"),
            "issues": issues,
            "issue_types": _issue_types_for(entry),
            "reasons": issues,
            "lines": lines,
            "photos": photos,
            "notes": [_note_view(n, deleted) for n in notes],
            "review": {
                "conclusion": status,
                "reviewer_name": "账号已删除" if note and note["actor_username"] in deleted else (note.get("actor_display_name") if note else None),
                "reviewed_at": note.get("updated_at") if note else None,
            },
            "prev_order_no": prev_no,
            "next_order_no": next_no,
        }

    # ---------- 3.3 复核结论与备注照片 ----------
    @app.post("/api/v1/admin/workbench/review-orders/{order_no}/review", tags=["workbench"])
    def submit_review(
        request: Request,
        order_no: str,
        payload: dict[str, Any] = Body(...),
    ) -> Any:
        ctx = _require_admin(request)
        stage3 = _stage3(request)
        if stage3.store.get_order(order_no) is None:
            raise HTTPException(status_code=404, detail="采购单不存在")
        action = payload.get("action")
        if action not in {"approve", "reject"}:
            raise HTTPException(status_code=422, detail="action 只能是 approve 或 reject")
        conclusion = "approved" if action == "approve" else "rejected"
        note_text = (payload.get("note") or "").strip()
        wb = _wb(request)
        if action == "reject" and not note_text:
            raise HTTPException(status_code=422, detail="请填写需补充的资料")
        event = {
            "event_id": "WEB-" + uuid.uuid4().hex,
            "action": "admin_accept" if action == "approve" else "return_for_supplement",
            "note": note_text,
            "basis": "管理员核对采购资料" if action == "approve" else "管理员退回补证",
        }
        if action == "approve":
            event["review_method"] = "document_check"
        note = {}

        def save_note(session):
            # 结论与备注同事务提交，照片仍使用稳定的 note_id。
            note.update(wb.append_note(
                order_no, conclusion, note_text, actor_username=ctx.username,
                actor_display_name=ctx.display_name, role=ctx.role, transaction=session,
            ))

        try:
            with stage3._mutation_lock:
                if stage3.review_state(order_no).get("pending_correction_request"):
                    raise Stage3ConflictError("请先处理更正申请")
                stage3.add_review_event(
                    order_no, event, actor=ctx.username, role=ctx.role, before_commit=save_note
                )
        except Stage3NotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except Stage3ConflictError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except (Stage3ValidationError, WorkbenchValidationError) as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        return {"ok": True, "note_id": note["note_id"], "review_status": conclusion}

    @app.post("/api/v1/admin/workbench/review-notes/{note_id}/photos", tags=["workbench"])
    async def upload_note_photo(
        request: Request,
        note_id: str,
        files: list[UploadFile] = File(default=[]),
        file: UploadFile | None = File(default=None),
        original: UploadFile | None = File(default=None),
        watermarked: UploadFile | None = File(default=None),
        source: str = Form(default="gallery"),
        photo_id: str | None = Form(default=None),
    ) -> Any:
        _require_admin(request)
        wb = _wb(request)
        note = wb.get_note(note_id)
        if note is None:
            raise HTTPException(status_code=404, detail="复核记录不存在")
        # 网页管理端逐张上传，字段为 files（兼容 file / original+watermarked）。
        primary: UploadFile | None = None
        if files:
            primary = files[0]
        elif file is not None:
            primary = file
        elif original is not None:
            primary = original
        if primary is None:
            raise HTTPException(status_code=422, detail="请选择要上传的照片（字段 files/file/original）")
        original_bytes = await primary.read()
        watermarked_bytes = await watermarked.read() if watermarked is not None else b""
        # 客户端可传稳定幂等键 photo_id；未传时由服务端生成随机 ID（兼容旧行为）。
        client_photo_id = (photo_id or "").strip() or None
        try:
            record, deduplicated = wb.add_note_photo(
                note_id,
                photo_id=client_photo_id,
                source=source or "gallery",
                taken_at=datetime.now(BEIJING_TZ).replace(microsecond=0).isoformat(),
                original=original_bytes,
                watermarked=watermarked_bytes,
                uploaded_by="admin",
            )
        except WorkbenchValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        except WorkbenchConflictError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        return {
            "ok": True,
            "deduplicated": deduplicated,
            "photos": [{
                "photo_id": record["photo_id"],
                "url": f"/api/v1/admin/workbench/review-notes/{note_id}/photos/{record['photo_id']}/watermarked",
            }],
        }

    @app.get("/api/v1/admin/workbench/review-notes/{note_id}/photos/{photo_id}/{variant}", tags=["workbench"])
    def note_photo_file(
        request: Request,
        note_id: str,
        photo_id: str,
        variant: str,
    ) -> Any:
        _require_admin(request)
        wb = _wb(request)
        note = wb.get_note(note_id)
        if note is None:
            raise HTTPException(status_code=404, detail="复核记录不存在")
        try:
            found = wb.file_for_note_photo(photo_id, variant)
        except WorkbenchValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        if found is None:
            raise HTTPException(status_code=404, detail="照片不存在")
        path, filename, media_type = found
        if not path.is_file():
            raise HTTPException(status_code=404, detail="照片文件不存在")
        return FileResponse(path, media_type=media_type, filename=filename)

    # ---------- 3.4 月/周/日账目树 ----------
    @app.get("/api/v1/admin/workbench/ledger", tags=["workbench"])
    def ledger(
        request: Request,
        start_date: str | None = Query(default=None),
        end_date: str | None = Query(default=None),
        q: str | None = Query(default=None),
    ) -> Any:
        _require_admin(request)
        entries = _filtered_entries(request, start_date=start_date, end_date=end_date, q=q)

        by_day: dict[str, list[dict[str, Any]]] = {}
        for entry in entries:
            if entry.get("voided"):
                continue
            day_text = entry.get("purchase_date_beijing") or (_beijing_date(entry.get("purchased_at")) or date.min).isoformat()
            by_day.setdefault(day_text, []).append(entry)

        months: dict[str, dict[str, Any]] = {}
        for day_text, day_entries in sorted(by_day.items()):
            day_date = date.fromisoformat(day_text)
            month_key = day_text[:7]
            if day_date.month == 12:
                month_end = date(day_date.year, 12, 31)
            else:
                month_end = date(day_date.year, day_date.month + 1, 1) - timedelta(days=1)
            month = months.setdefault(month_key, {
                "label": f"{day_date.year}年{day_date.month}月",
                "start": f"{month_key}-01",
                "end": month_end.isoformat(),
                "order_count": 0,
                "total_amount": "0.00",
                "weeks": [],
            })
            week_start = _week_start_of(day_date)
            week_end = week_start + timedelta(days=6)
            week_label = f"第{day_date.isocalendar().week}周 · {week_start.month}月{week_start.day}日—{week_end.month}月{week_end.day}日"
            week = next((w for w in month["weeks"] if w["start"] == week_start.isoformat()), None)
            if week is None:
                week = {"label": week_label, "start": week_start.isoformat(), "end": week_end.isoformat(), "total_amount": "0.00", "days": []}
                month["weeks"].append(week)
            day_items = []
            day_total = Decimal("0")
            for entry in day_entries:
                effective = entry.get("effective_order") or entry.get("order_detail") or {}
                present = {_LEDGER_EVIDENCE_MAP.get(p.get("category"), "scale") for p in entry.get("photos", [])}
                for item in effective.get("items", []):
                    day_items.append({
                        "order_no": entry["order_no"],
                        "name": item.get("name", ""),
                        "unit_price": item.get("price", ""),
                        "price_unit": item.get("unit", ""),
                        "weight": item.get("qty", ""),
                        "weight_unit": item.get("unit", ""),
                        "amount": item.get("subtotal", ""),
                        "evidence": sorted(present),
                    })
                day_total += Decimal(_entry_amount(entry))
            week["days"].append({
                "date": day_text,
                "weekday": ["星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日"][day_date.weekday()],
                "order_count": len(day_entries),
                "total_amount": f"{day_total:.2f}",
                "items": day_items,
            })
            month["order_count"] += len(day_entries)
            month["total_amount"] = f"{Decimal(month['total_amount']) + day_total:.2f}"
            week["total_amount"] = f"{Decimal(week['total_amount']) + day_total:.2f}"

        ordered_months = sorted(months.values(), key=lambda m: m["start"], reverse=True)
        for month in ordered_months:
            month["weeks"].sort(key=lambda w: w["start"], reverse=True)
            for week in month["weeks"]:
                week["days"].sort(key=lambda d: d["date"], reverse=True)
        return {"months": ordered_months}

    # ---------- 3.7 近期价格（契约 v1 3.1） ----------
    @app.get("/api/v1/admin/workbench/recent-prices", tags=["workbench"])
    def recent_prices(
        request: Request,
        name: str = Query(default=""),
        unit: str = Query(default=""),
        exclude_order_no: str | None = Query(default=None),
        limit: int = Query(default=3, ge=1, le=10),
    ) -> Any:
        _require_admin(request)
        target_name = _norm_name(name)
        if not target_name:
            raise HTTPException(status_code=422, detail="name 不能为空")
        # 查历史单时从该单生效时刻往前看，不能以今天为锚点。
        target_time = _order_time(request, exclude_order_no) if exclude_order_no else datetime.now(BEIJING_TZ)
        end = target_time.date()
        report = _stage3(request).build_report(end - timedelta(days=365), end)
        entries = report.get("orders") or []

        rows: list[dict[str, Any]] = []
        for entry in entries:
            if entry.get("voided"):
                continue
            if exclude_order_no and entry["order_no"] == exclude_order_no:
                continue
            purchased_at = datetime.fromisoformat(entry["purchased_at"].replace("Z", "+00:00"))
            if purchased_at >= target_time:
                continue
            effective = entry.get("effective_order") or entry.get("order_detail") or {}
            for item in effective.get("items", []):
                if _norm_name(item.get("name")) != target_name:
                    continue
                if (item.get("unit") or "") != unit:
                    continue
                rows.append({
                    "order_no": entry["order_no"],
                    "purchase_date": entry.get("purchase_date_beijing") or "",
                    "merchant": entry.get("merchant") or "",
                    "unit_price": str(item["price"]),
                    "quantity": str(item.get("qty", "")),
                    "amount": _money2(item.get("subtotal", "")),
                    "spec_verified": False,
                    "_purchased_at": purchased_at,
                })
        rows.sort(key=lambda r: (r["_purchased_at"], r["order_no"]), reverse=True)
        rows = rows[:limit]
        for row in rows:
            row.pop("_purchased_at", None)
        return {
            "name": (name or "").strip(),
            "spec": "",
            "unit": unit,
            "spec_verified": False,
            "prices": rows,
        }

    # ---------- 3.8 月度统计（契约 v1 3.3） ----------
    @app.get("/api/v1/admin/workbench/monthly-stats", tags=["workbench"])
    def monthly_stats(
        request: Request,
        month: str = Query(default=""),
    ) -> Any:
        _require_admin(request)
        text = (month or "").strip()
        if not re.fullmatch(r"[0-9]{4}-[0-9]{2}", text):
            raise HTTPException(status_code=422, detail="month 必须是 YYYY-MM 格式")
        year, month_no = int(text[:4]), int(text[5:7])
        if not 1 <= month_no <= 12:
            raise HTTPException(status_code=422, detail="月份不合法")
        start = date(year, month_no, 1)
        end = date(year, 12, 31) if month_no == 12 else date(year, month_no + 1, 1) - timedelta(days=1)
        report = _stage3(request).build_report(start, end)

        groups: dict[tuple[str, str, str], dict[str, Any]] = {}
        amount_total = Decimal("0")
        for entry in report.get("orders") or []:
            if entry.get("voided"):
                continue
            effective = entry.get("effective_order") or entry.get("order_detail") or {}
            for item in effective.get("items", []):
                key = (_norm_name(item.get("name")), "", item.get("unit") or "")
                group = groups.setdefault(key, {
                    "name": item.get("name", ""),
                    "spec": "",
                    "unit": item.get("unit", ""),
                    "quantity": Decimal("0"),
                    "amount": Decimal("0"),
                    "line_count": 0,
                    "order_nos": set(),
                    "spec_verified": False,
                })
                qty = Decimal(str(item.get("qty") or "0"))
                amt = Decimal(str(item.get("subtotal") or "0"))
                group["quantity"] += qty
                group["amount"] += amt
                group["line_count"] += 1
                group["order_nos"].add(entry["order_no"])
                amount_total += amt

        def pack(group: dict[str, Any]) -> dict[str, Any]:
            qty = group["quantity"]
            avg = (group["amount"] / qty).quantize(Decimal("0.01")) if qty > 0 else None
            return {
                "name": group["name"],
                "spec": group["spec"],
                "unit": group["unit"],
                "quantity": f"{qty:.2f}",
                "amount": f"{group['amount']:.2f}",
                "weighted_avg_price": f"{avg:.2f}" if avg is not None else None,
                "spec_verified": group["spec_verified"],
                "line_count": group["line_count"],
                "order_count": len(group["order_nos"]),
            }

        verified: list[dict[str, Any]] = []
        unverified: list[dict[str, Any]] = []
        for group in groups.values():
            target = verified if group["spec_verified"] else unverified
            target.append(pack(group))
        verified.sort(key=lambda g: g["amount"], reverse=True)
        unverified.sort(key=lambda g: g["amount"], reverse=True)
        return {
            "month": text,
            "item_amount_total": f"{amount_total:.2f}",
            "groups": verified,
            "unverified_spec_groups": unverified,
        }

    # ---------- 3.5 导出任务 ----------
    def _build_export(
        kind: str,
        report: dict[str, Any],
        start_text: str,
        end_text: str,
        evidence: Any,
        wb_store: Any,
    ) -> tuple[bytes, str, str, int]:
        from purchase_export import build_photos_zip

        info = {
            "version": "WORKBENCH-R1",
            "mode_label": "管理后台导出",
            "generated_at": datetime.now(timezone.utc).isoformat(),
            "generated_at_beijing": datetime.now(BEIJING_TZ).isoformat(),
            "scope_label": f"{start_text} 至 {end_text}",
            "start_date": start_text,
            "end_date": end_text,
            "basis_lines": ["金额为十进制精确计算，保留两位小数；复称差异不自动扣款。"],
        }
        if kind == "evidence":
            if evidence is None:
                raise HTTPException(status_code=500, detail="佐证照片服务未初始化")
            content, _ = build_photos_zip(report, info, evidence)
            return content, "application/zip", f"食堂采购照片_{start_text}_{end_text}.zip", len(content)

        workbook = Workbook()
        ws = workbook.active
        ws.title = "明细"
        headers = ["日期", "物品", "单价", "重量", "总价", "实付"]
        if kind == "detail":
            headers += ["商家", "佐证上传情况", "复核状态", "复核备注"]
        ws.append(headers)
        for cell in ws[1]:
            cell.font = Font(bold=True, color="FFFFFF")
            cell.fill = PatternFill("solid", fgColor="2459D3")
            cell.alignment = Alignment(horizontal="center", vertical="center", wrap_text=True)

        rows: list[list[Any]] = []
        daily: dict[str, Decimal] = {}
        review_labels = {"approved": "复核通过", "rejected": "复核不通过", "pending": "待复核", "none": "无复核"}
        for entry in report.get("orders", []):
            if entry.get("voided"):
                continue
            effective = entry.get("effective_order") or entry.get("order_detail") or {}
            day_text = entry.get("purchase_date_beijing") or ""
            present = sorted({p.get("category") for p in entry.get("photos", []) if p.get("category")})
            notes = wb_store.list_notes_for_order(entry["order_no"])
            note = notes[-1] if notes else None
            status = _review_status(entry, note)
            note_text = note["text"] if note else ""
            # 整单实付只在该单首行落一次，后续明细行留空（契约：实付不按明细重复）。
            first_item = True
            for item in effective.get("items", []):
                paid_cell = Decimal(_entry_amount(entry)) if first_item else None
                first_item = False
                row = [
                    day_text,
                    item.get("name", ""),
                    Decimal(str(item["price"])),
                    Decimal(str(item["qty"])),
                    Decimal(str(item["subtotal"])),
                    paid_cell,
                ]
                if kind == "detail":
                    evidence_text = "、".join(_CATEGORY_LABELS.get(c, c) for c in present) or "无"
                    row += [entry.get("merchant") or "", evidence_text, review_labels.get(status, status), note_text]
                rows.append(row)
            daily[day_text] = daily.get(day_text, Decimal("0")) + Decimal(_entry_amount(entry))

        for row in rows:
            ws.append(row)
        for day_text, total in sorted(daily.items()):
            ws.append([day_text, "当日合计", None, None, None, total])
        for price, quantity, subtotal, paid in ws.iter_rows(min_row=2, min_col=3, max_col=6):
            price.number_format = "0.00#############"
            quantity.number_format = "General"
            subtotal.number_format = paid.number_format = "0.00"
        for idx, header in enumerate(headers, start=1):
            ws.column_dimensions[get_column_letter(idx)].width = 16 if idx != 2 else 22
        buffer = io.BytesIO()
        workbook.save(buffer)
        content = buffer.getvalue()
        filename = f"食堂采购账目_{start_text}_{end_text}.xlsx"
        return content, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", filename, len(content)

    @app.post("/api/v1/admin/workbench/exports", tags=["workbench"])
    def create_export(request: Request, payload: dict[str, Any] = Body(...)) -> Any:
        _require_admin(request)
        kind = payload.get("kind")
        start_text = (payload.get("start_date") or "").strip()
        end_text = (payload.get("end_date") or "").strip()
        start = _parse_date_text(start_text, "start_date")
        end = _parse_date_text(end_text, "end_date")
        if start is not None and end is not None and start > end:
            raise HTTPException(status_code=422, detail="日期区间倒置：start_date 不能晚于 end_date")
        today = datetime.now(BEIJING_TZ).date()
        report = _stage3(request).build_report(start or date(2000, 1, 1), end or date(today.year, today.month, today.day))
        wb = _wb(request)
        evidence = getattr(request.app.state, "evidence_service", None)
        job = wb.create_job(
            kind=kind or "",
            start_date=start_text,
            end_date=end_text,
            range_text=f"{start_text} 至 {end_text}",
        )
        try:
            content, media_type, filename, size = _build_export(
                kind, report, start_text or "全部", end_text or "全部", evidence, wb
            )
            rel = f"{job['job_id']}{Path(filename).suffix}"
            target = wb.exports_root / rel
            target.write_bytes(content)
            job = wb.finish_job(job["job_id"], filename=filename, result_rel_path=rel, media_type=media_type, size_bytes=size)
        except Exception as exc:  # 导出失败落任务状态，不丢已有单据
            wb.fail_job(job["job_id"], str(exc))
            raise HTTPException(status_code=500, detail="导出失败") from exc
        return {"job": _job_view(job)}

    @app.get("/api/v1/admin/workbench/exports", tags=["workbench"])
    def list_exports(request: Request) -> Any:
        _require_admin(request)
        return {"jobs": [_job_view(j) for j in _wb(request).list_jobs(limit=20)]}

    @app.get("/api/v1/admin/workbench/exports/{job_id}/download", tags=["workbench"])
    def download_export(request: Request, job_id: str) -> Any:
        _require_admin(request)
        wb = _wb(request)
        job = wb.get_job(job_id)
        if job is None or _status_normalized(job["status"]) != "succeeded":
            raise HTTPException(status_code=404, detail="导出任务不存在或尚未完成")
        try:
            path, filename, media_type = wb.job_file(job)
        except WorkbenchValidationError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc
        if not Path(path).is_file():
            raise HTTPException(status_code=404, detail="导出文件不存在")
        return FileResponse(path, media_type=media_type, filename=filename, content_disposition_type="attachment")

    # ---------- 3.6 账号（挂既有 /api/v1/admin/accounts 前缀） ----------
    @app.post("/api/v1/admin/accounts/{username}/password", tags=["workbench"])
    def admin_change_password(request: Request, username: str, payload: dict[str, Any] = Body(...)) -> Any:
        ctx = _require_admin(request)
        auth = getattr(request.app.state, "auth_service", None)
        if auth is None:
            raise HTTPException(status_code=500, detail="鉴权服务未初始化")
        new_password = payload.get("new_password")
        old_password = payload.get("old_password")
        if username == ctx.username:
            if not old_password:
                raise HTTPException(status_code=422, detail="修改本人密码必须提供旧密码")
            if not auth.verify_password(ctx.username, old_password):
                raise HTTPException(status_code=403, detail="旧密码不正确")
        try:
            account = auth.change_password(username, new_password, old_password=old_password)
        except Exception as exc:
            name = type(exc).__name__
            if name == "AuthConflictError":
                raise HTTPException(status_code=409, detail=str(exc)) from exc
            if name == "ValueError":
                raise HTTPException(status_code=422, detail=str(exc)) from exc
            if name == "AuthenticationError":
                raise HTTPException(status_code=404, detail=str(exc)) from exc
            raise HTTPException(status_code=500, detail="修改密码失败") from exc
        return {"account": account}

    @app.delete("/api/v1/admin/accounts/{username}", tags=["workbench"])
    def admin_delete_account(request: Request, username: str, payload: dict[str, Any] = Body(default=None)) -> Any:
        ctx = _require_admin(request)
        auth = getattr(request.app.state, "auth_service", None)
        if auth is None:
            raise HTTPException(status_code=500, detail="鉴权服务未初始化")
        admin_password = (payload or {}).get("admin_password")
        if not admin_password or not auth.verify_password(ctx.username, admin_password):
            raise HTTPException(status_code=403, detail="管理员密码不正确")
        try:
            account = auth.soft_delete_user(username, actor_username=ctx.username)
        except WorkbenchConflictError:
            raise HTTPException(status_code=409, detail="该账号已删除")
        except Exception as exc:
            name = type(exc).__name__
            if name == "AuthenticationError":
                raise HTTPException(status_code=404, detail="账号不存在") from exc
            if name == "AuthConflictError":
                raise HTTPException(status_code=409, detail=str(exc)) from exc
            raise HTTPException(status_code=500, detail="删除账号失败") from exc
        return {"account": account}

    # ---------- 3.9 账号活动深链（契约 v1 §5） ----------
    ACT_ORDER_ACTIONS = {
        "order.submit",
        "reweigh.submit",
        "photo.upload",
        "review.submit",
        "review.note",
    }

    @app.get("/api/v1/admin/workbench/accounts/{username}/activity", tags=["workbench"])
    def account_activity(
        request: Request,
        username: str,
        limit: int = Query(default=50, ge=1, le=500),
    ) -> Any:
        _require_admin(request)
        auth = getattr(request.app.state, "auth_service", None)
        if auth is None:
            raise HTTPException(status_code=500, detail="鉴权服务未初始化")
        operations = auth.list_operations(actor=username, limit=limit)
        activity: list[dict[str, Any]] = []
        for op in operations:
            raw_target = op["target"] if op["action"] in ACT_ORDER_ACTIONS and op["target"] else ""
            order_no = raw_target.split("/")[0] if raw_target else ""
            activity.append({
                "id": op["id"],
                "order_no": order_no,
                "occurred_at": op["created_at"],
                "activity_type": op["action"],
                "summary": op["detail"] or op["target"],
                "actor": op["actor"],
                "result": op["result"],
                "can_open": bool(order_no),
            })
        return {"activity": activity}
