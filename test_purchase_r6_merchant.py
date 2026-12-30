"""R6 A3：商家必填的服务端约束（新版本新单拦截，旧版本/旧单/幂等重放兼容保留）。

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


class R6MerchantTests(Stage3ApiBase):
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
            json=self._payload("PO-R6-M1", client_version="1.9.7", merchant="   "),
            headers=self.headers(self.token_a),
        )
        self.assertEqual(resp.status_code, 422, resp.text)
        self.assertIn("请填写商家", resp.json()["detail"])

    def test_new_client_merchant_accepted(self) -> None:
        resp = self.submit(
            self.token_a,
            self._payload("PO-R6-M2", client_version="1.9.7", merchant="虚构便民菜铺"),
        )
        self.assertEqual(resp["merchant"], "虚构便民菜铺")

    def test_legacy_client_blank_merchant_kept(self) -> None:
        self.submit(self.token_a, self._payload("PO-R6-M3", merchant=""))
        detail = self.client.get(
            "/api/v1/orders/PO-R6-M3", headers=self.headers(self.token_a)
        ).json()
        self.assertEqual(detail["merchant"], "")

    def test_legacy_version_below_threshold_blank_kept(self) -> None:
        self.submit(
            self.token_a,
            self._payload("PO-R6-M4", client_version="1.9.6", merchant=""),
        )
        detail = self.client.get(
            "/api/v1/orders/PO-R6-M4", headers=self.headers(self.token_a)
        ).json()
        self.assertEqual(detail["merchant"], "")

    def test_idempotent_replay_legacy_blank_merchant(self) -> None:
        payload = self._payload("PO-R6-M5", merchant="")
        self.submit(self.token_a, payload)
        replay = self.submit(self.token_a, payload)
        self.assertEqual(replay["order_no"], "PO-R6-M5")
        detail = self.client.get(
            "/api/v1/orders/PO-R6-M5", headers=self.headers(self.token_a)
        ).json()
        self.assertEqual(detail["merchant"], "")

    def test_reweigh_and_photo_legacy_blank_merchant_ok(self) -> None:
        self.submit(self.token_a, self._payload("PO-R6-M6", merchant=""))
        rw = self.client.post(
            "/api/v1/orders/PO-R6-M6/reweighs",
            json={
                "event_id": "RW-R6-M6",
                "line_no": 1,
                "received": "9.5",
                "received_unit": "公斤",
                "weighed_at": safe_purchased_at().replace("08:00:00", "11:00:00"),
                "expected_version": 0,
            },
            headers=self.headers(self.token_a),
        )
        self.assertEqual(rw.status_code, 200, rw.text)
        photo = self.client.post(
            "/api/v1/orders/PO-R6-M6/photos",
            data={
                "photo_id": "PH-R6-M6",
                "category": "receipt",
                "source": "camera",
                "taken_at": safe_purchased_at(),
            },
            files={
                "original": ("o.jpg", b"\xff\xd8\xff\xe0" + b"x" * 16 + b"\xff\xd9", "image/jpeg"),
                "watermarked": ("w.jpg", b"\xff\xd8\xff\xe0" + b"y" * 16 + b"\xff\xd9", "image/jpeg"),
            },
            headers=self.headers(self.token_a),
        )
        self.assertEqual(photo.status_code, 201, photo.text)
        detail = self.client.get(
            "/api/v1/orders/PO-R6-M6", headers=self.headers(self.token_a)
        ).json()
        self.assertEqual(detail["merchant"], "")

    def test_new_client_replay_existing_blank_merchant_not_forced(self) -> None:
        # 旧版本先落单（空商家）；后续带新版本号的幂等重放不得强制补商家或改原值。
        legacy = self._payload("PO-R6-M7", merchant="")
        self.submit(self.token_a, legacy)
        replay_payload = self._payload("PO-R6-M7", client_version="1.9.7", merchant="")
        resp = self.client.post(
            "/api/v1/orders",
            json=replay_payload,
            headers=self.headers(self.token_a),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        detail = self.client.get(
            "/api/v1/orders/PO-R6-M7", headers=self.headers(self.token_a)
        ).json()
        self.assertEqual(detail["merchant"], "")


if __name__ == "__main__":
    unittest.main()
