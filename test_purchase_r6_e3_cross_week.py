"""E3 跨周汇总回归：按“采购人 × 与查询区间相交的每个自然周”独立判断确认状态。

覆盖：
- 周顺序互换：先造后周/首周单据，结果不依赖插入顺序；
- 首尾不足一周：相交周仍被识别，周起始/结束边界正确；
- 来源筛选：当前来源无命中但其他来源整周已交，标“筛选无匹配”，不算未交；
- 单周完全无采购日/无单据：状态为整周未交；
- 已收到待确认 / 需重新确认 / 已确认 / 整周未交的具体周列表；
- 明细金额、实付、照片、物品行数不因人×周汇总而重复累计；
- 单周封账、封账快照重导与既有金额链回归不受影响。

全部使用临时 SQLite、临时照片目录和虚构数据，不访问正式数据。
"""

from __future__ import annotations

import hashlib
import io
import json
import unittest
import warnings
from decimal import Decimal

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from openpyxl import load_workbook

from test_purchase_stage3 import Stage3ApiBase, order_payload

W1 = "2026-12-07"
W1_END = "2026-12-13"
W2 = "2026-12-14"
W2_END = "2026-12-20"


class E3CrossWeekBase(Stage3ApiBase):
    def submit_order(
        self,
        token: str,
        order_no: str,
        *,
        source: str = "",
        day: str,
        paid: str = "100",
        merchant: str = "虚构便民菜铺",
        name: str = "白菜",
        price: str = "10",
    ) -> dict:
        payload = order_payload(
            order_no,
            source=source,
            merchant=merchant,
            purchased_at=f"{day}T09:00:00+08:00",
            items=[{"name": name, "qty": "5", "unit": "斤", "price": price}],
            paid=paid,
            refund="0",
            reimbursed="0",
        )
        return self.submit(token, payload)

    def add_finance(
        self,
        order_no: str,
        entry_id: str,
        entry_type: str,
        amount: str,
        *,
        entry_date: str,
        basis: str = "E3 虚构流水依据",
    ):
        return self.admin_post(
            f"/api/v1/admin/orders/{order_no}/finance/entries",
            {
                "entry_id": entry_id,
                "entry_type": entry_type,
                "amount": amount,
                "entry_date": entry_date,
                "basis": basis,
                "note": "",
            },
        )

    def dashboard(self, query: str) -> dict:
        resp = self.client.get(
            f"/api/v1/admin/dashboard?{query}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    @staticmethod
    def row(dash: dict, username: str) -> dict:
        return next(p for p in dash["purchasers"] if p["username"] == username)

    @staticmethod
    def week_of(row: dict, week_start: str) -> dict:
        return next(w for w in row["weeks"] if w["week_start"] == week_start)

    def export_excel(self, query: str) -> bytes:
        resp = self.client.get(
            f"/api/v1/admin/exports/excel?{query}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.content

    def confirm_a(self, week: str):
        self.assertEqual(self.confirm_week(self.token_a, week).status_code, 200)


class InsertionOrderIndependenceTests(E3CrossWeekBase):
    def test_status_independent_of_order_insertion(self):
        # 先造后周单据，再造首周单据：顺序互换后各人各周状态仍正确。
        # 甲：W1 已确认；W2 无单未交。乙：W2 已确认；W1 无单未交。
        self.submit_order(self.token_b, "PO-E3-B-W2", source="乙店", day="2026-12-15", paid="110")
        self.upload(self.token_b, "PO-E3-B-W2", "B-W2-PAY", "payment", taken_at="2026-12-15T09:00:00+08:00")
        self.assertEqual(self.confirm_week(self.token_b, W2).status_code, 200)

        self.submit_order(self.token_a, "PO-E3-A-W1", source="甲店", day="2026-12-08", paid="120")
        self.upload(self.token_a, "PO-E3-A-W1", "A-W1-PAY", "payment", taken_at="2026-12-08T09:00:00+08:00")
        self.confirm_a(W1)

        dash = self.dashboard(f"start_date={W1}&end_date={W2_END}")
        a = self.row(dash, "buyer_a")
        b = self.row(dash, "buyer_b")

        self.assertEqual(self.week_of(a, W1)["status"], "confirmed")
        self.assertEqual(self.week_of(a, W2)["status"], "not_received")
        self.assertEqual(self.week_of(b, W1)["status"], "not_received")
        self.assertEqual(self.week_of(b, W2)["status"], "confirmed")

        unreceived = {(u["username"], u["week_start"], u["week_end"]) for u in dash["summary"]["unreceived_weeks"]}
        self.assertIn(("buyer_a", W2, W2_END), unreceived)
        self.assertIn(("buyer_b", W1, W1_END), unreceived)

        # 再给甲补一张 W2 单：W2 不再算未交，且不影响 W1 已确认。
        self.submit_order(self.token_a, "PO-E3-A-W2", source="甲店", day="2026-12-16", paid="90")
        dash2 = self.dashboard(f"start_date={W1}&end_date={W2_END}")
        a2 = self.row(dash2, "buyer_a")
        self.assertEqual(self.week_of(a2, W2)["status"], "received_unconfirmed")
        self.assertEqual(self.week_of(a2, W1)["status"], "confirmed")


class PartialWeekBoundaryTests(E3CrossWeekBase):
    def test_partial_weeks_boundaries(self):
        # 起点 12-12（周六，属 W1）、终点 12-15（周二，属 W2）：相交周为 W1、W2。
        self.submit_order(self.token_a, "PO-E3-P-A", source="甲店", day="2026-12-12", paid="80")
        dash = self.dashboard("start_date=2026-12-12&end_date=2026-12-15")
        ranges = dash["summary"]["week_ranges"]
        self.assertEqual(
            [(r["week_start"], r["week_end"]) for r in ranges],
            [(W1, W1_END), (W2, W2_END)],
        )
        a = self.row(dash, "buyer_a")
        self.assertEqual(self.week_of(a, W1)["received_in_scope"], True)
        self.assertEqual(self.week_of(a, W2)["received_in_scope"], False)


class SourceFilterNoMatchTests(E3CrossWeekBase):
    def test_other_source_received_not_counted_unreceived(self):
        self.submit_order(self.token_a, "PO-E3-S-A", source="甲店", day="2026-12-08", paid="100")
        self.upload(self.token_a, "PO-E3-S-A", "S-A-PAY", "payment", taken_at="2026-12-08T09:00:00+08:00")
        self.confirm_a(W1)

        # 筛选不存在的来源：整周已交，只标“筛选无匹配”，不算未交。
        dash = self.dashboard(f"week_start={W1}&source=不存在的虚构店")
        a = self.row(dash, "buyer_a")
        w1 = self.week_of(a, W1)
        self.assertTrue(w1["has_data"])
        self.assertFalse(w1["received_in_scope"])
        self.assertEqual(w1["week_kind"], "scope_no_match")
        self.assertNotIn("buyer_a", dash["summary"]["unreceived_purchasers"])
        self.assertEqual(dash["summary"]["unreceived_weeks"], [])
        self.assertEqual(a["scope_message"], "所选期间该来源没有采购单。")


class NoOrderWeekStatusTests(E3CrossWeekBase):
    def test_purchaser_with_no_order_is_not_received(self):
        dash = self.dashboard(f"week_start={W1}")
        b = self.row(dash, "buyer_b")
        self.assertEqual(b["status"], "not_received")
        self.assertEqual(len(b["weeks"]), 1)
        self.assertEqual(b["weeks"][0]["week_start"], W1)
        self.assertEqual(b["weeks"][0]["week_end"], W1_END)
        self.assertIn("buyer_b", dash["summary"]["unreceived_purchasers"])


class PerWeekStatusListTests(E3CrossWeekBase):
    def test_four_states_listed_per_week(self):
        # 甲：W1 已确认；W2 收到待确认。
        self.submit_order(self.token_a, "PO-E3-ST-A1", source="甲店", day="2026-12-08", paid="100")
        self.upload(self.token_a, "PO-E3-ST-A1", "A1-PAY", "payment", taken_at="2026-12-08T09:00:00+08:00")
        self.confirm_a(W1)
        self.submit_order(self.token_a, "PO-E3-ST-A2", source="甲店", day="2026-12-16", paid="100")

        # 乙：W2 确认后又补传照片 → 需重新确认；W1 无单未交。
        self.submit_order(self.token_b, "PO-E3-ST-B2", source="乙店", day="2026-12-15", paid="100")
        self.upload(self.token_b, "PO-E3-ST-B2", "B2-PAY", "payment", taken_at="2026-12-15T09:00:00+08:00")
        self.assertEqual(self.confirm_week(self.token_b, W2).status_code, 200)
        self.upload(self.token_b, "PO-E3-ST-B2", "B2-PAY2", "payment", taken_at="2026-12-17T09:00:00+08:00")

        dash = self.dashboard(f"start_date={W1}&end_date={W2_END}")
        a = self.row(dash, "buyer_a")
        b = self.row(dash, "buyer_b")
        self.assertEqual(self.week_of(a, W1)["status"], "confirmed")
        self.assertEqual(self.week_of(a, W2)["status"], "received_unconfirmed")
        self.assertEqual(self.week_of(b, W1)["status"], "not_received")
        self.assertEqual(self.week_of(b, W2)["status"], "needs_reconfirmation")

        status_map = {
            (u["username"], u["week_start"]): u["status"]
            for u in dash["summary"]["unreceived_weeks"]
        }
        self.assertEqual(status_map.get(("buyer_b", W1)), "not_received")
        self.assertNotIn(("buyer_a", W1), status_map)


class NoDoubleCountTests(E3CrossWeekBase):
    def test_totals_not_doubled_by_person_week(self):
        self.submit_order(self.token_a, "PO-E3-DC-A1", source="甲店", day="2026-12-08", paid="200", price="20")
        self.submit_order(self.token_a, "PO-E3-DC-A2", source="甲店", day="2026-12-16", paid="300", price="30")
        self.upload(self.token_a, "PO-E3-DC-A1", "DC1-PAY", "payment", taken_at="2026-12-08T09:00:00+08:00")
        self.upload(self.token_a, "PO-E3-DC-A2", "DC2-PAY", "payment", taken_at="2026-12-16T09:00:00+08:00")

        dash = self.dashboard(f"start_date={W1}&end_date={W2_END}")
        active = [o for o in dash["orders"] if not o["voided"]]
        expected_subtotal = sum(Decimal(o["subtotal_total"]) for o in active)
        expected_paid = sum(Decimal(o["paid"]) for o in active)
        expected_lines = sum(o["line_count"] for o in active)
        expected_photos = sum(o["photo_count"] for o in active)

        s = dash["summary"]
        self.assertEqual(Decimal(s["subtotal_total"]), expected_subtotal)
        self.assertEqual(Decimal(s["paid_total"]), expected_paid)
        self.assertEqual(s["line_count"], expected_lines)
        self.assertEqual(s["photo_count"], expected_photos)
        # 两单分属两周，人×周枚举不应把单据/金额/照片翻倍。
        self.assertEqual(len(active), 2)
        self.assertEqual(s["order_count"], 2)


class SingleWeekClosingSnapshotRegressionTests(E3CrossWeekBase):
    def test_single_week_close_and_snapshot_reexport_unchanged(self):
        self.submit_order(self.token_a, "PO-E3-M1", source="", day="2026-12-08", name="牛肉", paid="728", price="28")
        self.add_finance("PO-E3-M1", "FIN-E3-M1-REF", "refund", "28", entry_date="2026-12-08")
        self.add_finance("PO-E3-M1", "FIN-E3-M1-REIMB", "reimbursement", "500", entry_date="2026-12-08")

        dash = self.dashboard(f"week_start={W1}")
        m1 = next(o for o in dash["orders"] if o["order_no"] == "PO-E3-M1")
        self.assertEqual(m1["unreimbursed"], "200.00")
        self.assertFalse(m1["settled"])

        self.confirm_a(W1)
        v1 = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": W1,
                "note": "E3 金额链 v1",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        ).json()
        self.assertEqual(v1["version"], 1)
        v1_bytes_before = self.export_excel(f"closing_id={v1['closing_id']}")

        self.add_finance("PO-E3-M1", "FIN-E3-M1-REIMB2", "reimbursement", "200", entry_date="2026-12-08")
        v2 = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": W1,
                "note": "E3 金额链 v2",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        ).json()
        self.assertEqual(v2["version"], 2)

        # V1 重导字节不变，快照仍记欠 200、未结清。
        v1_bytes_after = self.export_excel(f"closing_id={v1['closing_id']}")
        self.assertEqual(
            hashlib.sha256(v1_bytes_before).hexdigest(),
            hashlib.sha256(v1_bytes_after).hexdigest(),
        )
        wb1 = load_workbook(io.BytesIO(v1_bytes_after))
        rows1 = [
            r for r in list(wb1["垫付报销"].iter_rows(values_only=True))[1:]
            if r[1] == "PO-E3-M1"
        ]
        self.assertTrue(
            any(Decimal(str(r[15])) == Decimal("200.00") and r[16] == "未结清" for r in rows1),
            rows1,
        )

        wb2 = load_workbook(io.BytesIO(self.export_excel(f"closing_id={v2['closing_id']}")))
        rows2 = [
            r for r in list(wb2["垫付报销"].iter_rows(values_only=True))[1:]
            if r[1] == "PO-E3-M1"
        ]
        self.assertTrue(
            any(Decimal(str(r[15])) == Decimal("0.00") and r[16] == "已结清" for r in rows2),
            rows2,
        )

    def test_single_week_precheck_still_blocks_unconfirmed(self):
        self.submit_order(self.token_a, "PO-E3-PC", source="甲店", day="2026-12-08", paid="100")
        pre = self.client.get(
            f"/api/v1/admin/weekly-closings/precheck?week_start={W1}",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertFalse(pre["can_close"])
        blocker = next(b for b in pre["blockers"] if "buyer_a" in b)
        self.assertIn("资料已收到，待采购人确认", blocker)
        self.assertNotIn("received_unconfirmed", blocker)


if __name__ == "__main__":
    unittest.main()
