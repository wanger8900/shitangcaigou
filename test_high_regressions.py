"""高等级问题回归，每个场景单独创建临时 SQLite 数据库和凭证目录。"""
from unittest.mock import patch

from test_purchase_stage3 import Stage3ApiBase, fake_jpeg, order_payload

API = "/api/v1"
WB = API + "/admin/workbench"


class HighRegressions(Stage3ApiBase):
    def test_ownership_write_failure_rolls_back_and_retry_succeeds(self):
        auth = self.app.state.auth_service
        data = order_payload("ATOMIC")
        headers = self.headers(self.token_a)
        with patch.object(auth, "claim_order", side_effect=RuntimeError("模拟归属写入失败")):
            result = self.client.post(API + "/orders", headers=headers, json=data)
        self.assertEqual(result.status_code, 500)
        self.assertIsNone(self.app.state.store.get_order("ATOMIC"))
        self.assertIsNone(auth.get_order_owner("ATOMIC"))
        saved = self.submit(self.token_a, data)
        self.assertEqual(auth.get_order_owner("ATOMIC"), "buyer_a")
        self.assertEqual(self.submit(self.token_a, data)["server_received_at"], saved["server_received_at"])
        self.assertEqual(self.client.post(API + "/orders", json=data,
                                          headers=self.headers(self.token_b)).status_code, 403)
        self.app.state.store.submit_order(order_payload("LEGACY"))
        self.assertEqual(self.client.post(API + "/orders", json=order_payload("LEGACY"),
                                          headers=headers).status_code, 409)
        self.assertIsNone(auth.get_order_owner("LEGACY"))

    def test_reviews_keep_their_own_authors_and_photos(self):
        self.submit(self.token_a, order_payload("HISTORY"))
        self.app.state.auth_service.create_user("admin_b", "AdminB-pass-789", "admin", display_name="管理员乙")
        second = self.login("admin_b", "AdminB-pass-789")["token"]
        first = self.headers(self.token_admin)
        path = WB + "/review-orders/HISTORY"
        def review(headers, action, note):
            result = self.client.post(path + "/review", headers=headers, json=dict(action=action, note=note))
            self.assertEqual(result.status_code, 200, result.text)
            return result.json()["note_id"]

        original = review(first, "reject", "请补充小票")
        latest = review(self.headers(second), "approve", "已查验")
        self.assertNotEqual(original, latest)
        # 模拟首位管理员的照片在下一次审核之后才续传。
        self.app.state.workbench_store.add_note_photo(
            original, photo_id="NOTE-FIRST", source="camera", taken_at="2026-12-26T12:00:00+08:00",
            original=fake_jpeg("first"), watermarked=fake_jpeg("first-mark"), uploaded_by="admin_a",
        )
        detail = self.client.get(path, headers=first).json()
        notes = detail["notes"]
        self.assertEqual([(n["author_name"], n["text"], n["conclusion"], len(n["photos"])) for n in notes],
                         [("管理员甲", "请补充小票", "rejected", 1), ("管理员乙", "已查验", "approved", 0)])
        self.assertEqual(self.client.get(notes[0]["photos"][0]["url"], headers=first).content,
                         fake_jpeg("first-mark"))
        self.assertEqual(detail["review"]["conclusion"], "approved")
