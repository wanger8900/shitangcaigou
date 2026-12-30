"""佐证照片上传、重传去重、跨单重复提示与内容校验（第二阶段 009）。

原图和水印图两份文件必须同时完整上传；写文件与写数据库分离并带清理，
只有两份文件加数据库记录都成功才返回成功，半份附件不会标记为成功。
文件类型按魔数识别（JPEG/PNG/WebP），不信任客户端文件名或 Content-Type。
"""

from __future__ import annotations

import hashlib
import os
import re
import tempfile
import uuid
from collections.abc import Iterable
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

BEIJING_TZ = timezone(timedelta(hours=8))

from sqlalchemy import DateTime, Integer, String, inspect, select, text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column, sessionmaker

class EvidenceBase(DeclarativeBase):
    pass

__all__ = [
    "EvidencePhoto",
    "EvidenceError",
    "EvidenceValidationError",
    "EvidenceConflictError",
    "CrossOrderDuplicateError",
    "EvidenceNotFoundError",
    "EvidenceService",
]

_PHOTO_ID_PATTERN = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_ORDER_NO_PATTERN = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_CATEGORIES = {"receipt", "payment", "goods", "scale", "reweigh"}
_SOURCES = {"camera", "gallery"}
_ORDER_LEVEL = {"receipt", "payment"}
_LINE_LEVEL = {"goods", "scale", "reweigh"}
_ISO_SUFFIX = re.compile(
    r"^[+-](?P<h>[0-9]{2})(?::?(?P<m>[0-9]{2}))?(?::?(?P<s>[0-9]{2}))?(?:\.[0-9]+)?$"
)

# R9 §2 单图协议（v1）角色与来源
_V1_ROLES = {"item_scale", "order_receipt", "reweigh", "supplement"}
_V1_SOURCES = {"camera", "gallery"}
_V1_CATEGORIES = {
    "order_receipt": ("receipt", "payment"),
    "item_scale": ("scale", "goods"),
    "reweigh": ("reweigh",),
    "supplement": ("supplement",),
}
_CLIENT_PHOTO_ID_PATTERN = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_IDENT_PATTERN = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_WATERMARK_VERSION = "r9-single-v1"


class EvidenceError(Exception):
    """佐证模块异常基类。"""


class EvidenceValidationError(EvidenceError, ValueError):
    """字段、订单关联、文件类型或大小不合法（422）。"""


class EvidenceConflictError(EvidenceError):
    """同一照片编号内容或元数据冲突，拒绝覆盖（409）。"""


class CrossOrderDuplicateError(EvidenceConflictError):
    """相同图片内容已用于另一张订单（409，提示跨单重复）。"""


class EvidenceNotFoundError(EvidenceError):
    """照片或订单不存在（404）。"""


def _utcnow() -> datetime:
    return datetime.now(timezone.utc)


def _as_utc(value: datetime) -> datetime:
    if value.tzinfo is None or value.utcoffset() is None:
        return value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def _iso(value: datetime) -> str:
    return _as_utc(value).isoformat()


def _parse_aware_time(value: object) -> datetime:
    if not isinstance(value, str) or not value.strip():
        raise EvidenceValidationError("taken_at 必须为带时区的 ISO 8601 时间字符串")
    text = value.strip()
    if text.endswith(("Z", "z")):
        pass
    else:
        sign = max(text.rfind("+"), text.rfind("-"))
        if sign >= 0:
            match = _ISO_SUFFIX.fullmatch(text[sign:])
            if match is None:
                raise EvidenceValidationError(f"taken_at 时区偏移不合法：{text[sign:]}")
            if (
                int(match.group("h")) > 23
                or int(match.group("m") or 0) > 59
                or int(match.group("s") or 0) > 59
            ):
                raise EvidenceValidationError(f"taken_at 时区偏移不合法：{text[sign:]}")
    try:
        parsed = datetime.fromisoformat(text.replace("Z", "+00:00").replace("z", "+00:00"))
    except ValueError as exc:
        raise EvidenceValidationError("taken_at 不是有效的 ISO 8601 时间") from exc
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise EvidenceValidationError("taken_at 必须带时区")
    try:
        return parsed.astimezone(timezone.utc)
    except (OverflowError, ValueError) as exc:
        raise EvidenceValidationError("taken_at 超出可保存时间范围") from exc


def _detect_image(data: bytes, label: str) -> tuple[str, str]:
    if not data:
        raise EvidenceValidationError(f"{label}不能为空")
    if data.startswith(b"\xff\xd8\xff"):
        return ".jpg", "image/jpeg"
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return ".png", "image/png"
    if len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return ".webp", "image/webp"
    raise EvidenceValidationError(f"{label}仅支持 JPEG、PNG 或 WebP 图片（按文件内容识别）")


def _detect_jpeg(data: bytes, label: str) -> tuple[str, str]:
    """v1 单图协议只接受最终成品 JPEG（按魔数识别，不信任客户端扩展名/Content-Type）。"""
    if not data:
        raise EvidenceValidationError(f"{label}不能为空")
    if data.startswith(b"\xff\xd8\xff"):
        return ".jpg", "image/jpeg"
    raise EvidenceValidationError(f"{label}必须为 JPEG 图片（按文件内容识别）")


