"""采购时间更正后端测试：申请/驳回/批准、跨年跨月跨周归账、周确认失效与旧封账可重导。

全部使用临时 SQLite、临时照片目录和虚构数据，不访问正式数据。
"""

from __future__ import annotations

import hashlib
import io
import unittest
import warnings
import zipfile
from datetime import date, datetime, timedelta, timezone
from unittest.mock import patch

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from openpyxl import load_workbook

from test_purchase_stage3 import Stage3ApiBase, order_payload

OLD_WEEK = "2027-01-04"
NEW_WEEK = "2026-12-28"


def sheet_texts(content: bytes, sheet_name: str) -> list[str]:
    workbook = load_workbook(io.BytesIO(content), data_only=True)
    sheet = workbook[sheet_name]
    values: list[str] = []
    for row in sheet.iter_rows(values_only=True):
        for cell in row:
            if cell is not None:
                values.append(str(cell))
    return values


class PurchaseTimeCorrectionTests(Stage3ApiBase):
    def submit_order(
        self,
        order_no: str,
        *,
        purchased_at: str,
        source: str = "虚构城西李记牛肉铺",
        merchant: str = "虚构城西李记牛肉铺",
    ) -> dict:
        payload = order_payload(
            order_no,
            source=source,
            merchant=merchant,
            purchased_at=purchased_at,
            items=[{"name": "牛肉", "qty": "20", "unit": "斤", "price": "28"}],
            paid="560",
        )
        return self.submit(self.token_a, payload)

    def admin_detail(self, order_no: str) -> dict:
        resp = self.client.get(
            f"/api/v1/admin/orders/{order_no}/detail",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    def weekly_status(self, week_start: str) -> dict:
        resp = self.client.get(
            f"/api/v1/weekly-confirmations/status?week_start={week_start}",
            headers=self.headers(self.token_a),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    def admin_review_event(self, order_no: str, body: dict):
        return self.admin_post(f"/api/v1/admin/orders/{order_no}/review-events", body)

    def purchaser_request(self, order_no: str, body: dict):
        return self.client.post(
            f"/api/v1/orders/{order_no}/review-events",
            json=body,
            headers=self.headers(self.token_a),
        )

    def export_excel(self, query: str) -> bytes:
        resp = self.client.get(
            f"/api/v1/admin/exports/excel?{query}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.content

    def export_photos(self, query: str) -> bytes:
        resp = self.client.get(
            f"/api/v1/admin/exports/photos.zip?{query}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.content

    def create_closing(self, week_start: str, note: str) -> dict:
        resp = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": week_start,
                "note": note,
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    def test_time_correction_validation_reject_and_approve_preserves_original(self):
        order_no = "PO-TIME-VALID"
        self.submit_order(order_no, purchased_at="2026-12-01T09:00:00+08:00")
        path = f"/api/v1/orders/{order_no}/review-events"
        admin_path = f"/api/v1/admin/orders/{order_no}/review-events"

        invalid_cases = [
            {"reason": "未来时间", "changes": {"purchased_at": "2027-01-04T09:00:00+08:00"}},
            {"reason": "格式错误", "changes": {"purchased_at": "2026-12-02 09:00"}},
            {"reason": "空时间", "changes": {"purchased_at": "  "}},
            {"reason": "没有变化", "changes": {"purchased_at": "2026-12-01T09:00:00+08:00"}},
            {"reason": "夹带金额", "changes": {"purchased_at": "2026-12-02T09:00:00+08:00", "paid": "1"}},
            {"reason": "空变更", "changes": {}},
            {"reason": "  ", "changes": {"purchased_at": "2026-12-02T09:00:00+08:00"}},
        ]
        for index, case in enumerate(invalid_cases):
            with self.subTest(case=case):
                resp = self.client.post(
                    path,
                    json=dict(
                        {"event_id": f"BAD-TIME-{index}", "action": "purchaser_correction_request"},
                        **case,
                    ),
                    headers=self.headers(self.token_a),
                )
                self.assertEqual(resp.status_code, 422, resp.text)

        # 管理员不能冒充采购人申请；采购人乙不能改甲的单
        self.assertEqual(
            self.admin_post(
                admin_path,
                {
                    "event_id": "BAD-ADMIN-REQUEST",
                    "action": "purchaser_correction_request",
                    "reason": "越权",
                    "changes": {"purchased_at": "2026-12-02T09:00:00+08:00"},
                },
            ).status_code,
            422,
        )
        self.assertEqual(
            self.client.post(
                path,
                json={
                    "event_id": "BAD-B-REQUEST",
                    "action": "purchaser_correction_request",
                    "reason": "越权",
                    "changes": {"purchased_at": "2026-12-02T09:00:00+08:00"},
                },
                headers=self.headers(self.token_b),
            ).status_code,
            403,
        )

        # 申请 → 驳回：当前有效值与原周归属不动
        requested = self.purchaser_request(
            order_no,
            {
                "event_id": "REQ-TIME-REJECT",
                "action": "purchaser_correction_request",
                "reason": "日期抄错",
                "changes": {"purchased_at": "2026-12-05T10:30:00+08:00"},
            },
        )
        self.assertEqual(requested.status_code, 200, requested.text)
        self.assertEqual(requested.json()["correction_status"], "pending")
        self.assertEqual(requested.json()["effective_order"]["purchased_at"], "2026-12-01T01:00:00+00:00")
        self.assertEqual(requested.json()["week_start"], "2026-11-30")
        rejected = self.admin_review_event(
            order_no,
            {
                "event_id": "DEC-TIME-REJECT",
                "action": "admin_correction_reject",
                "request_event_id": "REQ-TIME-REJECT",
                "reason": "小票日期与申请不符",
                "basis": "核对原始小票",
            },
        )
        self.assertEqual(rejected.status_code, 200, rejected.text)
        self.assertEqual(rejected.json()["correction_status"], "rejected")
        self.assertEqual(rejected.json()["effective_order"]["purchased_at"], "2026-12-01T01:00:00+00:00")
        self.assertEqual(rejected.json()["week_start"], "2026-11-30")
        rejected_detail = self.admin_detail(order_no)
        self.assertEqual(rejected_detail["purchased_at"], "2026-12-01T01:00:00+00:00")
        self.assertEqual(rejected_detail["effective_order"]["effective_version"], 0)

        # 再申请 → 批准：追加生效版本，保留原值、人员、时间、原因、依据
        requested_again = self.purchaser_request(
            order_no,
            {
                "event_id": "REQ-TIME-APPROVE",
                "action": "purchaser_correction_request",
                "reason": "小票实际采购日期为12月5日",
                "changes": {"purchased_at": "2026-12-05T10:30:00+08:00"},
            },
        )
        self.assertEqual(requested_again.status_code, 200, requested_again.text)
        approved = self.admin_review_event(
            order_no,
            {
                "event_id": "DEC-TIME-APPROVE",
                "action": "admin_correction",
                "request_event_id": "REQ-TIME-APPROVE",
                "reason": "核对小票后同意改期",
                "basis": "小票日期 2026-12-05 10:30",
            },
        )
        self.assertEqual(approved.status_code, 200, approved.text)
        state = approved.json()
        self.assertEqual(state["correction_status"], "approved")
        self.assertEqual(state["effective_order"]["purchased_at"], "2026-12-05T02:30:00+00:00")
        self.assertEqual(state["effective_order"]["original_purchased_at"], "2026-12-01T01:00:00+00:00")
        self.assertTrue(state["effective_order"]["purchased_at_changed"])
        self.assertEqual(state["week_start"], "2026-11-30")
        latest = state["effective_order"]["latest_correction"]
        self.assertEqual(latest["actor"], self.token_admin_user())
        self.assertEqual(latest["reason"], "核对小票后同意改期")
        self.assertEqual(latest["basis"], "小票日期 2026-12-05 10:30")
        self.assertEqual(latest["purchased_at"]["before"], "2026-12-01T01:00:00+00:00")
        self.assertEqual(latest["purchased_at"]["after"], "2026-12-05T02:30:00+00:00")
        self.assertIsNotNone(latest["created_at_beijing"])
        requests = {item["event_id"]: item for item in state["correction_requests"]}
        self.assertEqual(requests["REQ-TIME-APPROVE"]["status"], "approved")
        self.assertEqual(requests["REQ-TIME-APPROVE"]["decided_by"], self.token_admin_user())
        self.assertEqual(requests["REQ-TIME-REJECT"]["status"], "rejected")

        # 原单明细、金额、照片、流水不因时间更正改变
        detail = self.admin_detail(order_no)
        self.assertEqual(detail["paid"], "560.00")
        self.assertEqual(detail["order_detail"]["items"][0]["qty"], "20")
        self.assertEqual(detail["original_purchased_at"], "2026-12-01T01:00:00+00:00")
        self.assertEqual(detail["purchase_date_beijing"], "2026-12-05")
        self.assertEqual(detail["order_detail"]["purchased_at"], "2026-12-01T01:00:00+00:00")

    @staticmethod
    def token_admin_user() -> str:
        # 测试服务器创建的管理员用户名固定为 admin_a（见 Stage3ApiBase.setUp）。
        return "admin_a"

    @patch(
        "purchase_api._now_utc",
        return_value=datetime(2027, 1, 5, 2, 0, tzinfo=timezone.utc),
    )
    @patch("purchase_api._current_beijing_week_start", return_value=date(2027, 1, 4))
    @patch(
        "purchase_stage3._utcnow",
        return_value=datetime(2027, 1, 5, 2, 0, tzinfo=timezone.utc),
    )
    def test_a07_cross_year_cross_month_cross_week_reconfirmation_and_old_closing(
        self, _mock_utcnow, _mock_week_start, _mock_now_utc
    ):
        moved = "PO-TIME-A07"
        anchor = "PO-TIME-A07-ANCHOR"
        self.submit_order(moved, purchased_at="2027-01-04T09:15:00+08:00")
        self.submit_order(anchor, purchased_at="2026-12-30T08:00:00+08:00")
        self.reweigh(
            self.token_a,
            moved,
            "RW-TIME-A07-1",
            1,
            "10",
            "公斤",
            0,
            weighed_at="2027-01-04T09:45:00+08:00",
        )
        self.upload_full_evidence(self.token_a, moved, line_versions={1: 1}, prefix="TIME-A07")
        before = self.admin_detail(moved)
        photo_before = sorted(
            (p["photo_id"], p["category"], p["taken_at"], p.get("original_sha256"), p.get("watermarked_sha256"))
            for p in before["photos"]
        )
        self.assertEqual(before["purchase_date_beijing"], "2027-01-04")

        # 测试时钟模拟到 2027-01-05（北京时间）：两周均已发生，可按正式接口确认。
        self.assertEqual(self.confirm_week(self.token_a, OLD_WEEK, reason="原始1月周确认").status_code, 200)
        self.assertEqual(self.confirm_week(self.token_a, NEW_WEEK, reason="原12月周确认").status_code, 200)
        self.assertEqual(self.weekly_status(OLD_WEEK)["status"], "confirmed")
        self.assertEqual(self.weekly_status(NEW_WEEK)["status"], "confirmed")
        closing_old = self.create_closing(OLD_WEEK, "改期前旧周封账 v1")
        closing_new = self.create_closing(NEW_WEEK, "改期前新周封账 v1")
        old_excel_before = self.export_excel(f"closing_id={closing_old['closing_id']}")
        old_zip_before = self.export_photos(f"closing_id={closing_old['closing_id']}")
        new_excel_before = self.export_excel(f"closing_id={closing_new['closing_id']}")
        new_zip_before = self.export_photos(f"closing_id={closing_new['closing_id']}")
        old_hashes = (
            hashlib.sha256(old_excel_before).hexdigest(),
            hashlib.sha256(old_zip_before).hexdigest(),
        )
        new_hashes = (
            hashlib.sha256(new_excel_before).hexdigest(),
            hashlib.sha256(new_zip_before).hexdigest(),
        )

        # 提交采购时间更正，申请中仍按原有效值归账，两已确认周不变
        request = self.purchaser_request(
            moved,
            {
                "event_id": "REQ-TIME-A07",
                "action": "purchaser_correction_request",
                "reason": "小票实际日期是2026年12月31日，先前误录成2027年1月4日",
                "changes": {"purchased_at": "2026-12-31T09:15:00+08:00"},
            },
        )
        self.assertEqual(request.status_code, 200, request.text)
        self.assertEqual(request.json()["correction_status"], "pending")
        self.assertEqual(request.json()["effective_order"]["purchased_at"], "2027-01-04T01:15:00+00:00")
        self.assertEqual(request.json()["pending_correction_request"]["changes"]["purchased_at"], "2026-12-31T01:15:00+00:00")
        self.assertEqual(self.weekly_status(OLD_WEEK)["status"], "confirmed")
        self.assertEqual(self.weekly_status(NEW_WEEK)["status"], "confirmed")

        # 管理员批准：新日期跨年、跨月、跨周生效
        approved = self.admin_review_event(
            moved,
            {
                "event_id": "DEC-TIME-A07",
                "action": "admin_correction",
                "request_event_id": "REQ-TIME-A07",
                "reason": "核对小票确认应改为2026年12月31日",
                "basis": "小票打印日期 2026-12-31 09:15",
            },
        )
        self.assertEqual(approved.status_code, 200, approved.text)
        state = approved.json()
        self.assertEqual(state["correction_status"], "approved")
        self.assertEqual(state["effective_order"]["purchased_at"], "2026-12-31T01:15:00+00:00")
        self.assertEqual(state["effective_order"]["original_purchased_at"], "2027-01-04T01:15:00+00:00")
        self.assertEqual(state["week_start"], NEW_WEEK)
        self.assertEqual(state["week_end"], "2027-01-03")

        # 旧周不再有数据：撤下确认，但不得把无数据当作零采购；新周有新增版本，需重新确认
        old_status = self.weekly_status(OLD_WEEK)
        self.assertEqual(old_status["status"], "not_received")
        self.assertFalse(old_status["confirmed"])
        self.assertFalse(old_status["has_data"])
        self.assertTrue(old_status["confirmation_invalidated"])
        self.assertIn("不代表零采购", old_status["invalidated_reason"])
        self.assertNotEqual(self.confirm_week(self.token_a, OLD_WEEK, reason="不得确认零采购").status_code, 200)
        new_status = self.weekly_status(NEW_WEEK)
        self.assertEqual(new_status["status"], "needs_reconfirmation")
        self.assertTrue(new_status["needs_reconfirmation"])
        self.assertFalse(new_status["confirmed"])
        self.assertEqual(new_status["order_count"], 2)
        reconfirm = self.confirm_week(self.token_a, NEW_WEEK, reason="改期后重新核对12月31日所属周")
        self.assertEqual(reconfirm.status_code, 200, reconfirm.text)
        self.assertEqual(self.weekly_status(NEW_WEEK)["status"], "confirmed")
        self.assertEqual(self.weekly_status(NEW_WEEK)["order_count"], 2)

        # 实时账：12月含改期单且只计一次；1月不再出现；原图时间原样保留
        detail = self.admin_detail(moved)
        self.assertEqual(detail["purchase_date_beijing"], "2026-12-31")
        self.assertEqual(detail["original_purchased_at"], "2027-01-04T01:15:00+00:00")
        photo_after = sorted(
            (p["photo_id"], p["category"], p["taken_at"], p.get("original_sha256"), p.get("watermarked_sha256"))
            for p in detail["photos"]
        )
        self.assertEqual(photo_after, photo_before)
        self.assertEqual(detail["paid"], "560.00")
        self.assertEqual(detail["subtotal_total"], "560.00")

        live_dec_excel = self.export_excel("month=2026-12")
        live_dec_texts = sheet_texts(live_dec_excel, "明细")
        self.assertEqual(live_dec_texts.count(moved), 1)
        self.assertIn(anchor, live_dec_texts)
        live_jan_excel = self.export_excel("month=2027-01")
        live_jan_texts = sheet_texts(live_jan_excel, "明细")
        self.assertNotIn(moved, live_jan_texts)
        self.assertNotIn(anchor, live_jan_texts)

        live_dec_zip = self.export_photos("month=2026-12")
        with zipfile.ZipFile(io.BytesIO(live_dec_zip)) as archive:
            names = archive.namelist()
            moved_entries = [n for n in names if moved in n]
            self.assertTrue(moved_entries)
            self.assertTrue(all("/2026-12/" in n and "/2026-12-31/" in n for n in moved_entries))
            self.assertFalse(any("/2027-01/" in n and moved in n for n in names))
        live_jan_zip = self.export_photos("month=2027-01")
        with zipfile.ZipFile(io.BytesIO(live_jan_zip)) as archive:
            names = archive.namelist()
            self.assertFalse(any(moved in n for n in names))
            self.assertFalse(any(anchor in n for n in names))

        # 旧封账版仍可重导且字节哈希完全一致（旧周保留原日期与资料，新周旧版也不混入改期单）
        old_excel_after = self.export_excel(f"closing_id={closing_old['closing_id']}")
        old_zip_after = self.export_photos(f"closing_id={closing_old['closing_id']}")
        new_excel_after = self.export_excel(f"closing_id={closing_new['closing_id']}")
        new_zip_after = self.export_photos(f"closing_id={closing_new['closing_id']}")
        self.assertEqual(
            (hashlib.sha256(old_excel_after).hexdigest(), hashlib.sha256(old_zip_after).hexdigest()),
            old_hashes,
        )
        self.assertEqual(
            (hashlib.sha256(new_excel_after).hexdigest(), hashlib.sha256(new_zip_after).hexdigest()),
            new_hashes,
        )
        self.assertIn(moved, sheet_texts(old_excel_after, "明细"))
        self.assertNotIn(moved, sheet_texts(new_excel_after, "明细"))
        with zipfile.ZipFile(io.BytesIO(old_zip_after)) as archive:
            self.assertTrue(any("/2027-01/" in n and "/2027-01-04/" in n and moved in n for n in archive.namelist()))
        # 旧周实时账已无有效单，原旧封账版仍可按原日期重导
        live_old_week_excel = self.export_excel(f"week_start={OLD_WEEK}")
        self.assertNotIn(moved, sheet_texts(live_old_week_excel, "明细"))


if __name__ == "__main__":
    unittest.main()