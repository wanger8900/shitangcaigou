"""第三阶段（011～015）后端测试：周核对异常、复核补证、流水、封账版本与导出回读。

全部使用临时 SQLite、临时受控照片目录和虚构数据，不访问正式数据。
"""

from __future__ import annotations

import csv
import hashlib
import io
import json
import sqlite3
import tempfile
import threading
import unittest
import warnings
import zipfile
from contextlib import closing
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal
from pathlib import Path

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from fastapi.testclient import TestClient
from openpyxl import load_workbook
from sqlalchemy import text

from purchase_api import create_app
from purchase_export import EXCEL_SHEETS


BEIJING_TZ = timezone(timedelta(hours=8))


def now_beijing() -> datetime:
    return datetime.now(BEIJING_TZ)


def current_week_start() -> str:
    today = now_beijing().date()
    return (today - timedelta(days=today.weekday())).isoformat()


def order_payload(order_no: str = "PO-STAGE3-001", **overrides):
    data = {
        "order_no": order_no,
        "purchaser": "张三",
        "source": "虚构城东老李牛肉摊",
        "merchant": "虚构城东老李牛肉摊",
        "difference_reason": "商家抹零少付2元",
        "purchased_at": "2026-12-26T10:00:00+08:00",
        "payment_method": "个人垫付",
        "receipt_status": "待补",
        "items": [
            {"name": "牛肉", "qty": "20", "unit": "斤", "price": "28"},
            {"name": "食用油", "qty": "2", "unit": "桶", "price": "85"},
        ],
        "paid": "728",
        "refund": "0",
        "reimbursed": "0",
    }
    data.update(overrides)
    return data


def fake_jpeg(tag: str) -> bytes:
    return b"\xff\xd8\xff\xe0" + tag.encode("utf-8") * 7 + b"\xff\xd9"


def safe_purchased_at() -> str:
    """钳制到昨天 08:00（北京时间），凌晨/周一凌晨运行夹具也不会落在未来。"""
    day = (now_beijing() - timedelta(days=1)).date()
    return f"{day.isoformat()}T08:00:00+08:00"


