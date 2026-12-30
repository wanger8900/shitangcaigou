"""purchase_api.py 的接口测试（FastAPI TestClient + 临时文件 SQLite）。

测试只使用临时数据库和虚构数据，不访问默认数据库。
运行全部项目测试：
    python -m unittest discover -s .
"""

import copy
import importlib.util
import os
import sqlite3
import sys
import tempfile
import unittest
import warnings
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path
from unittest.mock import patch

# Starlette 1.11 对 httpx 作为 TestClient 后端发出弃用提示；本项目按任务
# 依赖固定使用 httpx，测试仍可正常执行，仅忽略这一条第三方提示。
warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from fastapi.testclient import TestClient

from purchase_api import create_test_app
from purchase_store import PurchaseStore


def make_simple_order(order_no="API-ORDER-001", **overrides):
    order = {
        "order_no": order_no,
        "purchaser": "李四",
        "source": "甲供应商",
        "purchased_at": "2026-12-26T23:30:00+08:00",
        "payment_method": "个人垫付",
        "receipt_status": "已收票",
        "items": [
            {
                "name": "土豆",
                "qty": "1",
                "unit": "斤",
                "price": "10",
                "received": "1",
                "received_unit": "斤",
            }
        ],
        "paid": "10",
        "refund": "0",
        "reimbursed": "0",
    }
    order.update(overrides)
    return order


def make_multi_item_order(order_no="API-MULTI-001", **overrides):
    order = {
        "order_no": order_no,
        "purchaser": "张三",
        "source": "城西供应商",
        "purchased_at": "2026-12-26T23:30:00+08:00",
        "payment_method": "个人垫付",
        "receipt_status": "已收票",
        "items": [
            {
                "name": "牛肉",
                "qty": "20",
                "unit": "斤",
                "price": "28",
                "received": "9.5",
                "received_unit": "公斤",
            },
            {
                "name": "猪肉",
                "qty": "10",
                "unit": "斤",
                "price": "15",
                "received": "5",
                "received_unit": "公斤",
            },
            {
                "name": "青菜",
                "qty": "3",
                "unit": "斤",
                "price": "4",
            },
        ],
        "paid": "700",
        "refund": "28",
        "reimbursed": "600",
    }
    order.update(overrides)
    return order


class PurchaseApiTestBase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.db_path = Path(self._tmp.name) / "purchase_api_test.db"
        self.db_url = f"sqlite+pysqlite:///{self.db_path.as_posix()}"
        self.app = create_test_app(self.db_url)
        self._client_cm = TestClient(self.app)
        self.client = self._client_cm.__enter__()
        self._client_closed = False
        self.addCleanup(self._cleanup_client)

    def _cleanup_client(self):
        if not self._client_closed:
            self._client_cm.__exit__(None, None, None)
            self._client_closed = True

    def close_client(self):
        self._cleanup_client()

    def reopen_client(self):
        self.close_client()
        self.app = create_test_app(self.db_url)
        self._client_cm = TestClient(self.app)
        self.client = self._client_cm.__enter__()
        self._client_closed = False
        return self.client

    def table_counts(self, db_path=None):
        path = Path(db_path) if db_path is not None else self.db_path
        with closing(sqlite3.connect(path)) as conn:
            headers = int(
                conn.execute("SELECT COUNT(*) FROM purchase_orders").fetchone()[0]
            )
            items = int(
                conn.execute("SELECT COUNT(*) FROM purchase_order_items").fetchone()[0]
            )
        return headers, items

    def raw_header_amounts(self, order_no):
        with closing(sqlite3.connect(self.db_path)) as conn:
            row = conn.execute(
                "SELECT paid, refund, reimbursed FROM purchase_orders "
                "WHERE order_no = ?",
                (order_no,),
            ).fetchone()
        if row is None:
            return None
        return {"paid": row[0], "refund": row[1], "reimbursed": row[2]}


