"""R4 跨周流水类别与结清状态专项回归。

全部使用临时 SQLite、虚构账号和虚构采购数据；不访问真实数据目录。
"""

from __future__ import annotations

from io import BytesIO
from urllib.parse import urlencode

from openpyxl import load_workbook

from test_purchase_stage3 import order_payload
from test_purchase_stage3_r1 import R1Base

UNSPECIFIED = "__unspecified__"
WEEK_START = "2026-12-07"


class CrossWeekSettlementR4Tests(R1Base):
    def _excel_rows(self, query: str):
        content = self.export_excel(query)
        wb = load_workbook(BytesIO(content), data_only=True)
        ws = wb["垫付报销"]
        rows = list(ws.iter_rows(values_only=True))
        return rows[0], rows[1:]

    def _a1_cross_rows(self, rows):
        return [
            row for row in rows
            if row[1] == "R4-A1" and row[12] == "是（跨周）"
        ]

    def _close_week(self, *, version: int):
        resp = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": WEEK_START,
                "source": UNSPECIFIED,
                "note": f"R4虚构未指定来源封账v{version}",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        body = resp.json()
        self.assertEqual(body["version"], version)
        return body

    def test_cross_week_category_is_neutral_and_settlement_requires_zero_balance(self):
        # 12月1日采购、实付728；12月8日跨周退款28、报销500，余额200。
        payload_a = order_payload(
            "R4-A1",
            source="",
            merchant="",
            purchased_at="2026-12-01T09:00:00+08:00",
            items=[{"name": "虚构牛肉", "qty": "1", "unit": "批", "price": "728"}],
            paid="728",
        )
        self.submit(self.token_a, payload_a)
        self.upload(
            self.token_a, "R4-A1", "R4-A1-PAY", "payment",
            taken_at="2026-12-01T09:05:00+08:00",
        )
        for event_id, kind, amount in [
            ("R4-A1-REFUND-28", "refund", "28"),
            ("R4-A1-REIMB-500", "reimbursement", "500"),
        ]:
            resp = self.add_finance(
                "R4-A1", event_id, kind, amount, entry_date="2026-12-08"
            )
            self.assertEqual(resp.status_code, 200, resp.text)

        # 另一个有来源商家的跨周流水不得串入“未指定来源”筛选。
        payload_b = order_payload(
            "R4-B1",
            source="虚构乙店",
            merchant="虚构乙店",
            purchased_at="2026-12-01T10:00:00+08:00",
            items=[{"name": "虚构鸡蛋", "qty": "1", "unit": "批", "price": "30"}],
            paid="30",
        )
        self.submit(self.token_a, payload_b)
        self.upload(
            self.token_a, "R4-B1", "R4-B1-PAY", "payment",
            taken_at="2026-12-01T10:05:00+08:00",
        )
        b_refund = self.add_finance(
            "R4-B1", "R4-B1-REFUND", "refund", "10", entry_date="2026-12-08"
        )
        self.assertEqual(b_refund.status_code, 200, b_refund.text)

        payload_current = order_payload(
            "R4-A2",
            source="",
            merchant="",
            purchased_at="2026-12-08T09:00:00+08:00",
            items=[{"name": "虚构当日青菜", "qty": "1", "unit": "批", "price": "1"}],
            paid="1",
        )
        self.submit(self.token_a, payload_current)
        self.upload(
            self.token_a, "R4-A2", "R4-A2-PAY", "payment",
            taken_at="2026-12-08T09:05:00+08:00",
        )
        confirm = self.confirm_week(self.token_a, WEEK_START, reason="R4本周核对")
        self.assertEqual(confirm.status_code, 200, confirm.text)

        params = urlencode({"week_start": WEEK_START, "source": UNSPECIFIED})

        # 管理端看板：余额200，API明确未结清。
        dash = self.client.get(
            f"/api/v1/admin/dashboard?{params}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(dash.status_code, 200, dash.text)
        body = dash.json()
        cross = body["cross_week_entries"]
        self.assertEqual({e["order_no"] for e in cross}, {"R4-A1"})
        self.assertEqual(len(cross), 2)
        self.assertTrue(all(e["order_unreimbursed_after"] == "200.00" for e in cross))
        self.assertTrue(all(e["order_settled_after"] is False for e in cross))

        # 封账预检只称“跨周流水”，不提前声称结清。
        precheck = self.client.get(
            f"/api/v1/admin/weekly-closings/precheck?{params}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(precheck.status_code, 200, precheck.text)
        warnings = precheck.json()["warnings"]
        self.assertIn("本周含 2 条跨周流水", warnings)
        self.assertFalse(any("跨周结清" in text for text in warnings), warnings)

        # 周 Excel：E列为中性流水类别，P=200，Q=未结清。
        header, rows = self._excel_rows(f"week_start={WEEK_START}&source={UNSPECIFIED}")
        self.assertEqual(header[4], "流水类别")
        self.assertEqual(header[16], "该单结清状态")
        a_rows = self._a1_cross_rows(rows)
        self.assertEqual(len(a_rows), 2)
        self.assertEqual(
            sorted(row[4] for row in a_rows),
            ["跨周报销", "跨周退款"],
        )
        for row in a_rows:
            self.assertNotIn("结清后续", row[4])
            self.assertEqual(row[13:17], (28, 500, 200, "未结清"))

        # 指定北京时间单日区间同样保留这两笔跨周流水，且不串入乙店。
        _, day_rows = self._excel_rows(
            "start_date=2026-12-08&end_date=2026-12-08&source=" + UNSPECIFIED
        )
        day_a = self._a1_cross_rows(day_rows)
        self.assertEqual(len(day_a), 2)
        self.assertFalse(any(row[1] == "R4-B1" for row in day_rows))

        # 封账 v1 与封账重导保持同一状态。
        closing1 = self._close_week(version=1)
        self.assertIn("本周含 2 条跨周流水", closing1["precheck"]["warnings"])
        _, closed_rows1 = self._excel_rows(f"closing_id={closing1['closing_id']}")
        closed_a1 = self._a1_cross_rows(closed_rows1)
        self.assertEqual(len(closed_a1), 2)
        self.assertTrue(all(row[16] == "未结清" for row in closed_a1))

        # 补报销200后余额为零，类别仍只是报销，状态才变为已结清。
        final = self.add_finance(
            "R4-A1", "R4-A1-REIMB-200", "reimbursement", "200",
            entry_date="2026-12-08",
        )
        self.assertEqual(final.status_code, 200, final.text)

        dash2 = self.client.get(
            f"/api/v1/admin/dashboard?{params}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(dash2.status_code, 200, dash2.text)
        cross2 = dash2.json()["cross_week_entries"]
        self.assertEqual(len(cross2), 3)
        self.assertTrue(all(e["order_unreimbursed_after"] == "0.00" for e in cross2))
        self.assertTrue(all(e["order_settled_after"] is True for e in cross2))

        precheck2 = self.client.get(
            f"/api/v1/admin/weekly-closings/precheck?{params}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(precheck2.status_code, 200, precheck2.text)
        warnings2 = precheck2.json()["warnings"]
        self.assertIn("本周含 3 条跨周流水", warnings2)
        self.assertFalse(any("跨周结清" in text for text in warnings2), warnings2)

        _, rows2 = self._excel_rows(f"week_start={WEEK_START}&source={UNSPECIFIED}")
        a_rows2 = self._a1_cross_rows(rows2)
        self.assertEqual(len(a_rows2), 3)
        self.assertEqual(
            sorted(row[4] for row in a_rows2),
            ["跨周报销", "跨周报销", "跨周退款"],
        )
        for row in a_rows2:
            self.assertEqual(row[15], 0)
            self.assertEqual(row[16], "已结清")

        closing2 = self._close_week(version=2)
        _, closed_rows2 = self._excel_rows(f"closing_id={closing2['closing_id']}")
        closed_a2 = self._a1_cross_rows(closed_rows2)
        self.assertEqual(len(closed_a2), 3)
        self.assertTrue(all(row[15] == 0 and row[16] == "已结清" for row in closed_a2))