class Stage3ApiBase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        root = Path(self._tmp.name)
        self.db_path = root / "stage3.db"
        self.db_url = f"sqlite+pysqlite:///{self.db_path.as_posix()}"
        self.evidence_dir = root / "evidence"
        self.stage3_dir = root / "stage3_data"
        self.app = create_app(
            self.db_url,
            require_auth=True,
            evidence_dir=str(self.evidence_dir),
            session_secret="stage3-test-secret",
            session_ttl_seconds=8 * 3600,
            max_upload_bytes=1024 * 1024,
        )
        self._cm = TestClient(self.app)
        self.client = self._cm.__enter__()
        self._closed = False
        self.addCleanup(self._close)
        auth = self.app.state.auth_service
        auth.create_user("buyer_a", "BuyerA-pass-123", "purchaser", display_name="采购员甲")
        auth.create_user("buyer_b", "BuyerB-pass-456", "purchaser", display_name="采购员乙")
        auth.create_user("admin_a", "AdminA-pass-789", "admin", display_name="管理员甲")
        self.token_a = self.login("buyer_a", "BuyerA-pass-123")["token"]
        self.token_b = self.login("buyer_b", "BuyerB-pass-456")["token"]
        self.token_admin = self.login("admin_a", "AdminA-pass-789")["token"]

    def _close(self):
        if not self._closed:
            self._cm.__exit__(None, None, None)
            self._closed = True

    def login(self, username: str, password: str) -> dict:
        resp = self.client.post(
            "/api/v1/auth/login", json={"username": username, "password": password}
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    @staticmethod
    def headers(token: str) -> dict[str, str]:
        return {"Authorization": f"Bearer {token}"}

    def submit(self, token: str, payload: dict) -> dict:
        resp = self.client.post("/api/v1/orders", json=payload, headers=self.headers(token))
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    def reweigh(
        self,
        token: str,
        order_no: str,
        event_id: str,
        line_no: int,
        received: str,
        unit: str,
        version: int,
        reason: str | None = None,
        weighed_at: str | None = None,
    ) -> dict:
        body = {
            "event_id": event_id,
            "line_no": line_no,
            "received": received,
            "received_unit": unit,
            "weighed_at": weighed_at or f"{now_beijing().date().isoformat()}T11:00:00+08:00",
            "expected_version": version,
        }
        if reason:
            body["reason"] = reason
        resp = self.client.post(
            f"/api/v1/orders/{order_no}/reweighs", json=body, headers=self.headers(token)
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    def upload(
        self,
        token: str,
        order_no: str,
        photo_id: str,
        category: str,
        *,
        source: str = "camera",
        taken_at: str | None = None,
        line_no: int | None = None,
        version: int | None = None,
    ) -> dict:
        data = {
            "photo_id": photo_id,
            "category": category,
            "source": source,
            "taken_at": taken_at
            or datetime.now(BEIJING_TZ).replace(microsecond=0).isoformat(),
        }
        if line_no is not None:
            data["line_no"] = str(line_no)
        if version is not None:
            data["reweigh_version"] = str(version)
        files = {
            "original": ("original.jpg", fake_jpeg(photo_id + "-O"), "image/jpeg"),
            "watermarked": ("watermarked.jpg", fake_jpeg(photo_id + "-W"), "image/jpeg"),
        }
        resp = self.client.post(
            f"/api/v1/orders/{order_no}/photos",
            data=data,
            files=files,
            headers=self.headers(token),
        )
        self.assertEqual(resp.status_code, 201, resp.text)
        return resp.json()

    def upload_full_evidence(
        self,
        token: str,
        order_no: str,
        *,
        line_versions: dict[int, int] | None = None,
        prefix: str | None = None,
        source: str = "camera",
    ) -> None:
        prefix = prefix or order_no
        taken = datetime.now(BEIJING_TZ).replace(microsecond=0).isoformat()
        self.upload(token, order_no, f"{prefix}-RCPT", "receipt", source="gallery", taken_at=taken)
        self.upload(token, order_no, f"{prefix}-PAY", "payment", source="gallery", taken_at=taken)
        line_versions = line_versions or {1: 1, 2: 1}
        detail = self.client.get(
            f"/api/v1/orders/{order_no}", headers=self.headers(token)
        ).json()
        for line_no, item in enumerate(detail["items"], start=1):
            self.upload(
                token,
                order_no,
                f"{prefix}-GOODS-{line_no}",
                "goods",
                line_no=line_no,
                taken_at=taken,
            )
            version = line_versions.get(line_no)
            if version:
                self.upload(
                    token,
                    order_no,
                    f"{prefix}-RW-{line_no}-V{version}",
                    "reweigh",
                    line_no=line_no,
                    version=version,
                    taken_at=taken,
                )

    def admin_post(self, path: str, body: dict):
        return self.client.post(path, json=body, headers=self.headers(self.token_admin))

    def confirm_week(self, token: str, week_start: str, reason: str | None = None):
        body = {"week_start": week_start}
        if reason is not None:
            body["reason"] = reason
        status = self.client.get(
            "/api/v1/weekly-confirmations/status",
            params={"week_start": week_start} if week_start else {},
            headers=self.headers(token),
        )
        if status.status_code == 200:
            body["expected_fingerprint"] = status.json()["current_data_fingerprint"]
        return self.client.post(
            "/api/v1/weekly-confirmations", json=body, headers=self.headers(token)
        )

    def set_server_received_at(self, order_no: str, when: datetime) -> None:
        with self.app.state.store.engine.begin() as conn:
            conn.execute(
                text("UPDATE purchase_orders SET server_received_at = :ts WHERE order_no = :no"),
                {
                    "ts": when.astimezone(timezone.utc).replace(tzinfo=None),
                    "no": order_no,
                },
            )


class ReviewWorkflowTests(Stage3ApiBase):
    def test_review_return_response_accept_rereview_correction_void_and_permissions(self):
        today = now_beijing().date().isoformat()
        payload = order_payload(
            "PO-REVIEW-001",
            purchased_at=safe_purchased_at(),
        )
        self.submit(self.token_a, payload)
        self.reweigh(self.token_a, "PO-REVIEW-001", "RW-R-1", 1, "10", "公斤", 0)
        self.upload_full_evidence(
            self.token_a, "PO-REVIEW-001", line_versions={1: 1}, prefix="RV1"
        )

        # 初始为采购人自报，不是管理员核对
        state = self.client.get(
            "/api/v1/orders/PO-REVIEW-001/review", headers=self.headers(self.token_admin)
        ).json()
        self.assertEqual(state["status"], "pending_review")
        self.assertTrue(state["self_reported_only"])
        self.assertEqual(state["review_method"], "self_report")

        # 采购人不能调用管理员复核接口
        forbidden = self.client.post(
            "/api/v1/admin/orders/PO-REVIEW-001/review-events",
            json={"event_id": "EV-FORBID", "action": "admin_accept", "review_method": "document_check", "basis": "自批"},
            headers=self.headers(self.token_a),
        )
        self.assertEqual(forbidden.status_code, 403)

        # 管理员退回补证：版本/人员/原因/时间留痕
        ret = self.admin_post(
            "/api/v1/admin/orders/PO-REVIEW-001/review-events",
            {
                "event_id": "EV-RETURN-1",
                "action": "return_for_supplement",
                "note": "请补充第2行油桶复称照并说明金额差额",
                "reason": "资料不完整",
                "basis": "012 退回补证",
            },
        )
        self.assertEqual(ret.status_code, 200, ret.text)
        body = ret.json()
        self.assertTrue(body["created"])
        self.assertEqual(body["status"], "returned")
        self.assertEqual(body["event"]["version"], 1)
        self.assertEqual(body["event"]["actor"], "admin_a")
        self.assertEqual(body["event"]["basis"], "012 退回补证")
        self.assertIsNotNone(body["event"]["created_at"])

        # 同 event_id 同内容幂等，不追加版本
        replay = self.admin_post(
            "/api/v1/admin/orders/PO-REVIEW-001/review-events",
            {
                "event_id": "EV-RETURN-1",
                "action": "return_for_supplement",
                "note": "请补充第2行油桶复称照并说明金额差额",
                "reason": "资料不完整",
                "basis": "012 退回补证",
            },
        )
        self.assertEqual(replay.status_code, 200)
        self.assertFalse(replay.json()["created"])
        self.assertEqual(len(replay.json()["review_history"]), 1)

        # 同 event_id 不同内容冲突
        clash = self.admin_post(
            "/api/v1/admin/orders/PO-REVIEW-001/review-events",
            {"event_id": "EV-RETURN-1", "action": "return_for_supplement", "note": "改动"},
        )
        self.assertEqual(clash.status_code, 409)

        # 采购人 B 不能回应 A 的单；采购人 A 可查看任务并回应
        tasks_a = self.client.get(
            "/api/v1/purchaser/review-tasks", headers=self.headers(self.token_a)
        )
        self.assertEqual(tasks_a.status_code, 200)
        self.assertEqual(tasks_a.json()["tasks"][0]["order_no"], "PO-REVIEW-001")
        self.assertTrue(tasks_a.json()["tasks"][0]["can_respond"])
        self.assertIn("请补充第2行油桶复称照", tasks_a.json()["tasks"][0]["latest_note"])
        forbidden_b = self.client.post(
            "/api/v1/orders/PO-REVIEW-001/review-events",
            json={"event_id": "EV-B-RESP", "action": "purchaser_response", "note": "越权"},
            headers=self.headers(self.token_b),
        )
        self.assertEqual(forbidden_b.status_code, 403)
        # 采购人不能提交管理员动作
        bad_action = self.client.post(
            "/api/v1/orders/PO-REVIEW-001/review-events",
            json={"event_id": "EV-BAD", "action": "admin_accept", "review_method": "onsite_check", "basis": "x", "note": "x"},
            headers=self.headers(self.token_a),
        )
        self.assertEqual(bad_action.status_code, 422)

        # 补件：第2行复称并补第2行复称照
        self.reweigh(self.token_a, "PO-REVIEW-001", "RW-R-2", 2, "2", "桶", 0)
        self.upload(
            self.token_a,
            "PO-REVIEW-001",
            "RV1-RW-2-V1",
            "reweigh",
            line_no=2,
            version=1,
        )
        response = self.client.post(
            "/api/v1/orders/PO-REVIEW-001/review-events",
            json={
                "event_id": "EV-RESP-1",
                "action": "purchaser_response",
                "note": "已补第2行复称照；差额为商家抹零 2 元",
            },
            headers=self.headers(self.token_a),
        )
        self.assertEqual(response.status_code, 200, response.text)
        self.assertEqual(response.json()["status"], "responded")
        self.assertEqual(response.json()["event"]["version"], 2)
        self.assertEqual(response.json()["event"]["role"], "purchaser")
        self.assertEqual(response.json()["review_method"], "self_report")

        # 管理员资料核对通过后为 reviewed，并明确方式
        accept = self.admin_post(
            "/api/v1/admin/orders/PO-REVIEW-001/review-events",
            {
                "event_id": "EV-ACCEPT-1",
                "action": "admin_accept",
                "review_method": "document_check",
                "note": "补件齐全，金额差额有说明",
                "basis": "012 资料核对",
            },
        )
        self.assertEqual(accept.status_code, 200, accept.text)
        self.assertEqual(accept.json()["status"], "reviewed")
        self.assertEqual(accept.json()["review_method"], "document_check")
        self.assertEqual(accept.json()["latest_event"]["version"], 3)
        old_fp = accept.json()["content_fingerprint"]

        # 已核对内容变化：新增照片后自动变为需重新核对
        self.upload(
            self.token_a,
            "PO-REVIEW-001",
            "RV1-GOODS-EXTRA",
            "goods",
            line_no=2,
        )
        after_change = self.client.get(
            "/api/v1/orders/PO-REVIEW-001/review", headers=self.headers(self.token_admin)
        ).json()
        self.assertEqual(after_change["status"], "needs_rereview")
        self.assertTrue(after_change["content_changed_since_review"])
        self.assertNotEqual(after_change["content_fingerprint"], old_fp)

        # 本人现场抽查通过
        onsite = self.admin_post(
            "/api/v1/admin/orders/PO-REVIEW-001/review-events",
            {
                "event_id": "EV-ONSITE-1",
                "action": "admin_accept",
                "review_method": "onsite_check",
                "basis": "012 本人现场抽查",
            },
        )
        self.assertEqual(onsite.status_code, 200, onsite.text)
        self.assertEqual(onsite.json()["status"], "reviewed")
        self.assertEqual(onsite.json()["review_method"], "onsite_check")
        self.assertEqual(onsite.json()["latest_event"]["version"], 4)

        # 采购信息更正：只追加说明字段，原件金额/商户保持
        correction = self.admin_post(
            "/api/v1/admin/orders/PO-REVIEW-001/review-events",
            {
                "event_id": "EV-CORR-1",
                "action": "admin_correction",
                "reason": "补记实际收款商户",
                "basis": "012 更正留痕",
                "changes": {"merchant": "虚构城东老李牛肉摊（更正名）", "difference_reason": "抹零 2 元"},
            },
        )
        self.assertEqual(correction.status_code, 200, correction.text)
        self.assertEqual(correction.json()["status"], "needs_rereview")
        self.assertEqual(correction.json()["event"]["version"], 5)
        original = self.client.get(
            "/api/v1/orders/PO-REVIEW-001", headers=self.headers(self.token_admin)
        ).json()
        self.assertEqual(original["merchant"], "虚构城东老李牛肉摊")
        detail = self.client.get(
            "/api/v1/admin/orders/PO-REVIEW-001/detail", headers=self.headers(self.token_admin)
        ).json()
        self.assertEqual(detail["effective_order"]["merchant"], "虚构城东老李牛肉摊（更正名）")
        self.assertEqual(detail["order_detail"]["merchant"], "虚构城东老李牛肉摊")
        # 不允许覆盖原始金额/数量
        bad_corr = self.admin_post(
            "/api/v1/admin/orders/PO-REVIEW-001/review-events",
            {
                "event_id": "EV-CORR-BAD",
                "action": "admin_correction",
                "reason": "x",
                "basis": "y",
                "changes": {"paid": "1"},
            },
        )
        self.assertEqual(bad_corr.status_code, 422)

        # 作废只追加，原件保留；作废后不能再复核或记流水
        void = self.admin_post(
            "/api/v1/admin/orders/PO-REVIEW-001/review-events",
            {
                "event_id": "EV-VOID-1",
                "action": "admin_void",
                "reason": "重复录单",
                "basis": "012 作废留痕",
            },
        )
        self.assertEqual(void.status_code, 200, void.text)
        self.assertTrue(void.json()["voided"])
        self.assertEqual(void.json()["event"]["version"], 6)
        original_after = self.client.get(
            "/api/v1/orders/PO-REVIEW-001", headers=self.headers(self.token_admin)
        )
        self.assertEqual(original_after.status_code, 200)
        self.assertEqual(original_after.json()["paid"], "728.00")
        no_accept = self.admin_post(
            "/api/v1/admin/orders/PO-REVIEW-001/review-events",
            {
                "event_id": "EV-ACCEPT-AFTER-VOID",
                "action": "admin_accept",
                "review_method": "document_check",
                "basis": "x",
            },
        )
        self.assertEqual(no_accept.status_code, 409)
        no_fin = self.admin_post(
            "/api/v1/admin/orders/PO-REVIEW-001/finance/entries",
            {
                "entry_id": "FIN-VOID-1",
                "entry_type": "reimbursement",
                "amount": "1.00",
                "entry_date": today,
                "basis": "作废后不应入账",
            },
        )
        self.assertEqual(no_fin.status_code, 409)

    def test_review_validation_and_unknown_order(self):
        self.assertEqual(
            self.admin_post(
                "/api/v1/admin/orders/PO-NOT-EXIST/review-events",
                {"event_id": "E1", "action": "return_for_supplement", "note": "x"},
            ).status_code,
            404,
        )
        payload = order_payload("PO-VALID-001", purchased_at=safe_purchased_at())
        self.submit(self.token_a, payload)
        # 管理员不能以采购人自报方式通过
        bad = self.admin_post(
            "/api/v1/admin/orders/PO-VALID-001/review-events",
            {"event_id": "E2", "action": "admin_accept", "review_method": "self_report", "basis": "x"},
        )
        self.assertEqual(bad.status_code, 422)
        missing_basis = self.admin_post(
            "/api/v1/admin/orders/PO-VALID-001/review-events",
            {"event_id": "E3", "action": "admin_accept", "review_method": "document_check"},
        )
        self.assertEqual(missing_basis.status_code, 422)
        no_note = self.admin_post(
            "/api/v1/admin/orders/PO-VALID-001/review-events",
            {"event_id": "E4", "action": "return_for_supplement"},
        )
        self.assertEqual(no_note.status_code, 422)
        admin_cannot_response = self.client.post(
            "/api/v1/orders/PO-VALID-001/review-events",
            json={"event_id": "E5", "action": "purchaser_response", "note": "admin"},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(admin_cannot_response.status_code, 403)


class FinanceAndCaseTests(Stage3ApiBase):
    def test_ledger_exact_partial_refund_reimbursement_duplicate_over_and_permissions(self):
        today = now_beijing().date().isoformat()
        payload = order_payload(
            "PO-FIN-001",
            purchased_at=safe_purchased_at(),
            paid="728",
            refund="0",
            reimbursed="0",
        )
        self.submit(self.token_a, payload)
        # 复称差异不改变实付/垫付
        self.reweigh(self.token_a, "PO-FIN-001", "RW-F-1", 1, "9.5", "公斤", 0)

        fin = self.client.get(
            "/api/v1/admin/orders/PO-FIN-001/finance", headers=self.headers(self.token_admin)
        )
        self.assertEqual(fin.status_code, 200, fin.text)
        body = fin.json()
        self.assertEqual(body["paid"], "728.00")
        self.assertEqual(body["total_refund"], "0.00")
        self.assertEqual(body["reimbursed"], "0.00")
        self.assertEqual(body["unreimbursed"], "728.00")
        self.assertFalse(body["reweigh_affects_payment"])

        # 采购人不能确认报销/登记流水/查看管理员财务接口
        purchaser_entry = self.client.post(
            "/api/v1/admin/orders/PO-FIN-001/finance/entries",
            json={
                "entry_id": "FIN-A-FORBID",
                "entry_type": "reimbursement",
                "amount": "500.00",
                "entry_date": today,
                "basis": "自批",
            },
            headers=self.headers(self.token_a),
        )
        self.assertEqual(purchaser_entry.status_code, 403)
        self.assertEqual(
            self.client.get(
                "/api/v1/admin/orders/PO-FIN-001/finance", headers=self.headers(self.token_a)
            ).status_code,
            403,
        )
        # 采购人只读查看自己的余额（不改变任何账）
        readonly = self.client.get(
            "/api/v1/orders/PO-FIN-001/finance", headers=self.headers(self.token_a)
        )
        self.assertEqual(readonly.status_code, 200)
        self.assertEqual(readonly.json()["unreimbursed"], "728.00")

        # 后续退款 28（原单 refund 为 0，区分原单退款与后续流水）
        refund = self.admin_post(
            "/api/v1/admin/orders/PO-FIN-001/finance/entries",
            {
                "entry_id": "FIN-REFUND-1",
                "entry_type": "refund",
                "amount": "28.00",
                "entry_date": today,
                "basis": "事后退回短少/抹零部分",
                "note": "虚构测试退款",
            },
        )
        self.assertEqual(refund.status_code, 200, refund.text)
        data = refund.json()
        self.assertTrue(data["created"])
        self.assertEqual(data["order_refund"], "0.00")
        self.assertEqual(data["subsequent_refund"], "28.00")
        self.assertEqual(data["total_refund"], "28.00")
        self.assertEqual(data["unreimbursed"], "700.00")
        self.assertFalse(data["reweigh_affects_payment"])

        # 幂等重试不重复入账
        replay = self.admin_post(
            "/api/v1/admin/orders/PO-FIN-001/finance/entries",
            {
                "entry_id": "FIN-REFUND-1",
                "entry_type": "refund",
                "amount": "28.00",
                "entry_date": today,
                "basis": "事后退回短少/抹零部分",
                "note": "虚构测试退款",
            },
        )
        self.assertEqual(replay.status_code, 200)
        self.assertFalse(replay.json()["created"])
        self.assertEqual(replay.json()["total_refund"], "28.00")
        # 同编号不同内容冲突
        clash = self.admin_post(
            "/api/v1/admin/orders/PO-FIN-001/finance/entries",
            {
                "entry_id": "FIN-REFUND-1",
                "entry_type": "refund",
                "amount": "29.00",
                "entry_date": today,
                "basis": "修改金额",
            },
        )
        self.assertEqual(clash.status_code, 409)

        # 部分报销 500
        reimb = self.admin_post(
            "/api/v1/admin/orders/PO-FIN-001/finance/entries",
            {
                "entry_id": "FIN-REIMB-500",
                "entry_type": "reimbursement",
                "amount": "500",
                "entry_date": today,
                "basis": "2026-12 第1批报销",
            },
        )
        self.assertEqual(reimb.status_code, 200, reimb.text)
        self.assertEqual(reimb.json()["reimbursed"], "500.00")
        self.assertEqual(reimb.json()["unreimbursed"], "200.00")
        # 超额报销被拒绝，余额不变
        over = self.admin_post(
            "/api/v1/admin/orders/PO-FIN-001/finance/entries",
            {
                "entry_id": "FIN-REIMB-OVER",
                "entry_type": "reimbursement",
                "amount": "200.01",
                "entry_date": today,
                "basis": "超额测试",
            },
        )
        self.assertEqual(over.status_code, 422)
        self.assertIn("超过可报销余额", over.json()["detail"])
        # 金额最多两位小数
        bad_precision = self.admin_post(
            "/api/v1/admin/orders/PO-FIN-001/finance/entries",
            {
                "entry_id": "FIN-BAD-PREC",
                "entry_type": "reimbursement",
                "amount": "1.001",
                "entry_date": today,
                "basis": "x",
            },
        )
        self.assertEqual(bad_precision.status_code, 422)
        # 退款也不能超额
        over_refund = self.admin_post(
            "/api/v1/admin/orders/PO-FIN-001/finance/entries",
            {
                "entry_id": "FIN-REFUND-OVER",
                "entry_type": "refund",
                "amount": "701.00",
                "entry_date": today,
                "basis": "退款超额",
            },
        )
        self.assertEqual(over_refund.status_code, 422)

        # 跨周结清余 200
        settle = self.admin_post(
            "/api/v1/admin/orders/PO-FIN-001/finance/entries",
            {
                "entry_id": "FIN-REIMB-200-W2",
                "entry_type": "reimbursement",
                "amount": "200.00",
                "entry_date": (now_beijing().date() + timedelta(days=7)).isoformat(),
                "basis": "跨周结清余款",
            },
        )
        self.assertEqual(settle.status_code, 200, settle.text)
        self.assertEqual(settle.json()["reimbursed"], "700.00")
        self.assertEqual(settle.json()["unreimbursed"], "0.00")
        self.assertTrue(settle.json()["settled"])
        # 已结清后再报销 0.01 也拒绝
        over_after = self.admin_post(
            "/api/v1/admin/orders/PO-FIN-001/finance/entries",
            {
                "entry_id": "FIN-REIMB-OVER-2",
                "entry_type": "reimbursement",
                "amount": "0.01",
                "entry_date": today,
                "basis": "已结清",
            },
        )
        self.assertEqual(over_after.status_code, 422)
        # 流水含垫付和后续流水，无重复
        final = self.client.get(
            "/api/v1/admin/orders/PO-FIN-001/finance", headers=self.headers(self.token_admin)
        ).json()
        ids = [e["entry_id"] for e in final["entries"]]
        self.assertEqual(len(ids), len(set(ids)))
        self.assertEqual(final["entry_count"], 4)  # 垫付 + 退款 + 报销500 + 报销200（原单退款为0不产生）
        self.assertEqual(
            sum(1 for e in final["entries"] if e["entry_type"] == "advance"), 1
        )

    def test_original_refund_and_subsequent_refund_are_distinguished(self):
        today = now_beijing().date().isoformat()
        self.submit(
            self.token_a,
            order_payload(
                "PO-FIN-ORIG",
                purchased_at=safe_purchased_at(),
                paid="100",
                refund="5",
            ),
        )
        fin = self.client.get(
            "/api/v1/admin/orders/PO-FIN-ORIG/finance", headers=self.headers(self.token_admin)
        ).json()
        self.assertEqual(fin["order_refund"], "5.00")
        self.assertEqual(fin["subsequent_refund"], "0.00")
        self.assertEqual(fin["total_refund"], "5.00")
        self.assertEqual(fin["unreimbursed"], "95.00")
        originals = [e for e in fin["entries"] if e["origin"] == "order_original"]
        self.assertTrue(any(e["entry_type"] == "refund" and e["origin"] == "order_original" for e in originals))
        self.admin_post(
            "/api/v1/admin/orders/PO-FIN-ORIG/finance/entries",
            {
                "entry_id": "FIN-ORIG-SUB",
                "entry_type": "refund",
                "amount": "10",
                "entry_date": today,
                "basis": "后续退款",
            },
        )
        fin2 = self.client.get(
            "/api/v1/admin/orders/PO-FIN-ORIG/finance", headers=self.headers(self.token_admin)
        ).json()
        self.assertEqual(fin2["order_refund"], "5.00")
        self.assertEqual(fin2["subsequent_refund"], "10.00")
        self.assertEqual(fin2["total_refund"], "15.00")
        self.assertEqual(fin2["unreimbursed"], "85.00")

    def test_concurrent_reimbursement_cannot_overdraw(self):
        today = now_beijing().date().isoformat()
        self.submit(
            self.token_a,
            order_payload(
                "PO-FIN-CONC",
                purchased_at=safe_purchased_at(),
                paid="100",
                refund="0",
                items=[{"name": "牛肉", "qty": "5", "unit": "斤", "price": "20"}],
            ),
        )
        service = self.app.state.stage3_service
        barrier = threading.Barrier(2)
        results: list[tuple[str, object]] = []

        def worker(entry_id: str):
            barrier.wait()
            try:
                service.add_finance_entry(
                    "PO-FIN-CONC",
                    {
                        "entry_id": entry_id,
                        "entry_type": "reimbursement",
                        "amount": "80.00",
                        "entry_date": today,
                        "basis": "并发测试",
                    },
                    actor="admin_a",
                )
                results.append(("ok", entry_id))
            except Exception as exc:  # 预期一路 422 超额
                results.append(("err", str(exc)))

        threads = [
            threading.Thread(target=worker, args=("FIN-CONC-A",)),
            threading.Thread(target=worker, args=("FIN-CONC-B",)),
        ]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(sum(1 for kind, _ in results if kind == "ok"), 1, results)
        self.assertEqual(sum(1 for kind, _ in results if kind == "err"), 1, results)
        fin = self.client.get(
            "/api/v1/admin/orders/PO-FIN-CONC/finance", headers=self.headers(self.token_admin)
        ).json()
        self.assertEqual(fin["reimbursed"], "80.00")
        self.assertEqual(fin["unreimbursed"], "20.00")

    def test_conflict_case_trace_and_resolution_does_not_overwrite_original(self):
        payload = order_payload("PO-CONFLICT-001", purchased_at=safe_purchased_at())
        original = self.submit(self.token_a, payload)
        changed = dict(payload)
        changed["paid"] = "700"
        resp = self.client.post("/api/v1/orders", json=changed, headers=self.headers(self.token_a))
        self.assertEqual(resp.status_code, 409)
        # 原单不变
        again = self.client.get(
            "/api/v1/orders/PO-CONFLICT-001", headers=self.headers(self.token_admin)
        ).json()
        self.assertEqual(again["paid"], original["paid"])
        cases = self.client.get(
            "/api/v1/admin/cases?case_type=conflict&status=open",
            headers=self.headers(self.token_admin),
        ).json()["cases"]
        self.assertEqual(len(cases), 1)
        case_id = cases[0]["case_id"]
        self.assertEqual(cases[0]["details"]["submitted"]["paid"], "700")
        # 采购人不能处理
        forbidden = self.client.post(
            f"/api/v1/admin/cases/{case_id}/resolve",
            json={"action": "keep_server_reject_submitted", "reason": "x", "basis": "y"},
            headers=self.headers(self.token_a),
        )
        self.assertEqual(forbidden.status_code, 403)
        resolved = self.admin_post(
            f"/api/v1/admin/cases/{case_id}/resolve",
            {
                "action": "keep_server_reject_submitted",
                "reason": "与已保存原单不一致，保留原单",
                "basis": "012 冲突追溯",
            },
        )
        self.assertEqual(resolved.status_code, 200, resolved.text)
        self.assertEqual(resolved.json()["status"], "resolved")
        self.assertEqual(resolved.json()["resolved_by"], "admin_a")
        self.assertIn("keep_server", resolved.json()["resolution_action"])
        self.assertEqual(
            self.admin_post(
                f"/api/v1/admin/cases/{case_id}/resolve",
                {"action": "again", "reason": "x", "basis": "y"},
            ).status_code,
            409,
        )

    def test_legacy_nonzero_reimbursement_traceable_recognition_and_ignore(self):
        today = now_beijing().date().isoformat()
        store = self.app.state.store
        auth = self.app.state.auth_service
        # 直接写入旧离线单形态（绕过采购人 API 拦截），模拟历史旧单非零 reimbursed
        store.submit_order(
            order_payload(
                "PO-LEGACY-REC",
                purchased_at=f"{today}T09:00:00+08:00",
                paid="728",
                refund="0",
                reimbursed="300",
            )
        )
        auth.claim_order("PO-LEGACY-REC", "buyer_a")
        store.submit_order(
            order_payload(
                "PO-LEGACY-IGN",
                purchased_at=f"{today}T09:05:00+08:00",
                paid="728",
                refund="0",
                reimbursed="100",
            )
        )
        auth.claim_order("PO-LEGACY-IGN", "buyer_a")

        fin = self.client.get(
            "/api/v1/admin/orders/PO-LEGACY-REC/finance",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual(fin["order_reported_reimbursed"], "300.00")
        self.assertEqual(fin["reimbursed"], "0.00")
        self.assertEqual(fin["unreimbursed"], "728.00")
        self.assertEqual(fin["legacy_reimbursement"]["status"], "unresolved")
        # 追溯行存在但不计入余额
        self.assertTrue(
            any(
                e["entry_type"] == "legacy_reported_reimbursement" and not e["financial_effective"]
                for e in fin["entries"]
            )
        )
        # 采购人不能处理
        forbidden = self.client.post(
            "/api/v1/admin/orders/PO-LEGACY-REC/legacy-reimbursement",
            json={
                "event_id": "LEG-1",
                "action": "recognized",
                "reason": "补录凭证",
                "basis": "013 旧单处理",
                "entry_date": today,
            },
            headers=self.headers(self.token_a),
        )
        self.assertEqual(forbidden.status_code, 403)
        # 认可计入正式报销流水
        recognized = self.admin_post(
            "/api/v1/admin/orders/PO-LEGACY-REC/legacy-reimbursement",
            {
                "event_id": "LEG-REC-1",
                "action": "recognized",
                "reason": "已找到原报销凭证",
                "basis": "013 旧单处理-认可",
                "entry_date": today,
            },
        )
        self.assertEqual(recognized.status_code, 200, recognized.text)
        body = recognized.json()
        self.assertEqual(body["reimbursed"], "300.00")
        self.assertEqual(body["unreimbursed"], "428.00")
        self.assertEqual(body["legacy_reimbursement"]["status"], "resolved")
        self.assertTrue(any(e["origin"] == "legacy" and e["entry_type"] == "reimbursement" for e in body["entries"]))
        # 幂等重试
        replay = self.admin_post(
            "/api/v1/admin/orders/PO-LEGACY-REC/legacy-reimbursement",
            {
                "event_id": "LEG-REC-1",
                "action": "recognized",
                "reason": "已找到原报销凭证",
                "basis": "013 旧单处理-认可",
                "entry_date": today,
            },
        )
        self.assertEqual(replay.status_code, 200)
        self.assertFalse(replay.json()["created"])
        self.assertEqual(replay.json()["reimbursed"], "300.00")
        # 不同处理方式冲突
        conflict = self.admin_post(
            "/api/v1/admin/orders/PO-LEGACY-REC/legacy-reimbursement",
            {
                "event_id": "LEG-REC-2",
                "action": "ignored",
                "reason": "反悔",
                "basis": "x",
            },
        )
        self.assertEqual(conflict.status_code, 409)
        # 忽略但留痕：不计入余额
        ignored = self.admin_post(
            "/api/v1/admin/orders/PO-LEGACY-IGN/legacy-reimbursement",
            {
                "event_id": "LEG-IGN-1",
                "action": "ignored",
                "reason": "旧单自报无凭证",
                "basis": "013 旧单处理-忽略",
            },
        )
        self.assertEqual(ignored.status_code, 200, ignored.text)
        self.assertEqual(ignored.json()["reimbursed"], "0.00")
        self.assertEqual(ignored.json()["unreimbursed"], "728.00")
        self.assertEqual(ignored.json()["legacy_reimbursement"]["status"], "resolved")
        self.assertEqual(ignored.json()["legacy_reimbursement"]["resolution"]["resolution_action"], "ignored")


class WeeklyReportAndConfirmationTests(Stage3ApiBase):
    def _build_two_orders(self):
        now_bj = now_beijing()
        # 采购时间钳制到当前北京时间自然周内，且不晚于当前时刻；
        # 周一 00:00–00:20 运行时 now-20min 会落入上一周，需回收到本周一 00:00。
        week_start_dt = datetime.combine(
            now_bj.date() - timedelta(days=now_bj.weekday()),
            datetime.min.time(),
            tzinfo=BEIJING_TZ,
        )
        purchased_dt = max(now_bj - timedelta(minutes=20), week_start_dt)
        purchased = purchased_dt.replace(microsecond=0).isoformat()
        # 主单：完整证据 + 更正 + 金额差 + 退款/部分报销
        self.submit(
            self.token_a,
            order_payload(
                "PO-WEEK-001",
                purchased_at=purchased,
                paid="728",
                refund="0",
            ),
        )
        self.reweigh(self.token_a, "PO-WEEK-001", "RW-W1-1", 1, "9.5", "公斤", 0, weighed_at=purchased)
        self.reweigh(
            self.token_a,
            "PO-WEEK-001",
            "RW-W1-2",
            1,
            "10",
            "公斤",
            1,
            reason="首次读数看错秤盘",
            weighed_at=purchased,
        )
        self.reweigh(self.token_a, "PO-WEEK-001", "RW-W1-3", 2, "2", "桶", 0, weighed_at=purchased)
        self.upload_full_evidence(
            self.token_a, "PO-WEEK-001", line_versions={1: 2, 2: 1}, prefix="W1"
        )
        self.admin_post(
            "/api/v1/admin/orders/PO-WEEK-001/finance/entries",
            {
                "entry_id": "W1-REFUND-28",
                "entry_type": "refund",
                "amount": "28",
                "entry_date": purchased[:10],
                "basis": "事后退款 28",
            },
        )
        self.admin_post(
            "/api/v1/admin/orders/PO-WEEK-001/finance/entries",
            {
                "entry_id": "W1-REIMB-500",
                "entry_type": "reimbursement",
                "amount": "500",
                "entry_date": purchased[:10],
                "basis": "部分报销 500",
            },
        )
        # 第二单：多收 + 缺证 + 迟传（同一采购人、不同来源）
        self.submit(
            self.token_a,
            order_payload(
                "PO-WEEK-002",
                source="虚构城西王记牛肉铺",
                merchant="虚构城西王记牛肉铺",
                difference_reason="",
                purchased_at=purchased,
                items=[{"name": "牛肉", "qty": "10", "unit": "斤", "price": "26"}],
                paid="260",
                refund="0",
            ),
        )
        self.reweigh(
            self.token_a,
            "PO-WEEK-002",
            "RW-W2-1",
            1,
            "5.5",
            "公斤",
            0,
            weighed_at=purchased,
        )
        self.upload(
            self.token_a,
            "PO-WEEK-002",
            "W2-RCPT",
            "receipt",
            source="gallery",
            taken_at=purchased,
        )
        # 服务器接收时间改为采购后 48 小时，触发迟传
        self.set_server_received_at("PO-WEEK-002", purchased_dt + timedelta(hours=48))
        return purchased[:10]

    def test_dashboard_anomaly_priority_filters_detail_and_confirmation_reconfirm(self):
        purchase_date = self._build_two_orders()
        week_start = current_week_start()
        resp = self.client.get(
            f"/api/v1/admin/dashboard?week_start={week_start}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        dash = resp.json()
        self.assertEqual(dash["summary"]["active_order_count"], 2)
        types = [a["type"] for a in dash["anomalies"]]
        # 先列未收资料、未确认，再列漏称/短多收/缺证/金额差异/迟传/更正
        self.assertEqual(types[0], "unreceived")
        self.assertEqual(types[1], "unconfirmed")
        priorities = [a["priority"] for a in dash["anomalies"]]
        self.assertEqual(priorities, sorted(priorities))
        self.assertIn("over_received", types)
        self.assertIn("missing_evidence", types)
        self.assertIn("amount_difference", types)
        self.assertIn("late_upload", types)
        self.assertIn("correction", types)
        # 采购人乙未收到：明确不代表零采购
        self.assertEqual(dash["purchasers"][1]["username"], "buyer_b")
        self.assertEqual(dash["purchasers"][1]["status"], "not_received")
        self.assertFalse(dash["purchasers"][1]["received"])
        self.assertTrue(dash["purchasers"][1]["not_received_is_not_zero"])
        self.assertIn("不代表零采购", dash["purchasers"][1]["status_label"])
        # 主单财务与复称
        by_no = {o["order_no"]: o for o in dash["orders"]}
        main = by_no["PO-WEEK-001"]
        self.assertEqual(main["paid"], "728.00")
        self.assertEqual(main["total_refund"], "28.00")
        self.assertEqual(main["reimbursed"], "500.00")
        self.assertEqual(main["unreimbursed"], "200.00")
        self.assertFalse(main["settled"])
        self.assertEqual(main["reweighs"]["items"][0]["current_received"], "10")
        self.assertEqual(main["reweighs"]["items"][0]["status"], "matched")
        self.assertEqual(main["reweighs"]["items"][0]["current_version"], 2)
        self.assertEqual(len(main["reweighs"]["items"][0]["history"]), 2)
        self.assertEqual(len(main["photos"]), 6)
        self.assertIn("original_url", main["photos"][0])
        self.assertIn("watermarked_url", main["photos"][0])
        # 第二单异常
        second = by_no["PO-WEEK-002"]
        self.assertIn("over_received", second["anomaly_types"])
        self.assertIn("late_upload", second["anomaly_types"])
        self.assertIn("missing_evidence", second["anomaly_types"])
        self.assertTrue(any("付款截图" in m for m in second["missing_items"]))
        self.assertTrue(any("缺少明细佐证照片" in m for m in second["missing_items"]))
        # 来源筛选只返回对应单
        filtered = self.client.get(
            f"/api/v1/admin/dashboard?week_start={week_start}&source=虚构城西王记牛肉铺",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual([o["order_no"] for o in filtered["orders"]], ["PO-WEEK-002"])
        self.assertEqual(filtered["summary"]["active_order_count"], 1)
        # 日期范围筛选
        ranged = self.client.get(
            f"/api/v1/admin/dashboard?start_date={purchase_date}&end_date={purchase_date}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(ranged.status_code, 200, ranged.text)
        self.assertEqual(len(ranged.json()["orders"]), 2)
        # 非法参数
        self.assertEqual(
            self.client.get(
                "/api/v1/admin/dashboard?start_date=2026-12-01",
                headers=self.headers(self.token_admin),
            ).status_code,
            422,
        )
        self.assertEqual(
            self.client.get(
                "/api/v1/admin/dashboard?week_start=2026-12-01",
                headers=self.headers(self.token_admin),
            ).status_code,
            422,
        )
        # 详情接口
        detail = self.client.get(
            "/api/v1/admin/orders/PO-WEEK-001/detail", headers=self.headers(self.token_admin)
        )
        self.assertEqual(detail.status_code, 200, detail.text)
        dbody = detail.json()
        self.assertEqual(dbody["order_no"], "PO-WEEK-001")
        self.assertEqual(len(dbody["reweighs"]["items"][0]["history"]), 2)
        self.assertEqual(dbody["review_status"], "pending_review")
        self.assertEqual(dbody["finance"]["unreimbursed"], "200.00")

        # 采购人显式确认当前周 -> unconfirmed 消失（买家乙仍未收资料）
        confirm = self.confirm_week(self.token_a, week_start)
        self.assertEqual(confirm.status_code, 200, confirm.text)
        self.assertEqual(confirm.json()["status"], "confirmed")
        self.assertEqual(confirm.json()["confirmation_type"], "current_week")
        after = self.client.get(
            f"/api/v1/admin/dashboard?week_start={week_start}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertNotIn(
            "unconfirmed",
            [a["type"] for a in after["anomalies"] if a.get("order_no")],
        )
        # 数据变化 -> needs_reconfirmation，重新阻塞
        self.upload(
            self.token_a,
            "PO-WEEK-001",
            "W1-LATE-EXTRA",
            "goods",
            line_no=1,
        )
        stale = self.client.get(
            f"/api/v1/admin/dashboard?week_start={week_start}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertIn(
            "unconfirmed",
            [a["type"] for a in stale["anomalies"] if a.get("order_no") == "PO-WEEK-001"],
        )
        self.assertEqual(stale["purchasers"][0]["status"], "needs_reconfirmation")
        reconfirm = self.confirm_week(self.token_a, week_start)
        self.assertEqual(reconfirm.status_code, 200, reconfirm.text)
        self.assertTrue(reconfirm.json()["created"])
        self.assertEqual(reconfirm.json()["confirmation_count"], 2)

    def test_cross_week_confirmation_by_order_week_and_no_data_rejection(self):
        # 在两周前自然周构造一单；当前周没有任何单
        today = now_beijing().date()
        past_week = today - timedelta(days=today.weekday() + 14)
        past_week_start = past_week.isoformat()
        past_purchased = f"{past_week.isoformat()}T10:00:00+08:00"
        self.submit(
            self.token_a,
            order_payload("PO-PAST-WEEK-001", purchased_at=past_purchased),
        )
        # 当前周仍是未收到（不因旧周单而不为 zero / 不被旧周失败阻塞）
        cur = self.client.get(
            f"/api/v1/weekly-confirmations/status?week_start={current_week_start()}",
            headers=self.headers(self.token_a),
        ).json()
        self.assertEqual(cur["status"], "not_received")
        self.assertFalse(cur["received"])
        # 过去周只有有数据才允许跨周重确认并留痕
        past_state = self.client.get(
            f"/api/v1/weekly-confirmations/status?week_start={past_week_start}",
            headers=self.headers(self.token_a),
        ).json()
        self.assertEqual(past_state["status"], "received_unconfirmed")
        past_confirm = self.confirm_week(
            self.token_a, past_week_start, reason="跨周补证后确认所属周"
        )
        self.assertEqual(past_confirm.status_code, 200, past_confirm.text)
        self.assertEqual(past_confirm.json()["confirmation_type"], "cross_week_reconfirmation")
        history = past_confirm.json()["confirmation_history"]
        self.assertEqual(len(history), 1)
        self.assertEqual(history[0]["confirmation_type"], "cross_week_reconfirmation")
        self.assertEqual(history[0]["reason"], "跨周补证后确认所属周")
        # 空的历史周仍拒绝（保留 R1 422 约定；不把无数据当零采购）
        empty_week = (past_week - timedelta(days=7)).isoformat()
        empty = self.confirm_week(self.token_a, empty_week)
        self.assertEqual(empty.status_code, 422)
        self.assertIn("历史周没有已同步采购数据", empty.json()["detail"])
        # 未来周拒绝
        future_week = (today + timedelta(days=(7 - today.weekday()))).isoformat()
        future = self.confirm_week(self.token_a, future_week)
        self.assertEqual(future.status_code, 422)
        # 管理员不能确认
        admin_confirm = self.confirm_week(self.token_admin, past_week_start)
        self.assertEqual(admin_confirm.status_code, 403)
        # 管理员操作记录含跨周确认
        logs = self.client.get(
            "/api/v1/admin/operation-logs?action=weekly.confirm",
            headers=self.headers(self.token_admin),
        ).json()["logs"]
        self.assertTrue(any("cross_week_reconfirmation" in (item.get("detail") or "") for item in logs))


class ClosingAndExportTests(Stage3ApiBase):
    WEEK = "2026-11-30"  # 跨月周：2026-11-30（周一，11月）至 2026-12-06（周日，12月）
    WEEK_END = "2026-12-06"

    def _build_cross_month_sample(self):
        # 11月30日单（来自另一个来源，用于跨月归档）
        self.submit(
            self.token_a,
            order_payload(
                "PO-XMONTH-NOV",
                source="虚构西关蔬菜铺",
                merchant="虚构西关蔬菜铺",
                difference_reason="",
                purchased_at="2026-11-30T09:00:00+08:00",
                items=[{"name": "青菜", "qty": "10", "unit": "斤", "price": "3"}],
                paid="30",
                refund="0",
            ),
        )
        self.reweigh(
            self.token_a,
            "PO-XMONTH-NOV",
            "RW-NOV-1",
            1,
            "5",
            "公斤",
            0,
            weighed_at="2026-11-30T10:00:00+08:00",
        )
        self.upload_full_evidence(
            self.token_a,
            "PO-XMONTH-NOV",
            line_versions={1: 1},
            prefix="XN",
        )
        # 12月1日主单：牛肉+油，复称更正，金额差，退款28，部分报销500
        self.submit(
            self.token_a,
            order_payload(
                "PO-XMONTH-DEC",
                purchased_at="2026-12-01T09:00:00+08:00",
                paid="728",
                refund="0",
            ),
        )
        self.reweigh(
            self.token_a,
            "PO-XMONTH-DEC",
            "RW-DEC-1",
            1,
            "9.5",
            "公斤",
            0,
            weighed_at="2026-12-01T10:00:00+08:00",
        )
        self.reweigh(
            self.token_a,
            "PO-XMONTH-DEC",
            "RW-DEC-2",
            1,
            "10",
            "公斤",
            1,
            reason="首次读数看错秤盘",
            weighed_at="2026-12-01T10:10:00+08:00",
        )
        self.reweigh(
            self.token_a,
            "PO-XMONTH-DEC",
            "RW-DEC-3",
            2,
            "2",
            "桶",
            0,
            weighed_at="2026-12-01T10:20:00+08:00",
        )
        self.upload_full_evidence(
            self.token_a,
            "PO-XMONTH-DEC",
            line_versions={1: 2, 2: 1},
            prefix="XD",
        )
        self.admin_post(
            "/api/v1/admin/orders/PO-XMONTH-DEC/finance/entries",
            {
                "entry_id": "DEC-REFUND-28",
                "entry_type": "refund",
                "amount": "28",
                "entry_date": "2026-12-02",
                "basis": "事后退款 28",
            },
        )
        self.admin_post(
            "/api/v1/admin/orders/PO-XMONTH-DEC/finance/entries",
            {
                "entry_id": "DEC-REIMB-500",
                "entry_type": "reimbursement",
                "amount": "500",
                "entry_date": "2026-12-03",
                "basis": "部分报销 500",
            },
        )
        # 12月2日第二单（用于迟到更正/新版）：多收 1 斤，后在封账后改为一致
        self.submit(
            self.token_a,
            order_payload(
                "PO-XMONTH-DEC2",
                source="虚构城西王记牛肉铺",
                merchant="虚构城西王记牛肉铺",
                difference_reason="",
                purchased_at="2026-12-02T09:00:00+08:00",
                items=[{"name": "牛肉", "qty": "10", "unit": "斤", "price": "26"}],
                paid="260",
                refund="0",
            ),
        )
        self.reweigh(
            self.token_a,
            "PO-XMONTH-DEC2",
            "RW-DEC2-1",
            1,
            "5.5",
            "公斤",
            0,
            weighed_at="2026-12-02T10:00:00+08:00",
        )
        self.upload_full_evidence(
            self.token_a,
            "PO-XMONTH-DEC2",
            line_versions={1: 1},
            prefix="XD2",
        )
        # 作废单（原件保留，不计有效汇总）
        self.submit(
            self.token_a,
            order_payload(
                "PO-XMONTH-VOID",
                source="虚构南门粮油店",
                merchant="虚构南门粮油店",
                difference_reason="",
                purchased_at="2026-12-03T09:00:00+08:00",
                items=[{"name": "食用油", "qty": "1", "unit": "桶", "price": "85"}],
                paid="85",
                refund="0",
            ),
        )
        self.admin_post(
            "/api/v1/admin/orders/PO-XMONTH-VOID/review-events",
            {
                "event_id": "VOID-XMONTH",
                "action": "admin_void",
                "reason": "重复录单测试作废",
                "basis": "014 作废保留原件",
            },
        )

    def test_precheck_closing_versions_late_correction_and_exports(self):
        self._build_cross_month_sample()
        # 未确认 -> 封账被阻塞
        pre = self.client.get(
            f"/api/v1/admin/weekly-closings/precheck?week_start={self.WEEK}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(pre.status_code, 200, pre.text)
        pdata = pre.json()
        self.assertFalse(pdata["can_close"])
        self.assertTrue(any("purchaser" not in b and "采购人" in b for b in pdata["blockers"]))
        self.assertTrue(any(p["username"] == "buyer_b" for p in pdata["unreceived_purchasers"]))
        self.assertTrue(pdata["requires_unreceived_ack"])
        self.assertTrue(pdata["requires_issues_ack"])
        self.assertEqual(
            self.admin_post(
                "/api/v1/admin/weekly-closings", {"week_start": self.WEEK}
            ).status_code,
            409,
        )

        # 采购人跨周确认 2026-11-30 所属周（该周有数据）
        confirm = self.confirm_week(
            self.token_a, self.WEEK, reason="跨月周核对完成"
        )
        self.assertEqual(confirm.status_code, 200, confirm.text)
        self.assertEqual(confirm.json()["confirmation_type"], "cross_week_reconfirmation")
        pre2 = self.client.get(
            f"/api/v1/admin/weekly-closings/precheck?week_start={self.WEEK}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertTrue(pre2["can_close"], pre2["blockers"])
        self.assertEqual(pre2["unconfirmed_purchasers"], [])
        # 只确认不了缺项/未收 -> 仍拒绝；需明确确认
        only_issues = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {"week_start": self.WEEK, "acknowledge_issues": True},
        )
        self.assertEqual(only_issues.status_code, 409)
        self.assertIn("未收到", only_issues.json()["detail"])
        only_unreceived = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {"week_start": self.WEEK, "acknowledge_unreceived": True},
        )
        self.assertEqual(only_unreceived.status_code, 409)
        # 采购人不能封账
        self.assertEqual(
            self.confirm_week(self.token_admin, self.WEEK).status_code, 403
        )
        # 正式封账 v1
        close1 = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": self.WEEK,
                "note": "跨月周首次封账",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        )
        self.assertEqual(close1.status_code, 200, close1.text)
        c1 = close1.json()
        self.assertEqual(c1["version"], 1)
        self.assertEqual(c1["closing_id"], f"CLOSE-{self.WEEK}-ALL-v1")
        self.assertEqual(c1["summary"]["active_order_count"], 3)  # 作废不计
        self.assertEqual(c1["summary"]["voided_order_count"], 1)
        self.assertEqual(c1["summary"]["unreimbursed_total"], "490.00")  # NOV 30 + DEC 200 + DEC2 260
        self.assertEqual(len(c1["unsettled_orders"]), 3)
        main_unsettled = [u for u in c1["unsettled_orders"] if u["order_no"] == "PO-XMONTH-DEC"][0]
        self.assertEqual(main_unsettled["unreimbursed"], "200.00")
        snap_path = Path(c1["snapshot_path"])
        self.assertTrue(snap_path.is_file())
        self.assertEqual(
            hashlib.sha256(snap_path.read_bytes()).hexdigest(), c1["snapshot_sha256"]
        )
        old_snapshot = self.client.get(
            f"/api/v1/admin/weekly-closings/{c1['closing_id']}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual(old_snapshot["version"], 1)
        self.assertEqual(old_snapshot["report"]["summary"]["unreimbursed_total"], "490.00")
        self.assertEqual(
            {o["order_no"]: o["reweighs"]["items"][0]["status"] for o in old_snapshot["report"]["orders"]}
            ["PO-XMONTH-DEC2"],
            "over",
        )
        old_photo_count = old_snapshot["report"]["summary"]["photo_count"]
        old_zip = self.client.get(
            f"/api/v1/admin/exports/photos.zip?closing_id={c1['closing_id']}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(old_zip.status_code, 200, old_zip.text[:300])
        self.assertEqual(old_zip.headers["x-export-mode"], "closed")
        self.assertEqual(old_zip.headers["x-export-version"], c1["closing_id"])
        old_zip_bytes = old_zip.content
        old_zip_names = set(zipfile.ZipFile(io.BytesIO(old_zip_bytes)).namelist())
        old_excel = self.client.get(
            f"/api/v1/admin/exports/excel?closing_id={c1['closing_id']}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(old_excel.status_code, 200, old_excel.text[:300])
        old_excel_bytes = old_excel.content

        # 迟到更正（封账后）：第2单复称 5.5kg -> 5kg，并补一张新照片
        self.reweigh(
            self.token_a,
            "PO-XMONTH-DEC2",
            "RW-DEC2-2",
            1,
            "5",
            "公斤",
            1,
            reason="封账后复盘更正",
            weighed_at="2026-12-07T09:00:00+08:00",
        )
        self.upload(
            self.token_a,
            "PO-XMONTH-DEC2",
            "XD2-LATE-GOODS",
            "goods",
            line_no=1,
            taken_at="2026-12-07T09:05:00+08:00",
        )
        # 数据变化后周确认需重新确认，封账再次阻塞
        post_corr_pre = self.client.get(
            f"/api/v1/admin/weekly-closings/precheck?week_start={self.WEEK}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertFalse(post_corr_pre["can_close"])
        self.assertTrue(post_corr_pre["unconfirmed_purchasers"])
        # 跨周补证后明确重确认所属周（留痕增加）
        reconfirm = self.confirm_week(
            self.token_a, self.WEEK, reason="封账后迟到更正，跨周重确认所属周"
        )
        self.assertEqual(reconfirm.status_code, 200, reconfirm.text)
        self.assertEqual(reconfirm.json()["confirmation_type"], "cross_week_reconfirmation")
        self.assertEqual(reconfirm.json()["confirmation_count"], 2)
        self.assertEqual(
            reconfirm.json()["confirmation"]["confirmation_type"],
            "cross_week_reconfirmation",
        )
        # 封账 v2
        close2 = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": self.WEEK,
                "note": "迟到更正后新版 v2",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        )
        self.assertEqual(close2.status_code, 200, close2.text)
        c2 = close2.json()
        self.assertEqual(c2["version"], 2)
        self.assertEqual(c2["closing_id"], f"CLOSE-{self.WEEK}-ALL-v2")
        self.assertNotEqual(c2["snapshot_sha256"], c1["snapshot_sha256"])
        snap2 = self.client.get(
            f"/api/v1/admin/weekly-closings/{c2['closing_id']}",
            headers=self.headers(self.token_admin),
        ).json()
        by_no2 = {o["order_no"]: o for o in snap2["report"]["orders"]}
        self.assertEqual(by_no2["PO-XMONTH-DEC2"]["reweighs"]["items"][0]["status"], "matched")
        self.assertEqual(by_no2["PO-XMONTH-DEC2"]["reweighs"]["items"][0]["current_version"], 2)
        self.assertEqual(snap2["report"]["summary"]["photo_count"], old_photo_count + 1)
        # 旧版仍可复现：快照与旧导出一字节不差
        old_again = self.client.get(
            f"/api/v1/admin/weekly-closings/{c1['closing_id']}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual(old_again["snapshot_sha256"], c1["snapshot_sha256"])
        self.assertEqual(old_again["report"]["summary"]["photo_count"], old_photo_count)
        old_zip_again = self.client.get(
            f"/api/v1/admin/exports/photos.zip?closing_id={c1['closing_id']}",
            headers=self.headers(self.token_admin),
        ).content
        self.assertEqual(hashlib.sha256(old_zip_again).hexdigest(), hashlib.sha256(old_zip_bytes).hexdigest())
        old_excel_again = self.client.get(
            f"/api/v1/admin/exports/excel?closing_id={c1['closing_id']}",
            headers=self.headers(self.token_admin),
        ).content
        self.assertEqual(hashlib.sha256(old_excel_again).hexdigest(), hashlib.sha256(old_excel_bytes).hexdigest())
        # 新版导出包含迟到照片
        new_zip_bytes = self.client.get(
            f"/api/v1/admin/exports/photos.zip?closing_id={c2['closing_id']}",
            headers=self.headers(self.token_admin),
        ).content
        new_names = set(zipfile.ZipFile(io.BytesIO(new_zip_bytes)).namelist())
        self.assertTrue(
            any("XD2-LATE-GOODS" in n for n in new_names),
            [n for n in new_names if "XD2-LATE-GOODS" in n],
        )
        self.assertFalse(any("XD2-LATE-GOODS" in n for n in old_zip_names))
        # 封账 v1 与 v2 都存在
        listed = self.client.get(
            f"/api/v1/admin/weekly-closings?week_start={self.WEEK}",
            headers=self.headers(self.token_admin),
        ).json()["closings"]
        self.assertEqual({item["version"] for item in listed}, {1, 2})

        # 下一周（12-07～12-13）记报销 200 跨周结清
        settle = self.admin_post(
            "/api/v1/admin/orders/PO-XMONTH-DEC/finance/entries",
            {
                "entry_id": "DEC-REIMB-200-W2",
                "entry_type": "reimbursement",
                "amount": "200",
                "entry_date": "2026-12-08",
                "basis": "次周结清余款 200",
            },
        )
        self.assertEqual(settle.status_code, 200, settle.text)
        self.assertEqual(settle.json()["unreimbursed"], "0.00")
        self.assertTrue(settle.json()["settled"])
        fin_live = self.client.get(
            "/api/v1/admin/orders/PO-XMONTH-DEC/finance",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual(fin_live["unreimbursed"], "0.00")
        # 旧封账版仍固定未结 200
        self.assertEqual(
            self.client.get(
                f"/api/v1/admin/weekly-closings/{c1['closing_id']}",
                headers=self.headers(self.token_admin),
            ).json()["report"]["summary"]["unreimbursed_total"],
            "490.00",
        )

        # 实时导出：2026-12 月（仅包含12月采购单，不含11月30日单）
        dec_excel = self.client.get(
            "/api/v1/admin/exports/excel?month=2026-12",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(dec_excel.status_code, 200, dec_excel.text[:300])
        self.assertEqual(dec_excel.headers["x-export-mode"], "live")
        self.assertIn("attachment", dec_excel.headers["content-disposition"])
        wb = load_workbook(io.BytesIO(dec_excel.content), data_only=True)
        self.assertEqual(wb.sheetnames, EXCEL_SHEETS)
        ws_detail = wb["明细"]
        headers = [c.value for c in ws_detail[1]]
        order_col = headers.index("单据编号") + 1
        paid_col = headers.index("小计") + 1
        detail_orders = {ws_detail.cell(r, order_col).value for r in range(2, ws_detail.max_row + 1)}
        self.assertIn("PO-XMONTH-DEC", detail_orders)
        self.assertIn("PO-XMONTH-DEC2", detail_orders)
        self.assertNotIn("PO-XMONTH-NOV", detail_orders)
        # 金额是数值单元格且两位小数可运算
        for r in range(2, ws_detail.max_row + 1):
            val = ws_detail.cell(r, paid_col).value
            self.assertIsInstance(val, (int, float), f"row {r} subtotal not numeric: {val!r}")
        # 稳定明细编号与行号（原单 items 不带 line_no 时按顺序 1..N）
        detail_id_col = headers.index("明细编号") + 1
        line_no_col = headers.index("行号") + 1
        dec_line_pairs = []
        for r in range(2, ws_detail.max_row + 1):
            if ws_detail.cell(r, order_col).value == "PO-XMONTH-DEC":
                ln = ws_detail.cell(r, line_no_col).value
                dec_line_pairs.append(ln)
                self.assertEqual(
                    ws_detail.cell(r, detail_id_col).value, f"PO-XMONTH-DEC-L{int(ln):02d}"
                )
        self.assertEqual(dec_line_pairs, [1, 2])
        # 汇总 sheet 总计与 API 一致（有效单据不含作废）
        dash_dec = self.client.get(
            "/api/v1/admin/dashboard?month=2026-12",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(dash_dec.status_code, 422)  # dashboard 不支持 month 参数
        dash_range = self.client.get(
            "/api/v1/admin/dashboard?start_date=2026-12-01&end_date=2026-12-31",
            headers=self.headers(self.token_admin),
        ).json()
        expected_paid = Decimal(dash_range["summary"]["paid_total"])
        ws_sum = wb["汇总"]
        hsum = None
        paid_idx = None
        for r in range(1, 8):
            vals = [c.value for c in ws_sum[r]]
            if "单据编号" in vals and "实付" in vals:
                hsum = vals
                paid_idx = vals.index("实付") + 1
                break
        self.assertIsNotNone(hsum)
        self.assertIsNotNone(paid_idx)
        total_row = None
        for r in range(2, ws_sum.max_row + 1):
            if ws_sum.cell(r, 1).value == "有效单据合计":
                total_row = r
                break
        self.assertIsNotNone(total_row)
        self.assertEqual(Decimal(str(round(ws_sum.cell(total_row, paid_idx).value, 2))), expected_paid)
        # 数量核对与垫付报销 sheet
        self.assertGreaterEqual(wb["数量核对"].max_row, 4)
        ledger_ws = wb["垫付报销"]
        hled = [c.value for c in ledger_ws[1]]
        cat_idx = hled.index("流水类别") + 1
        cats = [ledger_ws.cell(r, cat_idx).value for r in range(2, ledger_ws.max_row + 1)]
        self.assertTrue(any(c and "后续退款" in c for c in cats))
        self.assertTrue(any(c and "后续报销" in c for c in cats))
        # 导出说明包含口径与缺项/未结清单
        notes = " ".join(str(c.value) for row in wb["导出说明"].iter_rows() for c in row if c.value)
        self.assertIn("未收到采购资料不代表零采购", notes)
        self.assertIn("复称差异不自动扣款", notes)
        self.assertIn("未结清单", notes)

        # 12月照片 ZIP：按采购日期（不是接收月份）归档；11月30日单不在12月ZIP
        dec_zip = self.client.get(
            "/api/v1/admin/exports/photos.zip?month=2026-12",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(dec_zip.status_code, 200, dec_zip.text[:300])
        zf = zipfile.ZipFile(io.BytesIO(dec_zip.content))
        names = zf.namelist()
        self.assertIn("manifest.json", names)
        self.assertIn("照片索引.csv", names)
        manifest = json.loads(zf.read("manifest.json"))
        self.assertFalse(any("PO-XMONTH-NOV" in n for n in names))
        self.assertTrue(any("2026-12/" in n and "PO-XMONTH-DEC" in n for n in names))
        self.assertEqual(manifest["counts"]["missing_files"], 0)
        self.assertGreater(manifest["counts"]["photos"], 0)
        # ZIP 内每个照片文件 SHA 与 manifest 一致，索引与文件一一对应
        file_hashes = {f["photo_id"]: f for f in manifest["files"]}
        for f in manifest["files"]:
            for variant in ("original", "watermarked"):
                apath = f[f"{variant}_path"]
                self.assertIn(apath, names)
                data = zf.read(apath)
                self.assertEqual(hashlib.sha256(data).hexdigest(), f[f"{variant}_sha256"])
        # 索引 CSV 行数与照片数量一致
        csv_text = zf.read("照片索引.csv").decode("utf-8-sig")
        rows = list(csv.DictReader(io.StringIO(csv_text)))
        self.assertEqual(len(rows), manifest["counts"]["photos"])
        # 照片路径包含月/周/日/单号/编号
        sample_file = next(f for f in manifest["files"] if f["order_no"] == "PO-XMONTH-DEC")
        sample_path = sample_file["original_path"]
        self.assertRegex(
            sample_path,
            r"^照片/2026-12/2026-W\d{2}/2026-12-\d{2}/PO-XMONTH-DEC/",
        )

        # 跨月周（2026-11-30～12-06）导出：同时包含 11 月与 12 月单，且与月导出无重复/无遗漏
        week_zip = self.client.get(
            f"/api/v1/admin/exports/photos.zip?week_start={self.WEEK}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(week_zip.status_code, 200, week_zip.text[:300])
        wzf = zipfile.ZipFile(io.BytesIO(week_zip.content))
        wnames = wzf.namelist()
        wmanifest = json.loads(wzf.read("manifest.json"))
        self.assertTrue(any("2026-11/" in n and "PO-XMONTH-NOV" in n for n in wnames))
        self.assertTrue(any("2026-12/" in n and "PO-XMONTH-DEC" in n for n in wnames))
        nov_zip = self.client.get(
            "/api/v1/admin/exports/photos.zip?month=2026-11",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(nov_zip.status_code, 200)
        nzf = zipfile.ZipFile(io.BytesIO(nov_zip.content))
        nmanifest = json.loads(nzf.read("manifest.json"))
        self.assertEqual(
            manifest["counts"]["photos"] + nmanifest["counts"]["photos"],
            wmanifest["counts"]["photos"],
        )
        self.assertEqual(wmanifest["counts"]["missing_files"], 0)
        # 来源筛选导出
        src_zip = self.client.get(
            "/api/v1/admin/exports/photos.zip?week_start=2026-11-30&source=虚构西关蔬菜铺",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(src_zip.status_code, 200, src_zip.text[:300])
        smanifest = json.loads(zipfile.ZipFile(io.BytesIO(src_zip.content)).read("manifest.json"))
        self.assertEqual(smanifest["counts"]["photos"], nmanifest["counts"]["photos"])
        self.assertEqual(
            {f["order_no"] for f in smanifest["files"]}, {"PO-XMONTH-NOV"}
        )
        src_excel = self.client.get(
            "/api/v1/admin/exports/excel?start_date=2026-11-30&end_date=2026-12-06&source=虚构西关蔬菜铺",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(src_excel.status_code, 200, src_excel.text[:300])
        swb = load_workbook(io.BytesIO(src_excel.content), data_only=True)
        s_orders = {
            swb["明细"].cell(r, 1).value for r in range(2, swb["明细"].max_row + 1)
        }
        self.assertEqual(s_orders, {"PO-XMONTH-NOV"})

        # 参数校验与权限
        for query in [
            "month=2026-13",
            "month=2026-12&start_date=2026-12-01&end_date=2026-12-02",
            "start_date=2026-12-02",
            "start_date=2026-12-02&end_date=2026-12-01",
        ]:
            self.assertEqual(
                self.client.get(
                    f"/api/v1/admin/exports/excel?{query}",
                    headers=self.headers(self.token_admin),
                ).status_code,
                422,
                query,
            )
        self.assertEqual(
            self.client.get(
                "/api/v1/admin/exports/excel?closing_id=CLOSE-NOT-EXIST",
                headers=self.headers(self.token_admin),
            ).status_code,
            404,
        )
        self.assertEqual(
            self.client.get(
                "/api/v1/admin/exports/excel?month=2026-12",
                headers=self.headers(self.token_a),
            ).status_code,
            403,
        )
        self.assertEqual(
            self.client.get(
                "/api/v1/admin/weekly-closings",
                headers=self.headers(self.token_a),
            ).status_code,
            403,
        )

    def test_web_static_routes_exist_without_auth_but_data_requires_auth(self):
        page = self.client.get("/admin")
        self.assertEqual(page.status_code, 200)
        # 20261228 管理后台改版：品牌文案与四导航外壳更新，旧 admin.js 仍保留为静态资产。
        self.assertIn("食堂账目后台", page.text)
        js = self.client.get("/admin-assets/admin.js")
        self.assertEqual(js.status_code, 200)
        self.assertIn("apiFetch", js.text)
        root = self.client.get("/", follow_redirects=False)
        self.assertIn(root.status_code, (302, 307))
        self.assertEqual(self.client.get("/api/v1/admin/dashboard").status_code, 401)
        self.assertEqual(self.client.get("/api/v1/purchaser/review-tasks").status_code, 401)


if __name__ == "__main__":
    unittest.main()