class HealthAndDocsApiTests(PurchaseApiTestBase):
    def test_health_docs_and_openapi_request_response_schemas(self):
        response = self.client.get("/health")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json(), {"status": "ok"})

        docs = self.client.get("/docs")
        self.assertEqual(docs.status_code, 200)
        self.assertIn("text/html", docs.headers.get("content-type", ""))

        openapi_response = self.client.get("/openapi.json")
        self.assertEqual(openapi_response.status_code, 200)
        openapi = openapi_response.json()
        self.assertIn("/health", openapi["paths"])
        self.assertIn("/api/v1/orders", openapi["paths"])
        self.assertIn("/api/v1/orders/{order_no}", openapi["paths"])

        schemas = openapi["components"]["schemas"]
        for name in (
            "PurchaseOrderRequest",
            "PurchaseOrderItemRequest",
            "PurchaseOrderDetail",
            "PurchaseOrderItemDetail",
        ):
            self.assertIn(name, schemas)

        request_schema = schemas["PurchaseOrderRequest"]
        self.assertIs(request_schema.get("additionalProperties"), False)
        self.assertIn("purchased_at", request_schema["properties"])
        self.assertIn("paid", request_schema["properties"])
        self.assertIn("refund", request_schema["properties"])
        self.assertIn("reimbursed", request_schema["properties"])
        self.assertEqual(
            request_schema["properties"]["purchased_at"]["type"], "string"
        )
        item_request_schema = schemas["PurchaseOrderItemRequest"]
        self.assertIs(item_request_schema.get("additionalProperties"), False)
        self.assertEqual(item_request_schema["properties"]["qty"]["type"], "string")
        self.assertEqual(item_request_schema["properties"]["price"]["type"], "string")

        detail_schema = schemas["PurchaseOrderDetail"]
        self.assertIn("server_received_at", detail_schema["properties"])
        self.assertIn("items", detail_schema["properties"])
        self.assertIn("unreimbursed", detail_schema["properties"])
        self.assertIn("warnings", detail_schema["properties"])

        get_params = {
            param["name"]
            for param in openapi["paths"]["/api/v1/orders"]["get"]["parameters"]
        }
        self.assertEqual(get_params, {"start_date", "end_date", "source"})
        self.assertIn("post", openapi["paths"]["/api/v1/orders"])
        self.assertIn(
            "get", openapi["paths"]["/api/v1/orders/{order_no}"]
        )