def _jpeg_dimensions(data: bytes) -> tuple[int | None, int | None]:
    """从 JPEG SOF 标记解析宽高；无法解析返回 (None, None)。"""
    if not data.startswith(b"\xff\xd8\xff"):
        return None, None
    i = 2
    n = len(data)
    sof = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}
    while i + 1 < n:
        if data[i] != 0xFF:
            return None, None
        marker = data[i + 1]
        i += 2
        if marker == 0xD8 or marker == 0xD9 or 0xD0 <= marker <= 0xD7:
            continue
        if i + 2 > n:
            return None, None
        seg_len = int.from_bytes(data[i:i + 2], "big")
        if i + seg_len > n:
            return None, None
        if marker in sof:
            if i + 7 > n:
                return None, None
            height = int.from_bytes(data[i + 3:i + 5], "big")
            width = int.from_bytes(data[i + 5:i + 7], "big")
            return width, height
        i += seg_len
    return None, None


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def ensure_photo_directory(root: Path, relative: Path) -> None:
    """并发首次上传时，逐级创建并校验已存在的目录，再解析文件路径。"""
    parent = root
    if relative.anchor or ".." in relative.parts:
        raise EvidenceValidationError("照片保存路径不合法")
    for part in relative.parts:
        parent = parent / part
        parent.mkdir(exist_ok=True)
        parent = parent.resolve(strict=True)
        if root not in parent.parents:
            raise EvidenceValidationError("照片保存路径不合法")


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


class EvidencePhoto(EvidenceBase):
    __tablename__ = "evidence_photos"

    photo_id: Mapped[str] = mapped_column(String(128), primary_key=True)
    order_no: Mapped[str] = mapped_column(String(128), nullable=False, index=True)
    line_no: Mapped[int | None] = mapped_column(Integer, nullable=True)
    reweigh_version: Mapped[int | None] = mapped_column(Integer, nullable=True)
    category: Mapped[str] = mapped_column(String(20), nullable=False, index=True)
    source: Mapped[str] = mapped_column(String(20), nullable=False)
    taken_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    server_received_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    original_rel_path: Mapped[str] = mapped_column(String(500), nullable=False)
    watermarked_rel_path: Mapped[str] = mapped_column(String(500), nullable=False)
    original_sha256: Mapped[str] = mapped_column(String(64), nullable=False, index=True)
    watermarked_sha256: Mapped[str] = mapped_column(String(64), nullable=False, index=True)
    original_size: Mapped[int] = mapped_column(Integer, nullable=False)
    watermarked_size: Mapped[int] = mapped_column(Integer, nullable=False)
    original_content_type: Mapped[str] = mapped_column(String(50), nullable=False)
    watermarked_content_type: Mapped[str] = mapped_column(String(50), nullable=False)
    uploaded_by: Mapped[str] = mapped_column(String(64), nullable=False)


class EvidencePhotoV1(EvidenceBase):
    """R9 §2 单图协议（v1）记录：一张最终成品 JPEG，元数据可空，旧双图表保持不动。"""

    __tablename__ = "evidence_photos_v1"

    photo_id: Mapped[str] = mapped_column(String(128), primary_key=True)
    client_photo_id: Mapped[str] = mapped_column(String(128), nullable=False, unique=True, index=True)
    order_no: Mapped[str | None] = mapped_column(String(128), nullable=True, index=True)
    draft_id: Mapped[str | None] = mapped_column(String(128), nullable=True, index=True)
    line_no: Mapped[int | None] = mapped_column(Integer, nullable=True)
    client_line_id: Mapped[str | None] = mapped_column(String(128), nullable=True)
    category: Mapped[str | None] = mapped_column(String(32), nullable=True)
    photo_role: Mapped[str] = mapped_column(String(32), nullable=False, index=True)
    source: Mapped[str] = mapped_column(String(20), nullable=False)
    captured_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    imported_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    item_name: Mapped[str | None] = mapped_column(String(128), nullable=True)
    spec: Mapped[str | None] = mapped_column(String(128), nullable=True)
    unit: Mapped[str | None] = mapped_column(String(32), nullable=True)
    portion_label: Mapped[str | None] = mapped_column(String(64), nullable=True)
    reweigh_event_id: Mapped[str | None] = mapped_column(String(128), nullable=True)
    reweigh_version: Mapped[int | None] = mapped_column(Integer, nullable=True)
    photo_sha256: Mapped[str] = mapped_column(String(64), nullable=False, index=True)
    size_bytes: Mapped[int] = mapped_column(Integer, nullable=False)
    width: Mapped[int | None] = mapped_column(Integer, nullable=True)
    height: Mapped[int | None] = mapped_column(Integer, nullable=True)
    watermark_version: Mapped[str] = mapped_column(String(32), nullable=False)
    final_rel_path: Mapped[str] = mapped_column(String(500), nullable=False)
    server_received_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    uploaded_by: Mapped[str] = mapped_column(String(64), nullable=False)


