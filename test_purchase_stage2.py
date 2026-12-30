"""第二阶段 008～010 后端接口测试：账号分权、操作记录、佐证照片、周汇总与联调主流程。

仅使用临时 SQLite、临时受控目录和虚构测试账号/数据。
"""

from __future__ import annotations

import hashlib
import sqlite3
import tempfile
import unittest
import warnings
from contextlib import closing
from pathlib import Path

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from fastapi.testclient import TestClient

from purchase_api import create_app
from purchase_store import PurchaseStore


def order_payload(order_no: str = "PO-STAGE2-001", **overrides):
    data = {
        "order_no": order_no,
        "purchaser": "张三",
        "source": "城东老李牛肉摊",
        "merchant": "虚构城东老李牛肉摊",
        "difference_reason": "商家抹零 2 元",
        "purchased_at": "2026-12-26T10:00:00+08:00",
        "payment_method": "个人垫付",
        "receipt_status": "待补",
        "items": [
            {"name": "牛肉", "qty": "20", "unit": "斤", "price": "28"},
            {"name": "食用油", "qty": "2", "unit": "桶", "price": "85"},
        ],
        "paid": "728",
        "refund": "0",
        "reimbursed": "0",
    }
    data.update(overrides)
    return data


def fake_jpeg(tag: str) -> bytes:
    return b"\xff\xd8\xff\xe0" + tag.encode("utf-8") * 12 + b"\xff\xd9"


