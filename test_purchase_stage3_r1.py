"""第三阶段 R1 返工后端测试：作废资金流水保护、更正申请与管理员复核、封账旧版确定性。

全部使用临时 SQLite、临时照片目录和虚构数据，不访问正式数据。
"""

from __future__ import annotations

import hashlib
import io
import unittest
import warnings
import zipfile
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from pathlib import Path

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from openpyxl import load_workbook

from purchase_export import EXCEL_SHEETS
from purchase_stage3 import ReviewEvent
from test_purchase_stage3 import Stage3ApiBase, order_payload

WEEK = "2026-11-30"
WEEK_END = "2026-12-06"


class R1Base(Stage3ApiBase):
    def add_finance(
        self,
        order_no: str,
        entry_id: str,
        entry_type: str,
        amount: str,
        *,
        entry_date: str = "2026-12-02",
        basis: str = "R1 虚构流水依据",
        note: str = "",
    ):
        return self.admin_post(
            f"/api/v1/admin/orders/{order_no}/finance/entries",
            {
                "entry_id": entry_id,
                "entry_type": entry_type,
                "amount": amount,
                "entry_date": entry_date,
                "basis": basis,
                "note": note,
            },
        )

    def submit_old_week_beef(self, order_no: str, **overrides) -> dict:
        payload = order_payload(
            order_no,
            source="虚构城西李记牛肉铺",
            merchant="虚构城西李记牛肉铺",
            difference_reason="商家抹零",
            purchased_at="2026-12-01T09:00:00+08:00",
            items=[{"name": "牛肉", "qty": "20", "unit": "斤", "price": "28"}],
            paid="560",
            refund="0",
            reimbursed="0",
        )
        payload.update(overrides)
        return self.submit(self.token_a, payload)

    def full_beef_evidence(self, order_no: str, prefix: str) -> None:
        self.reweigh(
            self.token_a,
            order_no,
            f"RW-{prefix}-1",
            1,
            "9.5",
            "公斤",
            0,
            weighed_at="2026-12-01T11:00:00+08:00",
        )
        self.upload_full_evidence(
            self.token_a,
            order_no,
            line_versions={1: 1},
            prefix=prefix,
        )

    def confirm_old_week(self, reason: str = "R1 所属周核对完成"):
        return self.confirm_week(self.token_a, WEEK, reason=reason)

    def create_closing_v1(self, note: str = "R1 首次封账"):
        resp = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": WEEK,
                "note": note,
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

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

    def detail(self, order_no: str) -> dict:
        resp = self.client.get(
            f"/api/v1/admin/orders/{order_no}/detail",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()


class VoidFinanceGuardTests(R1Base):
    def test_void_with_refund_or_reimbursement_flows_is_rejected_and_accounts_stay_complete(self):
        order_no = "PO-R1-VOID-FLOW"
        self.submit_old_week_beef(order_no)
        self.full_beef_evidence(order_no, "VF")
        # 事后退款 28 + 报销 500：未报销 = 560 - 28 - 500 = 32
        self.assertEqual(self.add_finance(order_no, "FIN-R1-REFUND", "refund", "28").status_code, 200)
        self.assertEqual(self.add_finance(order_no, "FIN-R1-REIMB", "reimbursement", "500").status_code, 200)
        self.assertEqual(self.confirm_old_week().status_code, 200)
        closing_v1 = self.create_closing_v1("作废拦截前封账")
        closing_excel_before = self.export_excel(f"closing_id={closing_v1['closing_id']}")
        closing_hash_before = hashlib.sha256(closing_excel_before).hexdigest()

        before = self.detail(order_no)
        self.assertFalse(before["voided"])
        self.assertEqual(before["subtotal_total"], "560.00")
        self.assertEqual(before["total_refund"], "28.00")
        self.assertEqual(before["reimbursed"], "500.00")
        self.assertEqual(before["unreimbursed"], "32.00")
        events_before = len(before["review"]["review_history"])

        void_payload = {
            "event_id": "EV-R1-VOID-1",
            "action": "admin_void",
            "reason": "误以为重复录单",
            "basis": "R1 作废保护测试",
        }
        rejected = self.admin_post(f"/api/v1/admin/orders/{order_no}/review-events", void_payload)
        self.assertEqual(rejected.status_code, 409, rejected.text)
        detail_text = rejected.json()["detail"]
        self.assertIn("禁止直接作废", detail_text)
        self.assertIn("后续退款 28.00 元", detail_text)
        self.assertIn("报销 500.00 元", detail_text)

        # 重复提交（同编号 / 不同编号）仍被拒绝，且不产生 admin_void 事件
        same_again = self.admin_post(f"/api/v1/admin/orders/{order_no}/review-events", void_payload)
        self.assertEqual(same_again.status_code, 409)
        other_again = self.admin_post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            dict(void_payload, event_id="EV-R1-VOID-2"),
        )
        self.assertEqual(other_again.status_code, 409)

        # 并发作废尝试：全部 409，不能有任何一个成功
        def attempt(index: int):
            client = self.app.state
            del client
            return self.client.post(
                f"/api/v1/admin/orders/{order_no}/review-events",
                json=dict(void_payload, event_id=f"EV-R1-VOID-C{index}"),
                headers=self.headers(self.token_admin),
            )

        with ThreadPoolExecutor(max_workers=6) as pool:
            results = list(pool.map(attempt, range(6)))
        self.assertEqual([r.status_code for r in results], [409] * 6)

        after = self.detail(order_no)
        self.assertFalse(after["voided"])
        self.assertEqual(len(after["review"]["review_history"]), events_before)
        self.assertFalse(any(e["action"] == "admin_void" for e in after["review"]["review_history"]))
        self.assertEqual(after["subtotal_total"], "560.00")
        self.assertEqual(after["total_refund"], "28.00")
        self.assertEqual(after["reimbursed"], "500.00")
        self.assertEqual(after["unreimbursed"], "32.00")
        self.assertEqual(after["finance"], before["finance"])

        # 看板汇总与未结清单保持完整
        dashboard = self.client.get(
            f"/api/v1/admin/dashboard?week_start={WEEK}",
            headers=self.headers(self.token_admin),
        ).json()
        summary = dashboard["summary"]
        self.assertEqual(summary["active_order_count"], 1)
        self.assertEqual(summary["voided_order_count"], 0)
        self.assertEqual(summary["subtotal_total"], "560.00")
        self.assertEqual(summary["total_refund_total"], "28.00")
        self.assertEqual(summary["reimbursed_total"], "500.00")
        self.assertEqual(summary["unreimbursed_total"], "32.00")
        self.assertEqual(summary["voided_with_finance_order_count"], 0)
        self.assertEqual(len(dashboard["unsettled_orders"]), 1)
        self.assertEqual(dashboard["unsettled_orders"][0]["unreimbursed"], "32.00")
        self.assertFalse(any(a["type"] == "voided" for a in dashboard["anomalies"]))
        # 历史流水一条不少
        ledger_types = [
            e["entry_type"]
            for e in next(o for o in dashboard["orders"] if o["order_no"] == order_no)["finance"]["entries"]
        ]
        self.assertEqual(ledger_types, ["advance", "refund", "reimbursement"])

        # 封账 v1 重导字节不变
        closing_excel_after = self.export_excel(f"closing_id={closing_v1['closing_id']}")
        self.assertEqual(hashlib.sha256(closing_excel_after).hexdigest(), closing_hash_before)

    def test_clean_order_void_is_idempotent_duplicate_rejected_and_concurrent_only_one_succeeds(self):
        order_no = "PO-R1-VOID-CLEAN"
        self.submit(
            self.token_a,
            order_payload(
                order_no,
                source="虚构南门粮油店",
                merchant="虚构南门粮油店",
                difference_reason="",
                purchased_at="2026-12-03T09:00:00+08:00",
                items=[{"name": "食用油", "qty": "1", "unit": "桶", "price": "85"}],
                paid="85",
                refund="0",
                reimbursed="0",
            ),
        )
        base = {
            "action": "admin_void",
            "reason": "重复录单",
            "basis": "R1 作废幂等测试",
        }
        # 并发不同 event_id：只允许一个成功，其余 409
        def attempt(index: int):
            return self.client.post(
                f"/api/v1/admin/orders/{order_no}/review-events",
                json=dict(base, event_id=f"EV-R1-CLEAN-{index}"),
                headers=self.headers(self.token_admin),
            )

        with ThreadPoolExecutor(max_workers=5) as pool:
            results = list(pool.map(attempt, range(5)))
        statuses = sorted(r.status_code for r in results)
        self.assertEqual(statuses, [200, 409, 409, 409, 409])

        detail = self.detail(order_no)
        void_events = [e for e in detail["review"]["review_history"] if e["action"] == "admin_void"]
        self.assertEqual(len(void_events), 1)
        self.assertTrue(detail["voided"])
        winner_id = void_events[0]["event_id"]

        # 同 event_id 同内容重放：幂等，不再追加版本
        replay = self.admin_post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            dict(base, event_id=winner_id),
        )
        self.assertEqual(replay.status_code, 200, replay.text)
        self.assertFalse(replay.json()["created"])
        self.assertEqual(replay.json()["event"]["version"], void_events[0]["version"])

        # 同 event_id 改内容：冲突
        changed = self.admin_post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            dict(base, event_id=winner_id, reason="改了原因"),
        )
        self.assertEqual(changed.status_code, 409)

        # 已作废单：重复作废（新编号）、记流水、更正、采购人申请一律拒绝
        dup = self.admin_post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            dict(base, event_id="EV-R1-CLEAN-AGAIN"),
        )
        self.assertEqual(dup.status_code, 409)
        self.assertIn("不能重复作废", dup.json()["detail"])
        self.assertEqual(self.add_finance(order_no, "FIN-R1-AFTER-VOID", "reimbursement", "10", entry_date="2026-12-03").status_code, 409)
        self.assertEqual(
            self.admin_post(
                f"/api/v1/admin/orders/{order_no}/review-events",
                {
                    "event_id": "EV-R1-AFTER-VOID-CORR",
                    "action": "admin_correction",
                    "reason": "x",
                    "basis": "y",
                    "changes": {"merchant": "改名"},
                },
            ).status_code,
            409,
        )
        self.assertEqual(
            self.client.post(
                f"/api/v1/orders/{order_no}/review-events",
                json={
                    "event_id": "EV-R1-AFTER-VOID-REQ",
                    "action": "purchaser_correction_request",
                    "reason": "数量误录",
                    "changes": {"lines": [{"line_no": 1, "qty": "2"}]},
                },
                headers=self.headers(self.token_a),
            ).status_code,
            409,
        )
        # 已作废单不能复核通过
        self.assertEqual(
            self.admin_post(
                f"/api/v1/admin/orders/{order_no}/review-events",
                {
                    "event_id": "EV-R1-AFTER-VOID-ACCEPT",
                    "action": "admin_accept",
                    "review_method": "document_check",
                    "basis": "不应通过",
                },
            ).status_code,
            409,
        )
        self.assertEqual(len(self.detail(order_no)["review"]["review_history"]), 1)


