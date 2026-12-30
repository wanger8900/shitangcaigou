"""自主优化迭代 R1 后端回归测试：O1 聚合等价性、O3 WAL/外键、O4 会话惰性清理、O5 复合索引、O2 空照片 ZIP 确定性。

全部使用临时 SQLite、临时照片目录与虚构数据，不访问正式数据。
运行：
    python -m unittest -v test_purchase_opt_r1.py
"""

from __future__ import annotations

import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

from sqlalchemy import inspect, select, text
from sqlalchemy.exc import IntegrityError

from purchase_auth import AuthSession, AuthUser, AuthService
from purchase_store import PurchaseOrderItem, PurchaseStore

BEIJING = timezone(timedelta(hours=8))
WORKSPACE = Path(__file__).resolve().parent
BASELINE_DIR = WORKSPACE / "基线"
if not BASELINE_DIR.is_dir():
    # 回拷到项目根后，基线副本仍保存在隔离工作区
    BASELINE_DIR = WORKSPACE / "协作交接" / "自主优化迭代" / "后端优化工作区" / "基线"


def _run_runner(mode: str, db_url: str, evidence_dir: str, out_json: str) -> None:
    runner = WORKSPACE / "_eq_runner.py"
    subprocess.run(
        [
            sys.executable,
            str(runner),
            mode,
            db_url,
            evidence_dir,
            out_json,
        ],
        check=True,
        capture_output=True,
        text=True,
    )


class TestO3SqlitePragma(unittest.TestCase):
    """O3：WAL + 外键约束生效；synchronous 保持 FULL（掉电安全）；孤儿明细被拒绝。"""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.db_path = Path(self._tmp.name) / "o3.db"
        self.store = PurchaseStore(f"sqlite+pysqlite:///{self.db_path.as_posix()}")
        self.store.create_tables()
        self.addCleanup(self.store.close)

    def _pragma(self, name: str) -> str:
        with self.store.engine.connect() as conn:
            return str(conn.execute(text(f"PRAGMA {name}")).scalar_one())

    def test_journal_mode_wal_and_foreign_keys_on(self) -> None:
        self.assertEqual(self._pragma("journal_mode"), "wal")
        self.assertEqual(self._pragma("foreign_keys"), "1")

    def test_synchronous_kept_full(self) -> None:
        # SQLite synchronous 默认 FULL=2；O3 不允许降级为 NORMAL(1) 以保掉电安全。
        self.assertEqual(self._pragma("synchronous"), "2")

    def test_orphan_order_item_rejected(self) -> None:
        with self.store._session_factory() as session:
            session.add(
                PurchaseOrderItem(
                    purchase_order_id=999999,
                    line_no=1,
                    name="虚构",
                    qty="1",
                    unit="斤",
                    price="10",
                    received="1",
                    received_unit="斤",
                )
            )
            with self.assertRaises(IntegrityError):
                session.commit()


class TestO4SessionLazyCleanup(unittest.TestCase):
    """O4：登录路径清理已过期与已撤销会话；有效会话保留。"""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.db_path = Path(self._tmp.name) / "o4.db"
        self.store = PurchaseStore(f"sqlite+pysqlite:///{self.db_path.as_posix()}")
        self.auth = AuthService(self.store, secret_key="o4-secret", session_ttl_seconds=3600)
        self.auth.create_tables()
        self.auth.create_user("o4buyer", "O4-pass-123", "purchaser", display_name="采购O4")
        self.addCleanup(self.store.close)

    def _seed_session(self, sid: str, *, expired: bool = False, revoked: bool = False) -> None:
        now = datetime.now(timezone.utc)
        with self.auth._session_factory() as session:
            user = session.execute(
                select(AuthUser).where(AuthUser.username == "o4buyer")
            ).scalar_one()
            expires = now - timedelta(minutes=1) if expired else now + timedelta(hours=2)
            session.add(
                AuthSession(
                    sid=sid,
                    user_id=user.id,
                    created_at=now,
                    expires_at=expires,
                    revoked_at=now if revoked else None,
                )
            )
            session.commit()

    def _session_count(self) -> int:
        with self.auth._session_factory() as session:
            return len(session.scalars(select(AuthSession)).all())

    def test_expired_and_revoked_cleared_valid_kept(self) -> None:
        self._seed_session("s-expired", expired=True)
        self._seed_session("s-revoked", revoked=True)
        self._seed_session("s-valid")
        self.assertEqual(self._session_count(), 3)

        self.auth.login("o4buyer", "O4-pass-123")

        with self.auth._session_factory() as session:
            remaining = {row.sid for row in session.scalars(select(AuthSession)).all()}
        self.assertNotIn("s-expired", remaining)
        self.assertNotIn("s-revoked", remaining)
        self.assertIn("s-valid", remaining)
        # 登录动作本身会新增一条有效会话。
        self.assertGreaterEqual(self._session_count(), 1)