class OrderSubmissionApiTests(PurchaseApiTestBase):
    def test_submit_multi_item_get_detail_and_server_receive_time(self):
        payload = make_multi_item_order("API-MULTI-001")
        before = datetime.now(timezone.utc)
        response = self.client.post("/api/v1/orders", json=payload)
        after = datetime.now(timezone.utc)
        self.assertEqual(response.status_code, 200, response.text)

        created = response.json()
        self.assertEqual(created["order_no"], "API-MULTI-001")
        self.assertEqual(created["purchaser"], "张三")
        self.assertEqual(created["source"], "城西供应商")
        self.assertEqual(created["payment_method"], "个人垫付")
        self.assertEqual(created["receipt_status"], "已收票")
        self.assertEqual(created["purchased_at"], "2026-12-26T15:30:00+00:00")

        received_at = datetime.fromisoformat(created["server_received_at"])
        self.assertIsNotNone(received_at.tzinfo)
        self.assertEqual(received_at.utcoffset(), timezone.utc.utcoffset(None))
        self.assertGreaterEqual(received_at, before)
        self.assertLessEqual(received_at, after)

        self.assertEqual(created["subtotal_total"], "722.00")
        self.assertEqual(created["paid"], "700.00")
        self.assertEqual(created["refund"], "28.00")
        self.assertEqual(created["reimbursed"], "600.00")
        self.assertEqual(created["unreimbursed"], "72.00")
        self.assertEqual(created["warnings"], [])

        items = created["items"]
        self.assertEqual([item["name"] for item in items], ["牛肉", "猪肉", "青菜"])
        self.assertEqual(
            [item["subtotal"] for item in items], ["560.00", "150.00", "12.00"]
        )
        self.assertEqual(
            [item["status"] for item in items], ["short", "matched", "not_reweighed"]
        )
        self.assertEqual([item["difference"] for item in items], ["-1", "0", None])
        self.assertEqual(items[0]["difference_unit"], "斤")
        self.assertIsNone(items[2]["received"])
        self.assertEqual(items[2]["difference_reason"], "未复称")

        detail = self.client.get("/api/v1/orders/API-MULTI-001")
        self.assertEqual(detail.status_code, 200)
        self.assertEqual(detail.json(), created)
        self.assertEqual(self.table_counts(), (1, 3))

    def test_defaults_and_missing_received_vs_explicit_zero(self):
        payload = make_simple_order("API-RECEIVED-001", paid="20")
        payload.pop("refund")
        payload.pop("reimbursed")
        payload["items"] = [
            {
                "name": "土豆",
                "qty": "2",
                "unit": "斤",
                "price": "5",
            },
            {
                "name": "土豆",
                "qty": "2",
                "unit": "斤",
                "price": "5",
                "received": "0",
                "received_unit": "斤",
            },
        ]
        response = self.client.post("/api/v1/orders", json=payload)
        self.assertEqual(response.status_code, 200, response.text)
        body = response.json()

        self.assertEqual(body["refund"], "0.00")
        self.assertEqual(body["reimbursed"], "0.00")
        self.assertEqual(body["subtotal_total"], "20.00")
        self.assertEqual(body["unreimbursed"], "20.00")

        missing, zero = body["items"]
        self.assertIsNone(missing["received"])
        self.assertIsNone(missing["received_unit"])
        self.assertIsNone(missing["difference"])
        self.assertIsNone(missing["difference_unit"])
        self.assertEqual(missing["status"], "not_reweighed")
        self.assertEqual(missing["difference_reason"], "未复称")

        self.assertEqual(zero["received"], "0")
        self.assertEqual(zero["received_unit"], "斤")
        self.assertEqual(zero["received_in_purchase_unit"], "0")
        self.assertEqual(zero["difference"], "-2")
        self.assertEqual(zero["difference_unit"], "斤")
        self.assertEqual(zero["status"], "short")
        self.assertIsNone(zero["difference_reason"])

        self.assertEqual(
            self.raw_header_amounts("API-RECEIVED-001"),
            {"paid": "20.00", "refund": "0.00", "reimbursed": "0.00"},
        )

    def test_retry_equivalent_content_and_reopen_app_preserves_receive_time(self):
        payload = make_simple_order(
            "API-RETRY-001",
            purchased_at="2026-12-26T23:30:00+08:00",
        )
        first_response = self.client.post("/api/v1/orders", json=payload)
        self.assertEqual(first_response.status_code, 200, first_response.text)
        first = first_response.json()

        retry_payload = copy.deepcopy(payload)
        retry_payload["purchased_at"] = "2026-12-26T15:30:00Z"
        retry_payload["items"][0]["qty"] = "1.0"
        retry_payload["items"][0]["price"] = "10.000"
        retry_payload["items"][0]["received"] = "1.0"
        retry_payload["paid"] = "10.00"
        retry_payload["refund"] = "0.000"
        retry_payload["reimbursed"] = "0.0"

        retry_response = self.client.post("/api/v1/orders", json=retry_payload)
        self.assertEqual(retry_response.status_code, 200, retry_response.text)
        retried = retry_response.json()
        self.assertEqual(retried, first)
        self.assertEqual(retried["server_received_at"], first["server_received_at"])
        self.assertEqual(self.table_counts(), (1, 1))

        self.reopen_client()
        reopened_response = self.client.post("/api/v1/orders", json=payload)
        self.assertEqual(reopened_response.status_code, 200, reopened_response.text)
        reopened = reopened_response.json()
        self.assertEqual(reopened, first)
        self.assertEqual(reopened["server_received_at"], first["server_received_at"])
        self.assertEqual(
            self.client.get("/api/v1/orders/API-RETRY-001").json(), first
        )
        self.assertEqual(self.table_counts(), (1, 1))

    def test_precision_equivalent_retry_conflict_and_raw_db_value(self):
        payload = make_simple_order(
            "API-PRECISION-001",
            paid="12.3440",
            refund="0",
            reimbursed="0",
        )
        first_response = self.client.post("/api/v1/orders", json=payload)
        self.assertEqual(first_response.status_code, 200, first_response.text)
        first = first_response.json()
        self.assertEqual(first["paid"], "12.34")
        self.assertEqual(first["unreimbursed"], "12.34")
        self.assertEqual(
            self.raw_header_amounts("API-PRECISION-001"),
            {"paid": "12.344", "refund": "0.00", "reimbursed": "0.00"},
        )

        equivalent_payload = copy.deepcopy(payload)
        equivalent_payload["paid"] = "12.344"
        equivalent_response = self.client.post(
            "/api/v1/orders", json=equivalent_payload
        )
        self.assertEqual(equivalent_response.status_code, 200, equivalent_response.text)
        self.assertEqual(equivalent_response.json(), first)
        self.assertEqual(self.table_counts(), (1, 1))

        conflict_payload = copy.deepcopy(payload)
        conflict_payload["paid"] = "12.341"
        conflict_response = self.client.post("/api/v1/orders", json=conflict_payload)
        self.assertEqual(conflict_response.status_code, 409, conflict_response.text)
        detail = conflict_response.json()["detail"]
        self.assertIsInstance(detail, str)
        self.assertTrue("内容不同" in detail or "拒绝覆盖" in detail)

        self.assertEqual(
            self.client.get("/api/v1/orders/API-PRECISION-001").json(), first
        )
        self.assertEqual(
            self.raw_header_amounts("API-PRECISION-001"),
            {"paid": "12.344", "refund": "0.00", "reimbursed": "0.00"},
        )
        self.assertEqual(self.table_counts(), (1, 1))

    def test_same_order_no_different_content_returns_409_and_keeps_original(self):
        payload = make_multi_item_order("API-CONFLICT-001")
        response = self.client.post("/api/v1/orders", json=payload)
        self.assertEqual(response.status_code, 200, response.text)
        snapshot = copy.deepcopy(response.json())

        conflict_payload = copy.deepcopy(payload)
        conflict_payload["items"][0]["price"] = "29"
        conflict_response = self.client.post("/api/v1/orders", json=conflict_payload)
        self.assertEqual(conflict_response.status_code, 409)
        self.assertIsInstance(conflict_response.json()["detail"], str)

        self.assertEqual(
            self.client.get("/api/v1/orders/API-CONFLICT-001").json(), snapshot
        )
        self.assertEqual(self.table_counts(), (1, 3))
        self.assertEqual(self.raw_header_amounts("API-CONFLICT-001")["paid"], "700.00")

        retry = self.client.post("/api/v1/orders", json=payload)
        self.assertEqual(retry.status_code, 200)
        self.assertEqual(retry.json(), snapshot)
        self.assertEqual(retry.json()["server_received_at"], snapshot["server_received_at"])

    def test_extra_and_derived_fields_rejected_without_persisting(self):
        cases = []
        for field, value in (
            ("server_received_at", "2000-01-01T00:00:00+00:00"),
            ("subtotal_total", "10.00"),
            ("unreimbursed", "0.00"),
            ("status", "matched"),
            ("foo", "bar"),
        ):
            payload = make_simple_order("API-EXTRA-001")
            payload[field] = value
            cases.append((field, payload))

        for field, value in (
            ("subtotal", "10.00"),
            ("status", "matched"),
            ("difference", "0"),
            ("received_in_purchase_unit", "1"),
        ):
            payload = make_simple_order("API-EXTRA-001")
            payload["items"][0][field] = value
            cases.append((field, payload))

        for field, payload in cases:
            with self.subTest(field=field):
                response = self.client.post("/api/v1/orders", json=payload)
                self.assertEqual(response.status_code, 422, response.text)
                detail = response.json()["detail"]
                self.assertIsInstance(detail, str)
                self.assertIn(field, detail)
                self.assertEqual(self.table_counts(), (0, 0))

        self.assertEqual(
            self.client.get("/api/v1/orders/API-EXTRA-001").status_code, 404
        )

    def test_order_no_format_is_consistent_for_submit_and_lookup(self):
        bad_order_nos = ["bad.order", "has space", "中文单号", "", "A" * 129]
        for bad in bad_order_nos:
            with self.subTest(order_no=bad):
                response = self.client.post(
                    "/api/v1/orders", json=make_simple_order(bad)
                )
                self.assertEqual(response.status_code, 422, response.text)
                self.assertIsInstance(response.json()["detail"], str)
                self.assertEqual(self.table_counts(), (0, 0))

        for path in (
            "/api/v1/orders/bad.order",
            "/api/v1/orders/has%20space",
            "/api/v1/orders/中文单号",
            "/api/v1/orders/" + "A" * 129,
        ):
            with self.subTest(path=path):
                response = self.client.get(path)
                self.assertEqual(response.status_code, 422, response.text)
                self.assertIsInstance(response.json()["detail"], str)

        valid_long_order_no = "A" * 128
        created = self.client.post(
            "/api/v1/orders", json=make_simple_order(valid_long_order_no)
        )
        self.assertEqual(created.status_code, 200, created.text)
        fetched = self.client.get(f"/api/v1/orders/{valid_long_order_no}")
        self.assertEqual(fetched.status_code, 200)
        self.assertEqual(fetched.json(), created.json())

        missing = self.client.get("/api/v1/orders/NOPE-001")
        self.assertEqual(missing.status_code, 404)
        self.assertEqual(missing.json(), {"detail": "采购单不存在"})

    def test_invalid_offset_and_invalid_orders_leave_no_rows(self):
        bad_offset = make_simple_order(
            "API-INVALID-001",
            purchased_at="2026-12-31T08:17:11+07:60",
        )
        response = self.client.post("/api/v1/orders", json=bad_offset)
        self.assertEqual(response.status_code, 422, response.text)
        detail = response.json()["detail"]
        self.assertIsInstance(detail, str)
        self.assertIn("purchased_at", detail)
        self.assertEqual(self.table_counts(), (0, 0))

        cases = []
        payload = make_simple_order("API-INVALID-001")
        payload["items"][0]["qty"] = "0"
        cases.append(("zero_qty", payload))

        payload = make_simple_order("API-INVALID-001")
        payload["items"][0]["price"] = "-0.01"
        cases.append(("negative_price", payload))

        payload = make_simple_order(
            "API-INVALID-001",
            purchased_at="2026-12-26T23:30:00",
        )
        cases.append(("naive_time", payload))

        payload = make_simple_order("API-INVALID-001", items=[])
        cases.append(("empty_items", payload))

        payload = make_simple_order("API-INVALID-001")
        payload["items"][0]["qty"] = 1
        cases.append(("numeric_qty", payload))

        payload = make_simple_order("API-INVALID-001")
        payload.pop("paid")
        cases.append(("missing_paid", payload))

        for label, payload in cases:
            with self.subTest(case=label):
                response = self.client.post("/api/v1/orders", json=payload)
                self.assertEqual(response.status_code, 422, response.text)
                self.assertIsInstance(response.json()["detail"], str)
                self.assertEqual(self.table_counts(), (0, 0))

        fixed = self.client.post(
            "/api/v1/orders", json=make_simple_order("API-INVALID-001")
        )
        self.assertEqual(fixed.status_code, 200, fixed.text)
        self.assertEqual(self.table_counts(), (1, 1))


