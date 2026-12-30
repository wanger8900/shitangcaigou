"""采购录入 v1.7.0 整阶段返工 R1：后端专项回归。

覆盖：
1. 删行后稳定商品行号：订单、复称、照片、更正、导出端到端一致；非法/旧接口行号校验。
2. 商家来源筛选限定明细、关联流水、跨周表、封账快照；跨周垫付报销周表 N/O/P 与月表一致。
3. 封账预检后补传新单原子拒绝；补确认后可封账；并发作废/报销互斥（两种先后顺序）。
所有数据为临时 SQLite、虚构账号与虚构资料。
"""

from __future__ import annotations

import hashlib
import io
import threading
import time
import unittest
import warnings
from concurrent.futures import ThreadPoolExecutor

from openpyxl import load_workbook

from test_purchase_stage3 import order_payload
from test_purchase_stage3_r1 import R1Base

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

WEEK = "2026-11-30"
NEXT_WEEK = "2026-12-07"
SOURCE_A = "虚构甲店"
SOURCE_B = "虚构乙店"


class LineNoChainTests(R1Base):
    def _submit_gapped_order(self, order_no: str = "PO-R1-LINE-001") -> None:
        payload = order_payload(
            order_no,
            source="虚构城东老李牛肉摊",
            merchant="虚构城东老李牛肉摊",
            difference_reason="虚构无差额",
            purchased_at="2026-12-01T09:00:00+08:00",
            items=[
                {"line_no": 2, "name": "牛肉", "qty": "2", "unit": "斤", "price": "30"},
                {"line_no": 3, "name": "土豆", "qty": "5", "unit": "斤", "price": "2"},
            ],
            paid="70",
            refund="0",
            reimbursed="0",
        )
        self.submit(self.token_a, payload)

    def test_deleted_first_line_keeps_number_for_order_reweigh_photo_correction_and_export(self):
        order_no = "PO-R1-LINE-001"
        self._submit_gapped_order(order_no)
        buyer = self.client.get(f"/api/v1/orders/{order_no}", headers=self.headers(self.token_a)).json()
        self.assertEqual([(it["line_no"], it["name"]) for it in buyer["items"]], [(2, "牛肉"), (3, "土豆")])
        detail = self.detail(order_no)
        self.assertEqual([(it["line_no"], it["name"]) for it in detail["order_detail"]["items"]], [(2, "牛肉"), (3, "土豆")])
        self.assertEqual([(it["line_no"], it["name"]) for it in detail["effective_order"]["items"]], [(2, "牛肉"), (3, "土豆")])

        # 复称按真实行号：2=牛肉、3=土豆；交集/简称都正确
        self.reweigh(self.token_a, order_no, "RW-LINE-2", 2, "2", "斤", 0, weighed_at="2026-12-01T11:00:00+08:00")
        self.reweigh(self.token_a, order_no, "RW-LINE-3", 3, "5", "斤", 0, weighed_at="2026-12-01T11:01:00+08:00")
        rw = self.client.get(f"/api/v1/orders/{order_no}/reweighs", headers=self.headers(self.token_a)).json()
        self.assertEqual([(it["line_no"], it["name"]) for it in rw["items"]], [(2, "牛肉"), (3, "土豆")])
        self.assertTrue(all(it["status"] == "matched" for it in rw["items"]))

        # 照片绑定真实行号，详情行名与照片行号一致
        taken = "2026-12-01T11:05:00+08:00"
        self.upload(self.token_a, order_no, "LN-RCPT", "receipt", source="gallery", taken_at=taken)
        self.upload(self.token_a, order_no, "LN-PAY", "payment", source="gallery", taken_at=taken)
        self.upload(self.token_a, order_no, "LN-GOODS-2", "goods", line_no=2, taken_at=taken)
        self.upload(self.token_a, order_no, "LN-GOODS-3", "goods", line_no=3, taken_at=taken)
        self.upload(self.token_a, order_no, "LN-RW-2", "reweigh", line_no=2, version=1, taken_at=taken)
        self.upload(self.token_a, order_no, "LN-RW-3", "reweigh", line_no=3, version=1, taken_at=taken)
        photos = self.client.get(f"/api/v1/orders/{order_no}/photos", headers=self.headers(self.token_a)).json()
        self.assertEqual(
            sorted((p["line_no"], p["category"]) for p in photos if p["line_no"] is not None),
            [(2, "goods"), (2, "reweigh"), (3, "goods"), (3, "reweigh")],
        )
        self.assertEqual(self.detail(order_no)["missing_items"], [])

        # 行号 1 已删除，不能再被更正或补照；行号 2 的更正准确改到牛肉而非土豆
        bad_line = self.client.post(
            f"/api/v1/orders/{order_no}/review-events",
            headers=self.headers(self.token_a),
            json={
                "event_id": "LN-BAD-1",
                "action": "purchaser_correction_request",
                "reason": "虚构错误行号校验",
                "changes": {"lines": [{"line_no": 1, "qty": "1"}]},
            },
        )
        self.assertEqual(bad_line.status_code, 422, bad_line.text)
        req = self.client.post(
            f"/api/v1/orders/{order_no}/review-events",
            headers=self.headers(self.token_a),
            json={
                "event_id": "LN-REQ-2",
                "action": "purchaser_correction_request",
                "reason": "虚构牛肉实为 1.5 斤",
                "basis": "虚构小票",
                "changes": {"lines": [{"line_no": 2, "qty": "1.5"}]},
            },
        )
        self.assertEqual(req.status_code, 200, req.text)
        reject = self.admin_post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            {
                "event_id": "LN-REJECT-2",
                "action": "admin_correction_reject",
                "request_event_id": "LN-REQ-2",
                "reason": "虚构驳回",
                "basis": "虚构依据",
            },
        )
        self.assertEqual(reject.status_code, 200, reject.text)
        # 驳回不生效
        self.assertEqual(self.detail(order_no)["subtotal_total"], "70.00")
        self.client.post(
            f"/api/v1/orders/{order_no}/review-events",
            headers=self.headers(self.token_a),
            json={
                "event_id": "LN-REQ-3",
                "action": "purchaser_correction_request",
                "reason": "补充虚构小票后重新申请 1.5 斤",
                "basis": "虚构小票补传",
                "changes": {"lines": [{"line_no": 2, "qty": "1.5"}]},
            },
        )
        approve = self.admin_post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            {
                "event_id": "LN-APPROVE-3",
                "action": "admin_correction",
                "request_event_id": "LN-REQ-3",
                "reason": "同意更正牛肉行",
                "basis": "虚构小票核对一致",
            },
        )
        self.assertEqual(approve.status_code, 200, approve.text)
        after = self.detail(order_no)
        by_no = {it["line_no"]: it for it in after["effective_order"]["items"]}
        self.assertEqual((by_no[2]["name"], by_no[2]["qty"], by_no[2]["subtotal"]), ("牛肉", "1.5", "45.00"))
        self.assertEqual((by_no[3]["name"], by_no[3]["qty"], by_no[3]["subtotal"]), ("土豆", "5", "10.00"))
        self.assertEqual(after["subtotal_total"], "55.00")
        self.assertEqual(after["effective_order"]["subtotal_total"], "55.00")
        eff_rw = self.client.get(f"/api/v1/orders/{order_no}/reweighs", headers=self.headers(self.token_a)).json()
        eff_by_no = {it["line_no"]: it for it in eff_rw["effective_reweighs"]["items"]}
        self.assertEqual(eff_by_no[2]["difference"], "0.5")
        self.assertEqual(eff_by_no[3]["difference"], "0")
        # 详情仍保留 2、3 两个真实行号，不把删行后的第二项写成 1 号
        self.assertEqual([it["line_no"] for it in after["effective_order"]["items"]], [2, 3])

        # 导出明细/数量核对/更正记录保持真实行号 L02/L03，且 2 号仍为牛肉
        excel = self.export_excel(f"week_start={WEEK}")
        wb = load_workbook(io.BytesIO(excel), data_only=True)
        detail_ws = wb["明细"]
        rows = [list(r) for r in detail_ws.iter_rows(min_row=2, values_only=True) if r[0] == order_no]
        self.assertEqual([(r[2], r[6]) for r in rows], [(2, "牛肉"), (3, "土豆")])
        self.assertTrue(all(r[1].endswith(f"-L{int(r[2]):02d}") for r in rows))
        self.assertEqual(rows[0][7], 1.5)
        self.assertEqual(rows[1][7], 5)
        corr_ws = wb["更正记录"]
        corr_rows = [list(r) for r in corr_ws.iter_rows(min_row=2, values_only=True) if r[0] == order_no]
        self.assertTrue(any("第2行" in str(r[4]) and "1.5" in str(r[4]) for r in corr_rows))
        self.assertFalse(any("第1行" in str(r[4]) for r in corr_rows))
        qty_ws = wb["数量核对"]
        qty_rows = [list(r) for r in qty_ws.iter_rows(min_row=2, values_only=True) if r[0] == order_no]
        self.assertEqual([(r[2], r[3]) for r in qty_rows], [(2, "牛肉"), (3, "土豆")])

    def test_line_number_validation_legacy_sequential_and_idempotent_retry(self):
        base = order_payload(
            "PO-R1-LINE-BAD",
            purchased_at="2026-12-01T09:00:00+08:00",
            items=[{"name": "牛肉", "qty": "1", "unit": "斤", "price": "30"}],
            paid="30",
            refund="0",
            reimbursed="0",
        )
        duplicate = dict(
            base,
            order_no="PO-R1-LINE-DUP",
            items=[
                {"line_no": 2, "name": "牛肉", "qty": "1", "unit": "斤", "price": "30"},
                {"line_no": 2, "name": "土豆", "qty": "1", "unit": "斤", "price": "2"},
            ],
        )
        mixed = dict(
            base,
            order_no="PO-R1-LINE-MIX",
            items=[
                {"line_no": 2, "name": "牛肉", "qty": "1", "unit": "斤", "price": "30"},
                {"name": "土豆", "qty": "1", "unit": "斤", "price": "2"},
            ],
        )
        zero = dict(base, order_no="PO-R1-LINE-ZERO", items=[{"line_no": 0, "name": "牛肉", "qty": "1", "unit": "斤", "price": "30"}])
        bool_line = dict(base, order_no="PO-R1-LINE-BOOL", items=[{"line_no": True, "name": "牛肉", "qty": "1", "unit": "斤", "price": "30"}])
        for bad in (duplicate, mixed, zero, bool_line):
            resp = self.client.post("/api/v1/orders", json=bad, headers=self.headers(self.token_a))
            self.assertEqual(resp.status_code, 422, f"{bad['order_no']} -> {resp.status_code} {resp.text}")

        # 旧接口不带 line_no：按 1..n，且同内容重试幂等；显式发送同号也视为同内容
        legacy = dict(
            base,
            order_no="PO-R1-LINE-LEGACY",
            items=[
                {"name": "牛肉", "qty": "2", "unit": "斤", "price": "30"},
                {"name": "土豆", "qty": "5", "unit": "斤", "price": "2"},
            ],
            paid="70",
        )
        first = self.submit(self.token_a, legacy)
        self.assertEqual([it["line_no"] for it in first["items"]], [1, 2])
        again = self.submit(self.token_a, legacy)
        self.assertEqual([it["line_no"] for it in again["items"]], [1, 2])
        explicit_same = dict(
            legacy,
            items=[
                {"line_no": 1, "name": "牛肉", "qty": "2", "unit": "斤", "price": "30"},
                {"line_no": 2, "name": "土豆", "qty": "5", "unit": "斤", "price": "2"},
            ],
        )
        self.assertEqual(self.submit(self.token_a, explicit_same)["server_received_at"], first["server_received_at"])
        # 同单号改成删除首行后的 2,3 号：拒绝覆盖旧单，不能张冠李戴
        changed = dict(
            legacy,
            items=[
                {"line_no": 2, "name": "牛肉", "qty": "2", "unit": "斤", "price": "30"},
                {"line_no": 3, "name": "土豆", "qty": "5", "unit": "斤", "price": "2"},
            ],
        )
        conflict = self.client.post("/api/v1/orders", json=changed, headers=self.headers(self.token_a))
        self.assertEqual(conflict.status_code, 409, conflict.text)


