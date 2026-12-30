"""R6 C4：审核状态批量拉取（游标分页、单号补漏、权限隔离、状态覆盖）。

全部使用临时 SQLite、临时照片目录和虚构数据，不访问正式数据。
"""

from __future__ import annotations

import unittest
import warnings

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from test_purchase_stage3 import Stage3ApiBase, order_payload, safe_purchased_at


class R6ReviewBatchTests(Stage3ApiBase):
    def _submit(self, token: str, order_no: str, merchant: str = "虚构菜铺") -> dict:
        payload = order_payload(
            order_no,
            purchased_at=safe_purchased_at(),
            merchant=merchant,
            items=[{"name": "白菜", "qty": "10", "unit": "斤", "price": "28"}],
            paid="280",
        )
        return self.submit(token, payload)

    def _admin_event(self, order_no: str, body: dict) -> dict:
        resp = self.client.post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            json=body,
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    def setUp(self) -> None:
        super().setUp()
        # 采购员甲：一单待核、一单已复核
        self._submit(self.token_a, "PO-R6-B1")
        self._submit(self.token_a, "PO-R6-B2")
        self._admin_event(
            "PO-R6-B2",
            {
                "event_id": "EV-R6-ACCEPT",
                "action": "admin_accept",
                "review_method": "document_check",
                "basis": "012 资料核对",
                "note": "补件齐全",
            },
        )
        # 采购员乙：一单退回补证、一单作废
        self._submit(self.token_b, "PO-R6-C1")
        self._admin_event(
            "PO-R6-C1",
            {
                "event_id": "EV-R6-RETURN",
                "action": "return_for_supplement",
                "note": "缺小票照片",
                "basis": "012 退回补证",
            },
        )
        self._submit(self.token_b, "PO-R6-C2")
        self._admin_event(
            "PO-R6-C2",
            {
                "event_id": "EV-R6-VOID",
                "action": "admin_void",
                "reason": "测试作废，原件保留",
                "basis": "012 作废",
            },
        )

    def _batch(self, token: str | None, body: dict) -> dict:
        headers = self.headers(token) if token else {}
        resp = self.client.post("/api/v1/review-states/batch", json=body, headers=headers)
        return resp

    def test_admin_pagination_covers_all_orders(self) -> None:
        collected: list[str] = []
        cursor = None
        pages = 0
        while True:
            body = {"limit": 1, "cursor": cursor}
            resp = self._batch(self.token_admin, body)
            self.assertEqual(resp.status_code, 200, resp.text)
            data = resp.json()
            collected.extend(item["order_no"] for item in data["items"])
            pages += 1
            if not data["has_more"]:
                self.assertIsNone(data["next_cursor"])
                break
            cursor = data["next_cursor"]
            self.assertIsNotNone(cursor)
        self.assertEqual(sorted(collected), ["PO-R6-B1", "PO-R6-B2", "PO-R6-C1", "PO-R6-C2"])
        self.assertGreaterEqual(pages, 4)

    def test_purchaser_sees_only_own_orders(self) -> None:
        resp = self._batch(self.token_a, {"limit": 50})
        self.assertEqual(resp.status_code, 200, resp.text)
        owned = [item["order_no"] for item in resp.json()["items"]]
        self.assertEqual(sorted(owned), ["PO-R6-B1", "PO-R6-B2"])
        resp_b = self._batch(self.token_b, {"limit": 50})
        self.assertEqual(sorted(i["order_no"] for i in resp_b.json()["items"]), ["PO-R6-C1", "PO-R6-C2"])

    def test_order_nos_whitelist_lookup(self) -> None:
        resp = self._batch(self.token_admin, {"order_nos": ["PO-R6-C1", "PO-R6-B1"]})
        self.assertEqual(resp.status_code, 200, resp.text)
        self.assertEqual(sorted(i["order_no"] for i in resp.json()["items"]), ["PO-R6-B1", "PO-R6-C1"])
        # 采购人补漏只能取到本人单据
        resp = self._batch(self.token_a, {"order_nos": ["PO-R6-C1", "PO-R6-B1"]})
        self.assertEqual([i["order_no"] for i in resp.json()["items"]], ["PO-R6-B1"])

    def test_state_fields_cover_workflow_and_confirmation(self) -> None:
        resp = self._batch(self.token_admin, {"limit": 50})
        by_no = {i["order_no"]: i for i in resp.json()["items"]}
        self.assertEqual(by_no["PO-R6-B1"]["status"], "pending_review")
        self.assertEqual(by_no["PO-R6-B2"]["status"], "reviewed")
        self.assertEqual(by_no["PO-R6-C1"]["status"], "returned")
        self.assertTrue(by_no["PO-R6-C2"]["voided"])
        for item in by_no.values():
            self.assertIn("status_label", item)
            self.assertIn("content_fingerprint", item)
            self.assertIn("weekly_confirmation_status", item)
            self.assertIn("weekly_confirmation_label", item)
            self.assertIn("correction_status", item)
            self.assertIn("latest_event", item)

    def test_unauthenticated_rejected(self) -> None:
        resp = self._batch(None, {"limit": 50})
        self.assertEqual(resp.status_code, 401, resp.text)

    def test_purchaser_cannot_batch_admin_scope(self) -> None:
        # 采购人即便显式列出他人单号，服务端仍按归属过滤。
        resp = self._batch(self.token_a, {"order_nos": ["PO-R6-C2"]})
        self.assertEqual(resp.status_code, 200, resp.text)
        self.assertEqual(resp.json()["items"], [])


if __name__ == "__main__":
    unittest.main()