class OrderQueryApiTests(PurchaseApiTestBase):
    def _submit(self, order_no, purchased_at, source="甲供应商"):
        response = self.client.post(
            "/api/v1/orders",
            json=make_simple_order(
                order_no,
                purchased_at=purchased_at,
                source=source,
            ),
        )
        self.assertEqual(response.status_code, 200, response.text)
        return response.json()

    def _query(self, **params):
        response = self.client.get("/api/v1/orders", params=params)
        self.assertEqual(response.status_code, 200, response.text)
        body = response.json()
        self.assertIsInstance(body, list)
        return body

    def test_query_filters_cross_beijing_midnight_source_and_sorting(self):
        # 故意乱序写入；TIE-A/TIE-B 采购时间相同，用单号升序作为稳定次排序。
        self._submit("API-Q-TIE-B", "2026-12-26T02:00:00+08:00")
        self._submit("API-Q-D27-FIRST", "2026-12-27T00:00:00+08:00")
        self._submit("API-Q-D26-LAST", "2026-12-26T23:59:59.999999+08:00", "乙供应商")
        self._submit("API-Q-D25-LAST", "2026-12-25T23:59:59+08:00")
        self._submit("API-Q-TIE-A", "2026-12-26T02:00:00+08:00")
        self._submit("API-Q-D26-MID", "2026-12-26T00:30:00+08:00")
        self._submit("API-Q-D26-FIRST", "2026-12-26T00:00:00+08:00")

        def order_nos(rows):
            return [row["order_no"] for row in rows]

        all_nos = [
            "API-Q-D25-LAST",
            "API-Q-D26-FIRST",
            "API-Q-D26-MID",
            "API-Q-TIE-A",
            "API-Q-TIE-B",
            "API-Q-D26-LAST",
            "API-Q-D27-FIRST",
        ]
        self.assertEqual(order_nos(self._query()), all_nos)
        self.assertEqual(
            order_nos(
                self._query(start_date="2026-12-26", end_date="2026-12-26")
            ),
            [
                "API-Q-D26-FIRST",
                "API-Q-D26-MID",
                "API-Q-TIE-A",
                "API-Q-TIE-B",
                "API-Q-D26-LAST",
            ],
        )
        self.assertEqual(
            order_nos(self._query(source="甲供应商")),
            [
                "API-Q-D25-LAST",
                "API-Q-D26-FIRST",
                "API-Q-D26-MID",
                "API-Q-TIE-A",
                "API-Q-TIE-B",
                "API-Q-D27-FIRST",
            ],
        )
        self.assertEqual(
            order_nos(self._query(source=" 甲供应商 ")),
            [
                "API-Q-D25-LAST",
                "API-Q-D26-FIRST",
                "API-Q-D26-MID",
                "API-Q-TIE-A",
                "API-Q-TIE-B",
                "API-Q-D27-FIRST",
            ],
        )
        self.assertEqual(
            order_nos(
                self._query(
                    start_date="2026-12-26",
                    end_date="2026-12-26",
                    source="甲供应商",
                )
            ),
            [
                "API-Q-D26-FIRST",
                "API-Q-D26-MID",
                "API-Q-TIE-A",
                "API-Q-TIE-B",
            ],
        )
        self.assertEqual(
            order_nos(self._query(end_date="2026-12-25")),
            ["API-Q-D25-LAST"],
        )
        self.assertEqual(
            order_nos(self._query(start_date="2026-12-27")),
            ["API-Q-D27-FIRST"],
        )
        self.assertEqual(
            self._query(start_date="2026-12-24", end_date="2026-12-24"),
            [],
        )
        self.assertEqual(order_nos(self._query(start_date="0001-01-01")), all_nos)
        self.assertEqual(order_nos(self._query(end_date="9999-12-31")), all_nos)
        self.assertEqual(self._query(source="不存在"), [])
        self.assertEqual(self._query(), self._query())

        first_day = self.client.get("/api/v1/orders/API-Q-D26-FIRST").json()
        self.assertEqual(
            first_day["purchased_at"], "2026-12-25T16:00:00+00:00"
        )
        last_day = self.client.get("/api/v1/orders/API-Q-D27-FIRST").json()
        self.assertEqual(
            last_day["purchased_at"], "2026-12-26T16:00:00+00:00"
        )

    def test_query_rejects_typo_unknown_and_invalid_filters(self):
        self._submit("API-QUERY-ERR-001", "2026-12-26T12:00:00+08:00")

        unknown_cases = [
            ({"startdate": "2026-12-26"}, "startdate"),
            ({"sorce": "甲供应商"}, "sorce"),
            ({"foo": "bar"}, "foo"),
            ({"start_date": "2026-12-26", "limit": "5"}, "limit"),
        ]
        for params, bad_key in unknown_cases:
            with self.subTest(params=params):
                response = self.client.get("/api/v1/orders", params=params)
                self.assertEqual(response.status_code, 422, response.text)
                detail = response.json()["detail"]
                self.assertIsInstance(detail, str)
                self.assertIn(bad_key, detail)

        invalid_cases = [
            ({"start_date": "2026-02-30"}, "start_date"),
            ({"end_date": "2026/12/26"}, "end_date"),
            (
                {"start_date": "2026-12-27", "end_date": "2026-12-26"},
                "倒置",
            ),
            ({"start_date": ""}, "start_date"),
            ({"source": ""}, "source"),
        ]
        for params, expected in invalid_cases:
            with self.subTest(params=params):
                response = self.client.get("/api/v1/orders", params=params)
                self.assertEqual(response.status_code, 422, response.text)
                detail = response.json()["detail"]
                self.assertIsInstance(detail, str)
                self.assertIn(expected, detail)