class CorrectionRequestTests(R1Base):
    def test_validation_permissions_and_unknown_request(self):
        order_no = "PO-R1-CORR-VALID"
        self.submit_old_week_beef(order_no)
        path = f"/api/v1/orders/{order_no}/review-events"
        admin_path = f"/api/v1/admin/orders/{order_no}/review-events"
        good = {"lines": [{"line_no": 1, "qty": "18"}]}

        # 采购人不能直接走管理员更正；管理员不能冒充采购人申请
        self.assertEqual(
            self.client.post(
                path,
                json={"event_id": "BAD-1", "action": "admin_correction", "reason": "x", "basis": "y", "changes": good},
                headers=self.headers(self.token_a),
            ).status_code,
            422,
        )
        self.assertEqual(
            self.admin_post(
                admin_path,
                {
                    "event_id": "BAD-2",
                    "action": "purchaser_correction_request",
                    "reason": "数量误录",
                    "changes": good,
                },
            ).status_code,
            422,
        )
        # 采购人 B 不能修改采购人 A 的单据
        self.assertEqual(
            self.client.post(
                path,
                json={
                    "event_id": "BAD-B",
                    "action": "purchaser_correction_request",
                    "reason": "越权",
                    "changes": good,
                },
                headers=self.headers(self.token_b),
            ).status_code,
            403,
        )

        invalid_cases = [
            # 浮点数（非字符串）
            {"reason": "单价录成浮点", "changes": {"lines": [{"line_no": 1, "price": 30.5}]}},
            # 非法字符串
            {"reason": "负数量", "changes": {"lines": [{"line_no": 1, "qty": "-1"}]}},
            {"reason": "零数量", "changes": {"lines": [{"line_no": 1, "qty": "0"}]}},
            {"reason": "科学计数", "changes": {"lines": [{"line_no": 1, "qty": "1e2"}]}},
            # 不允许改单位/品名/金额
            {"reason": "改单位", "changes": {"lines": [{"line_no": 1, "unit": "公斤"}]}},
            {"reason": "改品名", "changes": {"lines": [{"line_no": 1, "name": "猪肉"}]}},
            {"reason": "改应计", "changes": {"paid": "1"}},
            # 行号越界 / 重复行 / 空
            {"reason": "越界", "changes": {"lines": [{"line_no": 2, "qty": "18"}]}},
            {"reason": "重复行", "changes": {"lines": [{"line_no": 1, "qty": "18"}, {"line_no": 1, "price": "30"}]}},
            {"reason": "空行", "changes": {"lines": []}},
            # 原因必填
            {"reason": "  ", "changes": good},
            # 与原值相同
            {"reason": "没变化", "changes": {"lines": [{"line_no": 1, "qty": "20", "price": "28"}]}},
        ]
        for index, case in enumerate(invalid_cases):
            with self.subTest(case=case):
                resp = self.client.post(
                    path,
                    json=dict(
                        {
                            "event_id": f"BAD-INVALID-{index}",
                            "action": "purchaser_correction_request",
                        },
                        **case,
                    ),
                    headers=self.headers(self.token_a),
                )
                self.assertEqual(resp.status_code, 422, resp.text)
        self.assertEqual(self.detail(order_no)["review"]["review_history"], [])

        # 管理员复核/驳回不存在的申请
        self.assertEqual(
            self.admin_post(
                admin_path,
                {
                    "event_id": "BAD-REJ-404",
                    "action": "admin_correction_reject",
                    "request_event_id": "NO-SUCH-REQUEST",
                    "reason": "x",
                    "basis": "y",
                },
            ).status_code,
            404,
        )
        self.assertEqual(
            self.admin_post(
                admin_path,
                {
                    "event_id": "BAD-CORR-404",
                    "action": "admin_correction",
                    "request_event_id": "NO-SUCH-REQUEST",
                    "reason": "x",
                    "basis": "y",
                },
            ).status_code,
            404,
        )
        # 驳回必须填原因与依据
        self.assertEqual(
            self.admin_post(
                admin_path,
                {
                    "event_id": "BAD-REJ-NO-REASON",
                    "action": "admin_correction_reject",
                    "request_event_id": "X",
                },
            ).status_code,
            422,
        )

    def test_request_reject_resubmit_approve_rereview_reconfirm_and_old_closing_immutable(self):
        order_no = "PO-R1-CORR-MAIN"
        self.submit_old_week_beef(order_no)
        self.full_beef_evidence(order_no, "CM")
        self.assertEqual(self.add_finance(order_no, "FIN-R1-CM-REFUND", "refund", "28").status_code, 200)
        self.assertEqual(self.add_finance(order_no, "FIN-R1-CM-REIMB", "reimbursement", "500").status_code, 200)

        # 管理员先完成资料核对（已复核）
        accept = self.admin_post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            {
                "event_id": "EV-R1-CM-ACCEPT",
                "action": "admin_accept",
                "review_method": "document_check",
                "basis": "核对小票与复称无误",
            },
        )
        self.assertEqual(accept.status_code, 200, accept.text)
        self.assertEqual(accept.json()["status"], "reviewed")
        # 采购人确认所属周
        self.assertEqual(self.confirm_old_week().status_code, 200)
        confirmed = self.client.get(
            f"/api/v1/weekly-confirmations/status?week_start={WEEK}",
            headers=self.headers(self.token_a),
        ).json()
        self.assertEqual(confirmed["status"], "confirmed")

        # 封账 v1 并记录导出的字节哈希
        closing_v1 = self.create_closing_v1("更正前封账 v1")
        v1_excel_before = self.export_excel(f"closing_id={closing_v1['closing_id']}")
        v1_zip_before = self.export_photos(f"closing_id={closing_v1['closing_id']}")
        v1_excel_hash = hashlib.sha256(v1_excel_before).hexdigest()
        v1_zip_hash = hashlib.sha256(v1_zip_before).hexdigest()

        order_path = f"/api/v1/orders/{order_no}/review-events"
        admin_path = f"/api/v1/admin/orders/{order_no}/review-events"

        # 采购人提交更正申请：数量 20→18 斤，单价 28→30 元
        request_body = {
            "event_id": "EV-R1-CM-REQ-1",
            "action": "purchaser_correction_request",
            "reason": "小票显示应为 18 斤、单价 30 元，原录入有误",
            "basis": "对照虚构小票原件",
            "changes": {"lines": [{"line_no": 1, "qty": "18", "price": "30"}]},
        }
        request = self.client.post(order_path, json=request_body, headers=self.headers(self.token_a))
        self.assertEqual(request.status_code, 200, request.text)
        state = request.json()
        self.assertEqual(state["status"], "reviewed")  # 申请未改变有效内容，原核对指纹仍一致
        pending = state["pending_correction_request"]
        self.assertIsNotNone(pending)
        self.assertEqual(pending["status"], "pending")
        self.assertEqual(pending["event_id"], "EV-R1-CM-REQ-1")
        self.assertEqual(pending["actor"], "buyer_a")
        self.assertEqual(pending["reason"], request_body["reason"])
        self.assertEqual(pending["basis"], "对照虚构小票原件")
        self.assertTrue(pending["created_at_beijing"])
        self.assertEqual(
            pending["diff"],
            [
                {"line_no": 1, "field": "qty", "before": "20", "after": "18"},
                {"line_no": 1, "field": "price", "before": "28", "after": "30"},
            ],
        )
        self.assertEqual(pending["snapshot"]["subtotal_total"], "560.00")
        self.assertEqual(pending["snapshot"]["lines"][0]["qty"], "20")
        self.assertEqual(pending["snapshot"]["lines"][0]["price"], "28")
        # 原单、有效单、流水均未被申请改动
        unchanged = self.detail(order_no)
        self.assertEqual(unchanged["subtotal_total"], "560.00")
        self.assertEqual(unchanged["effective_order"]["items"][0]["qty"], "20")
        self.assertEqual(unchanged["total_refund"], "28.00")
        self.assertEqual(unchanged["reimbursed"], "500.00")
        self.assertEqual(unchanged["unreimbursed"], "32.00")
        self.assertIn("correction_request", [a["type"] for a in unchanged["anomalies"]])
        # 申请待复核不使已确认的所属周失效
        still_confirmed = self.client.get(
            f"/api/v1/weekly-confirmations/status?week_start={WEEK}",
            headers=self.headers(self.token_a),
        ).json()
        self.assertEqual(still_confirmed["status"], "confirmed")

        # 同单再次申请：已有待复核申请 → 409
        dup_req = self.client.post(
            order_path,
            json=dict(request_body, event_id="EV-R1-CM-REQ-DUP"),
            headers=self.headers(self.token_a),
        )
        self.assertEqual(dup_req.status_code, 409)
        self.assertIn("待管理员复核", dup_req.json()["detail"])
        # 同 event_id 同内容重放：幂等返回 created False
        replay_req = self.client.post(order_path, json=request_body, headers=self.headers(self.token_a))
        self.assertEqual(replay_req.status_code, 200, replay_req.text)
        self.assertFalse(replay_req.json()["created"])
        self.assertEqual(len(replay_req.json()["correction_requests"]), 1)

        # 管理员驳回第一次申请（不改有效内容）
        reject = self.admin_post(
            admin_path,
            {
                "event_id": "EV-R1-CM-REJECT-1",
                "action": "admin_correction_reject",
                "request_event_id": "EV-R1-CM-REQ-1",
                "reason": "暂未看到小票，先按原单保留",
                "basis": "电话核对商户待补小票",
            },
        )
        self.assertEqual(reject.status_code, 200, reject.text)
        rejected = reject.json()
        self.assertIsNone(rejected["pending_correction_request"])
        self.assertEqual(rejected["status"], "reviewed")
        self.assertEqual(rejected["correction_requests"][0]["status"], "rejected")
        self.assertEqual(rejected["correction_requests"][0]["decision_event_id"], "EV-R1-CM-REJECT-1")
        self.assertEqual(self.detail(order_no)["effective_order"]["items"][0]["qty"], "20")
        self.assertNotIn("correction_request", [a["type"] for a in self.detail(order_no)["anomalies"]])
        # 已驳回的申请不能再次通过或重复驳回
        self.assertEqual(
            self.admin_post(
                admin_path,
                {
                    "event_id": "EV-R1-CM-APPROVE-OLD",
                    "action": "admin_correction",
                    "request_event_id": "EV-R1-CM-REQ-1",
                    "reason": "x",
                    "basis": "y",
                },
            ).status_code,
            409,
        )
        self.assertEqual(
            self.admin_post(
                admin_path,
                {
                    "event_id": "EV-R1-CM-REJECT-OLD",
                    "action": "admin_correction_reject",
                    "request_event_id": "EV-R1-CM-REQ-1",
                    "reason": "x",
                    "basis": "y",
                },
            ).status_code,
            409,
        )

        # 采购人补充小票说明后重新提交
        request2_body = {
            "event_id": "EV-R1-CM-REQ-2",
            "action": "purchaser_correction_request",
            "reason": "已补拍小票：应为 18 斤、单价 30 元",
            "basis": "小票照片已上传",
            "changes": {"lines": [{"line_no": 1, "qty": "18", "price": "30"}]},
        }
        request2 = self.client.post(order_path, json=request2_body, headers=self.headers(self.token_a))
        self.assertEqual(request2.status_code, 200, request2.text)
        self.assertEqual(request2.json()["pending_correction_request"]["event_id"], "EV-R1-CM-REQ-2")
        # 复核申请时不允许另填 changes
        self.assertEqual(
            self.admin_post(
                admin_path,
                {
                    "event_id": "EV-R1-CM-APPROVE-BAD",
                    "action": "admin_correction",
                    "request_event_id": "EV-R1-CM-REQ-2",
                    "reason": "x",
                    "basis": "y",
                    "changes": {"lines": [{"line_no": 1, "qty": "17"}]},
                },
            ).status_code,
            422,
        )

        approve_body = {
            "event_id": "EV-R1-CM-APPROVE-2",
            "action": "admin_correction",
            "request_event_id": "EV-R1-CM-REQ-2",
            "reason": "复核小票与商户确认，同意更正",
            "basis": "小票原件与复称照片一致",
        }
        approve = self.admin_post(admin_path, approve_body)
        self.assertEqual(approve.status_code, 200, approve.text)
        approved = approve.json()
        self.assertEqual(approved["status"], "needs_rereview")
        self.assertTrue(approved["needs_rereview"])
        self.assertIsNone(approved["pending_correction_request"])
        self.assertEqual(approved["correction_requests"][-1]["status"], "approved")
        self.assertEqual(approved["correction_requests"][-1]["decision_event_id"], "EV-R1-CM-APPROVE-2")
        self.assertEqual(approved["event"]["version"], 5)

        # 同 event_id 幂等重放；不同 event_id 再次处理同一申请 → 409
        replay_approve = self.admin_post(admin_path, approve_body)
        self.assertEqual(replay_approve.status_code, 200, replay_approve.text)
        self.assertFalse(replay_approve.json()["created"])
        self.assertEqual(
            self.admin_post(
                admin_path,
                dict(approve_body, event_id="EV-R1-CM-APPROVE-DUP"),
            ).status_code,
            409,
        )

        updated = self.detail(order_no)
        effective = updated["effective_order"]
        self.assertEqual(effective["items"][0]["qty"], "18")
        self.assertEqual(effective["items"][0]["price"], "30")
        self.assertEqual(effective["items"][0]["subtotal"], "540.00")
        self.assertEqual(effective["items"][0]["original_qty"], "20")
        self.assertEqual(effective["items"][0]["original_price"], "28")
        self.assertTrue(effective["items"][0]["corrected_qty"])
        self.assertTrue(effective["items"][0]["corrected_price"])
        self.assertEqual(effective["subtotal_total"], "540.00")
        self.assertEqual(effective["original_subtotal_total"], "560.00")
        self.assertEqual(updated["subtotal_total"], "540.00")
        self.assertEqual(updated["original_subtotal_total"], "560.00")

        # 原单接口仍返回原值，原始记录没有被覆盖
        original = self.client.get(
            f"/api/v1/orders/{order_no}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual(original["items"][0]["qty"], "20")
        self.assertEqual(original["items"][0]["price"], "28")
        self.assertEqual(original["subtotal_total"], "560.00")

        # 数量更正后重新比较复称：原 20 斤复称 19 斤 → 短收 -1 斤；更正为 18 斤 → 多收 +1 斤
        reweigh_line = updated["reweighs"]["items"][0]
        self.assertEqual(reweigh_line["qty"], "18")
        self.assertEqual(reweigh_line["difference"], "1")
        self.assertEqual(reweigh_line["difference_unit"], "斤")
        self.assertEqual(reweigh_line["status"], "over")
        self.assertEqual(reweigh_line["status_label"], "多收")
        self.assertEqual(reweigh_line["received_in_purchase_unit"], "19")
        self.assertEqual(reweigh_line["current_received"], "9.5")
        self.assertEqual(reweigh_line["current_received_unit"], "公斤")
        self.assertEqual(len(reweigh_line["history"]), 1)
        self.assertEqual(updated["original_reweighs"]["items"][0]["qty"], "20")
        self.assertEqual(updated["original_reweighs"]["items"][0]["difference"], "-1")
        self.assertEqual(updated["original_reweighs"]["items"][0]["status"], "short")
        self.assertIn("over_received", [a["type"] for a in updated["anomalies"]])
        # 金额差异按更正后应计 540 与实付 560 比较：多付 20 元
        amount_anomaly = next(a for a in updated["anomalies"] if a["type"] == "amount_difference")
        self.assertIn("应计 540.00 元", amount_anomaly["detail"])
        self.assertIn("实付 560.00 元", amount_anomaly["detail"])
        self.assertIn("多付 20.00 元", amount_anomaly["detail"])

        # 资金流水完全不变：实付 560、累计退款 28、累计报销 500、未报销 32
        self.assertEqual(updated["paid"], "560.00")
        self.assertEqual(updated["total_refund"], "28.00")
        self.assertEqual(updated["reimbursed"], "500.00")
        self.assertEqual(updated["unreimbursed"], "32.00")
        self.assertEqual(
            [e["entry_type"] for e in updated["finance"]["entries"]],
            ["advance", "refund", "reimbursement"],
        )
        self.assertEqual(updated["finance"], self.detail(order_no)["finance"])

        # 所属周确认因内容变更而失效，必须重新确认
        reconfirm_state = self.client.get(
            f"/api/v1/weekly-confirmations/status?week_start={WEEK}",
            headers=self.headers(self.token_a),
        ).json()
        self.assertEqual(reconfirm_state["status"], "needs_reconfirmation")
        self.assertTrue(reconfirm_state["needs_reconfirmation"])
        self.assertFalse(reconfirm_state["confirmed"])
        blocked_close = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": WEEK,
                "note": "未重确认前不应封账",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        )
        self.assertEqual(blocked_close.status_code, 409)
        reconfirm = self.confirm_old_week("更正后按所属周重新确认")
        self.assertEqual(reconfirm.status_code, 200, reconfirm.text)
        self.assertEqual(reconfirm.json()["status"], "confirmed")
        self.assertEqual(reconfirm.json()["confirmation_count"], 2)
        self.assertEqual(reconfirm.json()["confirmation_type"], "cross_week_reconfirmation")
        reconfirmed_state = self.client.get(
            f"/api/v1/weekly-confirmations/status?week_start={WEEK}",
            headers=self.headers(self.token_a),
        ).json()
        self.assertEqual(reconfirmed_state["status"], "confirmed")

        # 管理员重新核对通过后恢复“已复核”
        accept2 = self.admin_post(
            admin_path,
            {
                "event_id": "EV-R1-CM-ACCEPT-2",
                "action": "admin_accept",
                "review_method": "document_check",
                "basis": "按更正后资料重新核对",
            },
        )
        self.assertEqual(accept2.status_code, 200, accept2.text)
        self.assertEqual(accept2.json()["status"], "reviewed")

        # 旧封账 v1 重导字节完全一致，且仍保留更正前的原始数量/单价/金额
        v1_excel_after = self.export_excel(f"closing_id={closing_v1['closing_id']}")
        v1_zip_after = self.export_photos(f"closing_id={closing_v1['closing_id']}")
        self.assertEqual(hashlib.sha256(v1_excel_after).hexdigest(), v1_excel_hash)
        self.assertEqual(hashlib.sha256(v1_zip_after).hexdigest(), v1_zip_hash)
        wb_v1 = load_workbook(io.BytesIO(v1_excel_after))
        self.assertEqual(wb_v1.sheetnames, EXCEL_SHEETS)
        detail_rows_v1 = list(wb_v1["明细"].iter_rows(values_only=True))
        header_v1 = list(detail_rows_v1[0])
        row_v1 = next(r for r in detail_rows_v1[1:] if r[0] == order_no)
        self.assertEqual(row_v1[header_v1.index("采购数量")], 20)
        self.assertEqual(row_v1[header_v1.index("单价")], 28)
        self.assertEqual(row_v1[header_v1.index("小计")], 560)
        self.assertEqual(row_v1[header_v1.index("数量核对状态")], "短收")
        summary_v1 = list(wb_v1["汇总"].iter_rows(values_only=True))
        header_idx_v1 = next(i for i, r in enumerate(summary_v1) if r and "单据编号" in r)
        sh_v1 = list(summary_v1[header_idx_v1])
        srow_v1 = next(r for r in summary_v1[header_idx_v1 + 1:] if r and r[0] == order_no)
        self.assertEqual(srow_v1[sh_v1.index("应计合计")], 560)
        self.assertEqual(srow_v1[sh_v1.index("累计报销")], 500)
        self.assertEqual(srow_v1[sh_v1.index("未报销余额")], 32)
        # 封账 v1 快照在更正前生成，不包含后续更正记录
        correction_rows_v1 = list(wb_v1["更正记录"].iter_rows(values_only=True))
        self.assertEqual(len(correction_rows_v1), 1)  # 仅表头

        # 实时/按月导出显示更正后的有效口径，并在更正记录留痕
        live_excel = self.export_excel("month=2026-12")
        wb_live = load_workbook(io.BytesIO(live_excel))
        self.assertEqual(wb_live.sheetnames, EXCEL_SHEETS)
        detail_rows = list(wb_live["明细"].iter_rows(values_only=True))
        header = list(detail_rows[0])
        row = next(r for r in detail_rows[1:] if r[0] == order_no)
        self.assertEqual(row[header.index("采购数量")], 18)
        self.assertEqual(row[header.index("单价")], 30)
        self.assertEqual(row[header.index("小计")], 540)
        self.assertEqual(row[header.index("差异")], 1)
        self.assertEqual(row[header.index("数量核对状态")], "多收")
        summary_rows = list(wb_live["汇总"].iter_rows(values_only=True))
        header_idx = next(i for i, r in enumerate(summary_rows) if r and "单据编号" in r)
        sh = list(summary_rows[header_idx])
        srow = next(r for r in summary_rows[header_idx + 1:] if r and r[0] == order_no)
        self.assertEqual(srow[sh.index("应计合计")], 540)
        self.assertEqual(srow[sh.index("实付")], 560)
        self.assertEqual(srow[sh.index("累计退款")], 28)
        self.assertEqual(srow[sh.index("累计报销")], 500)
        self.assertEqual(srow[sh.index("未报销余额")], 32)
        correction_rows = list(wb_live["更正记录"].iter_rows(values_only=True))
        self.assertEqual(
            [r[3] for r in correction_rows[1:]],
            ["采购人更正申请（待复核）", "管理员驳回更正申请", "采购人更正申请（待复核）", "采购信息更正（追加版本）"],
        )
        self.assertIn("第1行采购数量 20 → 18", correction_rows[1][4])
        self.assertIn("第1行单价 28 → 30", correction_rows[1][4])
        self.assertEqual(correction_rows[1][5], request_body["reason"])
        self.assertEqual(correction_rows[1][7], "buyer_a")
        self.assertTrue(correction_rows[1][8] is not None)
        self.assertEqual(correction_rows[2][5], "暂未看到小票，先按原单保留")
        self.assertEqual(correction_rows[2][7], "admin_a")
        self.assertIn("有效应计 540.00 元（原单 560.00 元）", correction_rows[4][9])

        # 新封账 v2：反映更正后应计 540 与未报销 32；v1 仍保持原样
        closing_v2 = self.create_closing_v1("更正后封账 v2")
        self.assertEqual(closing_v2["version"], 2)
        v2_excel = self.export_excel(f"closing_id={closing_v2['closing_id']}")
        wb_v2 = load_workbook(io.BytesIO(v2_excel))
        detail_rows_v2 = list(wb_v2["明细"].iter_rows(values_only=True))
        row_v2 = next(r for r in detail_rows_v2[1:] if r[0] == order_no)
        self.assertEqual(row_v2[header.index("采购数量")], 18)
        self.assertEqual(row_v2[header.index("单价")], 30)
        self.assertEqual(row_v2[header.index("数量核对状态")], "多收")
        v2_correction = list(wb_v2["更正记录"].iter_rows(values_only=True))
        self.assertEqual(len(v2_correction), 5)
        # 再次重导 v1 仍是更正前字节
        self.assertEqual(
            hashlib.sha256(self.export_excel(f"closing_id={closing_v1['closing_id']}")).hexdigest(),
            v1_excel_hash,
        )

    def test_concurrent_approval_only_one_wins_and_audit_has_single_correction_version(self):
        order_no = "PO-R1-CORR-RACE"
        self.submit_old_week_beef(order_no)
        request = self.client.post(
            f"/api/v1/orders/{order_no}/review-events",
            json={
                "event_id": "EV-R1-RACE-REQ",
                "action": "purchaser_correction_request",
                "reason": "数量应为 19 斤",
                "changes": {"lines": [{"line_no": 1, "qty": "19"}]},
            },
            headers=self.headers(self.token_a),
        )
        self.assertEqual(request.status_code, 200, request.text)

        def approve(index: int):
            return self.client.post(
                f"/api/v1/admin/orders/{order_no}/review-events",
                json={
                    "event_id": f"EV-R1-RACE-APPROVE-{index}",
                    "action": "admin_correction",
                    "request_event_id": "EV-R1-RACE-REQ",
                    "reason": "同意更正",
                    "basis": "核对确认",
                },
                headers=self.headers(self.token_admin),
            )

        with ThreadPoolExecutor(max_workers=6) as pool:
            results = list(pool.map(approve, range(6)))
        statuses = sorted(r.status_code for r in results)
        self.assertEqual(statuses, [200, 409, 409, 409, 409, 409])

        detail = self.detail(order_no)
        corrections = [e for e in detail["review"]["review_history"] if e["action"] == "admin_correction"]
        self.assertEqual(len(corrections), 1)
        self.assertEqual(detail["subtotal_total"], "532.00")  # 19 * 28
        self.assertEqual(detail["effective_order"]["items"][0]["qty"], "19")
        self.assertFalse(detail["voided"])


