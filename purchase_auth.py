"""账号、会话、操作记录与采购单归属（第二阶段 008）。

- 密码使用 bcrypt（成熟库）哈希，数据库与日志不保存明文口令。
- 会话使用 itsdangerous 签名令牌 + 服务端会话表；退出即撤销会话。
- 所有角色判断由服务端执行：purchaser 仅能写/查自己的单据，admin 只读查询。
- 操作记录只写主体、动作、时间、结果和脱敏说明，不写口令或令牌。
"""

from __future__ import annotations

import json
import re
import secrets
from collections.abc import Iterable
from contextlib import nullcontext
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Any

import bcrypt
from itsdangerous import BadSignature, SignatureExpired, URLSafeTimedSerializer
from sqlalchemy import Boolean, DateTime, ForeignKey, Index, Integer, String, Text, delete, func, inspect, or_, select, text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column, sessionmaker

class AuthBase(DeclarativeBase):
    pass

__all__ = [
    "AuthUser",
    "AuthSession",
    "OperationLog",
    "OrderOwnership",
    "WeeklyConfirmation",
    "AuthContext",
    "AuthError",
    "AuthenticationError",
    "AuthorizationError",
    "AuthConflictError",
    "OwnershipError",
    "AuthService",
]

_USERNAME_PATTERN = re.compile(r"^[A-Za-z0-9_.-]{3,64}$")
_ROLES = ("purchaser", "admin")
_SESSION_SALT = "canteen-purchase-session-v1"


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


class AuthError(Exception):
    """账号/会话异常基类。"""


class AuthenticationError(AuthError):
    """未登录、会话过期或已撤销（HTTP 401）。"""


class AuthorizationError(AuthError):
    """已登录但角色/归属无权执行（HTTP 403）。"""


class AuthConflictError(AuthError):
    """用户名已存在等冲突（HTTP 409）。"""


class OwnershipError(AuthError):
    """采购单归属冲突（HTTP 409）。"""


class AuthUser(AuthBase):
    __tablename__ = "auth_users"

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    username: Mapped[str] = mapped_column(String(64), nullable=False, unique=True)
    display_name: Mapped[str] = mapped_column(String(200), nullable=False)
    role: Mapped[str] = mapped_column(String(20), nullable=False)
    password_hash: Mapped[str] = mapped_column(String(200), nullable=False)
    is_active: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    is_deleted: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False, server_default="0")
    deleted_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    deleted_by: Mapped[str | None] = mapped_column(String(64), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)


class AuthSession(AuthBase):
    __tablename__ = "auth_sessions"

    sid: Mapped[str] = mapped_column(String(80), primary_key=True)
    user_id: Mapped[int] = mapped_column(
        ForeignKey("auth_users.id", ondelete="CASCADE"), nullable=False, index=True
    )
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    revoked_at: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), nullable=True
    )


class OperationLog(AuthBase):
    __tablename__ = "operation_logs"
    __table_args__ = (
        Index("ix_operation_logs_actor_action_created", "actor", "action", "created_at"),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    actor: Mapped[str] = mapped_column(String(64), nullable=False)
    role: Mapped[str] = mapped_column(String(20), nullable=False)
    action: Mapped[str] = mapped_column(String(80), nullable=False)
    target: Mapped[str] = mapped_column(String(200), nullable=False, default="")
    result: Mapped[str] = mapped_column(String(20), nullable=False)
    detail: Mapped[str] = mapped_column(String(500), nullable=False, default="")
    created_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, index=True
    )


class OrderOwnership(AuthBase):
    __tablename__ = "order_ownership"

    order_no: Mapped[str] = mapped_column(String(128), primary_key=True)
    owner_username: Mapped[str] = mapped_column(String(64), nullable=False, index=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)


class WeeklyConfirmation(AuthBase):
    """采购人按北京时间自然周显式确认的追加留痕记录（同一指纹不重复追加）。"""

    __tablename__ = "weekly_confirmations"

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    username: Mapped[str] = mapped_column(String(64), nullable=False, index=True)
    week_start: Mapped[str] = mapped_column(String(10), nullable=False, index=True)
    confirmed_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    data_fingerprint: Mapped[str] = mapped_column(String(64), nullable=False)
    order_count: Mapped[int] = mapped_column(Integer, nullable=False, default=0)
    order_nos_json: Mapped[str] = mapped_column(Text, nullable=False, default="[]")
    confirmation_type: Mapped[str] = mapped_column(
        String(30), nullable=False, default="current_week", server_default="current_week"
    )
    reason: Mapped[str | None] = mapped_column(String(500), nullable=True)