class LifecycleAndErrorApiTests(PurchaseApiTestBase):
    def test_create_app_does_not_create_db_and_lifespan_creates_and_closes(self):
        with tempfile.TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "lifespan_test.db"
            db_url = f"sqlite+pysqlite:///{db_path.as_posix()}"
            app = create_test_app(db_url)
            self.assertFalse(db_path.exists())
            self.assertIsNone(app.state.store)

            with TestClient(app) as client:
                self.assertTrue(db_path.exists())
                self.assertIsNotNone(app.state.store)
                self.assertEqual(client.get("/health").status_code, 200)
                response = client.post(
                    "/api/v1/orders", json=make_simple_order("API-LIFE-001")
                )
                self.assertEqual(response.status_code, 200, response.text)

            self.assertIsNone(app.state.store)
            self.assertTrue(db_path.exists())
            self.assertEqual(self.table_counts(db_path), (1, 1))

    def test_module_import_does_not_create_database_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "import_probe.db"
            db_url = f"sqlite+pysqlite:///{db_path.as_posix()}"
            old_value = os.environ.get("PURCHASE_DB_URL")
            os.environ["PURCHASE_DB_URL"] = db_url
            spec = importlib.util.spec_from_file_location(
                "_purchase_api_import_probe",
                Path(__file__).with_name("purchase_api.py"),
            )
            module = importlib.util.module_from_spec(spec)
            sys.modules[spec.name] = module
            try:
                spec.loader.exec_module(module)
                self.assertFalse(db_path.exists())
                self.assertIsNone(module.app.state.store)
            finally:
                sys.modules.pop(spec.name, None)
                if old_value is None:
                    os.environ.pop("PURCHASE_DB_URL", None)
                else:
                    os.environ["PURCHASE_DB_URL"] = old_value

    def test_internal_errors_return_500_without_leaking_details(self):
        secret = (
            "sqlite:///C:/secret.db SELECT * FROM purchase_orders "
            "password=topsecret Traceback"
        )
        requests = (
            (
                "submit_order",
                lambda: self.client.post(
                    "/api/v1/orders", json=make_simple_order("API-500-001")
                ),
            ),
            (
                "get_order",
                lambda: self.client.get("/api/v1/orders/API-500-001"),
            ),
            (
                "query_orders",
                lambda: self.client.get("/api/v1/orders"),
            ),
        )
        for method_name, request_call in requests:
            with self.subTest(method=method_name):
                with patch.object(
                    PurchaseStore,
                    method_name,
                    side_effect=RuntimeError(secret),
                ):
                    response = request_call()
                self.assertEqual(response.status_code, 500)
                self.assertEqual(response.json(), {"detail": "服务器内部错误"})
                for leaked in (
                    "secret",
                    "SELECT",
                    "password",
                    "Traceback",
                    "sqlite",
                ):
                    self.assertNotIn(leaked, response.text)


if __name__ == "__main__":
    unittest.main(verbosity=2)