r"""阶段二本机试用服务启动器（仅绑定 127.0.0.1，使用隔离数据目录）。

用法（在项目根执行）：
    .\.venv\Scripts\python.exe stage2_local_server.py --data-dir "%TEMP%\canteen-stage2-trial" --seed-test-users --port 8000

说明：
- 数据库、佐证照片、会话密钥全部落在 --data-dir 指定的隔离临时目录，不接触项目根或正式数据。
- --seed-test-users 仅创建三个明确标注为虚构测试的账号；不创建任何默认账号。
- 服务只监听本机回环地址；安卓模拟器通过 http://10.0.2.2:<port> 访问。
"""

from __future__ import annotations

import argparse
import secrets
import sys
from pathlib import Path

import uvicorn

from purchase_api import create_app
from purchase_auth import AuthService
from purchase_store import PurchaseStore

PROJECT_ROOT = Path(__file__).resolve().parent

TEST_USERS = (
    ("buyer_a", "BuyerA-pass-123", "purchaser", "测试采购员甲"),
    ("buyer_b", "BuyerB-pass-456", "purchaser", "测试采购员乙"),
    ("admin_a", "AdminA-pass-789", "admin", "测试管理员甲"),
)


def _prepare_data_dir(raw: str) -> Path:
    path = Path(raw).expanduser().resolve()
    if path == PROJECT_ROOT:
        raise SystemExit("--data-dir 不能是项目根目录；请使用隔离的临时目录")
    path.mkdir(parents=True, exist_ok=True)
    return path


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="食堂采购阶段二本机试用服务（仅回环）")
    parser.add_argument("--data-dir", required=True, help="隔离数据目录（数据库与佐证照片存放处）")
    parser.add_argument("--port", type=int, default=8000, help="监听端口（默认 8000）")
    parser.add_argument("--seed-test-users", action="store_true", help="创建三个虚构测试账号")
    args = parser.parse_args(argv)
    if not (1 <= args.port <= 65535):
        raise SystemExit("端口须在 1 至 65535 之间")

    data_dir = _prepare_data_dir(args.data_dir)
    db_path = data_dir / "purchase_stage2.sqlite3"
    evidence_dir = data_dir / "evidence"
    evidence_dir.mkdir(parents=True, exist_ok=True)
    secret = secrets.token_urlsafe(32)

    database_url = f"sqlite:///{db_path.as_posix()}"
    store = PurchaseStore(database_url)
    try:
        store.create_tables()
        auth = AuthService(store, secret_key=secret)
        auth.create_tables()
        if args.seed_test_users:
            for username, password, role, display_name in TEST_USERS:
                if auth.get_user(username) is None:
                    auth.create_user(username, password, role, display_name=display_name)
            print("已确保 3 个虚构测试账号存在（仅本次隔离库）：buyer_a / buyer_b / admin_a")
    finally:
        store.close()

    app = create_app(
        database_url,
        require_auth=True,
        evidence_dir=str(evidence_dir),
        session_secret=secret,
    )
    print(f"隔离数据目录：{data_dir}")
    print(f"本机地址：http://127.0.0.1:{args.port}；安卓模拟器：http://10.0.2.2:{args.port}")
    uvicorn.run(app, host="127.0.0.1", port=args.port, log_level="info")
    return 0


if __name__ == "__main__":
    sys.exit(main())