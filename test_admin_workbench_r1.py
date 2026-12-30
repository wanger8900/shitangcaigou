"""管理后台 20261228 改版（R1）：管理员侧聚合接口后端自测。

覆盖：鉴权、列表筛选/复称状态、详情照片分组与异常、复核结论+备注照片且金额不变、
账目树合计与仅已上传佐证、两种 Excel 与 ZIP 导出、账号改密/停用/删除密码确认/软删除留痕/禁删自己。

全部使用临时 SQLite、临时受控照片目录和虚构数据，不访问正式数据。
"""

from __future__ import annotations

import io
import unittest
import warnings
import zipfile
from datetime import datetime, timezone
from typing import Any

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from openpyxl import load_workbook

from test_purchase_stage3 import BEIJING_TZ, Stage3ApiBase, fake_jpeg


def _dt(day: str, hm: str = "10:00") -> str:
    return f"{day}T{hm}:00+08:00"


class AdminWorkbenchR1Tests(Stage3ApiBase):
    def seed_orders(self) -> None:
        # 001：苹果摊，10 斤 @4.80，实付 48.00，复称 9.6 斤差 0.4
        self.submit(self.token_a, {
            "order_no": "PO-WB-001",
            "purchaser": "王采购",
            "source": "苹果摊",
            "merchant": "苹果摊",
            "purchased_at": _dt("2026-12-28", "12:51"),
            "payment_method": "现金支付",
            "receipt_status": "已补",
            "items": [{"name": "苹果", "qty": "10", "unit": "斤", "price": "4.80"}],
            "paid": "48.00",
        })
        self.reweigh(self.token_a, "PO-WB-001", "RW-001-V1", 1, "9.6", "斤", 0, weighed_at=_dt("2026-12-28", "12:55"))
        taken = _dt("2026-12-28", "12:52")
        self.upload(self.token_a, "PO-WB-001", "WB-001-RCPT", "receipt", source="gallery", taken_at=taken)
        self.upload(self.token_a, "PO-WB-001", "WB-001-PAY", "payment", source="gallery", taken_at=taken)
        self.upload(self.token_a, "PO-WB-001", "WB-001-GOODS1", "goods", line_no=1, taken_at=taken)
        self.upload(self.token_a, "PO-WB-001", "WB-001-GOODS2", "goods", line_no=1, taken_at=taken)
        self.upload(self.token_a, "PO-WB-001", "WB-001-SCALE", "scale", line_no=1, taken_at=taken)
        self.upload(self.token_a, "PO-WB-001", "WB-001-RW", "reweigh", line_no=1, version=1, taken_at=taken)

        # 002：猪皮 1 斤 @5.00，未复称，仅小票
        self.submit(self.token_a, {
            "order_no": "PO-WB-002",
            "purchaser": "王采购",
            "source": "蔬菜店",
            "merchant": "蔬菜店",
            "purchased_at": _dt("2026-12-28", "13:05"),
            "payment_method": "现金支付",
            "receipt_status": "已补",
            "items": [{"name": "猪皮", "qty": "1", "unit": "斤", "price": "5.00"}],
            "paid": "5.00",
        })
        self.upload(self.token_a, "PO-WB-002", "WB-002-RCPT", "receipt", taken_at=_dt("2026-12-28", "13:06"))

        # 003：秦家肉铺 5 斤 @17.80，实付 89.00，复称一致
        self.submit(self.token_a, {
            "order_no": "PO-WB-003",
            "purchaser": "王采购",
            "source": "秦家肉铺",
            "merchant": "秦家肉铺",
            "purchased_at": _dt("2026-12-27", "09:20"),
            "payment_method": "个人垫付",
            "receipt_status": "已补",
            "items": [{"name": "猪肉", "qty": "5", "unit": "斤", "price": "17.80"}],
            "paid": "89.00",
        })
        self.reweigh(self.token_a, "PO-WB-003", "RW-003-V1", 1, "5.0", "斤", 0, weighed_at=_dt("2026-12-27", "09:22"))
        taken3 = _dt("2026-12-27", "09:25")
        self.upload(self.token_a, "PO-WB-003", "WB-003-RCPT", "receipt", taken_at=taken3)
        self.upload(self.token_a, "PO-WB-003", "WB-003-PAY", "payment", taken_at=taken3)
        self.upload(self.token_a, "PO-WB-003", "WB-003-GOODS", "goods", line_no=1, taken_at=taken3)
        self.upload(self.token_a, "PO-WB-003", "WB-003-SCALE", "scale", line_no=1, taken_at=taken3)
        self.upload(self.token_a, "PO-WB-003", "WB-003-RW", "reweigh", line_no=1, version=1, taken_at=taken3)

        # 004：11 月蔬菜店 63.50；005：10 月粮油店 80.00
        self.submit(self.token_a, {
            "order_no": "PO-WB-004",
            "purchaser": "王采购",
            "source": "蔬菜店",
            "merchant": "蔬菜店",
            "purchased_at": _dt("2026-11-15", "16:40"),
            "payment_method": "现金支付",
            "receipt_status": "已补",
            "items": [{"name": "白菜", "qty": "20", "unit": "斤", "price": "3.175"}],
            "paid": "63.50",
        })
        self.upload(self.token_a, "PO-WB-004", "WB-004-RCPT", "receipt", taken_at=_dt("2026-11-15", "16:41"))
        self.submit(self.token_a, {
            "order_no": "PO-WB-005",
            "purchaser": "王采购",
            "source": "粮油店",
            "merchant": "粮油店",
            "purchased_at": _dt("2026-10-20", "11:10"),
            "payment_method": "现金支付",
            "receipt_status": "已补",
            "items": [{"name": "大米", "qty": "25", "unit": "斤", "price": "3.20"}],
            "paid": "80.00",
        })
        self.upload(self.token_a, "PO-WB-005", "WB-005-RCPT", "receipt", taken_at=_dt("2026-10-20", "11:11"))

    def setUp(self) -> None:
        super().setUp()
        self.seed_orders()

    # ---------- 鉴权 ----------
    def test_auth_required_and_admin_only(self) -> None:
        resp = self.client.get("/api/v1/admin/workbench/review-orders")
        self.assertIn(resp.status_code, (401, 403), resp.text)
        resp = self.client.get(
            "/api/v1/admin/workbench/review-orders", headers=self.headers(self.token_a)
        )
        self.assertEqual(resp.status_code, 403, resp.text)
        resp = self.client.get(
            "/api/v1/admin/workbench/review-orders", headers=self.headers(self.token_admin)
        )
        self.assertEqual(resp.status_code, 200, resp.text)

    # ---------- 3.1 列表 ----------
    def test_list_filters_and_reweigh_state(self) -> None:
        resp = self.client.get(
            "/api/v1/admin/workbench/review-orders", headers=self.headers(self.token_admin)
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        items = resp.json()["items"]
        self.assertEqual(resp.json()["total"], 5)
        by_no = {i["order_no"]: i for i in items}
        # 时间倒序：001/002 在前
        self.assertEqual(items[0]["order_no"], "PO-WB-002")
        self.assertEqual(by_no["PO-WB-001"]["reweigh_state"], "done")
        self.assertEqual(by_no["PO-WB-002"]["reweigh_state"], "none")
        self.assertEqual(by_no["PO-WB-003"]["reweigh_state"], "done")
        self.assertEqual(by_no["PO-WB-001"]["total_amount"], "48.00")
        self.assertTrue(by_no["PO-WB-001"]["has_issue"])

        # q 模糊匹配商家与物品名
        q = self.client.get(
            "/api/v1/admin/workbench/review-orders?q=" + "苹果", headers=self.headers(self.token_admin)
        ).json()["items"]
        self.assertEqual([i["order_no"] for i in q], ["PO-WB-001"])
        q = self.client.get(
            "/api/v1/admin/workbench/review-orders?q=" + "秦家", headers=self.headers(self.token_admin)
        ).json()["items"]
        self.assertEqual([i["order_no"] for i in q], ["PO-WB-003"])

        # 日期区间
        rng = self.client.get(
            "/api/v1/admin/workbench/review-orders?start_date=2026-11-01&end_date=2026-11-30",
            headers=self.headers(self.token_admin),
        ).json()["items"]
        self.assertEqual([i["order_no"] for i in rng], ["PO-WB-004"])

        # 只看异常
        abnormal = self.client.get(
            "/api/v1/admin/workbench/review-orders?abnormal=1", headers=self.headers(self.token_admin)
        ).json()["items"]
        self.assertIn("PO-WB-001", [i["order_no"] for i in abnormal])

    # ---------- 3.2 详情 ----------
    def test_detail_photos_groups_and_issues(self) -> None:
        resp = self.client.get(
            "/api/v1/admin/workbench/review-orders/PO-WB-001",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        detail = resp.json()
        self.assertEqual(detail["total_amount"], "48.00")
        categories = {p["category"] for p in detail["photos"]}
        self.assertEqual(categories, {"receipt", "payment", "goods", "scale", "reweigh"})
        labels = {p["category_label"] for p in detail["photos"]}
        self.assertTrue(any("第1版" in label for label in labels))
        self.assertTrue(detail["issues"])
        issue_text = "\n".join(detail["issues"])
        # 产品口径：核对单据页不展示垫付/退款/报销余额与旧单报销等财务结清提示；
        # 复称、缺证等业务核对提示仍保留（PO-WB-001 有短收差异）。
        for forbidden in ("未报销", "报销余额", "尚未结清", "旧单自报已报销", "退款"):
            self.assertNotIn(forbidden, issue_text, issue_text)
        self.assertTrue(any(("复称" in text or "差异" in text or "短收" in text)
                            for text in detail["issues"]))
        line = detail["lines"][0]
        self.assertEqual(line["name"], "苹果")
        self.assertEqual(line["quantity"], "10")
        self.assertEqual(line["unit_price"], "4.8")
        self.assertEqual(line["amount"], "48.00")
        self.assertIsNotNone(line["reweigh_text"])
        self.assertIn("9.6", line["reweigh_text"])
        self.assertIn("0.4", line["reweigh_text"])
        # 复称差异不得改变实付
        self.assertEqual(detail["total_amount"], "48.00")
        # 上一单/下一单（按采购时间倒序）
        self.assertEqual(detail["prev_order_no"], "PO-WB-002")
        self.assertEqual(detail["next_order_no"], "PO-WB-003")

    def test_finance_settlement_anomalies_hidden_only_in_workbench(self) -> None:
        from purchase_workbench import filter_workbench_anomalies

        anomalies = [
            {"type": "voided", "detail": "已作废"},
            {"type": "voided_with_finance", "detail": "历史作废单仍有退款、报销与未报销余额"},
            {"type": "unsettled", "detail": "未报销余额 48.00 元（尚未结清）"},
            {"type": "legacy_reimbursement", "detail": "旧单自报已报销 48.00 元"},
            {"type": "missing_evidence", "detail": "缺少明细佐证照片"},
            {"type": "short_received", "detail": "短收 0.4 斤"},
            {"type": "over_received", "detail": "多收 0.2 斤"},
            {"type": "not_weighed", "detail": "尚未复称"},
        ]
        visible = filter_workbench_anomalies(anomalies)
        self.assertEqual(
            {a["type"] for a in visible},
            {"missing_evidence", "short_received", "over_received", "not_weighed"},
        )

    # ---------- 3.3 复核结论 + 备注照片 ----------
    def test_review_conclusion_note_photo_and_amount_unchanged(self) -> None:
        review = self.client.post(
            "/api/v1/admin/workbench/review-orders/PO-WB-001/review",
            json={"action": "approve", "note": "凭证齐全，核对通过"},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(review.status_code, 200, review.text)
        body = review.json()
        self.assertEqual(body["review_status"], "approved")
        note_id = body["note_id"]

        # 备注照片（multipart，逐张上传原图+水印图）
        for suffix in ("note-1", "note-2"):
            photo = self.client.post(
                f"/api/v1/admin/workbench/review-notes/{note_id}/photos",
                files={
                    "original": ("o.jpg", fake_jpeg(suffix + "-O"), "image/jpeg"),
                    "watermarked": ("w.jpg", fake_jpeg(suffix + "-W"), "image/jpeg"),
                },
                headers=self.headers(self.token_admin),
            )
            self.assertEqual(photo.status_code, 200, photo.text)
        note_photos = self.client.get(
            f"/api/v1/admin/workbench/review-orders/PO-WB-001",
            headers=self.headers(self.token_admin),
        ).json()["notes"][0]["photos"]
        self.assertEqual(len(note_photos), 2)

        detail = self.client.get(
            "/api/v1/admin/workbench/review-orders/PO-WB-001",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual(detail["review"]["conclusion"], "approved")
        self.assertEqual(detail["notes"][0]["text"], "凭证齐全，核对通过")
        self.assertEqual(len(detail["notes"][0]["photos"]), 2)
        # 实付未被复核动作改动
        self.assertEqual(detail["total_amount"], "48.00")

        # 不通过结论
        reject = self.client.post(
            "/api/v1/admin/workbench/review-orders/PO-WB-002/review",
            json={"action": "reject", "note": "缺少付款截图，退回补充"},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(reject.status_code, 200, reject.text)
        detail2 = self.client.get(
            "/api/v1/admin/workbench/review-orders/PO-WB-002",
            headers=self.headers(self.token_admin),
        ).json()
        self.assertEqual(detail2["review"]["conclusion"], "rejected")
        self.assertEqual(detail2["total_amount"], "5.00")

    # ---------- 3.3.1 备注照片幂等上传 ----------
    def _upload_note_photo(
        self,
        note_id: str,
        original: bytes,
        *,
        photo_id: str | None = None,
        watermarked: bytes | None = None,
    ) -> Any:
        data: dict[str, str] = {}
        if photo_id is not None:
            data["photo_id"] = photo_id
        files = {
            "original": ("o.jpg", original, "image/jpeg"),
            "watermarked": (
                "w.jpg",
                watermarked if watermarked is not None else original,
                "image/jpeg",
            ),
        }
        return self.client.post(
            f"/api/v1/admin/workbench/review-notes/{note_id}/photos",
            data=data,
            files=files,
            headers=self.headers(self.token_admin),
        )

    def _note_photos(self, note_id: str) -> list[dict]:
        detail = self.client.get(
            "/api/v1/admin/workbench/review-orders/PO-WB-001",
            headers=self.headers(self.token_admin),
        ).json()
        note = next(n for n in detail["notes"] if n["note_id"] == note_id)
        return note["photos"]

    def test_note_photo_idempotent_retry_and_conflict(self) -> None:
        review = self.client.post(
            "/api/v1/admin/workbench/review-orders/PO-WB-001/review",
            json={"action": "approve", "note": "幂等上传测试"},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(review.status_code, 200, review.text)
        note_id = review.json()["note_id"]

        original = fake_jpeg("idem-O")
        watermarked = fake_jpeg("idem-W")

        # 1) 同一客户端 photo_id + 相同字节连续上传两次：均 200，照片数仍为 1，photo_id 相同
        first = self._upload_note_photo(
            note_id, original, photo_id="WB-IDEM-1", watermarked=watermarked
        )
        self.assertEqual(first.status_code, 200, first.text)
        self.assertFalse(first.json()["deduplicated"])
        second = self._upload_note_photo(
            note_id, original, photo_id="WB-IDEM-1", watermarked=watermarked
        )
        self.assertEqual(second.status_code, 200, second.text)
        self.assertTrue(second.json()["deduplicated"])
        self.assertEqual(
            first.json()["photos"][0]["photo_id"],
            second.json()["photos"][0]["photo_id"],
        )
        photos = self._note_photos(note_id)
        self.assertEqual(len(photos), 1)
        self.assertEqual(photos[0]["photo_id"], "WB-IDEM-1")

        # 2) 同一 photo_id 不同字节：第二次 409，原照片不变
        clash = self._upload_note_photo(
            note_id,
            fake_jpeg("idem-O-2"),
            photo_id="WB-IDEM-1",
            watermarked=fake_jpeg("idem-W-2"),
        )
        self.assertEqual(clash.status_code, 409, clash.text)
        photos = self._note_photos(note_id)
        self.assertEqual(len(photos), 1)
        self.assertEqual(photos[0]["photo_id"], "WB-IDEM-1")

        # 3) 不同 photo_id、相同字节：也复用既有记录，不新增
        alt = self._upload_note_photo(
            note_id, original, photo_id="WB-IDEM-2", watermarked=watermarked
        )
        self.assertEqual(alt.status_code, 200, alt.text)
        self.assertTrue(alt.json()["deduplicated"])
        self.assertEqual(alt.json()["photos"][0]["photo_id"], "WB-IDEM-1")
        photos = self._note_photos(note_id)
        self.assertEqual(len(photos), 1)

        # 3.1) 同一原图但水印成品不同，且未传稳定 photo_id：作为不同凭证保留
        changed_watermark = fake_jpeg("idem-W-version-2")
        versioned = self._upload_note_photo(
            note_id, original, watermarked=changed_watermark
        )
        self.assertEqual(versioned.status_code, 200, versioned.text)
        self.assertFalse(versioned.json()["deduplicated"])
        photos = self._note_photos(note_id)
        self.assertEqual(len(photos), 2)
        self.assertNotEqual(photos[0]["photo_id"], photos[1]["photo_id"])

        # 3.2) 未传 photo_id 但原图与水印成品完全一致：仍按内容幂等返回
        content_retry = self._upload_note_photo(
            note_id, original, watermarked=watermarked
        )
        self.assertEqual(content_retry.status_code, 200, content_retry.text)
        self.assertTrue(content_retry.json()["deduplicated"])
        self.assertEqual(content_retry.json()["photos"][0]["photo_id"], "WB-IDEM-1")
        self.assertEqual(len(self._note_photos(note_id)), 2)

        # 4) 空文件 / 非法图片 / 非法 photo_id / note 不存在 分别为 422 / 422 / 422 / 404
        empty = self._upload_note_photo(note_id, b"", photo_id="WB-IDEM-3")
        self.assertEqual(empty.status_code, 422, empty.text)
        bad_image = self._upload_note_photo(note_id, b"not-an-image", photo_id="WB-IDEM-3")
        self.assertEqual(bad_image.status_code, 422, bad_image.text)
        bad_id = self._upload_note_photo(note_id, original, photo_id="bad id!!")
        self.assertEqual(bad_id.status_code, 422, bad_id.text)
        missing = self._upload_note_photo("NOTE-NO-SUCH", original, photo_id="WB-IDEM-X")
        self.assertEqual(missing.status_code, 404, missing.text)

    # ---------- 3.4 账目树 ----------
    def test_ledger_tree_totals_and_evidence(self) -> None:
        resp = self.client.get(
            "/api/v1/admin/workbench/ledger", headers=self.headers(self.token_admin)
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        months = {m["label"]: m for m in resp.json()["months"]}
        self.assertIn("2026年12月", months)
        self.assertIn("2026年11月", months)
        self.assertIn("2026年10月", months)

        dec = months["2026年12月"]
        self.assertEqual(dec["order_count"], 3)
        self.assertEqual(dec["total_amount"], "142.00")
        days = {d["date"]: d for w in dec["weeks"] for d in w["days"]}
        day = days["2026-12-28"]
        self.assertEqual(day["order_count"], 2)
        self.assertEqual(day["total_amount"], "53.00")
        item001 = next(i for i in day["items"] if i["order_no"] == "PO-WB-001")
        # 仅列实际已上传佐证；复称秤面归入 scale
        self.assertEqual(item001["evidence"], ["goods", "payment", "receipt", "scale"])
        # 11 月合计
        self.assertEqual(months["2026年11月"]["total_amount"], "63.50")
        self.assertEqual(months["2026年10月"]["total_amount"], "80.00")

    # ---------- 3.5 导出 ----------
    def _create_export(self, kind: str) -> dict:
        resp = self.client.post(
            "/api/v1/admin/workbench/exports",
            json={"start_date": "2026-10-01", "end_date": "2026-12-31", "kind": kind},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()["job"]

    def test_export_simple_detail_excel_and_zip(self) -> None:
        simple = self._create_export("simple")
        self.assertEqual(simple["status"], "done")
        self.assertTrue(simple["filename"].endswith(".xlsx"))
        dl = self.client.get(simple["download_url"], headers=self.headers(self.token_admin))
        self.assertEqual(dl.status_code, 200, dl.text)
        wb = load_workbook(io.BytesIO(dl.content))
        ws = wb["明细"]
        headers = [c.value for c in ws[1]]
        self.assertEqual(headers, ["日期", "物品", "单价", "重量", "总价", "实付"])
        self.assertTrue(any(ws.cell(row=r, column=2).value == "当日合计" for r in range(2, ws.max_row + 1)))

        detail = self._create_export("detail")
        self.assertEqual(detail["status"], "done")
        dl2 = self.client.get(detail["download_url"], headers=self.headers(self.token_admin))
        wb2 = load_workbook(io.BytesIO(dl2.content))
        headers2 = [c.value for c in wb2["明细"][1]]
        self.assertIn("商家", headers2)
        self.assertIn("复核状态", headers2)
        self.assertIn("复核备注", headers2)

        evidence = self._create_export("evidence")
        self.assertEqual(evidence["status"], "done")
        dl3 = self.client.get(evidence["download_url"], headers=self.headers(self.token_admin))
        self.assertEqual(dl3.status_code, 200, dl3.text)
        with zipfile.ZipFile(io.BytesIO(dl3.content)) as archive:
            self.assertIn("manifest.json", archive.namelist())

        listing = self.client.get(
            "/api/v1/admin/workbench/exports", headers=self.headers(self.token_admin)
        ).json()["jobs"]
        self.assertGreaterEqual(len(listing), 3)

    # ---------- 3.6 账号 ----------
    def test_account_password_deactivate_and_soft_delete(self) -> None:
        # 列表含新字段
        accounts = self.client.get(
            "/api/v1/admin/accounts", headers=self.headers(self.token_admin)
        ).json()["accounts"]
        buyer = next(a for a in accounts if a["username"] == "buyer_a")
        self.assertIn("last_login_at", buyer)
        self.assertIn("is_deleted", buyer)
        self.assertNotIn("password_hash", buyer)

        # 修改本人密码：缺旧密码 422；旧密码错误 403
        own = self.client.post(
            "/api/v1/admin/accounts/admin_a/password",
            json={"new_password": "AdminA-new-789"},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(own.status_code, 422, own.text)
        wrong = self.client.post(
            "/api/v1/admin/accounts/admin_a/password",
            json={"old_password": "wrong-pass", "new_password": "AdminA-new-789"},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(wrong.status_code, 403, wrong.text)
        ok = self.client.post(
            "/api/v1/admin/accounts/admin_a/password",
            json={"old_password": "AdminA-pass-789", "new_password": "AdminA-new-789"},
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(ok.status_code, 200, ok.text)
        # 改密后旧会话被撤销
        me_old = self.client.get("/api/v1/auth/me", headers=self.headers(self.token_admin))
        self.assertEqual(me_old.status_code, 401, me_old.text)
        new_login = self.client.post(
            "/api/v1/auth/login", json={"username": "admin_a", "password": "AdminA-new-789"}
        )
        self.assertEqual(new_login.status_code, 200, new_login.text)
        token_admin = new_login.json()["token"]

        # 管理员重置采购人密码
        reset = self.client.post(
            "/api/v1/admin/accounts/buyer_a/reset-password",
            json={"new_password": "BuyerA-new-123"},
            headers=self.headers(token_admin),
        )
        self.assertEqual(reset.status_code, 200, reset.text)

        # 停用采购人并撤销会话
        deactivate = self.client.patch(
            "/api/v1/admin/accounts/buyer_a",
            json={"is_active": False},
            headers=self.headers(token_admin),
        )
        self.assertEqual(deactivate.status_code, 200, deactivate.text)
        me_buyer = self.client.get("/api/v1/auth/me", headers=self.headers(self.token_a))
        self.assertEqual(me_buyer.status_code, 401, me_buyer.text)

        # 删除：未填/错误管理员密码 403；禁止删自己 409；最后一个管理员 409
        import json as _json

        def _delete(path: str, body: dict, token: str) -> Any:
            return self.client.request(
                "DELETE",
                path,
                content=_json.dumps(body),
                headers={**self.headers(token), "content-type": "application/json"},
            )

        no_pwd = _delete("/api/v1/admin/accounts/buyer_a", {}, token_admin)
        self.assertEqual(no_pwd.status_code, 403, no_pwd.text)
        wrong_pwd = _delete("/api/v1/admin/accounts/buyer_a", {"admin_password": "nope"}, token_admin)
        self.assertEqual(wrong_pwd.status_code, 403, wrong_pwd.text)
        self_delete = _delete(
            "/api/v1/admin/accounts/admin_a", {"admin_password": "AdminA-new-789"}, token_admin
        )
        self.assertEqual(self_delete.status_code, 409, self_delete.text)

        # 软删除采购人：单据/照片/复核记录保留
        deleted = _delete(
            "/api/v1/admin/accounts/buyer_a", {"admin_password": "AdminA-new-789"}, token_admin
        )
        self.assertEqual(deleted.status_code, 200, deleted.text)
        self.assertTrue(deleted.json()["account"]["is_deleted"])
        login_blocked = self.client.post(
            "/api/v1/auth/login", json={"username": "buyer_a", "password": "BuyerA-new-123"}
        )
        self.assertEqual(login_blocked.status_code, 401, login_blocked.text)

        # 历史单据仍在，展示位标注“账号已删除”
        detail = self.client.get(
            "/api/v1/admin/workbench/review-orders/PO-WB-001",
            headers=self.headers(token_admin),
        ).json()
        self.assertTrue(detail["purchaser_deleted"])
        self.assertEqual(detail["purchaser_name"], "账号已删除")
        accounts2 = self.client.get(
            "/api/v1/admin/accounts", headers=self.headers(token_admin)
        ).json()["accounts"]
        buyer2 = next(a for a in accounts2 if a["username"] == "buyer_a")
        self.assertTrue(buyer2["is_deleted"])


if __name__ == "__main__":
    unittest.main()
