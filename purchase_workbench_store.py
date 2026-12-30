"""管理后台四页改版（20261228）：管理员复核备注、备注照片与导出任务持久化。

- 独立三张表，只追加/更新管理核对记录；不改动采购单、金额、复称与采购凭证。
- 备注照片存放于受控佐证目录下的 `admin_notes/<note_id>/`，与采购凭证分开。
- 兼容已存在的 SQLite 库：缺列时 ALTER TABLE ADD COLUMN，不要求删库。
"""

from __future__ import annotations

import hashlib
import os
import re
import secrets
import tempfile
from contextlib import nullcontext
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from sqlalchemy import DateTime, ForeignKey, Integer, String, Text, inspect, select, text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column, sessionmaker

from purchase_evidence import EvidenceValidationError, ensure_photo_directory

__all__ = [
    "WorkbenchError",
    "WorkbenchValidationError",
    "WorkbenchNotFoundError",
    "WorkbenchConflictError",
    "WorkbenchStore",
]

_NOTE_ID_PATTERN = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_PHOTO_ID_PATTERN = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_CONCLUSIONS = {"approved", "rejected"}
_CATEGORIES = {"admin_note"}
_SOURCES = {"camera", "gallery"}


def _utcnow() -> datetime:
    return datetime.now(timezone.utc)


def _as_utc(value: datetime) -> datetime:
    if value.tzinfo is None or value.utcoffset() is None:
        return value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def _iso(value: datetime | None) -> str | None:
    return _as_utc(value).isoformat() if value else None


class WorkbenchError(Exception):
    """管理工作台数据层异常基类。"""


class WorkbenchValidationError(WorkbenchError, ValueError):
    """字段、文件或元数据不合法（422）。"""


class WorkbenchNotFoundError(WorkbenchError):
    """备注或导出任务不存在（404）。"""


class WorkbenchConflictError(WorkbenchError):
    """并发或状态冲突（409）。"""


class WBBase(DeclarativeBase):
    pass


class AdminReviewNote(WBBase):
    """管理员复核记录：结论、备注、填写人与时间；与采购原始数据分开留存。"""

    __tablename__ = "admin_review_notes"

    note_id: Mapped[str] = mapped_column(String(128), primary_key=True)
    order_no: Mapped[str] = mapped_column(String(128), nullable=False, index=True)
    conclusion: Mapped[str] = mapped_column(String(20), nullable=False)
    actor_username: Mapped[str] = mapped_column(String(64), nullable=False)
    actor_display_name: Mapped[str] = mapped_column(String(200), nullable=False, default="")
    role: Mapped[str] = mapped_column(String(20), nullable=False, default="admin")
    text: Mapped[str] = mapped_column(Text, nullable=False, default="")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)


class AdminNotePhoto(WBBase):
    """管理员备注附件；独立于采购凭证表。"""

    __tablename__ = "admin_note_photos"

    photo_id: Mapped[str] = mapped_column(String(128), primary_key=True)
    note_id: Mapped[str] = mapped_column(
        String(128), ForeignKey("admin_review_notes.note_id", ondelete="CASCADE"), nullable=False, index=True
    )
    category: Mapped[str] = mapped_column(String(20), nullable=False, default="admin_note")
    source: Mapped[str] = mapped_column(String(20), nullable=False)
    taken_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    server_received_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    original_rel_path: Mapped[str] = mapped_column(String(500), nullable=False)
    watermarked_rel_path: Mapped[str] = mapped_column(String(500), nullable=False)
    original_sha256: Mapped[str] = mapped_column(String(64), nullable=False)
    watermarked_sha256: Mapped[str] = mapped_column(String(64), nullable=False)
    original_size: Mapped[int] = mapped_column(Integer, nullable=False)
    watermarked_size: Mapped[int] = mapped_column(Integer, nullable=False)
    original_content_type: Mapped[str] = mapped_column(String(50), nullable=False)
    watermarked_content_type: Mapped[str] = mapped_column(String(50), nullable=False)
    uploaded_by: Mapped[str] = mapped_column(String(64), nullable=False)


