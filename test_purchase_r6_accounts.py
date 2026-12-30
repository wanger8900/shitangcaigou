"""R6 D4：账号管理真实后端（列表/筛选/新增/改名/启停/重置密码/撤会话/保护/权限）。

全部使用临时 SQLite、临时照片目录和虚构数据，不访问正式数据。
"""

from __future__ import annotations

import unittest
import warnings

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from test_purchase_stage3 import Stage3ApiBase


class R6AccountTests(Stage3ApiBase):
    def _admin_get(self, path: str):
        return self.client.get(path, headers=self.headers(self.token_admin))

    def test_list_accounts_and_filters(self) -> None:
        resp = self._admin_get("/api/v1/admin/accounts")
        self.assertEqual(resp.status_code, 200, resp.text)
        accounts = resp.json()["accounts"]
        usernames = {a["username"] for a in accounts}
        self.assertEqual(usernames, {"buyer_a", "buyer_b", "admin_a"})

        purchasers = self._admin_get("/api/v1/admin/accounts?role=purchaser").json()["accounts"]
        self.assertEqual({a["username"] for a in purchasers}, {"buyer_a", "buyer_b"})
        admins = self._admin_get("/api/v1/admin/accounts?role=admin").json()["accounts"]
        self.assertEqual({a["username"] for a in admins}, {"admin_a"})
        active = self._admin_get("/api/v1/admin/accounts?status=active").json()["accounts"]
        self.assertEqual(len(active), 3)
        by_name = self._admin_get("/api/v1/admin/accounts?q=" + "采购员甲").json()["accounts"]
        self.assertEqual([a["username"] for a in by_name], ["buyer_a"])

    def test_create_purchaser_and_login(self) -> None:
        resp = self.client.post(
            "/api/v1/admin/accounts",
            json={
                "username": "buyer_c",
                "password": "BuyerC-pass-1",
                "display_name": "采购员丙",
                "role": "purchaser",
            },
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        account = resp.json()["account"]
        self.assertEqual(account["display_name"], "采购员丙")
        self.assertNotIn("password_hash", account)
        login = self.client.post(
            "/api/v1/auth/login",
            json={"username": "buyer_c", "password": "BuyerC-pass-1"},
        )
        self.assertEqual(login.status_code, 200, login.text)

    def test_duplicate_username_conflict(self) -> None:
        resp = self.client.post(
            "/api/v1/admin/accounts",
            json={
                "username": "buyer_a",
                "password": "Another-pass-1",
                "display_name": "重复",
                "role": "purchaser",
            },
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 409, resp.text)

    def test_invalid_payload_rejected(self) -> None:
        resp = self.client.post(
            "/api/v1/admin/accounts",
            json={
                "username": "x",
                "password": "short",
                "display_name": "无效",
                "role": "purchaser",
            },
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 422, resp.text)

    def test_update_display_name(self) -> None:
        resp = self.client.patch(
            "/api/v1/admin/accounts/buyer_b",
            json={"display_name": "采购员乙（改名）"},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        self.assertEqual(resp.json()["account"]["display_name"], "采购员乙（改名）")

    def test_deactivate_revokes_session(self) -> None:
        login = self.client.post(
            "/api/v1/auth/login",
            json={"username": "buyer_b", "password": "BuyerB-pass-456"},
        ).json()
        token = login["token"]
        me = self.client.get("/api/v1/auth/me", headers={"Authorization": f"Bearer {token}"})
        self.assertEqual(me.status_code, 200, me.text)

        resp = self.client.patch(
            "/api/v1/admin/accounts/buyer_b",
            json={"is_active": False},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        self.assertFalse(resp.json()["account"]["is_active"])

        me_after = self.client.get("/api/v1/auth/me", headers={"Authorization": f"Bearer {token}"})
        self.assertEqual(me_after.status_code, 401, me_after.text)

        # 重新启用后，旧会话仍不自动恢复，需本人重新登录。
        reactivate = self.client.patch(
            "/api/v1/admin/accounts/buyer_b",
            json={"is_active": True},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(reactivate.status_code, 200, reactivate.text)
        me_old = self.client.get("/api/v1/auth/me", headers={"Authorization": f"Bearer {token}"})
        self.assertEqual(me_old.status_code, 401, me_old.text)

    def test_last_admin_cannot_be_deactivated(self) -> None:
        # 仅有的一个可用管理员不能被停用。
        resp = self.client.patch(
            "/api/v1/admin/accounts/admin_a",
            json={"is_active": False},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 409, resp.text)
        # 第二个管理员存在时，停用他人不触发最后管理员保护。
        self.client.post(
            "/api/v1/admin/accounts",
            json={"username": "admin_b", "password": "AdminB-pass-1", "display_name": "管理员乙", "role": "admin"},
            headers=self.headers(self.token_admin),
        )
        deactivate_b = self.client.patch(
            "/api/v1/admin/accounts/admin_b",
            json={"is_active": False},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(deactivate_b.status_code, 200, deactivate_b.text)
        # 回到只剩 admin_a 可用，再停用仍被保护。
        resp_a = self.client.patch(
            "/api/v1/admin/accounts/admin_a",
            json={"is_active": False},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp_a.status_code, 409, resp_a.text)
        admins = self._admin_get("/api/v1/admin/accounts?role=admin").json()["accounts"]
        self.assertEqual({a["username"]: a["is_active"] for a in admins}, {"admin_a": True, "admin_b": False})

    def test_reset_password_revokes_old_session(self) -> None:
        login = self.client.post(
            "/api/v1/auth/login",
            json={"username": "buyer_b", "password": "BuyerB-pass-456"},
        ).json()
        token = login["token"]
        resp = self.client.post(
            "/api/v1/admin/accounts/buyer_b/reset-password",
            json={"new_password": "BuyerB-new-789"},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        me_old = self.client.get("/api/v1/auth/me", headers={"Authorization": f"Bearer {token}"})
        self.assertEqual(me_old.status_code, 401, me_old.text)
        old_login = self.client.post(
            "/api/v1/auth/login",
            json={"username": "buyer_b", "password": "BuyerB-pass-456"},
        )
        self.assertEqual(old_login.status_code, 401, old_login.text)
        new_login = self.client.post(
            "/api/v1/auth/login",
            json={"username": "buyer_b", "password": "BuyerB-new-789"},
        )
        self.assertEqual(new_login.status_code, 200, new_login.text)

    def test_revoke_sessions(self) -> None:
        self.client.post(
            "/api/v1/admin/accounts",
            json={"username": "buyer_d", "password": "BuyerD-pass-1", "display_name": "采购员丁", "role": "purchaser"},
            headers=self.headers(self.token_admin),
        )
        login = self.client.post(
            "/api/v1/auth/login",
            json={"username": "buyer_d", "password": "BuyerD-pass-1"},
        ).json()
        token = login["token"]
        resp = self.client.post(
            "/api/v1/admin/accounts/buyer_d/revoke-sessions",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        me = self.client.get("/api/v1/auth/me", headers={"Authorization": f"Bearer {token}"})
        self.assertEqual(me.status_code, 401, me.text)

    def test_purchaser_forbidden_from_account_management(self) -> None:
        cases = [
            ("get", "/api/v1/admin/accounts", None),
            ("get", "/api/v1/admin/accounts/buyer_b", None),
            ("post", "/api/v1/admin/accounts", {"username": "x2", "password": "Another-pass-1", "display_name": "越权", "role": "purchaser"}),
            ("patch", "/api/v1/admin/accounts/buyer_b", {}),
            ("post", "/api/v1/admin/accounts/buyer_b/reset-password", {"new_password": "Another-pass-1"}),
            ("post", "/api/v1/admin/accounts/buyer_b/revoke-sessions", None),
        ]
        for method, path, body in cases:
            caller = getattr(self.client, method)
            resp = caller(path, json=body, headers=self.headers(self.token_a)) if body is not None \
                else caller(path, headers=self.headers(self.token_a))
            self.assertIn(resp.status_code, (401, 403), f"{method} {path}: {resp.text}")

    def test_detail_exposes_no_secret(self) -> None:
        resp = self._admin_get("/api/v1/admin/accounts/buyer_a")
        self.assertEqual(resp.status_code, 200, resp.text)
        detail = resp.json()
        self.assertNotIn("password_hash", detail)
        self.assertIn("recent_operations", detail)


if __name__ == "__main__":
    unittest.main()
