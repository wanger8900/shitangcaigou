"""004 复称记录与更正留痕的单元/接口测试。

仅使用临时目录中的 SQLite 文件和虚构数据，不接触默认数据库。
运行全部项目测试：
    python -m unittest discover -s .
"""

import concurrent.futures
import copy
import sqlite3
import tempfile
import threading
import unittest
import warnings
from contextlib import ExitStack, closing
from datetime import datetime, timezone
from pathlib import Path
from unittest.mock import patch

# Starlette 1.11 对 httpx 作为 TestClient 后端发出弃用提示；本项目依赖固定
# 使用 httpx，测试仍可正常执行，仅忽略这一条第三方提示。
warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from fastapi.testclient import TestClient
from sqlalchemy import inspect

from purchase_api import create_test_app
from purchase_reweigh import (
    PurchaseReweighStore,
    ReweighConflictError,
)
from purchase_store import PurchaseStore


# R2 在采购单详情上追加的审核/生效版本/所属周字段；旧用例“原单未被复称改写”
# 仍逐字段严格比较全部既有字段，仅排除这些由 R2 新增且会随复称/更正变化的视图字段。
_R2_DETAIL_ADDITIVE_FIELDS = frozenset(
    {
        "original_subtotal_total",
        "effective_subtotal_total",
        "effective_order",
        "effective_reweighs",
        "original_reweighs",
        "review",
        "effective_version",
        "effective_version_label",
        "week_start",
        "week_end",
        "weekly_confirmation",
    }
)


def legacy_order_fields(payload):
    return {k: v for k, v in payload.items() if k not in _R2_DETAIL_ADDITIVE_FIELDS}


def make_order(order_no="RW-001", **overrides):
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
            }
        ],
        "paid": "560",
        "refund": "0",
        "reimbursed": "0",
    }
    order.update(overrides)
    return order


def make_multi_item_order(order_no="RW-MULTI-001", **overrides):
    order = {
        "order_no": order_no,
        "purchaser": "李四",
        "source": "城西供应商",
        "purchased_at": "2026-12-26T23:30:00+08:00",
        "payment_method": "个人垫付",
        "receipt_status": "已收票",
        "items": [
            {"name": "牛肉", "qty": "20", "unit": "斤", "price": "28"},
            {"name": "牛肉", "qty": "10", "unit": "斤", "price": "20"},
            {"name": "青菜", "qty": "3", "unit": "斤", "price": "4"},
        ],
        "paid": "600",
        "refund": "0",
        "reimbursed": "0",
    }
    order.update(overrides)
    return order


def make_reweigh_payload(
    event_id="EV-001",
    line_no=1,
    received="9.5",
    received_unit="公斤",
    weighed_at="2026-12-26T23:40:00+08:00",
    expected_version=0,
    reason=None,
    include_reason=False,
):
    payload = {
        "event_id": event_id,
        "line_no": line_no,
        "received": received,
        "received_unit": received_unit,
        "weighed_at": weighed_at,
        "expected_version": expected_version,
    }
    if include_reason or reason is not None:
        payload["reason"] = reason
    return payload


class ReweighApiTestBase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.db_path = Path(self._tmp.name) / "reweigh_api_test.db"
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

    def create_order(self, order):
        response = self.client.post("/api/v1/orders", json=order)
        self.assertEqual(response.status_code, 200, response.text)
        return response.json()

    def submit_reweigh(self, order_no, payload, expected_status=200):
        response = self.client.post(
            f"/api/v1/orders/{order_no}/reweighs", json=payload
        )
        self.assertEqual(response.status_code, expected_status, response.text)
        body = response.json()
        if expected_status != 200:
            self.assertIsInstance(body.get("detail"), str)
            self.assertTrue(body["detail"])
        return response, body

    def get_reweighs(self, order_no, expected_status=200):
        response = self.client.get(f"/api/v1/orders/{order_no}/reweighs")
        self.assertEqual(response.status_code, expected_status, response.text)
        body = response.json()
        if expected_status != 200:
            self.assertIsInstance(body.get("detail"), str)
            self.assertTrue(body["detail"])
        return response, body

    def event_count(self, order_no=None):
        with closing(sqlite3.connect(self.db_path)) as conn:
            if order_no is None:
                row = conn.execute(
                    "SELECT COUNT(*) FROM purchase_reweigh_events"
                ).fetchone()
            else:
                row = conn.execute(
                    "SELECT COUNT(*) FROM purchase_reweigh_events WHERE order_no = ?",
                    (order_no,),
                ).fetchone()
        return int(row[0])

    def raw_order_header(self, order_no):
        with closing(sqlite3.connect(self.db_path)) as conn:
            row = conn.execute(
                "SELECT paid, refund, reimbursed, purchaser FROM purchase_orders "
                "WHERE order_no = ?",
                (order_no,),
            ).fetchone()
        if row is None:
            return None
        return {
            "paid": row[0],
            "refund": row[1],
            "reimbursed": row[2],
            "purchaser": row[3],
        }

    def raw_order_item(self, order_no, line_no):
        with closing(sqlite3.connect(self.db_path)) as conn:
            row = conn.execute(
                "SELECT i.name, i.qty, i.unit, i.price, i.received, "
                "i.received_unit FROM purchase_order_items AS i "
                "JOIN purchase_orders AS o ON o.id = i.purchase_order_id "
                "WHERE o.order_no = ? AND i.line_no = ?",
                (order_no, line_no),
            ).fetchone()
        if row is None:
            return None
        return {
            "name": row[0],
            "qty": row[1],
            "unit": row[2],
            "price": row[3],
            "received": row[4],
            "received_unit": row[5],
        }

    def raw_event_rows(self, order_no):
        with closing(sqlite3.connect(self.db_path)) as conn:
            conn.row_factory = sqlite3.Row
            rows = conn.execute(
                "SELECT event_id, line_no, version, expected_version, received, "
                "received_unit, weighed_at, server_received_at, reason, operator "
                "FROM purchase_reweigh_events WHERE order_no = ? "
                "ORDER BY line_no, version, id",
                (order_no,),
            ).fetchall()
        return [dict(row) for row in rows]


