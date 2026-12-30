"""R7 契约与旧空商家兼容回归（真实 TestClient API，临时 SQLite/虚构数据，不访问正式数据）。

覆盖：
- 新客户端新正式单空商家仍被 422 拦截；
- 升级前已正式保存的旧记录（legacy_record=true）空商家兼容保留；
- legacy_record 类型严格校验；未知/冗余字段仍被严格契约拒绝；
- 幂等重放不改写旧空商家；旧版本/旧单兼容口径不回退；
- 明细行号、金额字符串、归属与权限校验不被兼容标记削弱。
"""

from __future__ import annotations

import unittest
import warnings

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from test_purchase_stage3 import Stage3ApiBase, order_payload, safe_purchased_at


class R7ContractTests(Stage3ApiBase):
    def _payload(self, order_no: str, **overrides) -> dict:
        payload = order_payload(
            order_no,
            purchased_at=safe_purchased_at(),
            items=[{"name": "白菜", "qty": "10", "unit": "斤", "price": "28"}],
            paid="280",
        )
        payload.update(overrides)
        return payload

    def test_new_client_blank_merchant_rejected(self) -> None:
        resp = self.client.post(
            "/api/v1/orders",
            json=self._payload("PO-R7-C1", client_version="1.9.8", merchant="   "),
            headers=self.headers(self.token_a),
        )
        self.assertEqual(resp.status_code, 422, resp.text)
        self.assertIn("请填写商家", resp.json()["detail"])

    def test_new_client_merchant_accepted(self) -> None:
        resp = self.submit(
            self.token_a,
            self._payload("PO-R7-C2", client_version="1.9.8", merchant="虚构便民菜铺"),
        )
        self.assertEqual(resp["merchant"], "虚构便民菜铺")

    def test_legacy_record_blank_merchant_kept(self) -> None:
        resp = self.client.post(
            "/api/v1/orders",
            json=self._payload(
                "PO-R7-C3", client_version="1.9.8", merchant="", legacy_record=True
            ),
            headers=self.headers(self.token_a),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        detail = self.client.get(
            "/api/v1/orders/PO-R7-C3", headers=self.headers(self.token_a)
        ).json()
        self.assertEqual(detail["merchant"], "")

    def test_legacy_record_requires_bool(self) -> None:
        resp = self.client.post(
            "/api/v1/orders",
            json=self._payload(
                "PO-R7-C4", client_version="1.9.8", merchant="", legacy_record="yes"
            ),
            headers=self.headers(self.token_a),
        )
        self.assertEqual(resp.status_code, 422, resp.text)

    def test_unknownRedundantFieldsStillRejected(self) -> None:
        # R7：客户端已移除 idempotency_key/client_version_code；服务端严格契约继续拒绝未知字段。
        payload = self._payload("PO-R7-C5", client_version="1.9.8", merchant="虚构菜铺")
        payload["idempotency_key"] = "PO-R7-C5"
        payload["client_version_code"] = 19
        resp = self.client.post(
            "/api/v1/orders", json=payload, headers=self.headers(self.token_a)
        )
        self.assertEqual(resp.status_code, 422, resp.text)

    def test_legacy_record_does_not_weaken_ownership(self) -> None:
        self.submit(
            self.token_a,
            self._payload("PO-R7-C6", merchant="", legacy_record=True),
        )
        # 另一账号不能认领/覆盖旧记录。
        resp = self.client.post(
            "/api/v1/orders",
            json=self._payload("PO-R7-C6", merchant="", legacy_record=True),
            headers=self.headers(self.token_b),
        )
        self.assertIn(resp.status_code, (403, 409, 422), resp.text)

    def test_idempotent_replay_keeps_legacy_blank_merchant(self) -> None:
        payload = self._payload("PO-R7-C7", merchant="", legacy_record=True)
        self.submit(self.token_a, payload)
        replay = self.submit(
            self.token_a,
            self._payload("PO-R7-C7", client_version="1.9.8", merchant="", legacy_record=True),
        )
        self.assertEqual(replay["order_no"], "PO-R7-C7")
        detail = self.client.get(
            "/api/v1/orders/PO-R7-C7", headers=self.headers(self.token_a)
        ).json()
        self.assertEqual(detail["merchant"], "")

    def test_legacy_version_below_threshold_blank_kept(self) -> None:
        self.submit(
            self.token_a,
            self._payload("PO-R7-C8", client_version="1.9.6", merchant=""),
        )
        detail = self.client.get(
            "/api/v1/orders/PO-R7-C8", headers=self.headers(self.token_a)
        ).json()
        self.assertEqual(detail["merchant"], "")

    def test_line_no_and_amounts_preserved(self) -> None:
        payload = self._payload(
            "PO-R7-C9",
            client_version="1.9.8",
            merchant="虚构菜铺",
            items=[
                {"name": "虚构牛肉", "qty": "20", "unit": "斤", "price": "28"},
                {"name": "虚构食用油", "qty": "2", "unit": "桶", "price": "85"},
            ],
            paid="730",
        )
        resp = self.submit(self.token_a, payload)
        items = resp["items"]
        self.assertEqual([i["line_no"] for i in items], [1, 2])
        # 金额仍是字符串，避免二进制浮点误差。
        self.assertIsInstance(resp["paid"], str)


if __name__ == "__main__":
    unittest.main()