class TestO5OperationIndex(unittest.TestCase):
    """O5：operation_logs 复合索引 (actor, action, created_at) 存在；查询行为不变。"""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.db_path = Path(self._tmp.name) / "o5.db"
        self.store = PurchaseStore(f"sqlite+pysqlite:///{self.db_path.as_posix()}")
        self.auth = AuthService(self.store, secret_key="o5-secret", session_ttl_seconds=3600)
        self.auth.create_tables()
        self.addCleanup(self.store.close)

    def test_composite_index_present(self) -> None:
        inspector = inspect(self.store.engine)
        indexes = [row["name"] for row in inspector.get_indexes("operation_logs")]
        self.assertIn("ix_operation_logs_actor_action_created", indexes)

    def test_list_operations_filter_behavior(self) -> None:
        self.auth.create_user("o5buyer", "O5-pass-123", "purchaser", display_name="采购O5")
        self.auth.record_operation("o5buyer", "purchaser", "order.submit", target="PO-O5-1")
        self.auth.record_operation("o5buyer", "purchaser", "order.submit", target="PO-O5-2")
        self.auth.record_operation("o5admin", "admin", "review.event", target="PO-O5-1")

        buyer_submit = self.auth.list_operations(actor="o5buyer", action="order.submit")
        self.assertEqual(len(buyer_submit), 2)
        self.assertEqual({row["target"] for row in buyer_submit}, {"PO-O5-1", "PO-O5-2"})
        admin_review = self.auth.list_operations(actor="o5admin", action="review.event")
        self.assertEqual(len(admin_review), 1)