class ReweighSchemaAndCoreTests(ReweighApiTestBase):
    def test_schema_docs_table_constraints_and_request_models(self):
        docs = self.client.get("/docs")
        self.assertEqual(docs.status_code, 200)
        openapi_response = self.client.get("/openapi.json")
        self.assertEqual(openapi_response.status_code, 200)
        schema = openapi_response.json()
        self.assertIn(
            "/api/v1/orders/{order_no}/reweighs", schema["paths"]
        )
        self.assertIn("post", schema["paths"]["/api/v1/orders/{order_no}/reweighs"])
        self.assertIn("get", schema["paths"]["/api/v1/orders/{order_no}/reweighs"])

        schemas = schema["components"]["schemas"]
        for name in (
            "PurchaseReweighRequest",
            "ReweighEventDetail",
            "ReweighLineDetail",
            "ReweighOrderDetail",
            "ReweighSubmitResponse",
        ):
            self.assertIn(name, schemas)

        request_schema = schemas["PurchaseReweighRequest"]
        self.assertIs(request_schema.get("additionalProperties"), False)
        self.assertEqual(
            set(request_schema["properties"].keys()),
            {
                "event_id",
                "line_no",
                "received",
                "received_unit",
                "weighed_at",
                "expected_version",
                "reason",
            },
        )
        self.assertEqual(
            set(request_schema["required"]),
            {
                "event_id",
                "line_no",
                "received",
                "received_unit",
                "weighed_at",
                "expected_version",
            },
        )
        self.assertEqual(
            request_schema["properties"]["line_no"]["type"], "integer"
        )
        self.assertEqual(
            request_schema["properties"]["expected_version"]["type"], "integer"
        )
        self.assertEqual(
            request_schema["properties"]["received"]["type"], "string"
        )
        self.assertEqual(
            request_schema["properties"]["weighed_at"]["type"], "string"
        )
        submit_schema = schemas["ReweighSubmitResponse"]
        for field in (
            "record",
            "version",
            "line_no",
            "difference",
            "status",
            "weighed_at",
            "server_received_at",
        ):
            self.assertIn(field, submit_schema["properties"])
        order_detail_schema = schemas["ReweighOrderDetail"]
        self.assertIn("items", order_detail_schema["properties"])
        line_schema = schemas["ReweighLineDetail"]
        for field in (
            "qty",
            "unit",
            "original_received",
            "current_received",
            "current_version",
            "difference",
            "status",
            "history",
        ):
            self.assertIn(field, line_schema["properties"])

        inspector = inspect(self.app.state.store.engine)
        table_names = set(inspector.get_table_names())
        self.assertEqual(
            table_names,
            {
                "purchase_orders",
                "purchase_order_items",
                "purchase_reweigh_events",
                # 第三阶段新增账务、复核、追溯与封账表（迁移不清除原三表）
                "order_review_events",
                "finance_entries",
                "resolution_cases",
                "weekly_closings",
                # 管理后台 20261228 改版：复核备注/备注照片/导出任务
                "admin_review_notes",
                "admin_note_photos",
                "admin_export_jobs",
            },
        )
        unique_constraints = inspector.get_unique_constraints(
            "purchase_reweigh_events"
        )
        unique_column_sets = {
            tuple(constraint["column_names"]) for constraint in unique_constraints
        }
        self.assertIn(("order_no", "event_id"), unique_column_sets)
        self.assertIn(("order_no", "line_no", "version"), unique_column_sets)

        # /docs 请求模型拒绝额外字段；无订单查询返回 404。
        self.get_reweighs("NOPE-001", expected_status=404)

    def test_core_beef_short_then_corrected_matched_and_old_retry_not_revert(self):
        initial_order = self.create_order(make_order("RW-CORE-001"))
        first_payload = make_reweigh_payload(
            "EV-001",
            received="9.5",
            received_unit="公斤",
            weighed_at="2026-12-26T23:40:00+08:00",
            expected_version=0,
        )
        before = datetime.now(timezone.utc)
        first_response, first = self.submit_reweigh("RW-CORE-001", first_payload)
        after = datetime.now(timezone.utc)
        self.assertEqual(first_response.status_code, 200)
        self.assertEqual(first["line_no"], 1)
        self.assertEqual(first["event_id"], "EV-001")
        self.assertEqual(first["version"], 1)
        self.assertEqual(first["expected_version"], 0)
        self.assertEqual(first["received"], "9.5")
        self.assertEqual(first["received_unit"], "公斤")
        self.assertEqual(first["received_in_purchase_unit"], "19")
        self.assertEqual(first["difference"], "-1")
        self.assertEqual(first["difference_unit"], "斤")
        self.assertEqual(first["status"], "short")
        self.assertEqual(first["status_label"], "短收")
        self.assertIsNone(first["difference_reason"])
        self.assertIsNone(first["reason"])
        self.assertEqual(first["operator"], "张三")
        self.assertEqual(first["weighed_at"], "2026-12-26T15:40:00+00:00")
        received_at = datetime.fromisoformat(first["server_received_at"])
        self.assertIsNotNone(received_at.tzinfo)
        self.assertEqual(received_at.utcoffset(), timezone.utc.utcoffset(None))
        self.assertGreaterEqual(received_at, before)
        self.assertLessEqual(received_at, after)
        record = first["record"]
        self.assertEqual(record, {k: v for k, v in first.items() if k != "record"})

        _, get1 = self.get_reweighs("RW-CORE-001")
        line = get1["items"][0]
        self.assertEqual(get1["order_no"], "RW-CORE-001")
        self.assertEqual(line["line_no"], 1)
        self.assertEqual(line["name"], "牛肉")
        self.assertEqual(line["qty"], "20")
        self.assertEqual(line["unit"], "斤")
        self.assertIsNone(line["original_received"])
        self.assertIsNone(line["original_received_unit"])
        self.assertEqual(line["original_status"], "not_reweighed")
        self.assertEqual(line["current_version"], 1)
        self.assertEqual(line["current_received"], "9.5")
        self.assertEqual(line["current_received_unit"], "公斤")
        self.assertEqual(line["received_in_purchase_unit"], "19")
        self.assertEqual(line["difference"], "-1")
        self.assertEqual(line["difference_unit"], "斤")
        self.assertEqual(line["status"], "short")
        self.assertEqual(line["status_label"], "短收")
        self.assertEqual([row["version"] for row in line["history"]], [1])
        self.assertEqual(line["history"][0], record)

        # 原单与付款未被复称改写（既有字段逐字段严格比较；R2 附加视图字段另行验证）。
        self.assertEqual(
            legacy_order_fields(self.client.get("/api/v1/orders/RW-CORE-001").json()),
            legacy_order_fields(initial_order),
        )
        self.assertEqual(
            self.raw_order_header("RW-CORE-001"),
            {
                "paid": "560.00",
                "refund": "0.00",
                "reimbursed": "0.00",
                "purchaser": "张三",
            },
        )
        self.assertEqual(
            self.raw_order_item("RW-CORE-001", 1),
            {
                "name": "牛肉",
                "qty": "20",
                "unit": "斤",
                "price": "28",
                "received": None,
                "received_unit": None,
            },
        )

        second_payload = make_reweigh_payload(
            "EV-002",
            received="10",
            received_unit="公斤",
            weighed_at="2026-12-26T23:50:00+08:00",
            expected_version=1,
            reason="复称更正为 10 公斤",
        )
        _, second = self.submit_reweigh("RW-CORE-001", second_payload)
        self.assertEqual(second["version"], 2)
        self.assertEqual(second["expected_version"], 1)
        self.assertEqual(second["received_in_purchase_unit"], "20")
        self.assertEqual(second["difference"], "0")
        self.assertEqual(second["difference_unit"], "斤")
        self.assertEqual(second["status"], "matched")
        self.assertEqual(second["status_label"], "数量一致")
        self.assertEqual(second["reason"], "复称更正为 10 公斤")
        self.assertEqual(second["operator"], "张三")
        self.assertEqual(second["weighed_at"], "2026-12-26T15:50:00+00:00")
        self.assertNotEqual(second["server_received_at"], first["server_received_at"])

        _, get2 = self.get_reweighs("RW-CORE-001")
        line2 = get2["items"][0]
        self.assertEqual(line2["current_version"], 2)
        self.assertEqual(line2["current_received"], "10")
        self.assertEqual(line2["current_received_unit"], "公斤")
        self.assertEqual(line2["received_in_purchase_unit"], "20")
        self.assertEqual(line2["difference"], "0")
        self.assertEqual(line2["status"], "matched")
        self.assertEqual(line2["status_label"], "数量一致")
        self.assertIsNone(line2["original_received"])
        self.assertEqual(line2["original_status"], "not_reweighed")
        self.assertEqual(
            [row["version"] for row in line2["history"]], [1, 2]
        )
        self.assertIsNone(line2["history"][0]["reason"])
        self.assertEqual(line2["history"][1]["reason"], "复称更正为 10 公斤")
        self.assertEqual(line2["history"][0], record)
        history_snapshot = copy.deepcopy(line2["history"])

        # 旧记录重传必须返回首次响应，不能使当前结果退回版本 1。
        _, retried = self.submit_reweigh("RW-CORE-001", first_payload)
        self.assertEqual(retried, first)
        self.assertEqual(retried["server_received_at"], first["server_received_at"])
        self.assertEqual(retried["version"], 1)
        self.assertEqual(self.event_count("RW-CORE-001"), 2)

        equivalent_retry = copy.deepcopy(first_payload)
        equivalent_retry["received"] = "9.50"
        equivalent_retry["weighed_at"] = "2026-12-26T15:40:00Z"
        _, equivalent = self.submit_reweigh("RW-CORE-001", equivalent_retry)
        self.assertEqual(equivalent, first)

        _, get3 = self.get_reweighs("RW-CORE-001")
        self.assertEqual(get3["items"][0]["current_version"], 2)
        self.assertEqual(get3["items"][0]["status"], "matched")
        self.assertEqual(get3["items"][0]["history"], history_snapshot)
        self.assertEqual(self.event_count("RW-CORE-001"), 2)

        # 原单及原付款在两次复称与重传后仍完全不变。
        self.assertEqual(
            legacy_order_fields(self.client.get("/api/v1/orders/RW-CORE-001").json()),
            legacy_order_fields(initial_order),
        )
        self.assertEqual(self.raw_order_header("RW-CORE-001")["paid"], "560.00")
        self.assertEqual(self.raw_order_item("RW-CORE-001", 1)["received"], None)

    def test_same_name_multiple_lines_reweighed_independently_and_zero_valid(self):
        initial_order = self.create_order(make_multi_item_order("RW-MULTI-001"))
        _, before = self.get_reweighs("RW-MULTI-001")
        self.assertEqual([line["line_no"] for line in before["items"]], [1, 2, 3])
        self.assertTrue(all(line["current_version"] == 0 for line in before["items"]))
        self.assertTrue(
            all(line["status"] == "not_reweighed" for line in before["items"])
        )
        self.assertTrue(
            all(line["current_received"] is None for line in before["items"])
        )
        self.assertTrue(all(line["history"] == [] for line in before["items"]))

        # 第 2 行也是牛肉，但独立按行号复称；4 公斤 = 8 斤，采购 10 斤 -> -2 斤。
        _, line2_resp = self.submit_reweigh(
            "RW-MULTI-001",
            make_reweigh_payload(
                "EV-L2",
                line_no=2,
                received="4",
                received_unit="公斤",
                weighed_at="2026-12-26T23:41:00+08:00",
                expected_version=0,
            ),
        )
        self.assertEqual(line2_resp["line_no"], 2)
        self.assertEqual(line2_resp["version"], 1)
        self.assertEqual(line2_resp["difference"], "-2")
        self.assertEqual(line2_resp["status"], "short")

        # 第 1 行显式零实收有效，不是未复称。
        _, line1_zero = self.submit_reweigh(
            "RW-MULTI-001",
            make_reweigh_payload(
                "EV-L1-ZERO",
                line_no=1,
                received="0",
                received_unit="斤",
                weighed_at="2026-12-26T23:42:00+08:00",
                expected_version=0,
            ),
        )
        self.assertEqual(line1_zero["received"], "0")
        self.assertEqual(line1_zero["received_in_purchase_unit"], "0")
        self.assertEqual(line1_zero["difference"], "-20")
        self.assertEqual(line1_zero["status"], "short")

        # 第 3 行采购 3 斤，复称 3 斤 -> 相符。
        _, line3_match = self.submit_reweigh(
            "RW-MULTI-001",
            make_reweigh_payload(
                "EV-L3",
                line_no=3,
                received="3",
                received_unit="斤",
                weighed_at="2026-12-26T23:43:00+08:00",
                expected_version=0,
            ),
        )
        self.assertEqual(line3_match["version"], 1)
        self.assertEqual(line3_match["difference"], "0")
        self.assertEqual(line3_match["status"], "matched")

        _, after = self.get_reweighs("RW-MULTI-001")
        lines = {line["line_no"]: line for line in after["items"]}
        self.assertEqual(lines[1]["current_version"], 1)
        self.assertEqual(lines[1]["current_received"], "0")
        self.assertEqual(lines[1]["status"], "short")
        self.assertEqual([row["event_id"] for row in lines[1]["history"]], ["EV-L1-ZERO"])

        self.assertEqual(lines[2]["current_version"], 1)
        self.assertEqual(lines[2]["current_received"], "4")
        self.assertEqual(lines[2]["current_received_unit"], "公斤")
        self.assertEqual(lines[2]["difference"], "-2")
        self.assertEqual(lines[2]["status"], "short")
        self.assertEqual([row["event_id"] for row in lines[2]["history"]], ["EV-L2"])

        self.assertEqual(lines[3]["current_version"], 1)
        self.assertEqual(lines[3]["current_received"], "3")
        self.assertEqual(lines[3]["difference"], "0")
        self.assertEqual(lines[3]["status"], "matched")
        self.assertEqual([row["event_id"] for row in lines[3]["history"]], ["EV-L3"])
        self.assertEqual(self.event_count("RW-MULTI-001"), 3)
        self.assertEqual(
            legacy_order_fields(self.client.get("/api/v1/orders/RW-MULTI-001").json()),
            legacy_order_fields(initial_order),
        )

    def test_not_reweighed_vs_explicit_zero_in_original_and_after_event(self):
        order = make_order("RW-ZERO-001")
        order["items"] = [
            {"name": "青菜", "qty": "3", "unit": "斤", "price": "4"},
            {
                "name": "青菜",
                "qty": "3",
                "unit": "斤",
                "price": "4",
                "received": "0",
                "received_unit": "斤",
            },
        ]
        initial_order = self.create_order(order)

        _, initial_reweigh = self.get_reweighs("RW-ZERO-001")
        line1, line2 = initial_reweigh["items"]
        self.assertIsNone(line1["original_received"])
        self.assertIsNone(line1["current_received"])
        self.assertEqual(line1["current_version"], 0)
        self.assertEqual(line1["status"], "not_reweighed")
        self.assertIsNone(line1["difference"])
        self.assertEqual(line1["difference_reason"], "未复称")

        self.assertEqual(line2["original_received"], "0")
        self.assertEqual(line2["original_received_unit"], "斤")
        self.assertEqual(line2["current_received"], "0")
        self.assertEqual(line2["current_received_unit"], "斤")
        self.assertEqual(line2["current_version"], 0)
        self.assertEqual(line2["difference"], "-3")
        self.assertEqual(line2["status"], "short")
        self.assertIsNone(line2["difference_reason"])

        # 第 2 行原单已有实收（显式零），首次追加按更正处理，缺原因 422。
        self.submit_reweigh(
            "RW-ZERO-001",
            make_reweigh_payload(
                "EV-L2-NO-REASON",
                line_no=2,
                received="0",
                received_unit="斤",
                weighed_at="2026-12-26T23:41:00+08:00",
                expected_version=0,
            ),
            expected_status=422,
        )
        self.assertEqual(self.event_count("RW-ZERO-001"), 0)

        # 第 1 行原未称，首次显式零复称无需更正原因。
        _, zero_event = self.submit_reweigh(
            "RW-ZERO-001",
            make_reweigh_payload(
                "EV-L1-ZERO",
                line_no=1,
                received="0.0",
                received_unit="斤",
                weighed_at="2026-12-26T23:42:00+08:00",
                expected_version=0,
            ),
        )
        self.assertEqual(zero_event["received"], "0")
        self.assertEqual(zero_event["version"], 1)
        self.assertEqual(zero_event["status"], "short")
        self.assertEqual(zero_event["difference"], "-3")

        _, after = self.get_reweighs("RW-ZERO-001")
        current_line1 = after["items"][0]
        self.assertEqual(current_line1["current_version"], 1)
        self.assertEqual(current_line1["current_received"], "0")
        self.assertEqual(current_line1["status"], "short")
        self.assertNotEqual(current_line1["status"], "not_reweighed")
        self.assertEqual(after["items"][1]["current_version"], 0)
        self.assertEqual(after["items"][1]["current_received"], "0")
        self.assertEqual(
            legacy_order_fields(self.client.get("/api/v1/orders/RW-ZERO-001").json()),
            legacy_order_fields(initial_order),
        )

    def test_incomparable_original_is_readable_and_can_be_corrected(self):
        no = "RW-ORIG-UNITS"
        order = make_order(no)
        order["items"][0].update(received="1", received_unit="袋")
        original = self.create_order(order)
        _, before = self.get_reweighs(no)
        line = before["items"][0]
        self.assertEqual(line["original_status"], "incomparable_unit")
        self.assertEqual(line["status"], "incomparable_unit")
        self.assertIsNone(line["difference"])
        self.assertEqual(line["history"], [])

        correction = make_reweigh_payload(received="10", reason="复称净重")
        self.submit_reweigh(no, {**correction, "received_unit": "袋"}, expected_status=422)
        self.assertEqual(self.event_count(no), 0)
        self.submit_reweigh(no, correction)
        _, after = self.get_reweighs(no)
        current = after["items"][0]
        self.assertEqual(current["original_received"], "1")
        self.assertEqual(current["original_received_unit"], "袋")
        self.assertEqual(current["original_status"], "incomparable_unit")
        self.assertIsNone(current["original_difference"])
        self.assertEqual(current["status"], "matched")
        self.assertEqual(current["difference"], "0")
        self.assertEqual(len(current["history"]), 1)
        self.assertEqual(current["history"][0]["reason"], "复称净重")
        self.assertEqual(
            legacy_order_fields(self.client.get(f"/api/v1/orders/{no}").json()),
            legacy_order_fields(original),
        )

    def test_original_order_with_received_first_append_requires_reason_and_preserves_original(self):
        order = make_order(
            "RW-ORIGINAL-RECEIVED-001",
            paid="560",
            refund="28",
            reimbursed="500",
        )
        order["items"] = [
            {
                "name": "牛肉",
                "qty": "20",
                "unit": "斤",
                "price": "28",
                "received": "9.5",
                "received_unit": "公斤",
            }
        ]
        initial_order = self.create_order(order)

        _, before = self.get_reweighs("RW-ORIGINAL-RECEIVED-001")
        line = before["items"][0]
        self.assertEqual(line["current_version"], 0)
        self.assertEqual(line["original_received"], "9.5")
        self.assertEqual(line["original_received_unit"], "公斤")
        self.assertEqual(line["original_status"], "short")
        self.assertEqual(line["original_difference"], "-1")
        self.assertEqual(line["current_received"], "9.5")
        self.assertEqual(line["current_received_unit"], "公斤")
        self.assertEqual(line["difference"], "-1")
        self.assertEqual(line["status"], "short")
        self.assertEqual(line["history"], [])

        no_reason = make_reweigh_payload(
            "EV-ORIG-CORR-1",
            received="10",
            received_unit="公斤",
            weighed_at="2026-12-26T23:45:00+08:00",
            expected_version=0,
        )
        self.submit_reweigh(
            "RW-ORIGINAL-RECEIVED-001", no_reason, expected_status=422
        )
        self.submit_reweigh(
            "RW-ORIGINAL-RECEIVED-001",
            {**no_reason, "reason": "   "},
            expected_status=422,
        )
        self.assertEqual(self.event_count("RW-ORIGINAL-RECEIVED-001"), 0)
        self.assertEqual(
            legacy_order_fields(
                self.client.get("/api/v1/orders/RW-ORIGINAL-RECEIVED-001").json()
            ),
            legacy_order_fields(initial_order),
        )

        corrected = make_reweigh_payload(
            "EV-ORIG-CORR-1",
            received="10",
            received_unit="公斤",
            weighed_at="2026-12-26T23:45:00+08:00",
            expected_version=0,
            reason="原单实收更正为 10 公斤",
        )
        _, result = self.submit_reweigh("RW-ORIGINAL-RECEIVED-001", corrected)
        self.assertEqual(result["version"], 1)
        self.assertEqual(result["expected_version"], 0)
        self.assertEqual(result["received"], "10")
        self.assertEqual(result["difference"], "0")
        self.assertEqual(result["status"], "matched")
        self.assertEqual(result["reason"], "原单实收更正为 10 公斤")

        _, after = self.get_reweighs("RW-ORIGINAL-RECEIVED-001")
        current = after["items"][0]
        self.assertEqual(current["current_version"], 1)
        self.assertEqual(current["current_received"], "10")
        self.assertEqual(current["current_received_unit"], "公斤")
        self.assertEqual(current["difference"], "0")
        self.assertEqual(current["status"], "matched")
        self.assertEqual(current["original_received"], "9.5")
        self.assertEqual(current["original_received_unit"], "公斤")
        self.assertEqual(current["original_status"], "short")
        self.assertEqual(current["original_difference"], "-1")
        self.assertEqual(len(current["history"]), 1)
        self.assertEqual(current["history"][0]["reason"], "原单实收更正为 10 公斤")

        # 原单仍返回原单，原单明细、付款金额不变。
        self.assertEqual(
            legacy_order_fields(
                self.client.get("/api/v1/orders/RW-ORIGINAL-RECEIVED-001").json()
            ),
            legacy_order_fields(initial_order),
        )
        self.assertEqual(
            self.raw_order_item("RW-ORIGINAL-RECEIVED-001", 1),
            {
                "name": "牛肉",
                "qty": "20",
                "unit": "斤",
                "price": "28",
                "received": "9.5",
                "received_unit": "公斤",
            },
        )
        self.assertEqual(
            self.raw_order_header("RW-ORIGINAL-RECEIVED-001"),
            {
                "paid": "560.00",
                "refund": "28.00",
                "reimbursed": "500.00",
                "purchaser": "张三",
            },
        )