class SourceAndCrossWeekExportTests(R1Base):
    def _order(
        self,
        order_no: str,
        source: str,
        purchased_at: str,
        paid: str,
        refund: str = "0",
        items: list[dict] | None = None,
    ):
        payload = order_payload(
            order_no,
            purchaser="虚构采购员甲",
            source=source,
            merchant=source,
            difference_reason="虚构说明",
            purchased_at=purchased_at,
            items=items or [{"name": "牛肉", "qty": "1", "unit": "斤", "price": paid}],
            paid=paid,
            refund=refund,
            reimbursed="0",
        )
        self.submit(self.token_a, payload)

    def _setup_sources(self):
        # 上周单 + 本周单，两商家；所有日期在 2026-11-30 周一所在周或 2026-12-07 周
        self._order("A-01", SOURCE_A, "2026-12-01T09:00:00+08:00", "728", refund="28", items=[{"name": "牛肉", "qty": "1", "unit": "斤", "price": "730"}])
        self._order("B-01", SOURCE_B, "2026-12-02T09:00:00+08:00", "728", refund="28", items=[{"name": "食用油", "qty": "8", "unit": "桶", "price": "90"}])
        self._order("A-02", SOURCE_A, "2026-12-08T09:00:00+08:00", "100")
        self._order("B-02", SOURCE_B, "2026-12-08T10:00:00+08:00", "100")
        # 跨周（2026-12-08）后续报销：A-01 500、B-01 500、B-02 100
        for order_no, eid, amount in [("A-01", "FIN-A-500", "500"), ("B-01", "FIN-B-500", "500"), ("B-02", "FIN-B2-100", "100")]:
            r = self.add_finance(order_no, eid, "reimbursement", amount, entry_date="2026-12-08")
            self.assertEqual(r.status_code, 200, r.text)
        self.assertEqual(self.confirm_week(self.token_a, WEEK, reason="上周核对").status_code, 200)
        self.assertEqual(self.confirm_week(self.token_a, NEXT_WEEK, reason="本周核对").status_code, 200)

    def _sheet_rows(self, content: bytes, title: str) -> list[list]:
        wb = load_workbook(io.BytesIO(content), data_only=True)
        return [list(r) for r in wb[title].iter_rows(values_only=True)]

    def test_source_filter_limits_orders_cross_week_flows_closing_and_exports(self):
        self._setup_sources()

        # 看板按来源 A：本周单、跨周流水、工作表都只能出现 A
        dash = self.client.get(
            f"/api/v1/admin/dashboard?week_start={NEXT_WEEK}&source={SOURCE_A}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(dash.status_code, 200, dash.text)
        data = dash.json()
        self.assertEqual([(o["order_no"], o["source"]) for o in data["orders"]], [("A-02", SOURCE_A)])
        self.assertTrue(data["cross_week_entries"])
        self.assertEqual({e["order_no"] for e in data["cross_week_entries"]}, {"A-01"})
        self.assertEqual({e["order_source"] for e in data["cross_week_entries"]}, {SOURCE_A})
        self.assertEqual({e["order_total_refund"] for e in data["cross_week_entries"]}, {"28.00"})
        self.assertEqual({e["order_reimbursed"] for e in data["cross_week_entries"]}, {"500.00"})
        self.assertEqual({e["order_unreimbursed_after"] for e in data["cross_week_entries"]}, {"200.00"})

        # 全选仍包含两个商家
        all_dash = self.client.get(
            f"/api/v1/admin/dashboard?week_start={NEXT_WEEK}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual({o["source"] for o in all_dash["orders"]}, {SOURCE_A, SOURCE_B})
        self.assertEqual({e["order_no"] for e in all_dash["cross_week_entries"]}, {"A-01", "B-01"})

        # 来源 A 本周实时 Excel：所有 sheet 不得出现 B 商家/单号；跨周流水 N/O/P=28/500/200
        excel_a = self.export_excel(f"week_start={NEXT_WEEK}&source={SOURCE_A}")
        for sheet_name in ["导出说明", "明细", "汇总", "数量核对", "异常", "垫付报销", "更正记录"]:
            flat = " ".join(str(cell) for row in self._sheet_rows(excel_a, sheet_name) for cell in row if cell is not None)
            self.assertNotIn(SOURCE_B, flat, sheet_name)
            for b_no in ("B-01", "B-02"):
                self.assertNotIn(b_no, flat, f"{sheet_name}: {b_no}")
        ledger = self._sheet_rows(excel_a, "垫付报销")
        header, *rows = ledger
        self.assertEqual(header[13:16], ["该单累计退款", "该单累计报销", "该单未报销余额"])
        a_cross = [r for r in rows if r[1] == "A-01" and r[0] == "FIN-A-500"]
        self.assertEqual(len(a_cross), 1)
        self.assertEqual(a_cross[0][13:16], [28, 500, 200])

        # 来源 B 本周实时 Excel：只包含 B 的三条跨周流水；不得出现 A
        excel_b = self.export_excel(f"week_start={NEXT_WEEK}&source={SOURCE_B}")
        flat_b = " ".join(str(cell) for row in self._sheet_rows(excel_b, "垫付报销") for cell in row if cell is not None)
        self.assertNotIn(SOURCE_A, flat_b)
        self.assertNotIn("A-01", flat_b)
        ledger_b = self._sheet_rows(excel_b, "垫付报销")[1:]
        self.assertEqual({r[1] for r in ledger_b if r[0]}, {"B-01", "B-02"})

        # 同一跨周单的周表与按月表 N/O/P 三列完全一致
        monthly_a = self.export_excel("month=2026-12&source=虚构甲店")
        m_ledger = self._sheet_rows(monthly_a, "垫付报销")[1:]
        a_month_row = next(r for r in m_ledger if r[0] == "FIN-A-500")
        self.assertEqual(a_month_row[13:16], [28, 500, 200])
        self.assertEqual(a_month_row[13:16], a_cross[0][13:16])

        # 按来源封账：快照只含 A 本周单和 A 跨周流水；再封全选不污染来源封账，旧版本可逐字节复现
        close_a = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": NEXT_WEEK,
                "source": SOURCE_A,
                "note": "来源甲封账",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        )
        self.assertEqual(close_a.status_code, 200, close_a.text)
        closing_a = close_a.json()
        snap_r = self.client.get(
            f"/api/v1/admin/weekly-closings/{closing_a['closing_id']}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(snap_r.status_code, 200, snap_r.text)
        snap = snap_r.json()
        self.assertEqual(snap["scope"]["source"], SOURCE_A)
        self.assertEqual({o["order_no"] for o in snap["report"]["orders"]}, {"A-02"})
        self.assertEqual({e["order_no"] for e in snap["report"]["cross_week_entries"]}, {"A-01"})
        self.assertNotIn(SOURCE_B, str(snap["report"]))
        closing_a_xlsx = self.export_excel(f"closing_id={closing_a['closing_id']}")
        for sheet_name in ["明细", "汇总", "数量核对", "异常", "垫付报销", "更正记录"]:
            flat = " ".join(str(cell) for row in self._sheet_rows(closing_a_xlsx, sheet_name) for cell in row if cell is not None)
            self.assertNotIn(SOURCE_B, flat, sheet_name)
            self.assertNotIn("B-01", flat, sheet_name)
            self.assertNotIn("B-02", flat, sheet_name)

        # 全选封账包括 A/B；来源 A 旧版本重导哈希保持不变且不混入 B
        close_all = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": NEXT_WEEK,
                "note": "全选封账",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        )
        self.assertEqual(close_all.status_code, 200, close_all.text)
        all_snap = self.client.get(
            f"/api/v1/admin/weekly-closings/{close_all.json()['closing_id']}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual({o["source"] for o in all_snap["report"]["orders"]}, {SOURCE_A, SOURCE_B})
        self.assertEqual({e["order_no"] for e in all_snap["report"]["cross_week_entries"]}, {"A-01", "B-01"})
        # 新数据到达后，旧封账来源 A 快照与导出字节保持可复现
        self._order("A-03", SOURCE_A, "2026-12-09T09:00:00+08:00", "50")
        self.assertEqual(
            self.client.get(
                f"/api/v1/admin/weekly-closings/{closing_a['closing_id']}",
                headers=self.headers(self.token_admin),
            ).json()["snapshot_sha256"],
            closing_a["snapshot_sha256"],
        )
        self.assertEqual(
            hashlib.sha256(self.export_excel(f"closing_id={closing_a['closing_id']}")).hexdigest(),
            hashlib.sha256(closing_a_xlsx).hexdigest(),
        )
        re_xlsx = self.export_excel(f"closing_id={closing_a['closing_id']}")
        for sheet_name in ["明细", "汇总", "垫付报销"]:
            flat = " ".join(str(cell) for row in self._sheet_rows(re_xlsx, sheet_name) for cell in row if cell is not None)
            self.assertNotIn("A-03", flat)
            self.assertNotIn(SOURCE_B, flat)


class ClosingAtomicityAndFinanceRaceTests(R1Base):
    def test_closing_revalidates_after_precheck_and_rejects_late_confirmation_invalidation(self):
        first_no = "FIRST-01"
        self.submit_old_week_beef(first_no)
        self.full_beef_evidence(first_no, "FIRST")
        self.assertEqual(self.confirm_old_week("首单已确认").status_code, 200)

        svc = self.app.state.stage3_service
        original_precheck = svc.precheck_closing
        paused = threading.Event()
        resume = threading.Event()
        lock = threading.Lock()
        state = {"paused": False}

        def paused_precheck(*args, **kwargs):
            result = original_precheck(*args, **kwargs)
            should_pause = False
            with lock:
                if not state["paused"] and result.get("can_close"):
                    state["paused"] = True
                    should_pause = True
            if should_pause:
                paused.set()
                if not resume.wait(20):
                    raise AssertionError("测试未在超时内恢复封账线程")
            return result

        svc.precheck_closing = paused_precheck  # type: ignore[method-assign]
        try:
            with ThreadPoolExecutor(max_workers=2) as pool:
                future = pool.submit(
                    self.client.post,
                    "/api/v1/admin/weekly-closings",
                    json={
                        "week_start": WEEK,
                        "note": "过期封账请求",
                        "acknowledge_issues": True,
                        "acknowledge_unreceived": True,
                    },
                    headers=self.headers(self.token_admin),
                )
                self.assertTrue(paused.wait(10), "封账线程未进入预检暂停点")
                # 预检通过之后、封账提交之前插入新单：原周确认失效
                late = dict(
                    order_payload(
                        "LATE-02",
                        source="虚构城西李记牛肉铺",
                        merchant="虚构城西李记牛肉铺",
                        difference_reason="虚构抹零",
                        purchased_at="2026-12-01T10:00:00+08:00",
                        items=[{"name": "牛肉", "qty": "10", "unit": "斤", "price": "28"}],
                        paid="280",
                        refund="0",
                        reimbursed="0",
                    )
                )
                self.assertEqual(self.submit(self.token_a, late)["order_no"], "LATE-02")
                resume.set()
                closing_resp = future.result(timeout=30)
            self.assertEqual(closing_resp.status_code, 409, closing_resp.text)
            detail_msg = closing_resp.json()["detail"]
            self.assertIn("数据已变化", detail_msg)
            self.assertIn("重新核对", detail_msg)
            self.assertIn("需重新确认", detail_msg)
            self.assertEqual(svc.list_closings(week_start=WEEK), [])
            self.assertFalse((self.stage3_dir / "closings").exists() and any((self.stage3_dir / "closings").glob("CLOSE-*.json")))
        finally:
            resume.set()
            svc.precheck_closing = original_precheck  # type: ignore[method-assign]

        # 补确认后可正常封账，且快照包含两单，buyer_a 已确认
        again = self.confirm_week(self.token_a, WEEK, reason="补传新单后重新核对确认")
        self.assertEqual(again.status_code, 200, again.text)
        created = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": WEEK,
                "note": "补确认后封账",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        )
        self.assertEqual(created.status_code, 200, created.text)
        closing = created.json()
        snap = self.client.get(
            f"/api/v1/admin/weekly-closings/{closing['closing_id']}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual({o["order_no"] for o in snap["report"]["orders"]}, {first_no, "LATE-02"})
        purchaser = next(p for p in snap["purchasers"] if p["username"] == "buyer_a")
        self.assertEqual(purchaser["status"], "confirmed")
        self.assertEqual(purchaser["order_count"], 2)
        # 封账后旧版本仍可导出且字节稳定
        x1 = self.export_excel(f"closing_id={closing['closing_id']}")
        x2 = self.export_excel(f"closing_id={closing['closing_id']}")
        self.assertEqual(hashlib.sha256(x1).hexdigest(), hashlib.sha256(x2).hexdigest())

    def _new_finance_race_order(self, order_no: str):
        self.submit_old_week_beef(order_no)
        self.full_beef_evidence(order_no, order_no[-4:])
        self.assertEqual(self.confirm_old_week("并发核对完成").status_code, 200)

    def _post_void(self, order_no: str, event_id: str):
        return self.client.post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            headers=self.headers(self.token_admin),
            json={
                "event_id": event_id,
                "action": "admin_void",
                "reason": "并发误作废测试",
                "basis": "并发互斥测试依据",
            },
        )

    def _post_finance(self, order_no: str, entry_id: str):
        return self.client.post(
            f"/api/v1/admin/orders/{order_no}/finance/entries",
            headers=self.headers(self.token_admin),
            json={
                "entry_id": entry_id,
                "entry_type": "reimbursement",
                "amount": "500",
                "entry_date": "2026-12-02",
                "basis": "并发报销测试依据",
                "note": "",
            },
        )

    def _assert_audit_consistent(self, order_no: str, expected: str) -> None:
        detail = self.detail(order_no)
        events = detail["review"]["review_history"]
        void_events = [e for e in events if e["action"] == "admin_void"]
        reimb_entries = [e for e in detail["finance"]["entries"] if e["entry_type"] == "reimbursement"]
        if expected == "finance_wins":
            self.assertFalse(detail["voided"])
            self.assertEqual(len(void_events), 0)
            self.assertEqual(len(reimb_entries), 1)
            self.assertEqual(detail["reimbursed"], "500.00")
            self.assertEqual(detail["unreimbursed"], "60.00")
        else:
            self.assertTrue(detail["voided"])
            self.assertEqual(len(void_events), 1)
            self.assertEqual(len(reimb_entries), 0)
            self.assertEqual(detail["reimbursed"], "0.00")
            self.assertEqual(detail["unreimbursed"], "560.00")
        # 流水条数和累计退款不被半写入
        self.assertEqual(detail["total_refund"], "0.00")
        self.assertEqual(detail["subtotal_total"], "560.00")
        with self.app.state.store.engine.connect() as conn:
            from sqlalchemy import text

            count = conn.execute(
                text("SELECT COUNT(*) FROM finance_entries WHERE order_no = :no AND entry_type = 'reimbursement'"),
                {"no": order_no},
            ).scalar_one()
            self.assertEqual(count, 1 if expected == "finance_wins" else 0)

    def test_concurrent_void_and_reimbursement_both_orders_are_mutually_exclusive(self):
        svc = self.app.state.stage3_service
        original_ledger_rows = svc._ledger_rows

        # 顺序 1：报销先进入服务端互斥区（用 _ledger_rows 暂停点确认已在锁内）；
        # 作废请求必须等待；报销成功后作废收到带原因的 409。
        first_order = "PO-RACE-A"
        self._new_finance_race_order(first_order)
        finance_paused = threading.Event()
        finance_release = threading.Event()
        paused_state = {"used": False}

        def paused_finance_ledger(key: str):
            rows = original_ledger_rows(key)
            if key == first_order and not paused_state["used"]:
                paused_state["used"] = True
                finance_paused.set()
                if not finance_release.wait(20):
                    raise AssertionError("报销临界区等待超时")
            return rows

        svc._ledger_rows = paused_finance_ledger  # type: ignore[method-assign]
        try:
            with ThreadPoolExecutor(max_workers=2) as pool:
                f_finance = pool.submit(lambda: self._post_finance(first_order, "FIN-RACE-A"))
                self.assertTrue(finance_paused.wait(10), "报销请求未进入服务端互斥区")
                f_void = pool.submit(lambda: self._post_void(first_order, "VOID-RACE-A"))
                time.sleep(0.3)
                self.assertFalse(f_void.done(), "作废请求未等待同一互斥门")
                finance_release.set()
                finance_resp = f_finance.result(timeout=20)
                void_resp = f_void.result(timeout=20)
        finally:
            finance_release.set()
            svc._ledger_rows = original_ledger_rows  # type: ignore[method-assign]
        self.assertEqual(finance_resp.status_code, 200, finance_resp.text)
        self.assertEqual(void_resp.status_code, 409, void_resp.text)
        self.assertIn("禁止直接作废", void_resp.json()["detail"])
        self._assert_audit_consistent(first_order, "finance_wins")

        # 顺序 2：作废先进入服务端互斥区（admin_void 在锁内读取流水时暂停）；
        # 报销请求必须等待；作废成功后报销收到 409 且没有半写入流水。
        second_order = "PO-RACE-B"
        self._new_finance_race_order(second_order)
        void_paused = threading.Event()
        void_release = threading.Event()
        void_state = {"used": False}

        def paused_void_ledger(key: str):
            rows = original_ledger_rows(key)
            if key == second_order and not void_state["used"]:
                void_state["used"] = True
                void_paused.set()
                if not void_release.wait(20):
                    raise AssertionError("作废临界区等待超时")
            return rows

        svc._ledger_rows = paused_void_ledger  # type: ignore[method-assign]
        try:
            with ThreadPoolExecutor(max_workers=2) as pool:
                f_void = pool.submit(lambda: self._post_void(second_order, "VOID-RACE-B"))
                self.assertTrue(void_paused.wait(10), "作废请求未进入服务端互斥区")
                f_finance = pool.submit(lambda: self._post_finance(second_order, "FIN-RACE-B"))
                time.sleep(0.3)
                self.assertFalse(f_finance.done(), "报销请求未等待同一互斥门")
                void_release.set()
                void_resp = f_void.result(timeout=20)
                finance_resp = f_finance.result(timeout=20)
        finally:
            void_release.set()
            svc._ledger_rows = original_ledger_rows  # type: ignore[method-assign]
        self.assertEqual(void_resp.status_code, 200, void_resp.text)
        self.assertEqual(finance_resp.status_code, 409, finance_resp.text)
        self.assertIn("已作废", finance_resp.json()["detail"])
        self._assert_audit_consistent(second_order, "void_wins")

    def test_concurrent_void_and_reimbursement_race_loop_never_both_succeed(self):
        # 无人工暂停的真实竞争循环：每轮两线程同时发，至多一个成功，结果只能是作废或报销之一。
        order_no = "PO-RACE-STRESS"
        self._new_finance_race_order(order_no)
        start = threading.Barrier(2)

        def do_void():
            start.wait(timeout=5)
            return self._post_void(order_no, "VOID-STRESS-1")

        def do_finance():
            start.wait(timeout=5)
            return self._post_finance(order_no, "FIN-STRESS-1")

        with ThreadPoolExecutor(max_workers=2) as pool:
            fv = pool.submit(do_void)
            ff = pool.submit(do_finance)
            vr, fr = fv.result(timeout=20), ff.result(timeout=20)
        codes = sorted([vr.status_code, fr.status_code])
        self.assertEqual(codes, [200, 409], f"void={vr.status_code} {vr.text}; finance={fr.status_code} {fr.text}")
        detail = self.detail(order_no)
        if vr.status_code == 200:
            self.assertTrue(detail["voided"])
            self.assertEqual(detail["finance"]["reimbursed"], "0.00") if "reimbursed" in detail["finance"] else self.assertEqual(detail["reimbursed"], "0.00")
            self.assertFalse(any(e["entry_type"] == "reimbursement" for e in detail["finance"]["entries"]))
        else:
            self.assertFalse(detail["voided"])
            self.assertEqual(detail["finance"]["reimbursed"] if "reimbursed" in detail["finance"] else detail["reimbursed"], "500.00")
            self.assertFalse(any(e["action"] == "admin_void" for e in detail["review"]["review_history"]))


if __name__ == "__main__":
    unittest.main()