@dataclass(frozen=True)
class AuthContext:
    user_id: int
    username: str
    display_name: str
    role: str

    @property
    def is_admin(self) -> bool:
        return self.role == "admin"

    @property
    def is_purchaser(self) -> bool:
        return self.role == "purchaser"


class AuthService:
    """账号、会话、操作记录与归属服务。"""

    def __init__(
        self,
        store: Any,
        *,
        secret_key: str | None = None,
        session_ttl_seconds: int = 8 * 3600,
    ) -> None:
        if session_ttl_seconds < 1:
            raise ValueError("session_ttl_seconds 必须大于 0")
        self.store = store
        self._session_factory = sessionmaker(bind=store.engine, expire_on_commit=False)
        self.secret_key = secret_key or secrets.token_urlsafe(32)
        self._serializer = URLSafeTimedSerializer(self.secret_key, salt=_SESSION_SALT)
        self.session_ttl_seconds = session_ttl_seconds

    def create_tables(self) -> None:
        AuthBase.metadata.create_all(self.store.engine)
        inspector = inspect(self.store.engine)
        if "operation_logs" in inspector.get_table_names():
            with self.store.engine.begin() as conn:
                conn.execute(text(
                    "CREATE INDEX IF NOT EXISTS ix_operation_logs_actor_action_created "
                    "ON operation_logs (actor, action, created_at)"
                ))
        if "weekly_confirmations" in inspector.get_table_names():
            columns = {col["name"] for col in inspector.get_columns("weekly_confirmations")}
            with self.store.engine.begin() as conn:
                if "confirmation_type" not in columns:
                    conn.execute(text(
                        "ALTER TABLE weekly_confirmations ADD COLUMN confirmation_type "
                        "VARCHAR(30) NOT NULL DEFAULT 'current_week'"
                    ))
                if "reason" not in columns:
                    conn.execute(text(
                        "ALTER TABLE weekly_confirmations ADD COLUMN reason VARCHAR(500)"
                    ))
        if "auth_users" in inspector.get_table_names():
            columns = {col["name"] for col in inspector.get_columns("auth_users")}
            with self.store.engine.begin() as conn:
                if "is_deleted" not in columns:
                    conn.execute(text(
                        "ALTER TABLE auth_users ADD COLUMN is_deleted BOOLEAN NOT NULL DEFAULT 0"
                    ))
                if "deleted_at" not in columns:
                    conn.execute(text(
                        "ALTER TABLE auth_users ADD COLUMN deleted_at DATETIME"
                    ))
                if "deleted_by" not in columns:
                    conn.execute(text(
                        "ALTER TABLE auth_users ADD COLUMN deleted_by VARCHAR(64)"
                    ))

    # ---------- 账号 ----------
    @staticmethod
    def _validate_username(username: str) -> str:
        if not isinstance(username, str) or not _USERNAME_PATTERN.fullmatch(username.strip()):
            raise ValueError("用户名须为 3 至 64 位英文字母、数字、点、短横线或下划线")
        return username.strip()

    @staticmethod
    def _validate_password(password: str) -> str:
        if not isinstance(password, str):
            raise ValueError("密码必须是字符串")
        if len(password) < 8:
            raise ValueError("密码至少 8 个字符")
        if len(password.encode("utf-8")) > 72:
            raise ValueError("密码 UTF-8 字节长度不能超过 72")
        return password

    def create_user(
        self,
        username: str,
        password: str,
        role: str,
        *,
        display_name: str | None = None,
    ) -> dict[str, Any]:
        username = self._validate_username(username)
        password = self._validate_password(password)
        if role not in _ROLES:
            raise ValueError("role 只能是 purchaser 或 admin")
        name = (display_name or username).strip()
        if not name or len(name) > 200:
            raise ValueError("display_name 须为 1 至 200 个字符")
        password_hash = bcrypt.hashpw(
            password.encode("utf-8"), bcrypt.gensalt(rounds=12)
        ).decode("ascii")
        user = AuthUser(
            username=username,
            display_name=name,
            role=role,
            password_hash=password_hash,
            is_active=True,
            created_at=_utcnow(),
        )
        try:
            with self._session_factory() as session:
                session.add(user)
                session.commit()
                session.refresh(user)
                return self._user_dict(user)
        except IntegrityError as exc:
            raise AuthConflictError("用户名已存在") from exc

    @staticmethod
    def _user_dict(user: AuthUser) -> dict[str, Any]:
        return {
            "username": user.username,
            "display_name": user.display_name,
            "role": user.role,
            "is_active": bool(user.is_active),
            "is_deleted": bool(user.is_deleted),
            "deleted_at": _iso(user.deleted_at),
            "created_at": _iso(user.created_at),
        }

    def get_user(self, username: str) -> dict[str, Any] | None:
        with self._session_factory() as session:
            user = session.scalars(
                select(AuthUser).where(AuthUser.username == username.strip())
            ).one_or_none()
            return self._user_dict(user) if user else None

    def list_active_purchasers(self) -> list[dict[str, Any]]:
        with self._session_factory() as session:
            users = session.scalars(
                select(AuthUser)
                .where(AuthUser.role == "purchaser", AuthUser.is_active.is_(True))
                .order_by(AuthUser.username.asc())
            ).all()
            return [self._user_dict(user) for user in users]

    # ---------- R6 账号管理（管理端；服务端授权与最后管理员保护） ----------
    @staticmethod
    def _active_session_count(session: Any, user_id: int) -> int:
        now = _utcnow()
        row = session.execute(
            select(func.count())
            .select_from(AuthSession)
            .where(
                AuthSession.user_id == user_id,
                AuthSession.revoked_at.is_(None),
                AuthSession.expires_at > now,
            )
        ).scalar_one()
        return int(row or 0)

    @staticmethod
    def _owned_order_count(session: Any, username: str) -> int:
        row = session.execute(
            select(func.count())
            .select_from(OrderOwnership)
            .where(OrderOwnership.owner_username == username)
        ).scalar_one()
        return int(row or 0)

    @staticmethod
    def _last_login_at(session: Any, username: str) -> str | None:
        row = session.execute(
            select(OperationLog.created_at)
            .where(OperationLog.actor == username)
            .where(OperationLog.action == "auth.login")
            .where(OperationLog.result == "success")
            .order_by(OperationLog.created_at.desc(), OperationLog.id.desc())
            .limit(1)
        ).first()
        return _iso(row[0]) if row else None

    def _account_dict(
        self,
        session: Any,
        user: AuthUser,
        *,
        include_counts: bool = True,
    ) -> dict[str, Any]:
        data = self._user_dict(user)
        data["last_login_at"] = self._last_login_at(session, user.username)
        if include_counts:
            data["active_session_count"] = self._active_session_count(session, user.id)
            data["owned_order_count"] = self._owned_order_count(session, user.username)
        return data

    def _find_user(self, session: Any, username: str) -> AuthUser:
        user = session.scalars(
            select(AuthUser).where(AuthUser.username == username.strip())
        ).one_or_none()
        if user is None:
            raise AuthenticationError("用户不存在")
        return user

    def active_admin_count(self) -> int:
        with self._session_factory() as session:
            return int(
                session.execute(
                    select(func.count())
                    .select_from(AuthUser)
                    .where(AuthUser.role == "admin", AuthUser.is_active.is_(True))
                ).scalar_one()
                or 0
            )

    def list_users(
        self,
        *,
        role: str | None = None,
        status: str | None = None,
        name_query: str | None = None,
    ) -> list[dict[str, Any]]:
        stmt = select(AuthUser)
        if role in _ROLES:
            stmt = stmt.where(AuthUser.role == role)
        if status == "active":
            stmt = stmt.where(AuthUser.is_active.is_(True))
        elif status == "disabled":
            stmt = stmt.where(AuthUser.is_active.is_(False))
        query = (name_query or "").strip()
        if query:
            like = f"%{query}%"
            stmt = stmt.where(
                or_(AuthUser.display_name.ilike(like), AuthUser.username.ilike(like))
            )
        stmt = stmt.order_by(AuthUser.role.asc(), AuthUser.username.asc())
        with self._session_factory() as session:
            users = session.scalars(stmt).all()
            return [self._account_dict(session, user) for user in users]

    def get_account_detail(self, username: str) -> dict[str, Any] | None:
        with self._session_factory() as session:
            user = session.scalars(
                select(AuthUser).where(AuthUser.username == username.strip())
            ).one_or_none()
            return self._account_dict(session, user) if user else None

    def update_display_name(self, username: str, display_name: str) -> dict[str, Any]:
        name = (display_name or "").strip()
        if not name or len(name) > 200:
            raise ValueError("显示名须为 1 至 200 个字符")
        with self._session_factory() as session:
            user = self._find_user(session, username)
            user.display_name = name
            session.commit()
            return self._account_dict(session, user)

    def set_active(
        self,
        username: str,
        active: bool,
        *,
        actor_username: str | None = None,
    ) -> dict[str, Any]:
        with self._session_factory() as session:
            user = self._find_user(session, username)
            if not active:
                if actor_username and actor_username == user.username:
                    raise AuthConflictError("不能停用当前登录的管理员账号")
                if user.role == "admin":
                    active_admins = [
                        row
                        for row in session.scalars(
                            select(AuthUser).where(
                                AuthUser.role == "admin", AuthUser.is_active.is_(True)
                            )
                        ).all()
                    ]
                    others = [row for row in active_admins if row.id != user.id]
                    if not others:
                        raise AuthConflictError("不能停用最后一个可用管理员")
                now = _utcnow()
                sessions = session.scalars(
                    select(AuthSession).where(
                        AuthSession.user_id == user.id,
                        AuthSession.revoked_at.is_(None),
                    )
                ).all()
                for item in sessions:
                    item.revoked_at = now
            user.is_active = active
            session.commit()
            return self._account_dict(session, user)

    def reset_password(self, username: str, new_password: str) -> dict[str, Any]:
        new_password = self._validate_password(new_password)
        with self._session_factory() as session:
            user = self._find_user(session, username)
            user.password_hash = bcrypt.hashpw(
                new_password.encode("utf-8"), bcrypt.gensalt(rounds=12)
            ).decode("ascii")
            now = _utcnow()
            sessions = session.scalars(
                select(AuthSession).where(
                    AuthSession.user_id == user.id,
                    AuthSession.revoked_at.is_(None),
                )
            ).all()
            for item in sessions:
                item.revoked_at = now
            session.commit()
            return self._account_dict(session, user)

    def revoke_sessions(self, username: str) -> dict[str, Any]:
        with self._session_factory() as session:
            user = self._find_user(session, username)
            now = _utcnow()
            sessions = session.scalars(
                select(AuthSession).where(
                    AuthSession.user_id == user.id,
                    AuthSession.revoked_at.is_(None),
                )
            ).all()
            for item in sessions:
                item.revoked_at = now
            session.commit()
            return self._account_dict(session, user)

    def verify_password(self, username: str, password: str) -> bool:
        """校验账号密码；账号不存在、已停用或已删除返回 False。"""
        if not isinstance(password, str) or not password:
            return False
        with self._session_factory() as session:
            user = session.scalars(
                select(AuthUser).where(AuthUser.username == username.strip())
            ).one_or_none()
            if user is None or not user.is_active or user.is_deleted:
                return False
            try:
                return bcrypt.checkpw(
                    password.encode("utf-8"), user.password_hash.encode("ascii")
                )
            except ValueError:
                return False

    def change_password(
        self,
        username: str,
        new_password: str,
        *,
        old_password: str | None = None,
    ) -> dict[str, Any]:
        """修改密码；目标为本人时必须传入旧密码并校验。成功后撤销该账号全部既有会话。"""
        new_password = self._validate_password(new_password)
        with self._session_factory() as session:
            user = self._find_user(session, username)
            if old_password is not None:
                try:
                    old_ok = bcrypt.checkpw(
                        old_password.encode("utf-8"), user.password_hash.encode("ascii")
                    )
                except ValueError:
                    old_ok = False
                if not old_ok:
                    raise AuthenticationError("旧密码不正确")
            user.password_hash = bcrypt.hashpw(
                new_password.encode("utf-8"), bcrypt.gensalt(rounds=12)
            ).decode("ascii")
            now = _utcnow()
            sessions = session.scalars(
                select(AuthSession).where(
                    AuthSession.user_id == user.id,
                    AuthSession.revoked_at.is_(None),
                )
            ).all()
            for item in sessions:
                item.revoked_at = now
            session.commit()
            return self._account_dict(session, user)

    def soft_delete_user(self, username: str, *, actor_username: str) -> dict[str, Any]:
        """软删除账号：单据、照片、复核记录与操作日志全部保留；展示位标注“账号已删除”。"""
        with self._session_factory() as session:
            user = self._find_user(session, username)
            if user.username == actor_username:
                raise AuthConflictError("不能删除当前登录的管理员账号")
            if user.is_deleted:
                raise AuthConflictError("该账号已删除")
            if user.role == "admin":
                active_admins = [
                    row
                    for row in session.scalars(
                        select(AuthUser).where(
                            AuthUser.role == "admin",
                            AuthUser.is_active.is_(True),
                            AuthUser.is_deleted.is_(False),
                        )
                    ).all()
                ]
                others = [row for row in active_admins if row.id != user.id]
                if not others:
                    raise AuthConflictError("不能删除最后一个可用管理员")
            now = _utcnow()
            sessions = session.scalars(
                select(AuthSession).where(
                    AuthSession.user_id == user.id,
                    AuthSession.revoked_at.is_(None),
                )
            ).all()
            for item in sessions:
                item.revoked_at = now
            user.is_deleted = True
            user.deleted_at = now
            user.deleted_by = actor_username
            session.commit()
            return self._account_dict(session, user)

    # ---------- 操作记录 ----------
    def record_operation(
        self,
        actor: str,
        role: str,
        action: str,
        *,
        target: str = "",
        result: str = "success",
        detail: str = "",
    ) -> None:
        """写一条脱敏操作记录；调用方不得传入口令、令牌或 Cookie。"""
        with self._session_factory() as session:
            session.add(
                OperationLog(
                    actor=(actor or "anonymous")[:64],
                    role=(role or "anonymous")[:20],
                    action=action[:80],
                    target=(target or "")[:200],
                    result=result[:20],
                    detail=(detail or "")[:500],
                    created_at=_utcnow(),
                )
            )
            session.commit()

    def list_operations(
        self,
        *,
        limit: int = 100,
        actor: str | None = None,
        action: str | None = None,
    ) -> list[dict[str, Any]]:
        limit = max(1, min(int(limit), 500))
        stmt = select(OperationLog)
        if actor:
            stmt = stmt.where(OperationLog.actor == actor.strip())
        if action:
            stmt = stmt.where(OperationLog.action == action.strip())
        stmt = stmt.order_by(OperationLog.created_at.desc(), OperationLog.id.desc()).limit(limit)
        with self._session_factory() as session:
            rows = session.scalars(stmt).all()
            return [
                {
                    "id": row.id,
                    "actor": row.actor,
                    "role": row.role,
                    "action": row.action,
                    "target": row.target,
                    "result": row.result,
                    "detail": row.detail,
                    "created_at": _iso(row.created_at),
                }
                for row in rows
            ]

    def last_successful_sync_at(self, username: str | None = None) -> str | None:
        """最近一次成功同步时间（订单、复称或照片成功写入）。"""
        actions = ("order.submit", "reweigh.submit", "photo.upload")
        stmt = select(OperationLog).where(
            OperationLog.result == "success", OperationLog.action.in_(actions)
        )
        if username:
            stmt = stmt.where(OperationLog.actor == username)
        stmt = stmt.order_by(OperationLog.created_at.desc(), OperationLog.id.desc()).limit(1)
        with self._session_factory() as session:
            row = session.scalars(stmt).first()
            return _iso(row.created_at) if row else None

    # ---------- 会话 ----------
    def login(
        self,
        username: str,
        password: str,
        *,
        now: datetime | None = None,
    ) -> dict[str, Any]:
        current = _as_utc(now) if now else _utcnow()
        clean_username = username.strip() if isinstance(username, str) else ""
        with self._session_factory() as session:
            user = session.scalars(
                select(AuthUser).where(AuthUser.username == clean_username)
            ).one_or_none()
            valid = False
            if user is not None and user.is_active and not user.is_deleted and isinstance(password, str):
                try:
                    valid = bcrypt.checkpw(
                        password.encode("utf-8"), user.password_hash.encode("ascii")
                    )
                except ValueError:
                    valid = False
            if not valid:
                self.record_operation(
                    clean_username or "anonymous",
                    user.role if user else "unknown",
                    "auth.login",
                    result="failure",
                    detail="用户名或密码错误",
                )
                raise AuthenticationError("用户名或密码错误")
            # 惰性清理：已过期或已撤销的会话行不再保留，避免会话表单调增长。
            session.execute(
                delete(AuthSession).where(
                    or_(
                        AuthSession.expires_at <= current,
                        AuthSession.revoked_at.is_not(None),
                    )
                )
            )
            sid = secrets.token_urlsafe(24)
            token = self._serializer.dumps({"sid": sid})
            expires_at = current + timedelta(seconds=self.session_ttl_seconds)
            session.add(
                AuthSession(
                    sid=sid,
                    user_id=user.id,
                    created_at=current,
                    expires_at=expires_at,
                    revoked_at=None,
                )
            )
            session.commit()
            user_info = self._user_dict(user)
        self.record_operation(
            user_info["username"], user_info["role"], "auth.login",
            target=user_info["username"], result="success", detail="登录成功",
        )
        return {
            "token": token,
            "token_type": "bearer",
            "expires_at": _iso(expires_at),
            "user": user_info,
        }

    def authenticate_token(self, token: str) -> AuthContext:
        if not isinstance(token, str) or not token.strip():
            raise AuthenticationError("缺少登录令牌，请先登录")
        try:
            payload = self._serializer.loads(
                token.strip(), max_age=self.session_ttl_seconds
            )
        except SignatureExpired as exc:
            raise AuthenticationError("会话已过期，请重新登录") from exc
        except BadSignature as exc:
            raise AuthenticationError("会话令牌无效，请重新登录") from exc
        sid = payload.get("sid") if isinstance(payload, dict) else None
        if not isinstance(sid, str) or not sid:
            raise AuthenticationError("会话令牌无效，请重新登录")
        now = _utcnow()
        with self._session_factory() as session:
            row = session.execute(
                select(AuthSession, AuthUser)
                .join(AuthUser, AuthSession.user_id == AuthUser.id)
                .where(AuthSession.sid == sid)
            ).one_or_none()
            if row is None:
                raise AuthenticationError("会话不存在或已失效，请重新登录")
            auth_session, user = row
            if auth_session.revoked_at is not None:
                raise AuthenticationError("会话已退出或已失效，请重新登录")
            if _as_utc(auth_session.expires_at) <= now:
                raise AuthenticationError("会话已过期，请重新登录")
            if not user.is_active:
                raise AuthenticationError("账号已停用")
            if user.is_deleted:
                raise AuthenticationError("账号已删除")
            return AuthContext(
                user_id=user.id,
                username=user.username,
                display_name=user.display_name,
                role=user.role,
            )

    def logout(self, token: str) -> dict[str, Any]:
        """撤销当前会话；令牌本身不落日志。"""
        ctx = self.authenticate_token(token)
        try:
            payload = self._serializer.loads(token.strip(), max_age=self.session_ttl_seconds)
        except (BadSignature, SignatureExpired):
            payload = {}
        sid = payload.get("sid") if isinstance(payload, dict) else None
        with self._session_factory() as session:
            row = session.get(AuthSession, sid) if sid else None
            if row is not None and row.revoked_at is None:
                row.revoked_at = _utcnow()
                session.commit()
        self.record_operation(
            ctx.username, ctx.role, "auth.logout", target=ctx.username,
            result="success", detail="退出登录并撤销会话",
        )
        return {"ok": True, "message": "已退出登录"}

    # ---------- 采购单归属 ----------
    def claim_order(
        self, order_no: str, owner_username: str, *, transaction: Any = None, allow_new: bool = True
    ) -> None:
        now = _utcnow()
        with (nullcontext(transaction) if transaction is not None else self._session_factory()) as session:
            existing = session.get(OrderOwnership, order_no)
            if existing is not None:
                if existing.owner_username != owner_username:
                    raise OwnershipError("该采购单已归属其他采购人，不能代写")
                return
            if not allow_new:
                raise OwnershipError("历史采购单归属不明，拒绝写入")
            session.add(
                OrderOwnership(
                    order_no=order_no,
                    owner_username=owner_username,
                    created_at=now,
                )
            )
            if transaction is not None:
                return
            try:
                session.commit()
            except IntegrityError as exc:
                raise OwnershipError("采购单归属冲突") from exc

    def get_order_owner(self, order_no: str) -> str | None:
        with self._session_factory() as session:
            row = session.get(OrderOwnership, order_no)
            return row.owner_username if row else None

    def get_order_owners(self, order_nos: Iterable[str]) -> dict[str, str]:
        """按单号批量取归属人，返回 {order_no: owner_username}；未归属不在映射中。"""
        keys = [n.strip() for n in order_nos if isinstance(n, str) and n.strip()]
        if not keys:
            return {}
        with self._session_factory() as session:
            rows = session.scalars(
                select(OrderOwnership).where(OrderOwnership.order_no.in_(keys))
            ).all()
            return {row.order_no: row.owner_username for row in rows}

    def owned_order_numbers(self, username: str) -> set[str]:
        with self._session_factory() as session:
            rows = session.scalars(
                select(OrderOwnership.order_no).where(
                    OrderOwnership.owner_username == username
                )
            ).all()
            return set(rows)

    # ---------- 周确认留痕 ----------
    @staticmethod
    def _weekly_dict(row: WeeklyConfirmation) -> dict[str, Any]:
        try:
            order_nos = json.loads(row.order_nos_json or "[]")
        except (TypeError, ValueError):
            order_nos = []
        return {
            "id": row.id,
            "username": row.username,
            "week_start": row.week_start,
            "confirmed_at": _iso(row.confirmed_at),
            "data_fingerprint": row.data_fingerprint,
            "order_count": row.order_count,
            "order_nos": order_nos,
            "confirmation_type": row.confirmation_type or "current_week",
            "reason": row.reason,
        }

    def latest_weekly_confirmation(
        self, username: str, week_start: str
    ) -> dict[str, Any] | None:
        with self._session_factory() as session:
            row = session.scalars(
                select(WeeklyConfirmation)
                .where(
                    WeeklyConfirmation.username == username,
                    WeeklyConfirmation.week_start == week_start,
                )
                .order_by(WeeklyConfirmation.confirmed_at.desc(), WeeklyConfirmation.id.desc())
                .limit(1)
            ).first()
            return self._weekly_dict(row) if row else None

    def weekly_confirmation_history(
        self, username: str, week_start: str
    ) -> list[dict[str, Any]]:
        with self._session_factory() as session:
            rows = session.scalars(
                select(WeeklyConfirmation)
                .where(
                    WeeklyConfirmation.username == username,
                    WeeklyConfirmation.week_start == week_start,
                )
                .order_by(WeeklyConfirmation.confirmed_at.desc(), WeeklyConfirmation.id.desc())
            ).all()
            return [self._weekly_dict(row) for row in rows]

    def record_weekly_confirmation(
        self,
        username: str,
        week_start: str,
        data_fingerprint: str,
        order_nos: list[str],
        *,
        now: datetime | None = None,
        confirmation_type: str = "current_week",
        reason: str | None = None,
    ) -> tuple[dict[str, Any], bool]:
        """同一用户同一周同一数据指纹重复确认时幂等，不追加重复留痕。"""
        clean_type = (confirmation_type or "current_week").strip()[:30] or "current_week"
        clean_reason = reason.strip()[:500] if isinstance(reason, str) and reason.strip() else None
        with self._session_factory() as session:
            latest = session.scalars(
                select(WeeklyConfirmation)
                .where(
                    WeeklyConfirmation.username == username,
                    WeeklyConfirmation.week_start == week_start,
                )
                .order_by(WeeklyConfirmation.confirmed_at.desc(), WeeklyConfirmation.id.desc())
                .limit(1)
            ).first()
            if latest is not None and latest.data_fingerprint == data_fingerprint:
                return self._weekly_dict(latest), False
            row = WeeklyConfirmation(
                username=username,
                week_start=week_start,
                confirmed_at=_as_utc(now) if now else _utcnow(),
                data_fingerprint=data_fingerprint,
                order_count=len(order_nos),
                order_nos_json=json.dumps(sorted(order_nos), ensure_ascii=False),
                confirmation_type=clean_type,
                reason=clean_reason,
            )
            session.add(row)
            session.commit()
            session.refresh(row)
            return self._weekly_dict(row), True