class AdminExportJob(WBBase):
    """后台导出任务记录；本期数据量小，同步完成，status 保留 packing/done/failed 供前端轮询。"""

    __tablename__ = "admin_export_jobs"

    job_id: Mapped[str] = mapped_column(String(128), primary_key=True)
    kind: Mapped[str] = mapped_column(String(20), nullable=False)
    start_date: Mapped[str] = mapped_column(String(10), nullable=False, default="")
    end_date: Mapped[str] = mapped_column(String(10), nullable=False, default="")
    range_text: Mapped[str] = mapped_column(String(200), nullable=False, default="")
    filename: Mapped[str] = mapped_column(String(300), nullable=False, default="")
    status: Mapped[str] = mapped_column(String(20), nullable=False, default="packing")
    size_bytes: Mapped[int] = mapped_column(Integer, nullable=False, default=0)
    result_rel_path: Mapped[str] = mapped_column(String(500), nullable=False, default="")
    media_type: Mapped[str] = mapped_column(String(100), nullable=False, default="")
    error: Mapped[str] = mapped_column(Text, nullable=False, default="")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False, index=True)


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _detect_image(data: bytes, label: str) -> tuple[str, str]:
    if not data:
        raise WorkbenchValidationError(f"{label}不能为空")
    if data.startswith(b"\xff\xd8\xff"):
        return ".jpg", "image/jpeg"
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return ".png", "image/png"
    if len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return ".webp", "image/webp"
    raise WorkbenchValidationError(f"{label}仅支持 JPEG、PNG 或 WebP 图片（按文件内容识别）")


def _atomic_write(target: Path, data: bytes) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, temp_name = tempfile.mkstemp(prefix=".upload_", dir=str(target.parent))
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp_name, target)
    except Exception:
        try:
            os.unlink(temp_name)
        except OSError:
            pass
        raise