class ReweighValidationAndConflictTests(ReweighApiTestBase):
    def test_correction_requires_non_empty_reason(self):
        self.create_order(make_order("RW-REASON-001"))
        first = make_reweigh_payload(
            "EV-1",
            received="9.5",
            received_unit="公斤",
            weighed_at="2026-12-26T23:40:00+08:00",
            expected_version=0,
        )
        self.submit_reweigh("RW-REASON-001", first)
        _, before = self.get_reweighs("RW-REASON-001")
        snapshot = copy.deepcopy(before)

        missing_reason_cases = [
            make_reweigh_payload(
                "EV-2",
                received="10",
                received_unit="公斤",
                weighed_at="2026-12-26T23:50:00+08:00",
                expected_version=1,
            ),
            {**make_reweigh_payload(
                "EV-2",
                received="10",
                received_unit="公斤",
                weighed_at="2026-12-26T23:50:00+08:00",
                expected_version=1,
            ), "reason": None},
            make_reweigh_payload(
                "EV-2",
                received="10",
                received_unit="公斤",
                weighed_at="2026-12-26T23:50:00+08:00",
                expected_version=1,
                reason="",
                include_reason=True,
            ),
            make_reweigh_payload(
                "EV-2",
                received="10",
                received_unit="公斤",
                weighed_at="2026-12-26T23:50:00+08:00",
                expected_version=1,
                reason="   ",
                include_reason=True,
            ),
        ]
        for payload in missing_reason_cases:
            with self.subTest(payload=payload):
                self.submit_reweigh("RW-REASON-001", payload, expected_status=422)
                self.assertEqual(self.event_count("RW-REASON-001"), 1)
                self.assertEqual(
                    self.get_reweighs("RW-REASON-001")[1], snapshot
                )

        # 非字符串 reason 也拒绝。
        self.submit_reweigh(
            "RW-REASON-001",
            {
                **make_reweigh_payload(
                    "EV-2",
                    received="10",
                    received_unit="公斤",
                    weighed_at="2026-12-26T23:50:00+08:00",
                    expected_version=1,
                ),
                "reason": 123,
            },
            expected_status=422,
        )

        corrected = make_reweigh_payload(
            "EV-2",
            received="10",
            received_unit="公斤",
            weighed_at="2026-12-26T23:50:00+08:00",
            expected_version=1,
            reason="  复核更正  ",
        )
        _, result = self.submit_reweigh("RW-REASON-001", corrected)
        self.assertEqual(result["version"], 2)
        self.assertEqual(result["reason"], "复核更正")

    def test_unit_conversion_and_incomparable_or_invalid_units_rejected(self):
        order = make_order("RW-UNIT-001")
        order["items"] = [
            {"name": "牛肉", "qty": "20", "unit": "斤", "price": "28"},
            {"name": "白糖", "qty": "2", "unit": "袋", "price": "10"},
        ]
        initial_order = self.create_order(order)

        # 克与斤自动换算：9500 克 = 19 斤，差 -1 斤。
        _, grams = self.submit_reweigh(
            "RW-UNIT-001",
            make_reweigh_payload(
                "EV-GRAMS",
                line_no=1,
                received="9500",
                received_unit="克",
                weighed_at="2026-12-26T23:40:00+08:00",
                expected_version=0,
            ),
        )
        self.assertEqual(grams["received_in_purchase_unit"], "19")
        self.assertEqual(grams["difference"], "-1")
        self.assertEqual(grams["difference_unit"], "斤")
        self.assertEqual(grams["status"], "short")

        # 袋与斤不可比 -> 422，不落库。
        self.submit_reweigh(
            "RW-UNIT-001",
            make_reweigh_payload(
                "EV-BAG-BAD",
                line_no=2,
                received="1",
                received_unit="斤",
                weighed_at="2026-12-26T23:41:00+08:00",
                expected_version=0,
            ),
            expected_status=422,
        )
        # 非重量单位必须同单位：2 袋 -> 相符。
        _, bags = self.submit_reweigh(
            "RW-UNIT-001",
            make_reweigh_payload(
                "EV-BAG-OK",
                line_no=2,
                received="2",
                received_unit="袋",
                weighed_at="2026-12-26T23:42:00+08:00",
                expected_version=0,
            ),
        )
        self.assertEqual(bags["difference"], "0")
        self.assertEqual(bags["status"], "matched")
        self.assertEqual(self.event_count("RW-UNIT-001"), 2)

        for bad_unit in ("", "   ", "箱"):
            with self.subTest(bad_unit=bad_unit):
                self.submit_reweigh(
                    "RW-UNIT-001",
                    make_reweigh_payload(
                        f"EV-BAD-UNIT-{len(bad_unit)}-{bad_unit!r}",
                        line_no=2,
                        received="2",
                        received_unit=bad_unit,
                        weighed_at="2026-12-26T23:43:00+08:00",
                        expected_version=1,
                        reason="更正",
                    ),
                    expected_status=422,
                )
        self.assertEqual(self.event_count("RW-UNIT-001"), 2)
        self.assertEqual(
            legacy_order_fields(self.client.get("/api/v1/orders/RW-UNIT-001").json()),
            legacy_order_fields(initial_order),
        )

    def test_invalid_weighed_at_rejected_and_equal_purchase_time_allowed(self):
        self.create_order(make_order("RW-TIME-001"))
        invalid_times = [
            "",
            "   ",
            "not-a-time",
            "2026-12-26T23:40:00",
            "2026-12-27T00:10:00+07:60",
            "2026-12-26T23:29:59+08:00",  # 早于 23:30+08:00 的采购时间
            "0001-01-01T00:00:00+08:00",  # 转 UTC 越界
        ]
        for index, bad_time in enumerate(invalid_times):
            with self.subTest(weighed_at=bad_time):
                _, error = self.submit_reweigh(
                    "RW-TIME-001",
                    make_reweigh_payload(
                        f"EV-BAD-TIME-{index}",
                        received="9.5",
                        received_unit="公斤",
                        weighed_at=bad_time,
                        expected_version=0,
                    ),
                    expected_status=422,
                )
                self.assertEqual(self.event_count("RW-TIME-001"), 0)

        # 与采购时间相同的瞬间不算“早于”，允许首次复称。
        _, equal_time = self.submit_reweigh(
            "RW-TIME-001",
            make_reweigh_payload(
                "EV-EQUAL-TIME",
                received="9.5",
                received_unit="公斤",
                weighed_at="2026-12-26T23:30:00+08:00",
                expected_version=0,
            ),
        )
        self.assertEqual(equal_time["version"], 1)
        self.assertEqual(equal_time["weighed_at"], "2026-12-26T15:30:00+00:00")
        self.assertEqual(self.event_count("RW-TIME-001"), 1)

        # 时间字段为 JSON 数字也返回 422。
        bad_json_time = make_reweigh_payload(
            "EV-TIME-NUMBER", weighed_at=1700000000
        )
        self.submit_reweigh("RW-TIME-001", bad_json_time, expected_status=422)
        self.assertEqual(self.event_count("RW-TIME-001"), 1)

    def test_invalid_fields_types_and_extra_fields_rejected_without_rows(self):
        self.create_order(make_order("RW-BAD-001"))
        valid = make_reweigh_payload()

        def without(field):
            payload = copy.deepcopy(valid)
            payload.pop(field)
            return payload

        cases = []
        for field in (
            "event_id",
            "line_no",
            "received",
            "received_unit",
            "weighed_at",
            "expected_version",
        ):
            cases.append((f"missing_{field}", without(field)))

        for field in ("event_id", "received", "received_unit", "weighed_at"):
            for bad_value in ("", "   "):
                payload = copy.deepcopy(valid)
                payload[field] = bad_value
                cases.append((f"empty_{field}_{bad_value!r}", payload))

        for bad_received in (
            "-1",
            "-0.01",
            "abc",
            "1e3",
            "NaN",
            "Infinity",
            "1,000",
            0,
            9.5,
            True,
            None,
        ):
            payload = copy.deepcopy(valid)
            payload["received"] = bad_received
            cases.append((f"bad_received_{bad_received!r}", payload))

        for bad_line_no in (0, -1, 1.0, "1", True, None):
            payload = copy.deepcopy(valid)
            payload["line_no"] = bad_line_no
            cases.append((f"bad_line_no_{bad_line_no!r}", payload))

        for bad_version in (-1, 0.0, 1.0, "0", True, None):
            payload = copy.deepcopy(valid)
            payload["expected_version"] = bad_version
            cases.append((f"bad_version_{bad_version!r}", payload))

        for bad_event_id in (123, True, "E" * 129):
            payload = copy.deepcopy(valid)
            payload["event_id"] = bad_event_id
            cases.append((f"bad_event_id_{bad_event_id!r}", payload))

        for bad_reason in (123, True, "x" * 1001):
            payload = copy.deepcopy(valid)
            payload["reason"] = bad_reason
            cases.append((f"bad_reason_{bad_reason!r}", payload))

        for extra_field, extra_value in (
            ("operator", "管理员"),
            ("server_received_at", "2026-12-26T15:30:00+00:00"),
            ("version", 1),
            ("difference", "-1"),
            ("status", "short"),
            ("foo", "bar"),
        ):
            payload = copy.deepcopy(valid)
            payload[extra_field] = extra_value
            cases.append((f"extra_{extra_field}", payload))

        for label, payload in cases:
            with self.subTest(case=label):
                self.submit_reweigh("RW-BAD-001", payload, expected_status=422)
                self.assertEqual(self.event_count("RW-BAD-001"), 0)

        self.submit_reweigh(
            "RW-BAD-001",
            make_reweigh_payload(received="0"),
            expected_status=200,
        )
        self.assertEqual(self.event_count("RW-BAD-001"), 1)

    def test_order_not_found_line_not_found_and_order_no_validation(self):
        self.submit_reweigh(
            "NOPE-001", make_reweigh_payload(), expected_status=404
        )
        self.get_reweighs("NOPE-001", expected_status=404)
        self.assertEqual(self.event_count("NOPE-001"), 0)

        self.create_order(make_order("RW-NOTFOUND-001"))
        for line_no in (2, 999):
            with self.subTest(line_no=line_no):
                self.submit_reweigh(
                    "RW-NOTFOUND-001",
                    make_reweigh_payload(line_no=line_no),
                    expected_status=404,
                )
        self.assertEqual(self.event_count("RW-NOTFOUND-001"), 0)

        bad_order_nos = ["bad.order", "has space", "中文单号", "A" * 129]
        for bad_order_no in bad_order_nos:
            with self.subTest(order_no=bad_order_no):
                post_response = self.client.post(
                    f"/api/v1/orders/{bad_order_no}/reweighs",
                    json=make_reweigh_payload(),
                )
                self.assertEqual(post_response.status_code, 422, post_response.text)
                self.assertIsInstance(
                    post_response.json().get("detail"), str
                )
                get_response = self.client.get(
                    f"/api/v1/orders/{bad_order_no}/reweighs"
                )
                self.assertEqual(get_response.status_code, 422, get_response.text)
                self.assertIsInstance(get_response.json().get("detail"), str)

        long_valid = "A" * 128
        self.create_order(make_order(long_valid))
        _, initial = self.get_reweighs(long_valid)
        self.assertEqual(len(initial["items"]), 1)
        _, event = self.submit_reweigh(
            long_valid, make_reweigh_payload(event_id="E-LONG")
        )
        self.assertEqual(event["version"], 1)
        self.assertEqual(event["order_no"], long_valid)

    def test_event_id_retry_different_content_conflict_per_order_and_version_conflicts(self):
        self.create_order(make_multi_item_order("RW-RETRY-001"))
        self.create_order(make_order("RW-RETRY-002"))
        first_payload = make_reweigh_payload(
            "EV-1",
            line_no=1,
            received="9.5",
            received_unit="公斤",
            weighed_at="2026-12-26T23:40:00+08:00",
            expected_version=0,
        )
        _, first = self.submit_reweigh("RW-RETRY-001", first_payload)
        _, equivalent = self.submit_reweigh(
            "RW-RETRY-001",
            {
                **first_payload,
                "received": "9.500",
                "weighed_at": "2026-12-26T15:40:00Z",
            },
        )
        self.assertEqual(equivalent, first)
        self.assertEqual(self.event_count("RW-RETRY-001"), 1)

        conflict_payloads = [
            {**first_payload, "received": "9.6"},
            {**first_payload, "received_unit": "斤"},
            {**first_payload, "line_no": 2},
            {**first_payload, "weighed_at": "2026-12-26T23:41:00+08:00"},
            {**first_payload, "expected_version": 1},
            {**first_payload, "reason": "补写原因"},
        ]
        for payload in conflict_payloads:
            with self.subTest(payload=payload):
                self.submit_reweigh(
                    "RW-RETRY-001", payload, expected_status=409
                )
                self.assertEqual(self.event_count("RW-RETRY-001"), 1)
        _, after_conflicts = self.get_reweighs("RW-RETRY-001")
        self.assertEqual(after_conflicts["items"][0]["current_version"], 1)
        self.assertEqual(after_conflicts["items"][0]["current_received"], "9.5")
        self.assertEqual(len(after_conflicts["items"][0]["history"]), 1)

        # 同一订单内不同 event_id，版本落后/超前都返回 409 且不落库。
        stale = make_reweigh_payload(
            "EV-STALE",
            received="10",
            received_unit="公斤",
            weighed_at="2026-12-26T23:50:00+08:00",
            expected_version=0,
            reason="版本落后",
        )
        ahead = make_reweigh_payload(
            "EV-AHEAD",
            received="10",
            received_unit="公斤",
            weighed_at="2026-12-26T23:50:00+08:00",
            expected_version=2,
            reason="版本超前",
        )
        self.submit_reweigh("RW-RETRY-001", stale, expected_status=409)
        self.submit_reweigh("RW-RETRY-001", ahead, expected_status=409)
        self.assertEqual(self.event_count("RW-RETRY-001"), 1)

        # event_id 只在同一订单内唯一：另一张单可以复用相同编号。
        _, other_order_event = self.submit_reweigh(
            "RW-RETRY-002", first_payload
        )
        self.assertEqual(other_order_event["version"], 1)
        self.assertEqual(self.event_count("RW-RETRY-002"), 1)
        self.assertEqual(self.event_count("RW-RETRY-001"), 1)

        # 冲突和失败提交后，原单及原记录不变。
        self.assertEqual(self.raw_event_rows("RW-RETRY-001")[0]["event_id"], "EV-1")
        self.assertEqual(self.raw_event_rows("RW-RETRY-001")[0]["version"], 1)


