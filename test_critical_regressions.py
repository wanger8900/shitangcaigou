"""严重问题回归。每个用例都有独立的临时 SQLite 文件和照片目录。"""
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
from threading import Barrier, BrokenBarrierError
from unittest.mock import patch

from openpyxl import load_workbook

from purchase_stage3 import Stage3Service, Stage3ValidationError
from test_purchase_stage3 import Stage3ApiBase, fake_jpeg, order_payload

API = "/api/v1"
WB = API + "/admin/workbench"
WEEK = "2026-12-21"
TAKEN = "2026-12-26T12:00:00+08:00"


class CriticalRegressions(Stage3ApiBase):
    def setUp(self):
        super().setUp()
        self.admin = self.headers(self.token_admin)
        self.buyer = self.headers(self.token_a)

    def get(self, path, headers=None):
        response = self.client.get(path, headers=headers or self.admin)
        self.assertEqual(response.status_code, 200, response.text)
        return response.json()

    def post(self, path, status=200, headers=None, **payload):
        response = self.client.post(path, headers=headers or self.admin, json=payload)
        self.assertEqual(response.status_code, status, response.text)
        return response.json()

    def test_two_workers_cannot_reimburse_160_of_100(self):
        self.submit(self.token_a, order_payload(
            "FIN", paid="100", items=[dict(name="鱼", qty="1", unit="斤", price="100")]
        ))
        state = self.app.state
        other = Stage3Service(state.store, state.reweigh_store, state.evidence_service,
                              state.auth_service, data_dir=str(self.stage3_dir))
        gate = Barrier(2, timeout=10)

        # 让两个 worker 都有机会在写入前读到空流水。持锁时只有第一个能到达，
        # 超时后它提交，第二个才读到已占用的 80 元。
        both_empty = Barrier(2, timeout=1)
        summarize = Stage3Service._finance_summary_from

        def overlap(service, detail, rows, *args, **kwargs):
            if not rows:
                try:
                    both_empty.wait()
                except BrokenBarrierError:
                    pass
            return summarize(service, detail, rows, *args, **kwargs)

        def pay(pair):
            index, service = pair
            gate.wait()
            try:
                return service.add_finance_entry("FIN", dict(
                    entry_id=f"pay{index}", entry_type="reimbursement",
                    amount="80", entry_date="2026-12-26", basis="测试",
                ), actor="admin_a")["created"]
            except Stage3ValidationError as exc:
                self.assertIn("报销", str(exc))
                return False

        with patch.object(Stage3Service, "_finance_summary_from", overlap), ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(pay, enumerate([state.stage3_service, other])))
        self.assertCountEqual(results, [True, False])
        self.assertEqual(other.finance_summary("FIN")["unreimbursed"], "20.00")

    def test_void_excluded_from_ledger_and_both_workbooks(self):
        self.submit(self.token_a, order_payload("VOID"))
        self.submit(self.token_a, order_payload("KEEP", paid="730"))
        self.post(API + "/admin/orders/VOID/review-events", event_id="void-1",
                  action="admin_void", reason="重复单", basis="原始单据")
        months = self.get(WB + "/ledger")["months"]
        self.assertEqual([m["total_amount"] for m in months], ["730.00"])
        for kind in ("simple", "detail"):
            with self.subTest(kind=kind):
                job = self.post(WB + "/exports", kind=kind, start_date="2026-12-25",
                                end_date="2026-12-27")["job"]
                data = self.client.get(job["download_url"], headers=self.admin)
                rows = list(load_workbook(BytesIO(data.content)).active.values)
                self.assertEqual(len(rows), 4)
                self.assertEqual([r[5] for r in rows if r[1] == "当日合计"], ["730.00"])

    def test_default_range_follows_effective_date(self):
        self.submit(self.token_a, order_payload("DATE"))
        self.post(API + "/admin/orders/DATE/review-events", event_id="move-1",
                  action="admin_correction", reason="日期录错", basis="小票",
                  changes={"purchased_at": "2026-12-22T10:00:00+08:00"})
        ledger = self.get(WB + "/ledger")["months"]
        self.assertEqual(ledger[0]["weeks"][0]["days"][0]["date"], "2026-12-22")
        self.assertEqual(self.get(WB + "/ledger?start_date=2026-12-26")["months"], [])

    def test_parallel_retries_keep_evidence_and_note_files(self):
        self.submit(self.token_a, order_payload("PIC"))
        note = self.post(WB + "/review-orders/PIC/review", action="reject", note="请补证")
        evidence = self.app.state.evidence_service
        notes = self.app.state.workbench_store
        common = dict(source="camera", taken_at=TAKEN, original=fake_jpeg("original"),
                      watermarked=fake_jpeg("watermark"))

        def upload():
            return evidence.upload(order_no="PIC", photo_id="P-TEST", line_no=None,
                                   reweigh_version=None, category="receipt",
                                   uploaded_by="buyer_a", **common)

        def attach():
            return notes.add_note_photo(note["note_id"], photo_id="N-TEST",
                                        uploaded_by="admin_a", **common)

        for service, method, send, read, key in [
            (evidence, "_find_by_hashes", upload, evidence.file_for, "P-TEST"),
            (notes, "_find_photo_by_content", attach, notes.file_for_note_photo, "N-TEST"),
        ]:
            with self.subTest(key=key):
                gate = Barrier(2, timeout=10)
                lookup = getattr(service, method)

                def concurrent_lookup(*args):
                    result = lookup(*args)
                    gate.wait()
                    return result

                with patch.object(service, method, side_effect=concurrent_lookup), \
                        ThreadPoolExecutor(max_workers=2) as pool:
                    results = list(pool.map(lambda _: send()[1], range(2)))
                self.assertCountEqual(results, [True, False])
                # 采购照片返回 created，备注照片返回 duplicate。
                self.assertEqual(send()[1], service is notes)
                for kind in ("original", "watermarked"):
                    self.assertEqual(read(key, kind)[0].read_bytes(), common[kind])

    def test_confirmation_only_covers_seen_orders(self):
        path = API + "/weekly-confirmations"
        for key in ("FIRST", "SECOND"):
            self.submit(self.token_a, order_payload(key))
        seen = self.get(path + "/status?week_start=" + WEEK, self.buyer)
        self.assertEqual(len(seen["order_nos"]), 2)
        self.submit(self.token_a, order_payload("THIRD"))
        self.post(path, 409, self.buyer, week_start=WEEK)
        self.post(path, 409, self.buyer, week_start=WEEK,
                  expected_fingerprint=seen["current_data_fingerprint"])
        latest = self.get(path + "/status?week_start=" + WEEK, self.buyer)
        self.assertEqual(latest["confirmation_count"], 0)
        done = self.post(path, headers=self.buyer, week_start=WEEK,
                         expected_fingerprint=latest["current_data_fingerprint"])
        self.assertCountEqual(done["confirmation"]["order_nos"], ["FIRST", "SECOND", "THIRD"])

    def test_single_photo_projection_and_verification(self):
        self.submit(self.token_a, order_payload("PHOTO"))
        jpeg = bytes.fromhex("ffd8ffc0000b080001000101011100ffd9")
        response = self.client.post(API + "/orders/PHOTO/photos/v1", headers=self.buyer,
            data=dict(client_photo_id="P-TEST", order_no="PHOTO", category="payment",
                      photo_role="order_receipt", source="album", captured_at=TAKEN,
                      watermark_version="r9-single-v1"),
            files={"photo": ("image.jpg", jpeg, "image/jpeg")})
        self.assertEqual(response.status_code, 201, response.text)
        detail = self.get(WB + "/review-orders/PHOTO")
        photo, = detail["photos"]
        self.assertEqual(photo["category"], "payment")
        self.assertEqual(self.client.get(photo["url"], headers=self.admin).content, jpeg)
        verified = self.get(API + "/admin/evidence/verify?order_no=PHOTO")
        self.assertTrue(verified["valid"])
        self.assertEqual(verified["category_counts"], {"payment": 1})
        self.get(API + "/admin/weekly-summary?week_start=" + WEEK)

    def test_review_decisions_reach_purchaser(self):
        self.submit(self.token_a, order_payload("REVIEW"))
        path = WB + "/review-orders/REVIEW"
        state = API + "/orders/REVIEW/review"
        self.post(state + "-events", headers=self.buyer, event_id="CORR1",
                  action="purchaser_correction_request", reason="录错数量",
                  changes={"lines": [{"line_no": 1, "qty": "21"}]})
        batch = self.post(API + "/review-states/batch", headers=self.buyer, order_nos=["REVIEW"])
        self.assertEqual(batch["items"][0]["latest_event_version"], 1)
        self.assertEqual(self.get(path)["pending_correction"]["event_id"], "CORR1")
        self.post(path + "/review", 409, action="approve", note="不能绕过更正")
        self.post(API + "/admin/orders/REVIEW/review-events", event_id="CONFIRM1",
                  action="admin_correction", reason="确认", basis="凭证", request_event_id="CORR1")
        self.assertEqual(self.get(state, self.buyer)["effective_order"]["items"][0]["qty"], "21")
        self.post(path + "/review", action="reject", note="请补证")
        self.assertEqual(self.get(state, self.buyer)["status"], "returned")
        tasks = self.get(API + "/purchaser/review-tasks", self.buyer)
        self.assertEqual(tasks["tasks"][0]["latest_note"], "请补证")
        self.post(path + "/review", action="approve", note="通过")
        self.assertEqual(self.get(state, self.buyer)["status"], "reviewed")