class LegacyVoidedFlowDefenseTests(R1Base):
    def test_legacy_voided_order_with_flows_is_surfaced_not_silently_dropped(self):
        order_no = "PO-R1-LEGACY-VOID"
        self.submit_old_week_beef(order_no)
        self.full_beef_evidence(order_no, "LV")
        self.assertEqual(self.add_finance(order_no, "FIN-R1-LV-R", "refund", "28").status_code, 200)
        self.assertEqual(self.add_finance(order_no, "FIN-R1-LV-B", "reimbursement", "500").status_code, 200)

        # 模拟旧版本遗留的“带流水已作废”数据（现行 API 已无法达到此状态）
        service = self.app.state.stage3_service
        with service._sf() as session:
            session.add(
                ReviewEvent(
                    event_id="LEGACY-VOID-ROW",
                    order_no=order_no,
                    version=1,
                    action="admin_void",
                    actor="admin_a",
                    role="admin",
                    note="",
                    reason="旧版本遗留作废",
                    basis="模拟历史数据",
                    review_method=None,
                    content_fingerprint=None,
                    details_json="{}",
                    created_at=datetime.now(timezone.utc),
                )
            )
            session.commit()

        dashboard = self.client.get(
            f"/api/v1/admin/dashboard?week_start={WEEK}",
            headers=self.headers(self.token_admin),
        ).json()
        summary = dashboard["summary"]
        self.assertEqual(summary["voided_order_count"], 1)
        self.assertEqual(summary["active_order_count"], 0)
        self.assertEqual(summary["voided_with_finance_order_count"], 1)
        self.assertEqual(summary["voided_with_finance_refund_total"], "28.00")
        self.assertEqual(summary["voided_with_finance_reimbursed_total"], "500.00")
        self.assertEqual(summary["voided_with_finance_unreimbursed_total"], "32.00")
        self.assertEqual(summary["voided_with_finance_orders"][0]["order_no"], order_no)
        flagged = [a for a in dashboard["anomalies"] if a["type"] == "voided_with_finance"]
        self.assertEqual(len(flagged), 1)
        self.assertIn("历史作废单仍有生效流水", flagged[0]["detail"])
        self.assertIn("报销 500.00 元", flagged[0]["detail"])
        self.assertEqual(dashboard["unsettled_orders"], [])
        # 原流水仍能在订单详情中查到
        detail = self.detail(order_no)
        self.assertTrue(detail["voided"])
        self.assertEqual(detail["total_refund"], "28.00")
        self.assertEqual(detail["reimbursed"], "500.00")
        self.assertEqual(detail["unreimbursed"], "32.00")

        # Excel 导出仍保留作废单的原始金额与流水，并在导出说明与异常页标出
        excel = self.export_excel(f"start_date={WEEK}&end_date={WEEK_END}")
        wb = load_workbook(io.BytesIO(excel))
        info_values = [str(c) for row in wb["导出说明"].iter_rows(values_only=True) for c in row if c is not None]
        self.assertTrue(any("历史作废单仍有生效资金流水 1 单" in text for text in info_values))
        summary_rows = list(wb["汇总"].iter_rows(values_only=True))
        header_idx = next(i for i, r in enumerate(summary_rows) if r and "单据编号" in r)
        sh = list(summary_rows[header_idx])
        srow = next(r for r in summary_rows[header_idx + 1:] if r and r[0] == order_no)
        self.assertEqual(srow[sh.index("单据状态")], "已作废")
        self.assertEqual(srow[sh.index("实付")], 560)
        self.assertEqual(srow[sh.index("累计退款")], 28)
        self.assertEqual(srow[sh.index("累计报销")], 500)
        self.assertEqual(srow[sh.index("未报销余额")], 32)
        self.assertEqual(srow[sh.index("计入汇总")], "否")
        anomaly_rows = list(wb["异常"].iter_rows(values_only=True))
        self.assertTrue(any(r[2] == "voided_with_finance" for r in anomaly_rows[1:]))
        ledger_rows = list(wb["垫付报销"].iter_rows(values_only=True))
        self.assertTrue(any(r[1] == order_no and r[4] == "后续报销" and r[7] == 500 for r in ledger_rows[1:]))
        self.assertTrue(any(r[1] == order_no and r[4] == "后续退款" and r[7] == 28 for r in ledger_rows[1:]))


if __name__ == "__main__":
    unittest.main()