class ReweighConcurrencyLifecycleAndErrorTests(ReweighApiTestBase):
    def test_two_concurrent_same_version_submissions_only_one_succeeds(self):
        with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
            db_path = Path(tmp) / "concurrent.db"
            db_url = f"sqlite+pysqlite:///{db_path.as_posix()}"
            store = stack.enter_context(PurchaseStore(db_url))
            store.create_tables()
            reweigh_store = PurchaseReweighStore(store)
            reweigh_store.create_tables()

            for round_no in range(3):
                order_no = f"CONC-001-{round_no}"
                store.submit_order(make_order(order_no))
                barrier = threading.Barrier(2)
                payloads = [
                    make_reweigh_payload(
                        f"EV-{round_no}-A",
                        received="9.5",
                        received_unit="公斤",
                        weighed_at="2026-12-26T23:40:00+08:00",
                        expected_version=0,
                    ),
                    make_reweigh_payload(
                        f"EV-{round_no}-B",
                        received="10",
                        received_unit="公斤",
                        weighed_at="2026-12-26T23:41:00+08:00",
                        expected_version=0,
                    ),
                ]

                def worker(payload):
                    barrier.wait(timeout=5)
                    try:
                        result = reweigh_store.submit_reweigh(order_no, payload)
                        return ("ok", result)
                    except ReweighConflictError as exc:
                        return ("conflict", str(exc))
                    except Exception as exc:  # pragma: no cover - 失败时便于诊断
                        return ("error", type(exc).__name__, str(exc))

                with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                    results = list(pool.map(worker, payloads))
                statuses = sorted(item[0] for item in results)
                self.assertEqual(
                    statuses, ["conflict", "ok"], f"round={round_no} results={results}"
                )
                conflict_message = next(
                    item[1] for item in results if item[0] == "conflict"
                )
                self.assertIsInstance(conflict_message, str)
                self.assertTrue(conflict_message)

                with closing(sqlite3.connect(db_path)) as conn:
                    rows = conn.execute(
                        "SELECT event_id, line_no, version, received "
                        "FROM purchase_reweigh_events WHERE order_no = ?",
                        (order_no,),
                    ).fetchall()
                self.assertEqual(len(rows), 1)
                self.assertEqual(rows[0][1], 1)
                self.assertEqual(rows[0][2], 1)
                winner = next(item[1] for item in results if item[0] == "ok")
                self.assertEqual(rows[0][0], winner["event_id"])
                self.assertEqual(rows[0][3], winner["received"])
                current = reweigh_store.get_reweighs(order_no)["items"][0]
                self.assertEqual(current["current_version"], 1)
                self.assertEqual(current["history"][0]["event_id"], rows[0][0])

    def test_two_concurrent_same_event_same_content_both_return_first_response(self):
        with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
            db_path = Path(tmp) / "concurrent_same.db"
            db_url = f"sqlite+pysqlite:///{db_path.as_posix()}"
            store = stack.enter_context(PurchaseStore(db_url))
            store.create_tables()
            reweigh_store = PurchaseReweighStore(store)
            reweigh_store.create_tables()
            payload = make_reweigh_payload(
                "EV-SAME",
                received="9.5",
                received_unit="公斤",
                weighed_at="2026-12-26T23:40:00+08:00",
                expected_version=0,
            )
            for round_no in range(3):
                order_no = f"CONC-SAME-{round_no}"
                store.submit_order(make_order(order_no))
                barrier = threading.Barrier(2)

                def worker():
                    barrier.wait(timeout=5)
                    try:
                        return ("ok", reweigh_store.submit_reweigh(order_no, payload))
                    except Exception as exc:  # pragma: no cover
                        return ("error", type(exc).__name__, str(exc))

                with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                    results = list(pool.map(lambda _: worker(), range(2)))
                self.assertEqual(
                    [item[0] for item in results],
                    ["ok", "ok"],
                    f"round={round_no} results={results}",
                )
                self.assertEqual(results[0][1], results[1][1])
                self.assertEqual(results[0][1]["version"], 1)
                with closing(sqlite3.connect(db_path)) as conn:
                    count = conn.execute(
                        "SELECT COUNT(*) FROM purchase_reweigh_events "
                        "WHERE order_no = ?",
                        (order_no,),
                    ).fetchone()[0]
                self.assertEqual(count, 1)

    def test_close_and_reopen_app_preserves_history_retry_and_original_order(self):
        initial_order = self.create_order(make_order("RW-REOPEN-001"))
        payload1 = make_reweigh_payload(
            "EV-1",
            received="9.5",
            received_unit="公斤",
            weighed_at="2026-12-26T23:40:00+08:00",
            expected_version=0,
        )
        _, first = self.submit_reweigh("RW-REOPEN-001", payload1)
        _, before = self.get_reweighs("RW-REOPEN-001")

        self.close_client()
        self.reopen_client()
        _, after_reopen = self.get_reweighs("RW-REOPEN-001")
        self.assertEqual(after_reopen, before)
        self.assertEqual(after_reopen["items"][0]["current_version"], 1)
        self.assertEqual(after_reopen["items"][0]["history"][0], first["record"])

        # 重开应用后重传旧事件，仍返回首次响应和原接收时间。
        _, retried = self.submit_reweigh("RW-REOPEN-001", payload1)
        self.assertEqual(retried, first)
        self.assertEqual(self.event_count("RW-REOPEN-001"), 1)

        payload2 = make_reweigh_payload(
            "EV-2",
            received="10",
            received_unit="公斤",
            weighed_at="2026-12-26T23:50:00+08:00",
            expected_version=1,
            reason="重开后更正",
        )
        _, second = self.submit_reweigh("RW-REOPEN-001", payload2)
        self.assertEqual(second["version"], 2)
        self.assertEqual(second["status"], "matched")

        self.close_client()
        self.reopen_client()
        _, after_second_reopen = self.get_reweighs("RW-REOPEN-001")
        line = after_second_reopen["items"][0]
        self.assertEqual(line["current_version"], 2)
        self.assertEqual(line["current_received"], "10")
        self.assertEqual(line["status"], "matched")
        self.assertEqual([row["version"] for row in line["history"]], [1, 2])
        self.assertEqual(
            [row["reason"] for row in line["history"]],
            [None, "重开后更正"],
        )
        self.assertEqual(
            legacy_order_fields(
                self.client.get("/api/v1/orders/RW-REOPEN-001").json()
            ),
            legacy_order_fields(initial_order),
        )
        self.assertEqual(self.event_count("RW-REOPEN-001"), 2)

    def test_existing_002_database_gets_reweigh_table_and_keeps_existing_order(self):
        with tempfile.TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "legacy_002.db"
            db_url = f"sqlite+pysqlite:///{db_path.as_posix()}"
            store = PurchaseStore(db_url)
            store.create_tables()
            created_order = store.submit_order(make_order("RW-LEGACY-001"))
            self.assertEqual(
                set(inspect(store.engine).get_table_names()),
                {"purchase_order_items", "purchase_orders"},
            )
            store.close()

            app = create_test_app(db_url)
            with TestClient(app) as client:
                self.assertEqual(
                    legacy_order_fields(
                        client.get("/api/v1/orders/RW-LEGACY-001").json()
                    ),
                    created_order,
                )
                self.assertEqual(
                    set(inspect(app.state.store.engine).get_table_names()),
                    {
                        "purchase_orders",
                        "purchase_order_items",
                        "purchase_reweigh_events",
                        "order_review_events",
                        "finance_entries",
                        "resolution_cases",
                        "weekly_closings",
                        "admin_review_notes",
                        "admin_note_photos",
                        "admin_export_jobs",
                    },
                )
                response = client.post(
                    "/api/v1/orders/RW-LEGACY-001/reweighs",
                    json=make_reweigh_payload(
                        "EV-LEGACY",
                        received="9.5",
                        received_unit="公斤",
                        weighed_at="2026-12-26T23:40:00+08:00",
                        expected_version=0,
                    ),
                )
                self.assertEqual(response.status_code, 200, response.text)
                self.assertEqual(response.json()["status"], "short")
                self.assertEqual(
                    legacy_order_fields(
                        client.get("/api/v1/orders/RW-LEGACY-001").json()
                    ),
                    created_order,
                )

    def test_errors_leave_no_partial_rows_and_internal_500_does_not_leak(self):
        self.create_order(make_order("RW-ERR-001"))
        invalid_cases = [
            (
                make_reweigh_payload(
                    "EV-UNIT",
                    received="9.5",
                    received_unit="袋",
                    weighed_at="2026-12-26T23:40:00+08:00",
                    expected_version=0,
                ),
                422,
            ),
            (
                make_reweigh_payload(
                    "EV-TIME",
                    weighed_at="2026-12-26T23:20:00+08:00",
                ),
                422,
            ),
            (
                {**make_reweigh_payload("EV-EXTRA"), "operator": "管理员"},
                422,
            ),
            (
                make_reweigh_payload("EV-LINE", line_no=99),
                404,
            ),
        ]
        for payload, expected_status in invalid_cases:
            with self.subTest(event_id=payload["event_id"]):
                self.submit_reweigh(
                    "RW-ERR-001", payload, expected_status=expected_status
                )
                self.assertEqual(self.event_count("RW-ERR-001"), 0)
        self.submit_reweigh(
            "NOPE-ERR-001", make_reweigh_payload(), expected_status=404
        )
        self.assertEqual(self.event_count("NOPE-ERR-001"), 0)

        secret = (
            "sqlite:///C:/secret.db SELECT * FROM purchase_reweigh_events "
            "password=topsecret Traceback"
        )
        for method_name, call in (
            (
                "submit_reweigh",
                lambda: self.client.post(
                    "/api/v1/orders/RW-ERR-001/reweighs",
                    json=make_reweigh_payload("EV-500"),
                ),
            ),
            (
                "get_reweighs",
                lambda: self.client.get(
                    "/api/v1/orders/RW-ERR-001/reweighs"
                ),
            ),
        ):
            with self.subTest(method=method_name):
                with patch.object(
                    PurchaseReweighStore,
                    method_name,
                    side_effect=RuntimeError(secret),
                ):
                    response = call()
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
                self.assertEqual(self.event_count("RW-ERR-001"), 0)

        # 出错后，同一单仍可正常完成首次复称。
        _, ok = self.submit_reweigh(
            "RW-ERR-001",
            make_reweigh_payload(
                "EV-OK",
                received="20",
                received_unit="斤",
                weighed_at="2026-12-26T23:40:00+08:00",
                expected_version=0,
            ),
        )
        self.assertEqual(ok["version"], 1)
        self.assertEqual(ok["status"], "matched")
        self.assertEqual(self.event_count("RW-ERR-001"), 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