class EvidenceService:
    """受控目录保存原图与水印图；所有入口先做归属/元数据校验由 API 层配合完成。"""

    def __init__(
        self,
        store: Any,
        root_dir: str | os.PathLike[str],
        *,
        reweigh_store: Any | None = None,
        max_file_bytes: int = 10 * 1024 * 1024,
    ) -> None:
        self.store = store
        self.root = Path(root_dir).resolve()
        self.root.mkdir(parents=True, exist_ok=True)
        self.reweigh_store = reweigh_store
        self.max_file_bytes = int(max_file_bytes)
        self._session_factory = sessionmaker(bind=store.engine, expire_on_commit=False)

    def create_tables(self) -> None:
        EvidenceBase.metadata.create_all(self.store.engine)
        with self.store.engine.begin() as conn:
            if "category" not in {col["name"] for col in inspect(conn).get_columns("evidence_photos_v1")}:
                conn.execute(text("ALTER TABLE evidence_photos_v1 ADD COLUMN category VARCHAR(32)"))

    # ---------- 序列化 ----------
    def _to_dict(self, row: EvidencePhoto) -> dict[str, Any]:
        return {
            "photo_id": row.photo_id,
            "order_no": row.order_no,
            "line_no": row.line_no,
            "reweigh_version": row.reweigh_version,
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
            "schema_version": "r9-dual",
        }

    # ---------- R9 §2 v1 单图协议 ----------
    def _v1_line_ref(self, row: EvidencePhotoV1) -> str:
        if row.line_no is not None:
            return f"{row.order_no or row.draft_id}#L{row.line_no}"
        if row.client_line_id:
            return f"{row.order_no or row.draft_id}#C{row.client_line_id}"
        if row.reweigh_event_id:
            return f"{row.order_no or row.draft_id}#E{row.reweigh_event_id}"
        return row.order_no or row.draft_id or ""

    def _v1_to_dict(self, row: EvidencePhotoV1, *, duplicate: bool = False) -> dict[str, Any]:
        line_ref = self._v1_line_ref(row)
        archived_path = self.root / row.final_rel_path
        return {
            "photo_id": row.photo_id,
            "client_photo_id": row.client_photo_id,
            "order_no": row.order_no,
            "draft_id": row.draft_id,
            "line_no": row.line_no,
            "client_line_id": row.client_line_id,
            "line_ref": line_ref,
            "photo_role": row.photo_role,
            "category": row.category or _V1_CATEGORIES[row.photo_role][0],
            "taken_at": _iso(row.captured_at),
            "watermarked_sha256": row.photo_sha256,
            "source": row.source,
            "captured_at": _iso(row.captured_at),
            "imported_at": _iso(row.imported_at) if row.imported_at else None,
            "item_name": row.item_name,
            "spec": row.spec,
            "unit": row.unit,
            "portion_label": row.portion_label,
            "reweigh_event_id": row.reweigh_event_id,
            "reweigh_version": row.reweigh_version,
            "sha256": row.photo_sha256,
            "size_bytes": row.size_bytes,
            "width": row.width,
            "height": row.height,
            "watermark_version": row.watermark_version,
            "archived_path": row.final_rel_path,
            "server_received_at": _iso(row.server_received_at),
            "uploaded_by": row.uploaded_by,
            "schema_version": "r9-single-v1",
            "duplicate": duplicate,
            "final_url": f"/api/v1/orders/{row.order_no or row.draft_id}/photos/{row.photo_id}/final",
            "archived_exists": archived_path.is_file(),
        }

    @staticmethod
    def _validate_scope(
        category: str,
        line_no: int | None,
        reweigh_version: int | None,
        order_detail: dict[str, Any],
        reweigh_store: Any | None,
    ) -> None:
        if category in _ORDER_LEVEL:
            if line_no is not None or reweigh_version is not None:
                raise EvidenceValidationError(
                    f"类别 {category} 属于订单级凭证，不能绑定明细行或复称版本"
                )
            return
        if category not in _LINE_LEVEL:
            raise EvidenceValidationError("category 只能是 receipt、payment、goods、scale、reweigh")
        if not isinstance(line_no, int) or line_no < 1:
            raise EvidenceValidationError(f"类别 {category} 必须提供有效的明细行号 line_no")
        line_numbers: set[int] = set()
        for index, item in enumerate(order_detail.get("items", []), start=1):
            raw_line_no = item.get("line_no")
            if isinstance(raw_line_no, int) and not isinstance(raw_line_no, bool) and raw_line_no >= 1:
                line_numbers.add(raw_line_no)
            else:
                line_numbers.add(index)
        if line_no not in line_numbers:
            raise EvidenceValidationError(f"明细行不存在：第 {line_no} 行")
        if category in {"goods", "scale"}:
            if reweigh_version is not None:
                raise EvidenceValidationError(f"类别 {category} 不能绑定复称版本")
            return
        # reweigh 类别必须绑定真实存在的复称版本
        if not isinstance(reweigh_version, int) or reweigh_version < 1:
            raise EvidenceValidationError("复称照必须提供有效的 reweigh_version")
        if reweigh_store is None:
            raise EvidenceValidationError("服务端未配置复称记录，不能校验复称照版本")
        detail = reweigh_store.get_reweighs(order_detail["order_no"])
        line = next((it for it in detail["items"] if it["line_no"] == line_no), None)
        if line is None:
            raise EvidenceValidationError(f"明细行不存在：第 {line_no} 行")
        versions = {event["version"] for event in line.get("history", [])}
        if reweigh_version not in versions:
            raise EvidenceValidationError(
                f"复称版本不存在：第 {line_no} 行第 {reweigh_version} 版"
            )

    # ---------- R9 §2 v1 归属/范围校验 ----------
    @staticmethod
    def _v1_validate_scope(
        photo_role: str,
        order_no: str | None,
        line_no: int | None,
        reweigh_version: int | None,
        order_detail: dict[str, Any],
        reweigh_store: Any | None,
    ) -> None:
        order_level = {"order_receipt"}
        line_level = {"item_scale", "reweigh"}
        if photo_role in order_level:
            if line_no is not None or reweigh_version is not None:
                raise EvidenceValidationError(
                    "订单级凭证不能绑定明细行或复称版本"
                )
            return
        if photo_role not in line_level | {"supplement"}:
            raise EvidenceValidationError(
                "photo_role 只能是 item_scale、order_receipt、reweigh、supplement"
            )
        if photo_role in line_level:
            if not isinstance(line_no, int) or isinstance(line_no, bool) or line_no < 1:
                raise EvidenceValidationError("明细级凭证必须提供有效的 line_no")
            line_numbers: set[int] = set()
            for index, item in enumerate(order_detail.get("items", []), start=1):
                raw = item.get("line_no")
                if isinstance(raw, int) and not isinstance(raw, bool) and raw >= 1:
                    line_numbers.add(raw)
                else:
                    line_numbers.add(index)
            if line_no not in line_numbers:
                raise EvidenceValidationError(f"明细行不存在：第 {line_no} 行")
        if photo_role == "reweigh":
            if not isinstance(reweigh_version, int) or reweigh_version < 1:
                raise EvidenceValidationError("复称照必须提供有效的 reweigh_version")
            if reweigh_store is None:
                raise EvidenceValidationError("服务端未配置复称记录，不能校验复称照版本")
            detail = reweigh_store.get_reweighs(order_detail["order_no"])
            line = next((it for it in detail["items"] if it["line_no"] == line_no), None)
            if line is None:
                raise EvidenceValidationError(f"明细行不存在：第 {line_no} 行")
            versions = {event["version"] for event in line.get("history", [])}
            if reweigh_version not in versions:
                raise EvidenceValidationError(
                    f"复称版本不存在：第 {line_no} 行第 {reweigh_version} 版"
                )

    @staticmethod
    def _safe_ident(value: str, label: str) -> str:
        if _IDENT_PATTERN.fullmatch(value) is None:
            raise EvidenceValidationError(f"{label} 只能包含英文字母、数字、短横线、下划线")
        return value

    def _core_fields(
        self,
        *,
        order_no: str,
        photo_id: str,
        line_no: int | None,
        reweigh_version: int | None,
        category: str,
        source: str,
        taken_at: datetime,
    ) -> tuple[Any, ...]:
        return (
            order_no,
            line_no,
            reweigh_version,
            category,
            source,
            _as_utc(taken_at),
        )

    def _row_core(self, row: EvidencePhoto) -> tuple[Any, ...]:
        return self._core_fields(
            order_no=row.order_no,
            photo_id=row.photo_id,
            line_no=row.line_no,
            reweigh_version=row.reweigh_version,
            category=row.category,
            source=row.source,
            taken_at=row.taken_at,
        )[0:1] + self._core_fields(
            order_no=row.order_no,
            photo_id=row.photo_id,
            line_no=row.line_no,
            reweigh_version=row.reweigh_version,
            category=row.category,
            source=row.source,
            taken_at=row.taken_at,
        )[1:]

    # ---------- 上传 ----------
    def upload(
        self,
        *,
        order_no: str,
        photo_id: str,
        line_no: int | None,
        reweigh_version: int | None,
        category: str,
        source: str,
        taken_at: str,
        original: bytes,
        watermarked: bytes,
        uploaded_by: str,
    ) -> tuple[dict[str, Any], bool]:
        """上传一张佐证；返回 (记录, 是否新建)。重传同内容返回 False（幂等 200）。"""
        if not isinstance(order_no, str) or _ORDER_NO_PATTERN.fullmatch(order_no) is None:
            raise EvidenceValidationError("order_no 格式不合法")
        if not isinstance(photo_id, str) or _PHOTO_ID_PATTERN.fullmatch(photo_id) is None:
            raise EvidenceValidationError("photo_id 只能包含 1 至 128 位英文字母、数字、短横线、下划线")
        if category not in _CATEGORIES:
            raise EvidenceValidationError("category 只能是 receipt、payment、goods、scale、reweigh")
        if source not in _SOURCES:
            raise EvidenceValidationError("source 只能是 camera 或 gallery")
        if line_no is not None and (not isinstance(line_no, int) or isinstance(line_no, bool)):
            raise EvidenceValidationError("line_no 必须为整数或省略")
        if reweigh_version is not None and (
            not isinstance(reweigh_version, int) or isinstance(reweigh_version, bool)
        ):
            raise EvidenceValidationError("reweigh_version 必须为整数或省略")
        if uploaded_by is None or not isinstance(uploaded_by, str) or not uploaded_by.strip():
            raise EvidenceValidationError("缺少上传人")
        taken_utc = _parse_aware_time(taken_at)

        order_detail = self.store.get_order(order_no)
        if order_detail is None:
            raise EvidenceNotFoundError("采购单不存在")
        self._validate_scope(
            category, line_no, reweigh_version, order_detail, self.reweigh_store
        )

        if not isinstance(original, (bytes, bytearray)) or not isinstance(
            watermarked, (bytes, bytearray)
        ):
            raise EvidenceValidationError("原图和水印图必须同时上传")
        original_bytes = bytes(original)
        watermarked_bytes = bytes(watermarked)
        if len(original_bytes) > self.max_file_bytes or len(watermarked_bytes) > self.max_file_bytes:
            raise EvidenceValidationError(
                f"单张图片不能超过 {self.max_file_bytes} 字节"
            )
        original_ext, original_type = _detect_image(original_bytes, "原图")
        watermarked_ext, watermarked_type = _detect_image(watermarked_bytes, "水印图")
        original_hash = _sha256(original_bytes)
        watermarked_hash = _sha256(watermarked_bytes)
        if original_hash == watermarked_hash:
            raise EvidenceValidationError("水印图不能与原图完全相同，请上传加水印后的副本")

        core = self._core_fields(
            order_no=order_no,
            photo_id=photo_id,
            line_no=line_no,
            reweigh_version=reweigh_version,
            category=category,
            source=source,
            taken_at=taken_utc,
        )

        existing = self._get_row(photo_id)
        if existing is not None:
            same = (
                self._row_core(existing) == core
                and existing.original_sha256 == original_hash
                and existing.watermarked_sha256 == watermarked_hash
                and existing.original_size == len(original_bytes)
                and existing.watermarked_size == len(watermarked_bytes)
                and existing.original_content_type == original_type
                and existing.watermarked_content_type == watermarked_type
            )
            if same:
                return self._to_dict(existing), False
            raise EvidenceConflictError("同一照片编号已存在且内容或元数据不同，拒绝覆盖")

        # 内容重复：跨单明确提示，同单不同编号拒绝重复凭证
        duplicate = self._find_by_hashes(original_hash, watermarked_hash)
        if duplicate is not None:
            if duplicate.order_no != order_no:
                raise CrossOrderDuplicateError(
                    f"跨单重复：相同照片内容已用于采购单 {duplicate.order_no}（照片 {duplicate.photo_id}），拒绝重复使用"
                )
            raise EvidenceConflictError(
                f"同单已存在相同内容照片 {duplicate.photo_id}，请勿重复上传"
            )

        rel_dir = Path("orders") / order_no
        # 并发重传各写独立路径，回滚只清理当前请求自己的文件。
        attempt = uuid.uuid4().hex
        original_rel = (rel_dir / f"{photo_id}_{attempt}_original{original_ext}").as_posix()
        watermarked_rel = (rel_dir / f"{photo_id}_{attempt}_watermarked{watermarked_ext}").as_posix()
        ensure_photo_directory(self.root, rel_dir)
        original_path = (self.root / original_rel).resolve()
        watermarked_path = (self.root / watermarked_rel).resolve()
        if self.root not in original_path.parents or self.root not in watermarked_path.parents:
            raise EvidenceValidationError("照片保存路径不合法")

        received_at = _utcnow()
        wrote_original = False
        wrote_watermarked = False
        try:
            _atomic_write(original_path, original_bytes)
            wrote_original = True
            _atomic_write(watermarked_path, watermarked_bytes)
            wrote_watermarked = True
            row = EvidencePhoto(
                photo_id=photo_id,
                order_no=order_no,
                line_no=line_no,
                reweigh_version=reweigh_version,
                category=category,
                source=source,
                taken_at=taken_utc,
                server_received_at=received_at,
                original_rel_path=original_rel,
                watermarked_rel_path=watermarked_rel,
                original_sha256=original_hash,
                watermarked_sha256=watermarked_hash,
                original_size=len(original_bytes),
                watermarked_size=len(watermarked_bytes),
                original_content_type=original_type,
                watermarked_content_type=watermarked_type,
                uploaded_by=uploaded_by.strip(),
            )
            with self._session_factory() as session:
                session.add(row)
                session.commit()
            return self._to_dict(row), True
        except IntegrityError as exc:
            self._cleanup(original_path, wrote_original, watermarked_path, wrote_watermarked)
            # 并发重传：若同内容记录已落库按幂等处理，否则冲突
            existing = self._get_row(photo_id)
            if existing is not None:
                same = (
                    self._row_core(existing) == core
                    and existing.original_sha256 == original_hash
                    and existing.watermarked_sha256 == watermarked_hash
                )
                if same:
                    return self._to_dict(existing), False
            raise EvidenceConflictError("照片编号或文件内容并发冲突，拒绝覆盖") from exc
        except Exception:
            self._cleanup(original_path, wrote_original, watermarked_path, wrote_watermarked)
            raise

    @staticmethod
    def _cleanup(original: Path, wrote_original: bool, watermarked: Path, wrote_watermarked: bool) -> None:
        if wrote_original:
            try:
                original.unlink()
            except OSError:
                pass
        if wrote_watermarked:
            try:
                watermarked.unlink()
            except OSError:
                pass

    def _get_row(self, photo_id: str) -> EvidencePhoto | None:
        with self._session_factory() as session:
            return session.get(EvidencePhoto, photo_id)

    def _find_by_hashes(self, original_hash: str, watermarked_hash: str) -> EvidencePhoto | None:
        stmt = select(EvidencePhoto).where(
            EvidencePhoto.original_sha256 == original_hash,
            EvidencePhoto.watermarked_sha256 == watermarked_hash,
        )
        with self._session_factory() as session:
            return session.scalars(stmt).first()

    # ---------- R9 §2 v1 上传 ----------
    def _get_v1_row(self, client_photo_id: str) -> EvidencePhotoV1 | None:
        with self._session_factory() as session:
            stmt = select(EvidencePhotoV1).where(
                EvidencePhotoV1.client_photo_id == client_photo_id
            )
            return session.scalars(stmt).first()

    def _find_v1_by_hash(self, photo_hash: str) -> EvidencePhotoV1 | None:
        with self._session_factory() as session:
            stmt = select(EvidencePhotoV1).where(
                EvidencePhotoV1.photo_sha256 == photo_hash
            )
            return session.scalars(stmt).first()

    def upload_v1(
        self,
        *,
        client_photo_id: str,
        order_no: str | None,
        draft_id: str | None,
        line_no: int | None,
        client_line_id: str | None,
        photo_role: str,
        category: str | None = None,
        source: str,
        captured_at: str,
        imported_at: str | None,
        item_name: str | None,
        spec: str | None,
        unit: str | None,
        portion_label: str | None,
        reweigh_event_id: str | None,
        reweigh_version: int | None,
        photo_sha256: str | None,
        width: int | None,
        height: int | None,
        watermark_version: str | None,
        data: bytes,
        uploaded_by: str,
    ) -> tuple[dict[str, Any], bool]:
        """上传一张 v1 成品 JPEG；返回 (记录, 是否重复命中)。

        同 client_photo_id + 同摘要幂等重传返回既有记录 duplicate=True，不新增文件/照片行。
        跨单复用相同字节内容拒绝（409），不能串单。
        """
        if not isinstance(uploaded_by, str) or not uploaded_by.strip():
            raise EvidenceValidationError("缺少上传人")
        if not isinstance(client_photo_id, str) or _CLIENT_PHOTO_ID_PATTERN.fullmatch(
            client_photo_id
        ) is None:
            raise EvidenceValidationError("client_photo_id 只能包含 1 至 128 位英文字母、数字、短横线、下划线")

        order_no = order_no.strip() if isinstance(order_no, str) else None
        draft_id = draft_id.strip() if isinstance(draft_id, str) else None
        if bool(order_no) == bool(draft_id):
            raise EvidenceValidationError("必须提供 order_no 与 draft_id 中的一个，且只能提供一个")
        if order_no:
            self._safe_ident(order_no, "order_no")
        if draft_id:
            self._safe_ident(draft_id, "draft_id")
        if photo_role not in _V1_ROLES:
            raise EvidenceValidationError("photo_role 只能是 item_scale、order_receipt、reweigh、supplement")
        category = category or _V1_CATEGORIES[photo_role][0]
        if category not in _V1_CATEGORIES[photo_role]:
            raise EvidenceValidationError("照片类别与用途不一致")
        if source == "album":
            source = "gallery"
        if source not in _V1_SOURCES:
            raise EvidenceValidationError("source 只能是 camera 或 gallery")
        captured_dt = _parse_aware_time(captured_at)
        imported_dt = _parse_aware_time(imported_at) if imported_at else None

        if not isinstance(data, (bytes, bytearray)):
            raise EvidenceValidationError("photo 不能为空")
        data = bytes(data)
        if not data:
            raise EvidenceValidationError("photo 不能为空")
        if len(data) > self.max_file_bytes:
            raise EvidenceValidationError(f"单张图片不能超过 {self.max_file_bytes} 字节")
        _ext, content_type = _detect_jpeg(data, "photo")
        dec_w, dec_h = _jpeg_dimensions(data)
        if dec_w is None or dec_h is None:
            raise EvidenceValidationError("无法解析 JPEG 尺寸，文件可能已损坏或非有效 JPEG")
        if width is not None and int(width) != dec_w:
            raise EvidenceValidationError("声明宽度与实际解码宽度不一致")
        if height is not None and int(height) != dec_h:
            raise EvidenceValidationError("声明高度与实际解码高度不一致")
        actual_hash = _sha256(data)
        if photo_sha256 and photo_sha256.strip() and photo_sha256.strip() != actual_hash:
            raise EvidenceValidationError("photo_sha256 与文件实际摘要不一致")
        if watermark_version and watermark_version != _WATERMARK_VERSION:
            raise EvidenceValidationError(f"watermark_version 仅支持 {_WATERMARK_VERSION}")

        order_detail: dict[str, Any] | None = None
        if order_no:
            order_detail = self.store.get_order(order_no)
            if order_detail is None:
                raise EvidenceNotFoundError("采购单不存在")
        if order_detail is not None:
            self._v1_validate_scope(
                photo_role, order_no, line_no, reweigh_version, order_detail, self.reweigh_store
            )
        elif photo_role == "reweigh":
            raise EvidenceValidationError("复称照必须绑定已保存采购单")

        def matches(existing: EvidencePhotoV1) -> bool:
            return (
                existing.photo_sha256 == actual_hash
                and existing.order_no == order_no
                and existing.draft_id == draft_id
                and existing.photo_role == photo_role
                and (existing.category or _V1_CATEGORIES[photo_role][0]) == category
                and existing.line_no == line_no
                and existing.reweigh_version == reweigh_version
            )

        existing = self._get_v1_row(client_photo_id)
        if existing is not None:
            if matches(existing):
                return self._v1_to_dict(existing, duplicate=True), True
            raise EvidenceConflictError("同一 client_photo_id 已存在且内容或元数据不同，拒绝覆盖")

        dup = self._find_v1_by_hash(actual_hash)
        if dup is not None:
            dup_owner = dup.order_no or dup.draft_id
            new_owner = order_no or draft_id
            if dup_owner != new_owner:
                raise CrossOrderDuplicateError(
                    f"跨单重复：相同照片内容已用于 {dup_owner}（照片 {dup.photo_id}），拒绝重复使用"
                )
            raise EvidenceConflictError(f"同单已存在相同内容照片 {dup.photo_id}，请勿重复上传")

        bj = captured_dt.astimezone(BEIJING_TZ)
        date_dir = bj.strftime("%Y/%m/%d")
        owner = self._safe_ident(order_no or draft_id, "归属单据")
        if line_no is not None:
            anchor = f"L{line_no}"
        elif client_line_id:
            anchor = f"C{self._safe_ident(client_line_id, "client_line_id")}"
        elif reweigh_event_id:
            anchor = f"E{self._safe_ident(reweigh_event_id, "reweigh_event_id")}"
        else:
            anchor = "order"
        server_photo_id = "P" + uuid.uuid4().hex[:12]
        rel = Path("archive") / date_dir / f"{owner}__{anchor}__{photo_role}__{server_photo_id}.jpg"
        ensure_photo_directory(self.root, rel.parent)
        target = (self.root / rel).resolve()
        if self.root not in target.parents:
            raise EvidenceValidationError("照片保存路径不合法")

        received = _utcnow()
        _atomic_write(target, data)
        row = EvidencePhotoV1(
            photo_id=server_photo_id,
            client_photo_id=client_photo_id,
            order_no=order_no,
            draft_id=draft_id,
            line_no=line_no,
            client_line_id=client_line_id,
            photo_role=photo_role,
            category=category,
            source=source,
            captured_at=captured_dt,
            imported_at=imported_dt,
            item_name=(item_name.strip() or None) if isinstance(item_name, str) else None,
            spec=(spec.strip() or None) if isinstance(spec, str) else None,
            unit=(unit.strip() or None) if isinstance(unit, str) else None,
            portion_label=(portion_label.strip() or None) if isinstance(portion_label, str) else None,
            reweigh_event_id=(reweigh_event_id.strip() or None) if isinstance(reweigh_event_id, str) else None,
            reweigh_version=reweigh_version,
            photo_sha256=actual_hash,
            size_bytes=len(data),
            width=dec_w,
            height=dec_h,
            watermark_version=watermark_version or _WATERMARK_VERSION,
            final_rel_path=rel.as_posix(),
            server_received_at=received,
            uploaded_by=uploaded_by.strip(),
        )
        try:
            with self._session_factory() as session:
                session.add(row)
                session.commit()
        except IntegrityError as exc:
            try:
                target.unlink()
            except OSError:
                pass
            existing = self._get_v1_row(client_photo_id)
            if existing is not None and matches(existing):
                return self._v1_to_dict(existing, duplicate=True), True
            raise EvidenceConflictError("照片编号或文件内容并发冲突，拒绝覆盖") from exc
        return self._v1_to_dict(row, duplicate=False), False

    def get_v1(self, photo_id: str) -> dict[str, Any] | None:
        with self._session_factory() as session:
            row = session.get(EvidencePhotoV1, photo_id)
        return self._v1_to_dict(row) if row else None

    def file_for_v1(self, photo_id: str) -> tuple[Path, str, str] | None:
        row = self._get_v1_row_by_server_id(photo_id)
        if row is None:
            return None
        path = (self.root / row.final_rel_path).resolve()
        if self.root not in path.parents:
            raise EvidenceValidationError("照片保存路径不合法")
        return path, path.name, "image/jpeg"

    def _get_v1_row_by_server_id(self, photo_id: str) -> EvidencePhotoV1 | None:
        with self._session_factory() as session:
            return session.get(EvidencePhotoV1, photo_id)

    def list_v1_for_order(self, order_no: str) -> list[dict[str, Any]]:
        stmt = (
            select(EvidencePhotoV1)
            .where(
                (EvidencePhotoV1.order_no == order_no)
                | (EvidencePhotoV1.draft_id == order_no)
            )
            .order_by(EvidencePhotoV1.server_received_at.asc(), EvidencePhotoV1.photo_id.asc())
        )
        with self._session_factory() as session:
            return [self._v1_to_dict(r) for r in session.scalars(stmt).all()]

    # ---------- 查询 ----------
    def list_photos(self, order_no: str) -> list[dict[str, Any]]:
        stmt = (
            select(EvidencePhoto)
            .where(EvidencePhoto.order_no == order_no)
            .order_by(EvidencePhoto.server_received_at.asc(), EvidencePhoto.photo_id.asc())
        )
        with self._session_factory() as session:
            legacy = [self._to_dict(row) for row in session.scalars(stmt).all()]
        v1 = self.list_v1_for_order(order_no)
        combined = legacy + v1
        combined.sort(key=lambda p: (p["server_received_at"], p["photo_id"]))
        return combined

    def list_photos_for_orders(self, order_nos: Iterable[str]) -> dict[str, list[dict[str, Any]]]:
        """按单号批量取照片元数据，返回 {order_no: [photo_dict, ...]}；排序与 list_photos 一致。"""
        keys = [n.strip() for n in order_nos if isinstance(n, str) and n.strip()]
        if not keys:
            return {}
        stmt = (
            select(EvidencePhoto)
            .where(EvidencePhoto.order_no.in_(keys))
            .order_by(
                EvidencePhoto.order_no.asc(),
                EvidencePhoto.server_received_at.asc(),
                EvidencePhoto.photo_id.asc(),
            )
        )
        grouped: dict[str, list[dict[str, Any]]] = {}
        with self._session_factory() as session:
            rows = session.scalars(stmt).all()
        for row in rows:
            grouped.setdefault(row.order_no, []).append(self._to_dict(row))
        for key in keys:
            grouped.setdefault(key, [])
            grouped[key].extend(self.list_v1_for_order(key))
            grouped[key].sort(key=lambda p: (p["server_received_at"], p["photo_id"]))
        return grouped

    def get_photo(self, photo_id: str) -> dict[str, Any] | None:
        legacy = self._get_row(photo_id)
        if legacy is not None:
            return self._to_dict(legacy)
        return self.get_v1(photo_id)

    def file_for(self, photo_id: str, variant: str) -> tuple[Path, str, str] | None:
        """返回 (绝对路径, 文件名, MIME)；仅允许受控目录内文件。"""
        if variant not in {"original", "watermarked"}:
            raise EvidenceValidationError("variant 只能是 original 或 watermarked")
        row = self._get_row(photo_id)
        if row is None:
            return None
        rel = row.original_rel_path if variant == "original" else row.watermarked_rel_path
        content_type = (
            row.original_content_type if variant == "original" else row.watermarked_content_type
        )
        path = (self.root / rel).resolve()
        if self.root not in path.parents:
            raise EvidenceValidationError("照片保存路径不合法")
        return path, path.name, content_type

    def file_for_final(self, photo_id: str) -> tuple[Path, str, str] | None:
        """v1 成品文件；记录不存在返回 None。"""
        return self.file_for_v1(photo_id)

    def verify_order(self, order_no: str) -> dict[str, Any]:
        """管理员校验接口用：重新计算文件哈希、大小并汇总数量。"""
        photos = self.list_photos(order_no)
        category_counts: dict[str, int] = {}
        items: list[dict[str, Any]] = []
        all_valid = True
        for photo in photos:
            category_counts[photo["category"]] = category_counts.get(photo["category"], 0) + 1
            checks: dict[str, Any] = {}
            if photo.get("schema_version") == _WATERMARK_VERSION:
                variants = {"final": (photo["archived_path"], photo["sha256"], photo["size_bytes"])}
            else:
                row = self._get_row(photo["photo_id"])
                assert row is not None
                variants = {
                    "original": (row.original_rel_path, row.original_sha256, row.original_size),
                    "watermarked": (row.watermarked_rel_path, row.watermarked_sha256, row.watermarked_size),
                }
            for variant, (relative, expected_hash, expected_size) in variants.items():
                path = self.root / relative
                exists = path.is_file()
                size = path.stat().st_size if exists else 0
                digest = _sha256(path.read_bytes()) if exists else None
                checks[variant] = {
                    "exists": exists,
                    "size_ok": exists and size == expected_size,
                    "sha256_ok": exists and digest == expected_hash,
                    "actual_sha256": digest,
                    "actual_size": size,
                }
            valid = all(
                checks[variant]["exists"]
                and checks[variant]["size_ok"]
                and checks[variant]["sha256_ok"]
                for variant in checks
            )
            all_valid = all_valid and valid
            items.append({"photo": photo, "checks": checks, "valid": valid})
        return {
            "order_no": order_no,
            "photo_count": len(photos),
            "category_counts": category_counts,
            "valid": all_valid,
            "photos": items,
        }