class Stage2ApiBase(unittest.TestCase):
    session_ttl_seconds = 8 * 3600
    max_upload_bytes = 1024 * 1024

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        root = Path(self._tmp.name)
        self.db_path = root / "stage2.db"
        self.db_url = f"sqlite+pysqlite:///{self.db_path.as_posix()}"
        self.evidence_dir = root / "evidence"
        self.app = create_app(
            self.db_url,
            require_auth=True,
            evidence_dir=str(self.evidence_dir),
            session_secret="stage2-test-secret",
            session_ttl_seconds=self.session_ttl_seconds,
            max_upload_bytes=self.max_upload_bytes,
        )
        self._cm = TestClient(self.app)
        self.client = self._cm.__enter__()
        self._closed = False
        self.addCleanup(self._close)
        auth = self.app.state.auth_service
        auth.create_user("buyer_a", "BuyerA-pass-123", "purchaser", display_name="采购员甲")
        auth.create_user("buyer_b", "BuyerB-pass-456", "purchaser", display_name="采购员乙")
        auth.create_user("admin_a", "AdminA-pass-789", "admin", display_name="管理员甲")

    def _close(self):
        if not self._closed:
            self._cm.__exit__(None, None, None)
            self._closed = True

    def login(self, username: str, password: str) -> dict:
        resp = self.client.post(
            "/api/v1/auth/login",
            json={"username": username, "password": password},
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    def headers(self, token: str) -> dict[str, str]:
        return {"Authorization": f"Bearer {token}"}

    def submit_order(self, token: str, payload: dict) -> dict:
        resp = self.client.post(
            "/api/v1/orders", json=payload, headers=self.headers(token)
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()


class AuthAndRoleTests(Stage2ApiBase):
    def test_login_me_logout_revokes_session_and_logs_without_secrets(self):
        login = self.login("buyer_a", "BuyerA-pass-123")
        self.assertNotEqual(login["token"], "BuyerA-pass-123")
        self.assertEqual(login["user"]["role"], "purchaser")
        token = login["token"]
        me = self.client.get("/api/v1/auth/me", headers=self.headers(token))
        self.assertEqual(me.status_code, 200)
        self.assertEqual(me.json()["username"], "buyer_a")
        out = self.client.post("/api/v1/auth/logout", headers=self.headers(token))
        self.assertEqual(out.status_code, 200)
        self.assertTrue(out.json()["ok"])
        after = self.client.get("/api/v1/auth/me", headers=self.headers(token))
        self.assertEqual(after.status_code, 401)
        # 密码错误返回 401，不泄露账号是否存在
        bad = self.client.post(
            "/api/v1/auth/login",
            json={"username": "buyer_a", "password": "wrong-pass-000"},
        )
        self.assertEqual(bad.status_code, 401)
        # 操作记录包含成功/失败，且不含口令与令牌
        admin_token = self.login("admin_a", "AdminA-pass-789")["token"]
        logs_resp = self.client.get(
            "/api/v1/admin/operation-logs?limit=50", headers=self.headers(admin_token)
        )
        self.assertEqual(logs_resp.status_code, 200)
        logs_text = logs_resp.text
        self.assertNotIn("BuyerA-pass-123", logs_text)
        self.assertNotIn("wrong-pass-000", logs_text)
        self.assertNotIn(token, logs_text)
        actions = [(item["action"], item["result"]) for item in logs_resp.json()["logs"]]
        self.assertIn(("auth.login", "success"), actions)
        self.assertIn(("auth.login", "failure"), actions)
        self.assertIn(("auth.logout", "success"), actions)
        # 密码库内不保存明文
        with closing(sqlite3.connect(self.db_path)) as conn:
            hashes = [row[0] for row in conn.execute("SELECT password_hash FROM auth_users")]
        self.assertTrue(all("BuyerA-pass-123" not in h for h in hashes))
        self.assertTrue(all(h.startswith("$2") for h in hashes))

    def test_expired_session_rejected(self):
        login = self.login("buyer_a", "BuyerA-pass-123")
        token = login["token"]
        with closing(sqlite3.connect(self.db_path)) as conn:
            conn.execute(
                "UPDATE auth_sessions SET expires_at = ?",
                ("2000-01-01 00:00:00.000000",),
            )
            conn.commit()
        resp = self.client.get("/api/v1/orders", headers=self.headers(token))
        self.assertEqual(resp.status_code, 401)
        self.assertIn("过期", resp.json()["detail"])

    def test_anonymous_and_role_isolation_and_ownership(self):
        # 未登录无法访问任何业务路径
        for path in ("/api/v1/orders", "/api/v1/orders/PO-STAGE2-001", "/api/v1/auth/me"):
            self.assertEqual(self.client.get(path).status_code, 401, path)
        self.assertEqual(self.client.post("/api/v1/orders", json=order_payload()).status_code, 401)

        token_a = self.login("buyer_a", "BuyerA-pass-123")["token"]
        token_b = self.login("buyer_b", "BuyerB-pass-456")["token"]
        token_admin = self.login("admin_a", "AdminA-pass-789")["token"]

        detail = self.submit_order(token_a, order_payload())
        self.assertEqual(detail["merchant"], "虚构城东老李牛肉摊")
        self.assertEqual(detail["difference_reason"], "商家抹零 2 元")
        self.assertEqual(detail["subtotal_total"], "730.00")
        self.assertEqual(detail["paid"], "728.00")

        # 采购人 B 不能看/写 A 的单据，列表里不出现
        self.assertEqual(
            self.client.get("/api/v1/orders/PO-STAGE2-001", headers=self.headers(token_b)).status_code,
            403,
        )
        self.assertEqual(
            self.client.get("/api/v1/orders", headers=self.headers(token_b)).json(), []
        )
        reweigh_body = {
            "event_id": "RW-B-1",
            "line_no": 1,
            "received": "9.5",
            "received_unit": "公斤",
            "weighed_at": "2026-12-26T11:00:00+08:00",
            "expected_version": 0,
        }
        self.assertEqual(
            self.client.post(
                "/api/v1/orders/PO-STAGE2-001/reweighs",
                json=reweigh_body,
                headers=self.headers(token_b),
            ).status_code,
            403,
        )
        # 管理员只读：可查全部，不能提交订单或复称
        admin_list = self.client.get("/api/v1/orders", headers=self.headers(token_admin))
        self.assertEqual(admin_list.status_code, 200)
        self.assertEqual(len(admin_list.json()), 1)
        self.assertEqual(
            self.client.get("/api/v1/orders/PO-STAGE2-001", headers=self.headers(token_admin)).status_code,
            200,
        )
        self.assertEqual(
            self.client.post(
                "/api/v1/orders", json=order_payload("PO-ADMIN-1"), headers=self.headers(token_admin)
            ).status_code,
            403,
        )
        self.assertEqual(
            self.client.post(
                "/api/v1/orders/PO-STAGE2-001/reweighs",
                json=reweigh_body,
                headers=self.headers(token_admin),
            ).status_code,
            403,
        )
        # 采购人不能访问管理员接口
        self.assertEqual(
            self.client.get("/api/v1/admin/operation-logs", headers=self.headers(token_a)).status_code,
            403,
        )
        self.assertEqual(
            self.client.get("/api/v1/admin/weekly-summary", headers=self.headers(token_a)).status_code,
            403,
        )
        # 采购人 A 可读自己的单
        own = self.client.get("/api/v1/orders/PO-STAGE2-001", headers=self.headers(token_a))
        self.assertEqual(own.status_code, 200)
        self.assertEqual(own.json()["items"][0]["name"], "牛肉")

    def test_actual_default_entry_requires_auth(self):
        from purchase_api import app as real_app
        self.assertTrue(real_app.state.require_auth)


class EvidenceAndFlowTests(Stage2ApiBase):
    def _setup_order(self, token: str, order_no="PO-STAGE2-001"):
        self.submit_order(token, order_payload(order_no))
        v1 = self.client.post(
            f"/api/v1/orders/{order_no}/reweighs",
            json={
                "event_id": "RW-A-1",
                "line_no": 1,
                "received": "9.5",
                "received_unit": "公斤",
                "weighed_at": "2026-12-26T11:00:00+08:00",
                "expected_version": 0,
            },
            headers=self.headers(token),
        )
        self.assertEqual(v1.status_code, 200, v1.text)
        v2 = self.client.post(
            f"/api/v1/orders/{order_no}/reweighs",
            json={
                "event_id": "RW-A-2",
                "line_no": 1,
                "received": "10",
                "received_unit": "公斤",
                "weighed_at": "2026-12-26T11:10:00+08:00",
                "expected_version": 1,
                "reason": "首次读数看错秤盘",
            },
            headers=self.headers(token),
        )
        self.assertEqual(v2.status_code, 200, v2.text)
        return v1.json(), v2.json()

    def _upload(self, token, order_no, photo_id, category, source, taken_at,
                line_no=None, version=None, original=None, watermarked=None):
        data = {
            "photo_id": photo_id,
            "category": category,
            "source": source,
            "taken_at": taken_at,
        }
        if line_no is not None:
            data["line_no"] = str(line_no)
        if version is not None:
            data["reweigh_version"] = str(version)
        files = {
            "original": ("original.jpg", original or fake_jpeg(photo_id + "O"), "image/jpeg"),
            "watermarked": ("watermarked.jpg", watermarked or fake_jpeg(photo_id + "W"), "image/jpeg"),
        }
        return self.client.post(
            f"/api/v1/orders/{order_no}/photos",
            data=data,
            files=files,
            headers=self.headers(token),
        )

    def test_full_sync_flow_three_evidence_idempotent_and_admin_verify(self):
        token_a = self.login("buyer_a", "BuyerA-pass-123")["token"]
        token_b = self.login("buyer_b", "BuyerB-pass-456")["token"]
        token_admin = self.login("admin_a", "AdminA-pass-789")["token"]
        v1, v2 = self._setup_order(token_a)
        self.assertEqual([v1["version"], v2["version"]], [1, 2])

        # 3 组佐证：付款截图（订单级相册）、秤面（第1行相机）、第1版复称照（第1行相机）
        payment_orig = fake_jpeg("PAY-ORIG")
        payment_wm = fake_jpeg("PAY-WM")
        r1 = self._upload(token_a, "PO-STAGE2-001", "PH-PAY-1", "payment", "gallery",
                          "2026-12-26T10:05:00+08:00", original=payment_orig, watermarked=payment_wm)
        self.assertEqual(r1.status_code, 201, r1.text)
        self.assertTrue(r1.json()["created"])
        self.assertEqual(r1.json()["original_sha256"], hashlib.sha256(payment_orig).hexdigest())
        r2 = self._upload(token_a, "PO-STAGE2-001", "PH-SCALE-1", "scale", "camera",
                          "2026-12-26T10:50:00+08:00", line_no=1)
        self.assertEqual(r2.status_code, 201, r2.text)
        r3 = self._upload(token_a, "PO-STAGE2-001", "PH-RW-1", "reweigh", "camera",
                          "2026-12-26T11:00:00+08:00", line_no=1, version=1)
        self.assertEqual(r3.status_code, 201, r3.text)

        # 同编号同内容重传：200，不新增记录，服务器接收时间不变
        retry = self._upload(token_a, "PO-STAGE2-001", "PH-PAY-1", "payment", "gallery",
                             "2026-12-26T10:05:00+08:00", original=payment_orig, watermarked=payment_wm)
        self.assertEqual(retry.status_code, 200, retry.text)
        self.assertFalse(retry.json()["created"])
        self.assertEqual(retry.json()["server_received_at"], r1.json()["server_received_at"])

        # 同编号不同内容：409 拒绝覆盖，原内容不变
        conflict = self._upload(token_a, "PO-STAGE2-001", "PH-PAY-1", "payment", "gallery",
                                "2026-12-26T10:05:00+08:00", original=fake_jpeg("OTHER"),
                                watermarked=fake_jpeg("OTHER-WM"))
        self.assertEqual(conflict.status_code, 409)
        # 同一内容用另一单号上传：跨单重复提示
        self.submit_order(token_a, order_payload("PO-STAGE2-002"))
        cross = self._upload(token_a, "PO-STAGE2-002", "PH-PAY-2", "payment", "gallery",
                             "2026-12-26T10:05:00+08:00", original=payment_orig, watermarked=payment_wm)
        self.assertEqual(cross.status_code, 409)
        self.assertIn("跨单重复", cross.json()["detail"])
        self.assertIn("PO-STAGE2-001", cross.json()["detail"])

        # 列表与权限：A/admin 可看，B 不可看，匿名 401
        listed = self.client.get(
            "/api/v1/orders/PO-STAGE2-001/photos", headers=self.headers(token_a)
        )
        self.assertEqual(listed.status_code, 200)
        self.assertEqual(len(listed.json()), 3)
        self.assertEqual(
            self.client.get("/api/v1/orders/PO-STAGE2-001/photos").status_code, 401
        )
        self.assertEqual(
            self.client.get(
                "/api/v1/orders/PO-STAGE2-001/photos", headers=self.headers(token_b)
            ).status_code,
            403,
        )
        self.assertEqual(
            self.client.get(
                "/api/v1/orders/PO-STAGE2-001/photos/PH-PAY-1/original",
                headers=self.headers(token_b),
            ).status_code,
            403,
        )
        # 有权限读取原图/水印图，且字节与上传一致；受控目录外/不存在 404
        dl = self.client.get(
            "/api/v1/orders/PO-STAGE2-001/photos/PH-PAY-1/watermarked",
            headers=self.headers(token_a),
        )
        self.assertEqual(dl.status_code, 200)
        self.assertEqual(dl.content, payment_wm)
        self.assertEqual(dl.headers.get("content-type", "").split(";")[0], "image/jpeg")
        self.assertEqual(
            self.client.get(
                "/api/v1/orders/PO-STAGE2-001/photos/PH-PAY-1/original",
                headers=self.headers(token_admin),
            ).status_code,
            200,
        )
        self.assertEqual(
            self.client.get(
                "/api/v1/orders/PO-STAGE2-001/photos/PH-NOT-EXIST/original",
                headers=self.headers(token_a),
            ).status_code,
            404,
        )

        # 服务端联调核对：1 单 2 行、牛肉 2 版、3 组原图+水印均完整可查
        order = self.client.get("/api/v1/orders/PO-STAGE2-001", headers=self.headers(token_a)).json()
        self.assertEqual([i["name"] for i in order["items"]], ["牛肉", "食用油"])
        reweighs = self.client.get(
            "/api/v1/orders/PO-STAGE2-001/reweighs", headers=self.headers(token_a)
        ).json()
        self.assertEqual(len(reweighs["items"][0]["history"]), 2)
        self.assertEqual(reweighs["items"][0]["current_received"], "10")
        self.assertEqual(reweighs["items"][0]["status"], "matched")
        self.assertEqual(reweighs["items"][1]["current_version"], 0)
        verify = self.client.get(
            "/api/v1/admin/evidence/verify?order_no=PO-STAGE2-001",
            headers=self.headers(token_admin),
        )
        self.assertEqual(verify.status_code, 200, verify.text)
        body = verify.json()
        self.assertEqual(body["photo_count"], 3)
        self.assertTrue(body["valid"])
        self.assertEqual(body["category_counts"], {"payment": 1, "scale": 1, "reweigh": 1})
        for item in body["photos"]:
            self.assertTrue(item["checks"]["original"]["sha256_ok"])
            self.assertTrue(item["checks"]["watermarked"]["sha256_ok"])
        # 采购人不能调用管理员核验
        self.assertEqual(
            self.client.get(
                "/api/v1/admin/evidence/verify", headers=self.headers(token_a)
            ).status_code,
            403,
        )

    def test_partial_invalid_type_size_and_scope_rejected_without_records(self):
        token = self.login("buyer_a", "BuyerA-pass-123")["token"]
        self.submit_order(token, order_payload("PO-STAGE2-001"))

        # 缺一份水印图：422，数据库与受控目录不出现半份附件
        resp = self.client.post(
            "/api/v1/orders/PO-STAGE2-001/photos",
            data={"photo_id": "PH-HALF", "category": "payment", "source": "gallery",
                  "taken_at": "2026-12-26T10:05:00+08:00"},
            files={"original": ("a.jpg", fake_jpeg("A"), "image/jpeg")},
            headers=self.headers(token),
        )
        self.assertEqual(resp.status_code, 422)
        self.assertEqual(
            self.client.get("/api/v1/orders/PO-STAGE2-001/photos", headers=self.headers(token)).json(),
            [],
        )
        self.assertFalse((self.evidence_dir / "orders" / "PO-STAGE2-001").exists())

        # 非图片内容伪装成 jpg：422
        r = self._upload(token, "PO-STAGE2-001", "PH-BAD", "payment", "camera",
                         "2026-12-26T10:05:00+08:00", original=b"not-an-image",
                         watermarked=fake_jpeg("W"))
        self.assertEqual(r.status_code, 422)
        self.assertIn("JPEG", r.json()["detail"])
        # 超过大小限制：422
        big = b"\xff\xd8\xff" + b"x" * (self.max_upload_bytes + 10)
        r = self._upload(token, "PO-STAGE2-001", "PH-BIG", "payment", "camera",
                         "2026-12-26T10:05:00+08:00", original=big)
        self.assertEqual(r.status_code, 422)
        # 订单级照片绑定明细行：422
        r = self._upload(token, "PO-STAGE2-001", "PH-SCOPE", "payment", "camera",
                         "2026-12-26T10:05:00+08:00", line_no=1)
        self.assertEqual(r.status_code, 422)
        # 复称照不存在的版本：422
        r = self._upload(token, "PO-STAGE2-001", "PH-VER", "reweigh", "camera",
                         "2026-12-26T10:05:00+08:00", line_no=1, version=1)
        self.assertEqual(r.status_code, 422)
        self.assertIn("复称版本不存在", r.json()["detail"])
        # 无时区时间：422
        r = self._upload(token, "PO-STAGE2-001", "PH-TIME", "payment", "camera",
                         "2026-12-26T10:05:00")
        self.assertEqual(r.status_code, 422)
        # 所有失败均未落库
        self.assertEqual(
            self.client.get("/api/v1/orders/PO-STAGE2-001/photos", headers=self.headers(token)).json(),
            [],
        )

    def test_weekly_summary_reports_not_received_not_zero_and_missing(self):
        token_a = self.login("buyer_a", "BuyerA-pass-123")["token"]
        token_admin = self.login("admin_a", "AdminA-pass-789")["token"]
        self.submit_order(token_a, order_payload("PO-STAGE2-001"))
        # buyer_b 本周不提交任何数据
        resp = self.client.get(
            "/api/v1/admin/weekly-summary?week_start=2026-12-21",
            headers=self.headers(token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        body = resp.json()
        self.assertTrue(body["not_received_is_not_zero"])
        self.assertEqual(body["week_start"], "2026-12-21")
        self.assertEqual(body["week_end"], "2026-12-27")
        self.assertIsNotNone(body["last_successful_sync_at"])
        rows = {row["username"]: row for row in body["purchasers"]}
        row_a = rows["buyer_a"]
        # R1：收到首单只表示已收到数据，不再自动视为采购人已确认
        self.assertEqual(row_a["status"], "received_unconfirmed")
        self.assertTrue(row_a["received"])
        self.assertTrue(row_a["week_submitted"])
        self.assertFalse(row_a["submission_confirmed"])
        self.assertFalse(row_a["confirmed"])
        self.assertFalse(row_a["needs_reconfirmation"])
        self.assertIsNone(row_a["last_confirmed_at"])
        self.assertEqual(row_a["confirmation_count"], 0)
        self.assertEqual(row_a["order_count"], 1)
        self.assertIsNotNone(row_a["last_successful_sync_at"])
        self.assertTrue(any("未复称" in m for m in row_a["missing_items"]))
        self.assertTrue(any("缺少小票照片" in m for m in row_a["missing_items"]))
        self.assertFalse(row_a["complete"])
        row_b = rows["buyer_b"]
        self.assertEqual(row_b["status"], "not_received")
        self.assertFalse(row_b["week_submitted"])
        self.assertFalse(row_b["submission_confirmed"])
        self.assertEqual(row_b["order_count"], 0)
        self.assertIn("未收到采购数据", " ".join(row_b["missing_items"]))
        # 非周一参数拒绝
        bad = self.client.get(
            "/api/v1/admin/weekly-summary?week_start=2026-12-22",
            headers=self.headers(token_admin),
        )
        self.assertEqual(bad.status_code, 422)
        # 其它周无数据：状态仍 not_received，而非零采购
        empty = self.client.get(
            "/api/v1/admin/weekly-summary?week_start=2026-12-14",
            headers=self.headers(token_admin),
        ).json()
        for row in empty["purchasers"]:
            self.assertEqual(row["status"], "not_received")
            self.assertEqual(row["order_count"], 0)


class R1BackendReworkTests(Stage2ApiBase):
    @staticmethod
    def current_week_start() -> str:
        from datetime import datetime, timedelta, timezone

        today = datetime.now(timezone(timedelta(hours=8))).date()
        return (today - timedelta(days=today.weekday())).isoformat()

    @staticmethod
    def this_week_safe_time():
        """返回落在当前北京时间自然周内、且不晚于当前时刻的安全采购时间。

        避免写死的采购日期在周一凌晨等跨周窗口落入上一周，导致周状态/周汇总断言失败。
        """
        from datetime import datetime, timedelta, timezone

        bj = timezone(timedelta(hours=8))
        now = datetime.now(bj)
        week_start = datetime.combine(
            now.date() - timedelta(days=now.weekday()), datetime.min.time(), tzinfo=bj
        )
        return max(now - timedelta(minutes=20), week_start)

    def _weekly_status(self, token: str, week_start: str | None = None) -> dict:
        url = "/api/v1/weekly-confirmations/status"
        if week_start:
            url += f"?week_start={week_start}"
        resp = self.client.get(url, headers=self.headers(token))
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    def _confirm_week(self, token: str, week_start: str | None = None):
        payload = {} if week_start is None else {"week_start": week_start}
        status = self.client.get(
            "/api/v1/weekly-confirmations/status",
            params={"week_start": week_start} if week_start else {},
            headers=self.headers(token),
        )
        if status.status_code == 200:
            payload["expected_fingerprint"] = status.json()["current_data_fingerprint"]
        return self.client.post(
            "/api/v1/weekly-confirmations",
            json=payload,
            headers=self.headers(token),
        )

    def test_purchaser_cannot_report_reimbursed_and_balance_stays_zero(self):
        token_a = self.login("buyer_a", "BuyerA-pass-123")["token"]
        token_admin = self.login("admin_a", "AdminA-pass-789")["token"]
        # 采购人提交已报销 500 元必须被拒绝且不落库、不影响正式余额
        resp = self.client.post(
            "/api/v1/orders",
            json=order_payload("PO-R1-REIMB", reimbursed="500"),
            headers=self.headers(token_a),
        )
        self.assertEqual(resp.status_code, 422, resp.text)
        self.assertIn("报销", resp.json()["detail"])
        self.assertIn("0", resp.json()["detail"])
        admin_list = self.client.get(
            "/api/v1/orders", headers=self.headers(token_admin)
        ).json()
        self.assertEqual(admin_list, [])
        buyer_list = self.client.get(
            "/api/v1/orders", headers=self.headers(token_a)
        ).json()
        self.assertEqual(buyer_list, [])

        # 非法负报销值仍由存储层拒绝
        neg = self.client.post(
            "/api/v1/orders",
            json=order_payload("PO-R1-REIMB-NEG", reimbursed="-1"),
            headers=self.headers(token_a),
        )
        self.assertEqual(neg.status_code, 422)

        # 普通零报销正常同步：正式余额实付 728 - 退款 0 - 已报销 0 = 728.00
        ok = self.client.post(
            "/api/v1/orders",
            json=order_payload("PO-R1-REIMB", reimbursed="0"),
            headers=self.headers(token_a),
        )
        self.assertEqual(ok.status_code, 200, ok.text)
        body = ok.json()
        self.assertEqual(body["reimbursed"], "0.00")
        self.assertEqual(body["paid"], "728.00")
        self.assertEqual(body["unreimbursed"], "728.00")
        admin_order = self.client.get(
            "/api/v1/orders/PO-R1-REIMB", headers=self.headers(token_admin)
        )
        self.assertEqual(admin_order.status_code, 200)
        self.assertEqual(admin_order.json()["reimbursed"], "0.00")
        self.assertEqual(admin_order.json()["unreimbursed"], "728.00")
        # 显式 0.00 也允许
        ok_zero = self.client.post(
            "/api/v1/orders",
            json=order_payload("PO-R1-REIMB-ZERO", reimbursed="0.00"),
            headers=self.headers(token_a),
        )
        self.assertEqual(ok_zero.status_code, 200, ok_zero.text)
        self.assertEqual(ok_zero.json()["unreimbursed"], "728.00")
        # 失败日志不含口令/令牌且记录了拒绝原因
        logs = self.client.get(
            "/api/v1/admin/operation-logs?limit=100&action=order.submit",
            headers=self.headers(token_admin),
        ).json()["logs"]
        rejected = [log for log in logs if log["target"] == "PO-R1-REIMB" and log["result"] == "failure"]
        self.assertTrue(rejected)
        self.assertIn("报销", rejected[0]["detail"])
        whole_logs = self.client.get(
            "/api/v1/admin/operation-logs?limit=200",
            headers=self.headers(token_admin),
        ).json()["logs"]
        raw_logs = repr(whole_logs)
        self.assertNotIn("BuyerA-pass-123", raw_logs)
        self.assertNotIn(token_a, raw_logs)

    def test_weekly_confirmation_explicit_history_and_reconfirmation(self):
        token_a = self.login("buyer_a", "BuyerA-pass-123")["token"]
        token_b = self.login("buyer_b", "BuyerB-pass-456")["token"]
        token_admin = self.login("admin_a", "AdminA-pass-789")["token"]
        week = self.current_week_start()

        # 未收到数据：不能自动确认零采购，也不能显式确认
        state = self._weekly_status(token_a)
        self.assertEqual(state["week_start"], week)
        self.assertEqual(state["status"], "not_received")
        self.assertFalse(state["has_data"])
        self.assertFalse(state["submission_confirmed"])
        resp = self._confirm_week(token_a)
        self.assertEqual(resp.status_code, 409, resp.text)
        self.assertIn("无数据不等于零采购", resp.json()["detail"])
        self.assertEqual(self._weekly_status(token_a)["status"], "not_received")

        # 采购人乙同样无数据不能确认
        self.assertEqual(self._confirm_week(token_b).status_code, 409)

        # 收到首单后：只算已收到未确认，管理员看到 received_unconfirmed
        safe_purchased = self.this_week_safe_time().replace(microsecond=0).isoformat()
        self.submit_order(
            token_a, order_payload("PO-R1-WEEK-001", purchased_at=safe_purchased)
        )
        state = self._weekly_status(token_a)
        self.assertEqual(state["status"], "received_unconfirmed")
        self.assertTrue(state["has_data"])
        self.assertFalse(state["submission_confirmed"])
        summary = self.client.get(
            f"/api/v1/admin/weekly-summary?week_start={week}", headers=self.headers(token_admin)
        ).json()
        row_a = {row["username"]: row for row in summary["purchasers"]}["buyer_a"]
        self.assertEqual(row_a["status"], "received_unconfirmed")
        self.assertTrue(row_a["received"])
        self.assertFalse(row_a["submission_confirmed"])
        self.assertFalse(row_a["confirmed"])
        self.assertFalse(row_a["complete"])
        self.assertIsNone(row_a["last_confirmed_at"])

        # 采购人显式确认当前周：confirmed 并留痕确认时间
        resp = self._confirm_week(token_a)
        self.assertEqual(resp.status_code, 200, resp.text)
        confirmed = resp.json()
        self.assertEqual(confirmed["status"], "confirmed")
        self.assertTrue(confirmed["submission_confirmed"])
        self.assertTrue(confirmed["created"])
        self.assertEqual(confirmed["confirmation_count"], 1)
        first_confirmed_at = confirmed["last_confirmed_at"]
        self.assertIsNotNone(first_confirmed_at)
        summary = self.client.get(
            f"/api/v1/admin/weekly-summary?week_start={week}",
            headers=self.headers(token_admin),
        ).json()
        row_a = {row["username"]: row for row in summary["purchasers"]}["buyer_a"]
        self.assertEqual(row_a["status"], "confirmed")
        self.assertTrue(row_a["submission_confirmed"])
        self.assertTrue(row_a["confirmed"])
        self.assertFalse(row_a["needs_reconfirmation"])
        self.assertEqual(row_a["last_confirmed_at"], first_confirmed_at)
        self.assertEqual(row_a["confirmation_count"], 1)
        # 仍有真实缺项（小票/复称等）故 complete 仍为 False，不伪造完整
        self.assertFalse(row_a["complete"])
        self.assertTrue(row_a["missing_items"])

        # 重复点击确认幂等：不追加记录、不改变首次确认时间
        repeat = self._confirm_week(token_a)
        self.assertEqual(repeat.status_code, 200, repeat.text)
        repeated = repeat.json()
        self.assertFalse(repeated["created"])
        self.assertEqual(repeated["confirmation_count"], 1)
        self.assertEqual(repeated["last_confirmed_at"], first_confirmed_at)

        # 新增复称后：旧确认失效，提示重新确认；管理员区分 needs_reconfirmation
        rw = self.client.post(
            "/api/v1/orders/PO-R1-WEEK-001/reweighs",
            json={
                "event_id": "RW-R1-WEEK-1",
                "line_no": 1,
                "received": "9.5",
                "received_unit": "公斤",
                "weighed_at": safe_purchased,
                "expected_version": 0,
                "reason": None,
            },
            headers=self.headers(token_a),
        )
        self.assertEqual(rw.status_code, 200, rw.text)
        state = self._weekly_status(token_a)
        self.assertEqual(state["status"], "needs_reconfirmation")
        self.assertTrue(state["needs_reconfirmation"])
        self.assertFalse(state["submission_confirmed"])
        self.assertEqual(state["confirmation_count"], 1)
        self.assertEqual(state["confirmation_history"][0]["confirmed_at"], first_confirmed_at)
        summary = self.client.get(
            f"/api/v1/admin/weekly-summary?week_start={week}",
            headers=self.headers(token_admin),
        ).json()
        row_a = {row["username"]: row for row in summary["purchasers"]}["buyer_a"]
        self.assertEqual(row_a["status"], "needs_reconfirmation")
        self.assertFalse(row_a["submission_confirmed"])
        self.assertTrue(row_a["needs_reconfirmation"])
        self.assertFalse(row_a["complete"])
        self.assertEqual(row_a["confirmation_count"], 1)

        # 重新确认后新增一条留痕，状态恢复 confirmed
        again = self._confirm_week(token_a, week)
        self.assertEqual(again.status_code, 200, again.text)
        second = again.json()
        self.assertTrue(second["created"])
        self.assertEqual(second["status"], "confirmed")
        self.assertEqual(second["confirmation_count"], 2)
        self.assertEqual(len(second["confirmation_history"]), 2)
        history = second["confirmation_history"]
        self.assertNotEqual(history[0]["id"], history[1]["id"])
        self.assertNotEqual(history[0]["data_fingerprint"], history[1]["data_fingerprint"])
        summary = self.client.get(
            f"/api/v1/admin/weekly-summary?week_start={week}",
            headers=self.headers(token_admin),
        ).json()
        row_a = {row["username"]: row for row in summary["purchasers"]}["buyer_a"]
        self.assertEqual(row_a["status"], "confirmed")
        self.assertTrue(row_a["submission_confirmed"])
        self.assertEqual(row_a["confirmation_count"], 2)

        # 只允许确认当前北京时间自然周；过去周拒绝
        past = self._confirm_week(token_a, "2026-12-14")
        self.assertEqual(past.status_code, 422, past.text)
        # 非周一日期拒绝
        self.assertEqual(self._confirm_week(token_a, "2026-12-22").status_code, 422)
        # 管理员不能调用采购人周确认接口；匿名 401
        self.assertEqual(self._confirm_week(token_admin).status_code, 403)
        self.assertEqual(self._weekly_status(token_admin) if False else self.client.get(
            "/api/v1/weekly-confirmations/status", headers=self.headers(token_admin)
        ).status_code, 403)
        self.assertEqual(self.client.get("/api/v1/weekly-confirmations/status").status_code, 401)
        self.assertEqual(self.client.post("/api/v1/weekly-confirmations", json={}).status_code, 401)

        # 其它周仍为未收到；本周确认不会自动套用到别的周
        other = self._weekly_status(token_a, "2026-12-14")
        self.assertEqual(other["status"], "not_received")
        self.assertEqual(other["confirmation_count"], 0)


if __name__ == "__main__":
    unittest.main()