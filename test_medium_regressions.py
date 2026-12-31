"""历史单定位、价格精度和导出数值回归。"""
from io import BytesIO

from openpyxl import load_workbook

from test_purchase_stage3 import Stage3ApiBase, order_payload

ROOT = "/api/v1/admin/workbench"


class MediumRegressions(Stage3ApiBase):
    def setUp(self):
        super().setUp()
        self.admin = self.headers(self.token_admin)

    def create(self, no, time, price="1.005"):
        self.submit(self.token_a, order_payload(
            no, purchased_at=time, paid="100.50",
            items=[dict(name="白菜", qty="100", unit="斤", price=price)],
        ))

    def test_prices_before_the_effective_time_of_an_old_order(self):
        self.create("OLD", "2023-02-02T09:00:00+08:00")
        self.create("BEFORE", "2024-04-01T23:00:00+08:00")
        self.create("SAME", "2024-04-02T00:01:00+08:00")
        self.create("TARGET", "2024-04-02T00:01:00+08:00")
        self.create("LATER", "2024-04-02T00:02:00+08:00", "2.75")
        self.create("RECENT", "2026-12-25T10:00:00+08:00", "3")
        params = dict(name="白菜", unit="斤", exclude_order_no="TARGET")
        res = self.client.get(ROOT + "/recent-prices", params=params, headers=self.admin)
        self.assertEqual(res.status_code, 200, res.text)
        rows = res.json()["prices"]
        self.assertEqual([row["order_no"] for row in rows], ["BEFORE"])
        self.assertEqual(rows[0]["unit_price"], "1.005")
        self.assertEqual(rows[0]["amount"], "100.50")
        params["exclude_order_no"] = "MISSING"
        self.assertEqual(self.client.get(ROOT + "/recent-prices", params=params,
                                         headers=self.admin).status_code, 404)

    def test_locate_outside_filters_after_time_correction(self):
        self.create("HISTORY", "2025-11-12T10:00:00+08:00")
        change = self.client.post("/api/v1/admin/orders/HISTORY/review-events", headers=self.admin,
            json=dict(event_id="MOVE", action="admin_correction", reason="时间误填", basis="小票",
                      changes=dict(purchased_at="2025-11-01T01:00:00+08:00")))
        self.assertEqual(change.status_code, 200, change.text)
        path = ROOT + "/review-orders/HISTORY"
        params = dict(start_date="2026-12-01", end_date="2026-12-31", q="无匹配", abnormal="1")
        self.assertEqual(self.client.get(path, params=params, headers=self.admin).status_code, 404)
        params["locate"] = "true"
        result = self.client.get(path, params=params, headers=self.admin)
        self.assertEqual(result.status_code, 200, result.text)
        self.assertEqual(result.json()["order_no"], "HISTORY")
        self.assertEqual(result.json()["lines"][0]["unit_price"], "1.005")
        self.assertEqual(self.client.get(path, params=params, headers=self.headers(self.token_a)).status_code, 403)
        self.assertEqual(self.client.get(path + "X", params=params, headers=self.admin).status_code, 404)

    def test_workbook_numeric_cells_and_single_payment(self):
        self.create("FIRST", "2025-11-01T12:00:00+08:00")
        self.submit(self.token_a, order_payload("SECOND", purchased_at="2025-11-01T12:10:00+08:00"))
        for kind in ("simple", "detail"):
            with self.subTest(kind=kind):
                resp = self.client.post(ROOT + "/exports", headers=self.admin,
                    json=dict(kind=kind, start_date="2025-11-01", end_date="2025-11-01"))
                data = self.client.get(resp.json()["job"]["download_url"], headers=self.admin)
                sheet = load_workbook(BytesIO(data.content)).active
                rows = list(sheet.iter_rows(min_row=2))
                self.assertEqual(len(rows), 4)
                for row in rows[:-1]:
                    self.assertTrue(all(cell.data_type == "n" for cell in row[2:5]))
                cab = next(row for row in rows if row[1].value == "白菜")
                self.assertEqual([cell.value for cell in cab[2:6]], [1.005, 100, 100.5, 100.5])
                payments = [row[5].value for row in rows[:-1] if row[5].value is not None]
                self.assertCountEqual(payments, [728, 100.5])
                self.assertEqual(rows[-1][1].value, "当日合计")
                self.assertEqual(rows[-1][5].value, sum(payments))
                self.assertEqual(rows[-1][5].number_format, "0.00")
