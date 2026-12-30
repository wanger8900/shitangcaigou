"""自主优化迭代边界回归 R1：跨周/跨月/跨年边界、空来源隔离、重量单位换算精度。

全部使用固定历史日期（均早于当前时刻）与隔离临时 SQLite/虚构数据，
不依赖运行当天的时钟，凌晨/周一凌晨运行结果稳定。

运行：
    python -m unittest -v test_purchase_boundary_r1.py
"""

from __future__ import annotations

import unittest

from test_purchase_stage3 import Stage3ApiBase, order_payload


def _detail_items(detail: dict) -> dict[int, dict]:
    return {int(item["line_no"]): item for item in detail["items"]}


class BoundaryRegressionTests(Stage3ApiBase):
    def _submit(
        self,
        order_no: str,
        purchased_at: str,
        *,
        items: list[dict],
        paid: str,
        source: str = "虚构城东老李牛肉摊",
        merchant: str = "虚构城东老李牛肉摊",
    ) -> dict:
        payload = order_payload(
            order_no,
            purchased_at=purchased_at,
            source=source,
            merchant=merchant,
            items=items,
            paid=paid,
            refund="0",
            reimbursed="0",
        )
        return self.submit(self.token_a, payload)

    def _dashboard(self, **params: str) -> dict:
        qs = "&".join(f"{k}={v}" for k, v in params.items())
        resp = self.client.get(
            f"/api/v1/admin/dashboard?{qs}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    def _order_nos(self, dashboard: dict) -> set[str]:
        return {o["order_no"] for o in dashboard["orders"]}

    def _detail(self, order_no: str) -> dict:
        resp = self.client.get(
            f"/api/v1/admin/orders/{order_no}/detail",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    # ---- 周一 00:00 切周前后归属 ----

    def test_week_boundary_monday_zero_hour_and_sunday_night(self) -> None:
        self._submit(
            "PO-BW-MON",
            "2026-02-02T00:00:00+08:00",
            items=[{"name": "牛肉", "qty": "2", "unit": "斤", "price": "28"}],
            paid="56",
        )
        self._submit(
            "PO-BW-SUN",
            "2026-02-01T23:59:00+08:00",
            items=[{"name": "土豆", "qty": "10", "unit": "斤", "price": "2"}],
            paid="20",
        )

        mon = self._detail("PO-BW-MON")
        sun = self._detail("PO-BW-SUN")
        self.assertEqual(mon["purchase_date_beijing"], "2026-02-02")
        self.assertEqual(sun["purchase_date_beijing"], "2026-02-01")

        # 2026-02-02（周一）所属周：含周一单，不含前一日夜间单
        this_week = self._dashboard(week_start="2026-02-02")
        this_nos = self._order_nos(this_week)
        self.assertIn("PO-BW-MON", this_nos)
        self.assertNotIn("PO-BW-SUN", this_nos)

        # 上一周（2026-01-26 周一）：含周日夜间单，不含周一单
        prev_week = self._dashboard(week_start="2026-01-26")
        prev_nos = self._order_nos(prev_week)
        self.assertIn("PO-BW-SUN", prev_nos)
        self.assertNotIn("PO-BW-MON", prev_nos)

    # ---- 月末 23:59 与次月 00:00 ----

    def test_month_boundary_nov30_night_and_dec1_zero_hour(self) -> None:
        self._submit(
            "PO-BM-NOV",
            "2026-11-30T23:59:00+08:00",
            items=[{"name": "白菜", "qty": "5", "unit": "斤", "price": "2"}],
            paid="10",
        )
        self._submit(
            "PO-BM-DEC",
            "2026-12-01T00:00:00+08:00",
            items=[{"name": "青菜", "qty": "5", "unit": "斤", "price": "2"}],
            paid="10",
        )

        nov = self._dashboard(start_date="2026-11-30", end_date="2026-11-30")
        dec = self._dashboard(start_date="2026-12-01", end_date="2026-12-01")
        self.assertIn("PO-BM-NOV", self._order_nos(nov))
        self.assertNotIn("PO-BM-DEC", self._order_nos(nov))
        self.assertIn("PO-BM-DEC", self._order_nos(dec))
        self.assertNotIn("PO-BM-NOV", self._order_nos(dec))

    # ---- 跨年 12-31 23:59 与次年 01-01 00:00 ----

    def test_cross_year_dec31_night_and_jan1_zero_hour(self) -> None:
        self._submit(
            "PO-BY-DEC",
            "2025-12-31T23:59:00+08:00",
            items=[{"name": "猪肉", "qty": "2", "unit": "斤", "price": "15"}],
            paid="30",
        )
        self._submit(
            "PO-BY-JAN",
            "2026-01-01T00:00:00+08:00",
            items=[{"name": "鸡蛋", "qty": "10", "unit": "个", "price": "1"}],
            paid="10",
        )

        dec = self._dashboard(start_date="2025-12-31", end_date="2025-12-31")
        jan = self._dashboard(start_date="2026-01-01", end_date="2026-01-01")
        self.assertIn("PO-BY-DEC", self._order_nos(dec))
        self.assertNotIn("PO-BY-JAN", self._order_nos(dec))
        self.assertIn("PO-BY-JAN", self._order_nos(jan))
        self.assertNotIn("PO-BY-DEC", self._order_nos(jan))

    # ---- 空来源（__unspecified__）筛选与导出隔离 ----

    def test_unspecified_source_filter_isolation(self) -> None:
        self._submit(
            "PO-BS-EMPTY",
            "2026-12-05T09:00:00+08:00",
            source="",
            merchant="",
            items=[{"name": "豆腐", "qty": "2", "unit": "个", "price": "2"}],
            paid="4",
        )
        self._submit(
            "PO-BS-FULL",
            "2026-12-05T09:05:00+08:00",
            items=[{"name": "牛肉", "qty": "2", "unit": "斤", "price": "28"}],
            paid="56",
        )

        unspecified = self._dashboard(
            start_date="2026-12-05", end_date="2026-12-05", source="__unspecified__"
        )
        self.assertEqual(self._order_nos(unspecified), {"PO-BS-EMPTY"})

        full = self._dashboard(
            start_date="2026-12-05", end_date="2026-12-05",
            source="虚构城东老李牛肉摊",
        )
        self.assertEqual(self._order_nos(full), {"PO-BS-FULL"})

    # ---- 斤/公斤/克 单位换算与逐项小计精度 ----

    def test_weight_unit_conversion_and_subtotal_precision(self) -> None:
        items = [
            {"name": "牛肉", "qty": "2", "unit": "斤", "price": "28"},
            {"name": "食用油", "qty": "2", "unit": "桶", "price": "85"},
            {"name": "调料", "qty": "500", "unit": "克", "price": "0.03"},
        ]
        self._submit("PO-BU-1", "2026-12-05T10:00:00+08:00", items=items, paid="241")

        detail = self._detail("PO-BU-1")
        by_line = _detail_items({"items": detail["order_detail"]["items"]})
        self.assertEqual(by_line[1]["subtotal"], "56.00")
        self.assertEqual(by_line[2]["subtotal"], "170.00")
        self.assertEqual(by_line[3]["subtotal"], "15.00")
        self.assertEqual(detail["subtotal_total"], "241.00")

        # 复称 1 公斤 = 2 斤，与采购数量一致，判为 matched
        self.reweigh(
            self.token_a, "PO-BU-1", "RW-BU-1", 1, "1", "公斤", 0,
            weighed_at="2026-12-05T10:20:00+08:00",
        )
        detail2 = self._detail("PO-BU-1")
        reweigh_items = detail2["reweighs"]["items"]
        self.assertEqual(reweigh_items[0]["status"], "matched")
        self.assertEqual(reweigh_items[0]["difference"], "0")


if __name__ == "__main__":
    unittest.main()
