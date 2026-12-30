"""按日记账返工 R1 永久回归：未指定来源跨周流水/导出/封账标签，退回补件的结构化补图项。"""

from __future__ import annotations

import json
import warnings
from collections import Counter
from io import BytesIO
from urllib.parse import urlencode
from zipfile import ZipFile

from openpyxl import load_workbook

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from test_purchase_stage3 import order_payload, safe_purchased_at
from test_purchase_stage3_r1 import R1Base

FILTER = "__unspecified__"


class UnspecifiedSourceReworkTests(R1Base):
    def test_unspecified_source_cross_week_flows_exports_and_closing_label(self):
        for no, shop, day in [
            ("R1U-A1", "", "01"),
            ("R1U-A2", "", "08"),
            ("R1U-B1", "乙店", "01"),
            ("R1U-B2", "乙店", "08"),
        ]:
            purchased_at = f"2026-12-{day}T09:00:00+08:00"
            self.submit(self.token_a, order_payload(no, source=shop, merchant=shop, purchased_at=purchased_at))
            self.upload(self.token_a, no, "PAY" + no, "payment", taken_at=purchased_at)
            if day == "01":
                for kind, amount in [("refund", "28"), ("reimbursement", "500")]:
                    resp = self.add_finance(no, no + kind, kind, amount, entry_date="2026-12-08")
                    self.assertEqual(resp.status_code, 200, resp.text)

        # 未指定来源筛选必须包含跨周资金流水，且不混入具名商家。
        resp = self.client.get(
            "/api/v1/admin/dashboard",
            params={"week_start": "2026-12-07", "source": FILTER},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        body = resp.json()
        self.assertEqual(Counter(c["order_no"] for c in body["cross_week_entries"]), Counter({"R1U-A1": 2}))
        self.assertEqual([o["order_no"] for o in body["orders"]], ["R1U-A2"])

        # 七表 Excel：范围说明为可读中文，任何单元格不得漏出内部筛选代码，流水含未指定跨周单。
        excel = self.export_excel(urlencode({"week_start": "2026-12-07", "source": FILTER}))
        wb = load_workbook(BytesIO(excel), data_only=True)
        self.assertEqual(wb["导出说明"]["B5"].value, "来源：未指定来源")
        self.assertEqual({row[0] for row in list(wb["明细"].values)[1:] if row[0]}, {"R1U-A2"})
        flow_orders = {row[1] for row in list(wb["垫付报销"].values)[1:] if row[1]}
        self.assertIn("R1U-A1", flow_orders, "未指定来源导出漏掉跨周流水单 R1U-A1")
        self.assertIn("R1U-A2", flow_orders)
        self.assertNotIn("R1U-B1", flow_orders)
        for ws in wb.worksheets:
            for row in ws.iter_rows(values_only=True):
                for value in row:
                    if isinstance(value, str):
                        self.assertNotIn(FILTER, value, f"{ws.title} 漏出内部代码")

        # 照片 ZIP 只含当期未指定来源明细。
        photos = self.export_photos(urlencode({"week_start": "2026-12-07", "source": FILTER}))
        with ZipFile(BytesIO(photos)) as pkg:
            self.assertIsNone(pkg.testzip())
            self.assertEqual({p["order_no"] for p in json.loads(pkg.read("manifest.json"))["files"]}, {"R1U-A2"})

        # 未指定来源新封账：返回、快照、重导都用可读范围名称。
        for week in ["2026-11-30", "2026-12-07"]:
            self.assertEqual(self.confirm_week(self.token_a, week).status_code, 200)
        closing = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": "2026-12-07",
                "source": FILTER,
                "note": "未指定来源封账",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        )
        self.assertEqual(closing.status_code, 200, closing.text)
        closing_body = closing.json()
        self.assertEqual(closing_body["scope_label"], "来源：未指定来源")
        closing_id = closing_body["closing_id"]
        snapshot = self.client.get(f"/api/v1/admin/weekly-closings/{closing_id}", headers=self.headers(self.token_admin))
        self.assertEqual(snapshot.status_code, 200, snapshot.text)
        self.assertEqual(snapshot.json()["scope"]["label"], "来源：未指定来源")
        reexport = self.export_excel(urlencode({"closing_id": closing_id}))
        wb2 = load_workbook(BytesIO(reexport), data_only=True)
        self.assertEqual(wb2["导出说明"]["B5"].value, "来源：未指定来源")
        self.assertIn("R1U-A1", {row[1] for row in list(wb2["垫付报销"].values)[1:] if row[1]})