class TestO1ReportEquivalence(unittest.TestCase):
    """O1：同一隔离数据集，基线副本与优化版生成的报告 JSON 完全一致。"""

    def test_build_report_json_identical_baseline_vs_optimized(self) -> None:
        from test_purchase_stage3 import Stage3ApiBase, order_payload, fake_jpeg

        case = Stage3ApiBase(methodName="runTest")
        case.setUp()
        try:
            client = case.client
            # 1) 两张照片、一张复称、两张普通单、一张更正单、一张作废单。
            p1 = order_payload(
                "PO-EQ-001",
                purchaser="采购员甲",
                purchased_at="2026-12-01T09:00:00+08:00",
                items=[
                    {"name": "牛肉", "qty": "20", "unit": "斤", "price": "28"},
                    {"name": "食用油", "qty": "2", "unit": "桶", "price": "85"},
                ],
                paid="730",
            )
            client.post("/api/v1/orders", json=p1, headers=case.headers(case.token_a))
            p2 = order_payload(
                "PO-EQ-002",
                purchaser="采购员乙",
                purchased_at="2026-12-10T09:00:00+08:00",
                items=[{"name": "土豆", "qty": "10", "unit": "斤", "price": "3"}],
                paid="30",
            )
            client.post("/api/v1/orders", json=p2, headers=case.headers(case.token_b))
            p3 = order_payload(
                "PO-EQ-003",
                purchaser="采购员甲",
                purchased_at="2026-12-15T09:00:00+08:00",
                items=[{"name": "白菜", "qty": "5", "unit": "斤", "price": "2"}],
                paid="10",
            )
            client.post("/api/v1/orders", json=p3, headers=case.headers(case.token_a))
            p4 = order_payload(
                "PO-EQ-004",
                purchaser="采购员乙",
                purchased_at="2026-12-20T09:00:00+08:00",
                items=[{"name": "萝卜", "qty": "4", "unit": "斤", "price": "2"}],
                paid="8",
            )
            client.post("/api/v1/orders", json=p4, headers=case.headers(case.token_b))

            # 复称 PO-EQ-001 第 1 行
            client.post(
                "/api/v1/orders/PO-EQ-001/reweighs",
                json={
                    "event_id": "RW-EQ-1",
                    "line_no": 1,
                    "received": "9.5",
                    "received_unit": "公斤",
                    "weighed_at": "2026-12-01T10:00:00+08:00",
                    "expected_version": 0,
                },
                headers=case.headers(case.token_a),
            )
            # 照片：小票 + 付款截图
            for photo_id, category in [("PH-EQ-1", "receipt"), ("PH-EQ-2", "payment")]:
                files = {
                    "original": ("o.jpg", fake_jpeg(photo_id + "-O"), "image/jpeg"),
                    "watermarked": ("w.jpg", fake_jpeg(photo_id + "-W"), "image/jpeg"),
                }
                client.post(
                    "/api/v1/orders/PO-EQ-001/photos",
                    data={"photo_id": photo_id, "category": category, "source": "camera"},
                    files=files,
                    headers=case.headers(case.token_a),
                )
            # 管理员更正 PO-EQ-003 第 1 行数量与单价
            client.post(
                "/api/v1/admin/orders/PO-EQ-003/review-events",
                json={
                    "event_id": "EV-EQ-CORR-1",
                    "action": "admin_correction",
                    "reason": "录单数量有误",
                    "basis": "等价性测试虚构依据",
                    "changes": {"lines": [{"line_no": 1, "qty": "6", "price": "2.5"}]},
                },
                headers=case.headers(case.token_admin),
            )
            # 作废 PO-EQ-004（无后续流水，允许直接作废）
            client.post(
                "/api/v1/admin/orders/PO-EQ-004/review-events",
                json={
                    "event_id": "EV-EQ-VOID-1",
                    "action": "admin_void",
                    "reason": "误以为重复录单",
                    "basis": "等价性测试虚构依据",
                },
                headers=case.headers(case.token_admin),
            )
            # 退款流水 PO-EQ-003
            client.post(
                "/api/v1/admin/orders/PO-EQ-003/finance/entries",
                json={
                    "entry_id": "FIN-EQ-REFUND",
                    "entry_type": "refund",
                    "amount": "2",
                    "entry_date": "2026-12-16",
                    "basis": "等价性测试虚构退款依据",
                },
                headers=case.headers(case.token_admin),
            )

            # 检查点 WAL 并关闭连接，便于复制数据库文件。
            with case.app.state.store.engine.begin() as conn:
                conn.execute(text("PRAGMA wal_checkpoint(TRUNCATE)"))
            case._close()

            tmp = Path(case._tmp.name)
            db_src = tmp / "stage3.db"
            db_a = tmp / "eq_a.db"
            db_b = tmp / "eq_b.db"
            db_a.write_bytes(db_src.read_bytes())
            db_b.write_bytes(db_src.read_bytes())
            evidence_dir = str(tmp / "evidence")

            out_a = tmp / "eq_baseline.json"
            out_b = tmp / "eq_optimized.json"
            _run_runner("baseline", f"sqlite+pysqlite:///{db_a.as_posix()}", evidence_dir, str(out_a))
            _run_runner("optimized", f"sqlite+pysqlite:///{db_b.as_posix()}", evidence_dir, str(out_b))

            baseline = json.loads(out_a.read_text(encoding="utf-8"))
            optimized = json.loads(out_b.read_text(encoding="utf-8"))
            # 报告顶层 generated_at 为运行时刻戳，不属于业务数据，比较时剔除。
            for key in ("generated_at", "generated_at_beijing"):
                baseline.pop(key, None)
                optimized.pop(key, None)

            # R5 有意调整：整周未收按采购人+完整周+全部来源判定；待确认状态改为中文文案；
            # 采购人行新增 scope_message。冻结的 O1 基线早于 R5，以下 R5 改动字段不参与等价比较。
            # E3 有意新增：人×周枚举 weeks、汇总 unreceived_weeks/week_count/week_ranges，
            # 冻结基线不含这些字段，同样不参与 O1 等价比较。
            def _normalize_r5(report: dict) -> None:
                report.pop("anomalies", None)
                summary = report.get("summary", {})
                summary.pop("anomaly_count", None)
                summary.pop("anomaly_counts", None)
                summary.pop("unreceived_purchasers", None)
                summary.pop("unreceived_weeks", None)
                summary.pop("week_count", None)
                summary.pop("week_ranges", None)
                for purchaser in report.get("purchasers", []):
                    purchaser.pop("scope_message", None)
                    purchaser.pop("weeks", None)
                    purchaser["status_label"] = purchaser.get("status")
                for order in report.get("orders", []):
                    for anomaly in order.get("anomalies", []):
                        if anomaly.get("type") == "unconfirmed":
                            anomaly["detail"] = "unconfirmed"

            _normalize_r5(baseline)
            _normalize_r5(optimized)
            self.assertEqual(
                json.dumps(baseline, sort_keys=True, ensure_ascii=False),
                json.dumps(optimized, sort_keys=True, ensure_ascii=False),
            )
            # 抽样确认报告确实包含被覆盖的单据与更正/作废状态。
            nos = {o["order_no"] for o in optimized["orders"]}
            self.assertIn("PO-EQ-001", nos)
            self.assertIn("PO-EQ-003", nos)
            voided = {o["order_no"] for o in optimized["orders"] if o["voided"]}
            self.assertIn("PO-EQ-004", voided)
        finally:
            if not case._closed:
                case._close()