class WorkbenchStore:
    """管理工作台数据层入口；复用主库 engine，独立会话工厂。"""

    def __init__(self, store: Any, *, evidence_root: str | os.PathLike[str], exports_root: str | os.PathLike[str]):
        self.store = store
        self._session_factory = sessionmaker(bind=store.engine, expire_on_commit=False)
        self.evidence_root = Path(evidence_root).resolve()
        self.note_photo_root = self.evidence_root / "admin_notes"
        self.exports_root = Path(exports_root).resolve()
        self.note_photo_root.mkdir(parents=True, exist_ok=True)
        self.exports_root.mkdir(parents=True, exist_ok=True)

    def create_tables(self) -> None:
        WBBase.metadata.create_all(self.store.engine)
        inspector = inspect(self.store.engine)
        if "admin_review_notes" in inspector.get_table_names():
            columns = {col["name"] for col in inspector.get_columns("admin_review_notes")}
            with self.store.engine.begin() as conn:
                if "actor_display_name" not in columns:
                    conn.execute(text(
                        "ALTER TABLE admin_review_notes ADD COLUMN actor_display_name VARCHAR(200) NOT NULL DEFAULT ''"
                    ))
                if "role" not in columns:
                    conn.execute(text(
                        "ALTER TABLE admin_review_notes ADD COLUMN role VARCHAR(20) NOT NULL DEFAULT 'admin'"
                    ))

    # ---------- 复核备注 ----------
    def _note_dict(self, row: AdminReviewNote) -> dict[str, Any]:
        return {
            "note_id": row.note_id,
            "order_no": row.order_no,
            "conclusion": row.conclusion,
            "actor_username": row.actor_username,
            "actor_display_name": row.actor_display_name,
            "role": row.role,
            "text": row.text,
            "created_at": _iso(row.created_at),
            "updated_at": _iso(row.updated_at),
            "photos": [self._photo_dict(p) for p in self._note_photo_rows(row.note_id)],
        }

    def _note_photo_rows(self, note_id: str) -> list[AdminNotePhoto]:
        with self._session_factory() as session:
            return list(
                session.scalars(
                    select(AdminNotePhoto)
                    .where(AdminNotePhoto.note_id == note_id)
                    .order_by(AdminNotePhoto.server_received_at.asc(), AdminNotePhoto.photo_id.asc())
                ).all()
            )

    @staticmethod
    def _photo_dict(row: AdminNotePhoto) -> dict[str, Any]:
        return {
            "photo_id": row.photo_id,
            "note_id": row.note_id,
            "category": row.category,
            "source": row.source,
            "taken_at": _iso(row.taken_at),
            "server_received_at": _iso(row.server_received_at),
            "original_sha256": row.original_sha256,
            "watermarked_sha256": row.watermarked_sha256,
            "original_size": row.original_size,
            "watermarked_size": row.watermarked_size,
            "original_content_type": row.original_content_type,
            "watermarked_content_type": row.watermarked_content_type,
            "uploaded_by": row.uploaded_by,
        }

    def upsert_note(
        self,
        order_no: str,
        conclusion: str,
        text: str,
        *,
        actor_username: str,
        actor_display_name: str,
        role: str,
        transaction: Any = None,
    ) -> dict[str, Any]:
        if conclusion not in _CONCLUSIONS:
            raise WorkbenchValidationError("conclusion 只能是 approved 或 rejected")
        clean_text = (text or "").strip()
        if len(clean_text) > 2000:
            raise WorkbenchValidationError("备注不能超过 2000 字")
        now = _utcnow()
        with (nullcontext(transaction) if transaction is not None else self._session_factory()) as session:
            row = session.scalars(
                select(AdminReviewNote).where(AdminReviewNote.order_no == order_no)
            ).one_or_none()
            if row is None:
                note_id = "NOTE-" + secrets.token_urlsafe(16)
                row = AdminReviewNote(
                    note_id=note_id,
                    order_no=order_no,
                    conclusion=conclusion,
                    actor_username=actor_username,
                    actor_display_name=actor_display_name,
                    role=role,
                    text=clean_text,
                    created_at=now,
                    updated_at=now,
                )
                session.add(row)
            else:
                row.conclusion = conclusion
                row.actor_username = actor_username
                row.actor_display_name = actor_display_name
                row.role = role
                row.text = clean_text
                row.updated_at = now
            if transaction is not None:
                return {"note_id": row.note_id}
            session.commit()
            session.refresh(row)
            return self._note_dict(row)

    def get_note(self, note_id: str) -> dict[str, Any] | None:
        with self._session_factory() as session:
            row = session.get(AdminReviewNote, note_id)
            return self._note_dict(row) if row else None

    def list_notes_for_order(self, order_no: str) -> list[dict[str, Any]]:
        with self._session_factory() as session:
            rows = list(
                session.scalars(
                    select(AdminReviewNote)
                    .where(AdminReviewNote.order_no == order_no)
                    .order_by(AdminReviewNote.created_at.asc(), AdminReviewNote.note_id.asc())
                ).all()
            )
            return [self._note_dict(row) for row in rows]

    def add_note_photo(
        self,
        note_id: str,
        *,
        photo_id: str | None,
        source: str,
        taken_at: str,
        original: bytes,
        watermarked: bytes,
        uploaded_by: str,
    ) -> tuple[dict[str, Any], bool]:
        """追加备注照片，返回 (照片记录, 是否命中既有记录)。

        幂等规则（校验与哈希计算均在写文件之前完成，命中时不产生新文件、不新增数据库行）：
        1. 传了稳定 photo_id：同 note 且原图/水印哈希均一致 → 复用既有记录；
           归属其他 note 或字节哈希不一致 → 409，不覆盖原文件。
        2. 未命中 photo_id 时，同一 note 下原图与水印图 SHA-256 均一致的重复内容
           （即便客户端换了 photo_id）→ 复用既有记录，避免弱网重试/重复选择造成重复
           照片或孤儿文件；仅原图相同但水印版本不同仍作为两张凭证保留。
        3. 未传 photo_id 时保持服务端生成随机 ID 的兼容行为。
        """
        if not isinstance(note_id, str) or not _NOTE_ID_PATTERN.fullmatch(note_id):
            raise WorkbenchValidationError("note_id 格式不合法")
        client_photo_id = photo_id.strip() if isinstance(photo_id, str) else ""
        if client_photo_id and not _PHOTO_ID_PATTERN.fullmatch(client_photo_id):
            raise WorkbenchValidationError("photo_id 只能包含 1 至 128 位英文字母、数字、短横线、下划线")
        if source not in _SOURCES:
            raise WorkbenchValidationError("source 只能是 camera 或 gallery")
        original_bytes, watermarked_bytes = bytes(original), bytes(watermarked)
        if not original_bytes:
            raise WorkbenchValidationError("图片不能为空")
        if not watermarked_bytes:
            watermarked_bytes = original_bytes

        with self._session_factory() as session:
            note = session.get(AdminReviewNote, note_id)
            if note is None:
                raise WorkbenchNotFoundError("复核记录不存在")

        # 图片校验与哈希必须在写文件前完成；命中幂等时不得产生新文件。
        ext_or, type_or = _detect_image(original_bytes, "原图")
        ext_wm, type_wm = _detect_image(watermarked_bytes, "水印图")
        original_hash = _sha256(original_bytes)
        watermarked_hash = _sha256(watermarked_bytes)

        # 1) 按稳定 photo_id 查重
        by_id: AdminNotePhoto | None = None
        if client_photo_id:
            by_id = self._get_photo_row(client_photo_id)
        if by_id is not None:
            if by_id.note_id != note_id:
                raise WorkbenchConflictError("照片编号已属于其他复核记录，拒绝覆盖")
            if (by_id.original_sha256 == original_hash
                    and by_id.watermarked_sha256 == watermarked_hash):
                return self._photo_dict(by_id), True
            raise WorkbenchConflictError("照片编号已存在但内容不一致，拒绝覆盖")

        # 2) 同一 note 下按原图+水印成品哈希查重（不同 photo_id 也复用既有记录）
        by_content = self._find_photo_by_content(
            note_id, original_hash, watermarked_hash
        )
        if by_content is not None:
            return self._photo_dict(by_content), True

        final_photo_id = client_photo_id or f"{note_id}-P{secrets.token_urlsafe(6)}"

        rel_dir = Path("admin_notes") / note_id
        # 并发重传各写独立路径，回滚只清理当前请求自己的文件。
        attempt = secrets.token_hex(16)
        original_rel = (rel_dir / f"{final_photo_id}_{attempt}_original{ext_or}").as_posix()
        watermarked_rel = (rel_dir / f"{final_photo_id}_{attempt}_watermarked{ext_wm}").as_posix()
        try:
            ensure_photo_directory(self.evidence_root, rel_dir)
        except EvidenceValidationError as exc:
            raise WorkbenchValidationError(str(exc)) from exc
        original_path = (self.evidence_root / original_rel).resolve()
        watermarked_path = (self.evidence_root / watermarked_rel).resolve()
        if self.evidence_root not in original_path.parents or self.evidence_root not in watermarked_path.parents:
            raise WorkbenchValidationError("照片保存路径不合法")

        received_at = _utcnow()
        _atomic_write(original_path, original_bytes)
        try:
            _atomic_write(watermarked_path, watermarked_bytes)
        except Exception:
            self._safe_unlink(original_path)
            raise

        row = AdminNotePhoto(
            photo_id=final_photo_id,
            note_id=note_id,
            category="admin_note",
            source=source,
            taken_at=self._parse_taken_at(taken_at),
            server_received_at=received_at,
            original_rel_path=original_rel,
            watermarked_rel_path=watermarked_rel,
            original_sha256=original_hash,
            watermarked_sha256=watermarked_hash,
            original_size=len(original_bytes),
            watermarked_size=len(watermarked_bytes),
            original_content_type=type_or,
            watermarked_content_type=type_wm,
            uploaded_by=uploaded_by.strip(),
        )
        try:
            with self._session_factory() as session:
                session.add(row)
                session.commit()
                session.refresh(row)
                return self._photo_dict(row), False
        except IntegrityError:
            self._safe_unlink(original_path)
            self._safe_unlink(watermarked_path)
            # 并发回查：同 note 同内容的既有记录按幂等返回，其余视为冲突。
            existing = self._get_photo_row(final_photo_id)
            if (existing is not None and existing.note_id == note_id
                    and existing.original_sha256 == original_hash
                    and existing.watermarked_sha256 == watermarked_hash):
                return self._photo_dict(existing), True
            raise WorkbenchConflictError("照片编号并发冲突，拒绝覆盖")

    def _find_photo_by_content(
        self, note_id: str, original_hash: str, watermarked_hash: str
    ) -> AdminNotePhoto | None:
        with self._session_factory() as session:
            return session.scalars(
                select(AdminNotePhoto)
                .where(AdminNotePhoto.note_id == note_id)
                .where(AdminNotePhoto.original_sha256 == original_hash)
                .where(AdminNotePhoto.watermarked_sha256 == watermarked_hash)
            ).one_or_none()

    @staticmethod
    def _safe_unlink(path: Path) -> None:
        try:
            path.unlink()
        except OSError:
            pass

    @staticmethod
    def _parse_taken_at(value: str) -> datetime:
        from datetime import datetime as _dt
        text = (value or "").strip()
        if not text:
            return _utcnow()
        try:
            parsed = _dt.fromisoformat(text.replace("Z", "+00:00"))
        except ValueError as exc:
            raise WorkbenchValidationError("taken_at 不是有效的 ISO 8601 时间") from exc
        if parsed.tzinfo is None or parsed.utcoffset() is None:
            raise WorkbenchValidationError("taken_at 必须带时区")
        return _as_utc(parsed)

    def _get_photo_row(self, photo_id: str) -> AdminNotePhoto | None:
        with self._session_factory() as session:
            return session.get(AdminNotePhoto, photo_id)

    def get_note_photo(self, photo_id: str) -> dict[str, Any] | None:
        row = self._get_photo_row(photo_id)
        return self._photo_dict(row) if row else None

    def file_for_note_photo(self, photo_id: str, variant: str) -> tuple[Path, str, str] | None:
        if variant not in {"original", "watermarked"}:
            raise WorkbenchValidationError("variant 只能是 original 或 watermarked")
        row = self._get_photo_row(photo_id)
        if row is None:
            return None
        rel = row.original_rel_path if variant == "original" else row.watermarked_rel_path
        content_type = row.original_content_type if variant == "original" else row.watermarked_content_type
        path = (self.evidence_root / rel).resolve()
        if self.evidence_root not in path.parents:
            raise WorkbenchValidationError("照片保存路径不合法")
        return path, path.name, content_type

    # ---------- 导出任务 ----------
    def create_job(self, *, kind: str, start_date: str, end_date: str, range_text: str) -> dict[str, Any]:
        if kind not in {"simple", "detail", "evidence"}:
            raise WorkbenchValidationError("kind 只能是 simple、detail 或 evidence")
        job_id = "JOB-" + secrets.token_urlsafe(16)
        now = _utcnow()
        with self._session_factory() as session:
            row = AdminExportJob(
                job_id=job_id,
                kind=kind,
                start_date=start_date or "",
                end_date=end_date or "",
                range_text=range_text or "",
                status="packing",
                created_at=now,
            )
            session.add(row)
            session.commit()
            session.refresh(row)
            return self._job_dict(row)

    def finish_job(
        self,
        job_id: str,
        *,
        filename: str,
        result_rel_path: str,
        media_type: str,
        size_bytes: int,
    ) -> dict[str, Any]:
        with self._session_factory() as session:
            row = session.get(AdminExportJob, job_id)
            if row is None:
                raise WorkbenchNotFoundError("导出任务不存在")
            row.filename = filename
            row.result_rel_path = result_rel_path
            row.media_type = media_type
            row.size_bytes = int(size_bytes)
            row.status = "done"
            row.error = ""
            session.commit()
            session.refresh(row)
            return self._job_dict(row)

    def fail_job(self, job_id: str, error: str) -> None:
        with self._session_factory() as session:
            row = session.get(AdminExportJob, job_id)
            if row is None:
                return
            row.status = "failed"
            row.error = (error or "")[:500]
            session.commit()

    def list_jobs(self, limit: int = 20) -> list[dict[str, Any]]:
        limit = max(1, min(int(limit), 100))
        with self._session_factory() as session:
            rows = list(
                session.scalars(
                    select(AdminExportJob)
                    .order_by(AdminExportJob.created_at.desc(), AdminExportJob.job_id.desc())
                    .limit(limit)
                ).all()
            )
            return [self._job_dict(row) for row in rows]

    def get_job(self, job_id: str) -> dict[str, Any] | None:
        with self._session_factory() as session:
            row = session.get(AdminExportJob, job_id)
            return self._job_dict(row) if row else None

    def job_file(self, job: dict[str, Any]) -> tuple[Path, str, str]:
        rel = job["result_rel_path"]
        if not rel or ".." in Path(rel).parts:
            raise WorkbenchValidationError("导出文件路径不合法")
        path = (self.exports_root / rel).resolve()
        if self.exports_root not in path.parents:
            raise WorkbenchValidationError("导出文件路径不合法")
        return path, job["filename"], job["media_type"]

    def _job_dict(self, row: AdminExportJob) -> dict[str, Any]:
        return {
            "job_id": row.job_id,
            "id": row.job_id,
            "kind": row.kind,
            "start_date": row.start_date,
            "end_date": row.end_date,
            "range_text": row.range_text,
            "filename": row.filename,
            "status": row.status,
            "size_bytes": row.size_bytes,
            "result_rel_path": row.result_rel_path,
            "media_type": row.media_type,
            "error": row.error,
            "created_at": _iso(row.created_at),
            "download_url": f"/api/v1/admin/workbench/exports/{row.job_id}/download" if row.status == "done" else "",
        }