class SupplementItemsReworkTests(R1Base):
    def setUp(self):
        super().setUp()
        order_no = "PO-R1-SUPP"
        purchased_at = safe_purchased_at()
        payload = order_payload(order_no, purchased_at=purchased_at)
        self.submit(self.token_a, payload)

    def ret(self, event_id: str, items, **extra):
        return self.admin_post(
            f"/api/v1/admin/orders/PO-R1-SUPP/review-events",
            {
                "event_id": event_id,
                "action": "return_for_supplement",
                "note": "请按勾选项目补图",
                "reason": "资料不完整",
                "basis": "R1 结构化补件",
                "supplement_items": items,
                **extra,
            },
        )

    def test_invalid_supplement_items_are_rejected(self):
        cases = [
            ("EV-R1-BAD1", [{"category": "other"}], "不支持的类别"),
            ("EV-R1-BAD2", [{"category": "goods"}], "行级补图缺行号"),
            ("EV-R1-BAD3", [{"category": "scale", "line_no": 99}], "行级补图指向不存在行"),
            ("EV-R1-BAD4", [{"category": "receipt", "line_no": 1}], "整单补票不得绑定行号"),
            ("EV-R1-BAD5", [{"category": "goods", "line_no": 1}, {"category": "goods", "line_no": 1}], "重复目标"),
        ]
        for event_id, items, label in cases:
            with self.subTest(label=label):
                self.assertEqual(self.ret(event_id, items).status_code, 422)
        state = self.client.get("/api/v1/orders/PO-R1-SUPP/review", headers=self.headers(self.token_admin)).json()
        self.assertNotEqual(state["status"], "returned", "非法补件不得落库生效")

    def test_structured_items_round_trip_to_purchaser_tasks_and_idempotent(self):
        items = [
            {"category": "scale", "line_no": 1},
            {"category": "goods", "line_no": 2},
            {"category": "receipt"},
            {"category": "payment"},
        ]
        first = self.ret("EV-R1-SUPPL-1", items)
        self.assertEqual(first.status_code, 200, first.text)
        self.assertTrue(first.json()["created"])
        # 相同 event_id + 相同勾选幂等
        replay = self.ret("EV-R1-SUPPL-1", items)
        self.assertEqual(replay.status_code, 200, replay.text)
        self.assertFalse(replay.json()["created"])
        # 相同 event_id + 不同勾选冲突
        clash = self.ret("EV-R1-SUPPL-1", [{"category": "receipt"}])
        self.assertEqual(clash.status_code, 409)

        tasks = self.client.get("/api/v1/purchaser/review-tasks", headers=self.headers(self.token_a))
        self.assertEqual(tasks.status_code, 200, tasks.text)
        task = next(t for t in tasks.json()["tasks"] if t["order_no"] == "PO-R1-SUPP")
        self.assertEqual(
            task["supplement_items"],
            [
                {"line_no": 1, "category": "scale"},
                {"line_no": 2, "category": "goods"},
                {"line_no": None, "category": "receipt"},
                {"line_no": None, "category": "payment"},
            ],
        )
        self.assertEqual(task["latest_note"], "请按勾选项目补图")


if __name__ == "__main__":
    import unittest

    unittest.main()