class TestO2EmptyZipDeterminism(unittest.TestCase):
    """O2：封账版空照片 ZIP 重导字节一致；实时版结构稳定（manifest 时刻戳不参与字节比较）。"""

    def test_closed_reexport_bytes_stable(self) -> None:
        from test_purchase_stage3 import Stage3ApiBase, order_payload

        case = Stage3ApiBase(methodName="runTest")
        case.setUp()
        try:
            client = case.client
            p1 = order_payload(
                "PO-O2-1",
                purchased_at="2026-12-02T09:00:00+08:00",
                items=[{"name": "白菜", "qty": "5", "unit": "斤", "price": "2"}],
                paid="10",
            )
            client.post("/api/v1/orders", json=p1, headers=case.headers(case.token_a))

            # 实时版：两次导出可生成不同时刻戳；断言单据与索引条目结构一致即可。
            def export_live() -> tuple[bytes, dict]:
                resp = client.get(
                    "/api/v1/admin/exports/photos.zip?week_start=2026-11-30",
                    headers=case.headers(case.token_admin),
                )
                self.assertEqual(resp.status_code, 200, resp.text)
                import zipfile, io
                with zipfile.ZipFile(io.BytesIO(resp.content)) as zf:
                    manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
                return resp.content, manifest

            _, m1 = export_live()
            _, m2 = export_live()
            self.assertEqual(m1["counts"]["orders"], m2["counts"]["orders"])
            self.assertEqual(m1["counts"]["photos"], m2["counts"]["photos"])

            # 封账后重导：按 closing_id 读取快照，空照片 ZIP 必须字节一致（硬约束）。
            confirm = case.confirm_week(case.token_a, "2026-11-30")
            self.assertEqual(confirm.status_code, 200, confirm.text)
            closed_resp = client.post(
                "/api/v1/admin/weekly-closings",
                json={
                    "week_start": "2026-11-30",
                    "note": "O2 封账确定性",
                    "acknowledge_issues": True,
                    "acknowledge_unreceived": True,
                },
                headers=case.headers(case.token_admin),
            )
            closing_id = closed_resp.json()["closing_id"]
            closed = client.get(
                f"/api/v1/admin/exports/photos.zip?closing_id={closing_id}",
                headers=case.headers(case.token_admin),
            )
            self.assertEqual(closed.status_code, 200, closed.text)
            closed2 = client.get(
                f"/api/v1/admin/exports/photos.zip?closing_id={closing_id}",
                headers=case.headers(case.token_admin),
            )
            self.assertEqual(closed.content, closed2.content)
        finally:
            case._close()


if __name__ == "__main__":
    unittest.main()
