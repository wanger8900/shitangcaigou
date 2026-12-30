"""purchase_store.py 的单元测试（Python 3.12 + SQLAlchemy 2.x + 临时文件 SQLite）。

测试仅使用临时数据库和虚构数据，不访问正式数据。
运行全部测试：
    python -m unittest -v test_purchase.py test_purchase_store.py
"""

import copy
import json
import tempfile
import unittest
from datetime import date, datetime, timedelta, timezone
from pathlib import Path

from sqlalchemy import Text, event, inspect, text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from purchase_store import (
    OrderConflictError,
    PurchaseOrder,
    PurchaseStore,
    PurchaseStoreError,
    StoreValidationError,
)

BEIJING = timezone(timedelta(hours=8))


def make_simple_order(order_no, **overrides):
    """单明细虚构采购单，便于日期与幂等测试。"""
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


def make_multi_item_order(order_no="TEST-002-001", **overrides):
    """虚构牛肉多品采购单：短收、数量一致、未复称各一项。"""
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


class StoreTestBase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.db_path = Path(self._tmp.name) / "purchase_store_test.db"
        self.db_url = f"sqlite+pysqlite:///{self.db_path.as_posix()}"
        self.store = PurchaseStore(self.db_url)
        self.store.create_tables()
        self.addCleanup(self._close_store)

    def _close_store(self):
        self.store.close()

    def reopen_store(self):
        self.store.close()
        self.store = PurchaseStore(self.db_url)
        self.store.create_tables()
        return self.store

    def table_counts(self, store=None):
        target = store or self.store
        with target.engine.connect() as conn:
            headers = conn.execute(text("SELECT COUNT(*) FROM purchase_orders")).scalar_one()
            items = conn.execute(text("SELECT COUNT(*) FROM purchase_order_items")).scalar_one()
        return int(headers), int(items)

    def raw_header_amounts(self, order_no):
        with self.store.engine.connect() as conn:
            row = (
                conn.execute(
                    text(
                        "SELECT paid, refund, reimbursed FROM purchase_orders "
                        "WHERE order_no = :order_no"
                    ),
                    {"order_no": order_no},
                )
                .mappings()
                .one()
            )
        return dict(row)

    def raw_items(self, order_no):
        with self.store.engine.connect() as conn:
            rows = (
                conn.execute(
                    text(
                        "SELECT i.line_no, i.name, i.qty, i.unit, i.price, "
                        "i.received, i.received_unit "
                        "FROM purchase_order_items AS i "
                        "JOIN purchase_orders AS o ON o.id = i.purchase_order_id "
                        "WHERE o.order_no = :order_no ORDER BY i.line_no"
                    ),
                    {"order_no": order_no},
                )
                .mappings()
                .all()
            )
        return [dict(row) for row in rows]


class SchemaAndBasicStoreTests(StoreTestBase):
    def test_schema_has_separate_tables_unique_constraints_and_text_decimals(self):
        inspector = inspect(self.store.engine)
        self.assertEqual(
            set(inspector.get_table_names()),
            {"purchase_orders", "purchase_order_items"},
        )

        header_uniques = inspector.get_unique_constraints("purchase_orders")
        self.assertIn(
            ["order_no"],
            [constraint["column_names"] for constraint in header_uniques],
        )
        item_uniques = inspector.get_unique_constraints("purchase_order_items")
        self.assertIn(
            ["purchase_order_id", "line_no"],
            [constraint["column_names"] for constraint in item_uniques],
        )

        header_columns = {
            column["name"]: column
            for column in inspector.get_columns("purchase_orders")
        }
        required_header_columns = {
            "order_no",
            "purchaser",
            "source",
            "purchased_at",
            "server_received_at",
            "payment_method",
            "receipt_status",
            "paid",
            "refund",
            "reimbursed",
        }
        self.assertTrue(required_header_columns.issubset(header_columns))
        for column_name in ("paid", "refund", "reimbursed"):
            self.assertIsInstance(header_columns[column_name]["type"], Text)

        item_columns = {
            column["name"]: column
            for column in inspector.get_columns("purchase_order_items")
        }
        for column_name in (
            "purchase_order_id",
            "line_no",
            "name",
            "qty",
            "unit",
            "price",
            "received",
            "received_unit",
        ):
            self.assertIn(column_name, item_columns)
        for column_name in ("qty", "price", "received"):
            self.assertIsInstance(item_columns[column_name]["type"], Text)

        # 建表操作可重复调用。
        self.store.create_tables()

    def test_submit_get_query_round_trip_and_json_serializable(self):
        before = datetime.now(timezone.utc)
        created = self.store.submit_order(make_multi_item_order())
        after = datetime.now(timezone.utc)

        self.assertEqual(created["order_no"], "TEST-002-001")
        self.assertEqual(created["purchaser"], "张三")
        self.assertEqual(created["source"], "城西供应商")
        self.assertEqual(created["payment_method"], "个人垫付")
        self.assertEqual(created["receipt_status"], "已收票")
        self.assertEqual(created["purchased_at"], "2026-12-26T15:30:00+00:00")

        received_at = datetime.fromisoformat(created["server_received_at"])
        self.assertIsNotNone(received_at.tzinfo)
        self.assertEqual(received_at.utcoffset(), timedelta(0))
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
        self.assertEqual([item["subtotal"] for item in items], ["560.00", "150.00", "12.00"])
        self.assertEqual([item["status"] for item in items], ["short", "matched", "not_reweighed"])
        self.assertEqual([item["difference"] for item in items], ["-1", "0", None])
        self.assertEqual(items[0]["difference_unit"], "斤")
        self.assertIsNone(items[2]["received"])
        self.assertIsNone(items[2]["received_unit"])
        self.assertEqual(items[2]["difference_reason"], "未复称")

        self.assertEqual(self.store.get_order("TEST-002-001"), created)
        self.assertIsNone(self.store.get_order("不存在的单号"))
        self.assertEqual(self.store.query_orders(), [created])
        self.assertEqual(self.table_counts(), (1, 3))

        encoded = json.dumps(created, ensure_ascii=False)
        self.assertEqual(json.loads(encoded), created)

    def test_aware_datetime_object_is_accepted_and_stored_as_utc(self):
        payload = make_simple_order(
            "DATETIME-OBJECT-001",
            purchased_at=datetime(2026, 12, 27, 0, 15, 30, 123456, tzinfo=BEIJING),
        )

        created = self.store.submit_order(payload)

        self.assertEqual(
            created["purchased_at"],
            "2026-12-26T16:15:30.123456+00:00",
        )

    def test_client_supplied_server_received_at_is_ignored(self):
        payload = make_simple_order(
            "SERVER-TIME-001",
            server_received_at="2000-01-01T00:00:00+00:00",
            unknown_extra_field="应被忽略",
        )
        before = datetime.now(timezone.utc)
        created = self.store.submit_order(payload)
        after = datetime.now(timezone.utc)

        self.assertNotEqual(
            created["server_received_at"],
            "2000-01-01T00:00:00+00:00",
        )
        received_at = datetime.fromisoformat(created["server_received_at"])
        self.assertGreaterEqual(received_at, before)
        self.assertLessEqual(received_at, after)

    def test_whitespace_trimmed_and_missing_refund_reimbursed_default_to_zero(self):
        payload = {
            "order_no": "  TRIM-001  ",
            "purchaser": " 王五 ",
            "source": " 甲供应商 ",
            "purchased_at": " 2026-12-26T23:30:00+08:00 ",
            "payment_method": " 现金 ",
            "receipt_status": " 未收票 ",
            "items": [
                {
                    "name": " 土豆 ",
                    "qty": " 1.00 ",
                    "unit": " 斤 ",
                    "price": " 10.000 ",
                    "received": " 1 ",
                    "received_unit": " 斤 ",
                }
            ],
            "paid": " 10.00 ",
        }

        created = self.store.submit_order(payload)

        self.assertEqual(created["order_no"], "TRIM-001")
        self.assertEqual(created["purchaser"], "王五")
        self.assertEqual(created["source"], "甲供应商")
        self.assertEqual(created["payment_method"], "现金")
        self.assertEqual(created["receipt_status"], "未收票")
        self.assertEqual(created["refund"], "0.00")
        self.assertEqual(created["reimbursed"], "0.00")
        item = created["items"][0]
        self.assertEqual(item["name"], "土豆")
        self.assertEqual(item["qty"], "1")
        self.assertEqual(item["price"], "10")
        self.assertEqual(item["received"], "1")
        self.assertEqual(item["received_unit"], "斤")
        self.assertEqual(self.store.get_order(" TRIM-001 "), created)


class BeijingDateQueryTests(StoreTestBase):
    def _submit(self, order_no, purchased_at, source="甲供应商"):
        return self.store.submit_order(
            make_simple_order(
                order_no,
                purchased_at=purchased_at,
                source=source,
            )
        )

    def test_cross_beijing_midnight_and_inclusive_day_range(self):
        # 故意乱序写入，验证按采购时间而不是写入顺序返回。
        self._submit("D26-MID", "2026-12-26T00:30:00+08:00", source="甲供应商")
        self._submit("D27-FIRST", "2026-12-27T00:00:00+08:00", source="甲供应商")
        self._submit("D25-LAST", "2026-12-25T23:59:59+08:00", source="甲供应商")
        self._submit("D26-LAST", "2026-12-26T23:59:59.999999+08:00", source="乙供应商")
        self._submit("D26-FIRST", "2026-12-26T00:00:00+08:00", source="甲供应商")

        def order_nos(**query):
            return [order["order_no"] for order in self.store.query_orders(**query)]

        self.assertEqual(order_nos(start_date="2026-12-26", end_date="2026-12-26"),
                         ["D26-FIRST", "D26-MID", "D26-LAST"])
        self.assertEqual(order_nos(end_date="2026-12-25"), ["D25-LAST"])
        self.assertEqual(order_nos(start_date="2026-12-27"), ["D27-FIRST"])
        self.assertEqual(
            order_nos(start_date=date(2026, 12, 25), end_date=date(2026, 12, 26)),
            ["D25-LAST", "D26-FIRST", "D26-MID", "D26-LAST"],
        )
        self.assertEqual(order_nos(start_date="2026-12-24", end_date="2026-12-24"), [])
        self.assertEqual(order_nos(), ["D25-LAST", "D26-FIRST", "D26-MID", "D26-LAST", "D27-FIRST"])

        # 北京时间 26 日 00:00 对应 UTC 25 日 16:00；筛选仍须按北京时间自然日。
        self.assertEqual(
            self.store.get_order("D26-FIRST")["purchased_at"],
            "2026-12-25T16:00:00+00:00",
        )
        self.assertEqual(
            self.store.get_order("D26-LAST")["purchased_at"],
            "2026-12-26T15:59:59.999999+00:00",
        )
        self.assertEqual(
            self.store.get_order("D27-FIRST")["purchased_at"],
            "2026-12-26T16:00:00+00:00",
        )

    def test_source_filter_combinations_and_stable_sorting(self):
        # 写入顺序打乱；SRC-B 与 SRC-C 采购时间相同，用于验证按单号次排序。
        self._submit("SRC-C", "2026-12-26T02:00:00+08:00", source="甲供应商")
        self._submit("SRC-E", "2026-12-25T23:00:00+08:00", source="甲供应商")
        self._submit("SRC-A", "2026-12-26T01:00:00+08:00", source="甲供应商")
        self._submit("SRC-D", "2026-12-27T01:00:00+08:00", source="甲供应商")
        self._submit("SRC-B", "2026-12-26T02:00:00+08:00", source="乙供应商")

        def order_nos(**query):
            return [order["order_no"] for order in self.store.query_orders(**query)]

        self.assertEqual(order_nos(), ["SRC-E", "SRC-A", "SRC-B", "SRC-C", "SRC-D"])
        self.assertEqual(order_nos(source="甲供应商"), ["SRC-E", "SRC-A", "SRC-C", "SRC-D"])
        self.assertEqual(order_nos(source=" 甲供应商 "), ["SRC-E", "SRC-A", "SRC-C", "SRC-D"])
        self.assertEqual(order_nos(source="乙供应商"), ["SRC-B"])
        self.assertEqual(
            order_nos(start_date="2026-12-26", end_date="2026-12-26", source="甲供应商"),
            ["SRC-A", "SRC-C"],
        )
        self.assertEqual(
            order_nos(start_date="2026-12-26", source="甲供应商"),
            ["SRC-A", "SRC-C", "SRC-D"],
        )
        self.assertEqual(
            order_nos(end_date="2026-12-26", source="甲供应商"),
            ["SRC-E", "SRC-A", "SRC-C"],
        )
        self.assertEqual(order_nos(source="不存在"), [])

        first = self.store.query_orders(source="甲供应商")
        second = self.store.query_orders(source="甲供应商")
        self.assertEqual(first, second)
        self.assertEqual(len(first), 4)
        self.assertEqual(len({order["order_no"] for order in first}), 4)

    def test_invalid_dates_inverted_range_and_invalid_source_rejected(self):
        with self.assertRaisesRegex(StoreValidationError, "倒置"):
            self.store.query_orders(start_date="2026-12-27", end_date="2026-12-26")

        bad_dates = [
            "2026-02-30",
            "2026-13-01",
            "2026/12/26",
            "20261226",
            "2026-12-26T00:00:00+08:00",
            "",
            "   ",
            "abc",
            datetime(2026, 12, 26, 0, 0),
            20261226,
        ]
        for field in ("start_date", "end_date"):
            for bad in bad_dates:
                with self.subTest(field=field, value=bad):
                    with self.assertRaisesRegex(StoreValidationError, field):
                        self.store.query_orders(**{field: bad})

        for bad_source in ("", "   ", 123, ["甲供应商"], True):
            with self.subTest(source=bad_source):
                with self.assertRaisesRegex(StoreValidationError, "source"):
                    self.store.query_orders(source=bad_source)


class IdempotencyAndConflictTests(StoreTestBase):
    def test_same_order_no_same_content_retry_returns_original_even_after_reopen(self):
        original_payload = make_multi_item_order("IDEMPOTENT-001")
        original = self.store.submit_order(original_payload)
        self.assertEqual(self.table_counts(), (1, 3))

        retry = make_multi_item_order(
            "  IDEMPOTENT-001  ",
            purchaser=" 张三 ",
            source=" 城西供应商 ",
            purchased_at="2026-12-26T15:30:00Z",
            payment_method=" 个人垫付 ",
            receipt_status=" 已收票 ",
            paid="700.00",
            refund="28.0",
            reimbursed="600.000",
            items=[
                {
                    "name": " 牛肉 ",
                    "qty": "20.0",
                    "unit": " 斤 ",
                    "price": "28.000",
                    "received": "9.50",
                    "received_unit": " 公斤 ",
                },
                {
                    "name": "猪肉",
                    "qty": "10.00",
                    "unit": "斤",
                    "price": "15.0",
                    "received": "5.0",
                    "received_unit": "公斤",
                },
                {
                    "name": "青菜",
                    "qty": "3.0",
                    "unit": "斤",
                    "price": "4.00",
                    "received": None,
                    "received_unit": None,
                },
            ],
        )

        retried = self.store.submit_order(retry)
        self.assertEqual(retried, original)
        self.assertEqual(retried["server_received_at"], original["server_received_at"])
        self.assertEqual(self.table_counts(), (1, 3))

        self.reopen_store()
        retried_again = self.store.submit_order(copy.deepcopy(original_payload))
        self.assertEqual(retried_again, original)
        self.assertEqual(retried_again["server_received_at"], original["server_received_at"])
        self.assertEqual(self.table_counts(), (1, 3))
        self.assertEqual(len(self.store.query_orders()), 1)

    def test_same_order_no_different_content_conflicts_and_original_stays_unchanged(self):
        original = self.store.submit_order(make_multi_item_order("CONFLICT-001"))
        snapshot = copy.deepcopy(original)
        self.assertEqual(self.table_counts(), (1, 3))

        def mutated(**changes):
            payload = make_multi_item_order("CONFLICT-001")
            for key, value in changes.items():
                if callable(value):
                    value(payload)
                else:
                    payload[key] = value
            return payload

        def change_item(index, field, value):
            def apply(payload):
                payload["items"][index][field] = value
            return apply

        conflict_payloads = {
            "item_price": mutated(item_change=change_item(0, "price", "29")),
            "item_received": mutated(item_change=change_item(0, "received", "9.4")),
            "item_name": mutated(item_change=change_item(1, "name", "猪排")),
            "item_missing_received": mutated(
                item_change=lambda p: p["items"][2].update(
                    {"received": "0", "received_unit": "斤"}
                )
            ),
            "item_removed": mutated(item_change=lambda p: p["items"].pop()),
            "item_order": mutated(item_change=lambda p: p["items"].reverse()),
            "purchaser": mutated(purchaser="李四"),
            "source": mutated(source="另一供应商"),
            "purchased_at": mutated(purchased_at="2026-12-26T23:30:01+08:00"),
            "payment_method": mutated(payment_method="公务卡"),
            "receipt_status": mutated(receipt_status="未收票"),
            "paid": mutated(paid="701"),
            "refund": mutated(refund="0"),
            "reimbursed": mutated(reimbursed="599"),
        }

        for label, payload in conflict_payloads.items():
            with self.subTest(change=label):
                with self.assertRaisesRegex(OrderConflictError, "内容不同|拒绝覆盖"):
                    self.store.submit_order(payload)
                self.assertEqual(self.store.get_order("CONFLICT-001"), snapshot)
                self.assertEqual(self.table_counts(), (1, 3))

        self.assertEqual(len(self.store.query_orders()), 1)

    def test_same_content_different_order_no_is_allowed(self):
        first = self.store.submit_order(make_simple_order("DIFF-NO-A"))
        second = self.store.submit_order(make_simple_order("DIFF-NO-B"))

        self.assertEqual(first["order_no"], "DIFF-NO-A")
        self.assertEqual(second["order_no"], "DIFF-NO-B")
        self.assertEqual(self.table_counts(), (2, 2))
        self.assertEqual(
            [order["order_no"] for order in self.store.query_orders()],
            ["DIFF-NO-A", "DIFF-NO-B"],
        )
        self.assertEqual(self.store.get_order("DIFF-NO-A"), first)
        self.assertEqual(self.store.get_order("DIFF-NO-B"), second)

    def test_database_unique_constraint_rejects_duplicate_order_no_header(self):
        self.store.submit_order(make_simple_order("UNIQUE-DB-001"))
        now = datetime.now(timezone.utc)
        duplicate = PurchaseOrder(
            order_no="UNIQUE-DB-001",
            purchaser="李四",
            source="甲供应商",
            purchased_at=now,
            server_received_at=now,
            payment_method="个人垫付",
            receipt_status="已收票",
            paid="10.00",
            refund="0.00",
            reimbursed="0.00",
        )

        with Session(self.store.engine) as session:
            session.add(duplicate)
            with self.assertRaises(IntegrityError):
                session.commit()
            session.rollback()

        self.assertEqual(self.table_counts(), (1, 1))


class TransactionPersistenceAndPrecisionTests(StoreTestBase):
    def test_invalid_second_item_leaves_no_rows_and_corrected_retry_succeeds(self):
        payload = make_multi_item_order("BAD-ITEM-001")
        payload["items"][1]["qty"] = "0"

        with self.assertRaisesRegex(StoreValidationError, "第 2 项.*qty"):
            self.store.submit_order(payload)

        self.assertEqual(self.table_counts(), (0, 0))
        self.assertIsNone(self.store.get_order("BAD-ITEM-001"))
        self.assertEqual(self.store.query_orders(), [])

        payload["items"][1]["qty"] = "10"
        created = self.store.submit_order(payload)
        self.assertEqual(created["order_no"], "BAD-ITEM-001")
        self.assertEqual(self.table_counts(), (1, 3))

    def test_database_failure_during_item_insert_rolls_back_entire_order(self):
        def fail_on_item_insert(conn, cursor, statement, parameters, context, executemany):
            normalized = statement.lstrip().lower()
            if normalized.startswith("insert") and "purchase_order_items" in normalized:
                raise RuntimeError("模拟明细写入失败")

        event.listen(self.store.engine, "before_cursor_execute", fail_on_item_insert)
        try:
            with self.assertRaisesRegex(RuntimeError, "模拟明细写入失败"):
                self.store.submit_order(make_multi_item_order("ROLLBACK-001"))
        finally:
            event.remove(self.store.engine, "before_cursor_execute", fail_on_item_insert)

        self.assertEqual(self.table_counts(), (0, 0))
        self.assertIsNone(self.store.get_order("ROLLBACK-001"))
        self.assertEqual(self.store.query_orders(), [])

        created = self.store.submit_order(make_multi_item_order("ROLLBACK-001"))
        self.assertEqual(created["order_no"], "ROLLBACK-001")
        self.assertEqual(self.table_counts(), (1, 3))

    def test_close_reopen_restores_order_sequence_precision_and_reweigh_states(self):
        long_amount = "123456789012345678901234567.89"
        long_quantity = "1.0000000000000000000000000001"
        payload = make_multi_item_order(
            "REOPEN-PRECISION-001",
            purchaser="赵六",
            source="精度供应商",
            purchased_at="2026-12-26T23:59:59.123456+08:00",
            items=[
                {
                    "name": "牛肉",
                    "qty": "20",
                    "unit": "斤",
                    "price": "28",
                    "received": "9.5",
                    "received_unit": "公斤",
                },
                {
                    "name": "高精度称重品",
                    "qty": long_quantity,
                    "unit": "斤",
                    "price": "1.005",
                    "received": long_quantity,
                    "received_unit": "斤",
                },
                {
                    "name": "半分成零实收品",
                    "qty": "1",
                    "unit": "件",
                    "price": "0.005",
                    "received": "0",
                    "received_unit": "件",
                },
                {
                    "name": "尚未复称品",
                    "qty": "2",
                    "unit": "桶",
                    "price": "30",
                },
            ],
            paid=long_amount,
            refund=long_amount,
            reimbursed="0",
        )

        saved = self.store.submit_order(payload)
        self.assertEqual(saved["purchased_at"], "2026-12-26T15:59:59.123456+00:00")
        self.assertEqual(saved["subtotal_total"], "621.02")
        self.assertEqual(saved["paid"], long_amount)
        self.assertEqual(saved["refund"], long_amount)
        self.assertEqual(saved["reimbursed"], "0.00")
        self.assertEqual(saved["unreimbursed"], "0.00")
        self.assertEqual(saved["warnings"], [])
        self.assertEqual(
            [item["subtotal"] for item in saved["items"]],
            ["560.00", "1.01", "0.01", "60.00"],
        )
        self.assertEqual(
            [item["status"] for item in saved["items"]],
            ["short", "matched", "short", "not_reweighed"],
        )
        self.assertEqual(
            [item["difference"] for item in saved["items"]],
            ["-1", "0", "-1", None],
        )
        self.assertEqual(saved["items"][1]["qty"], long_quantity)
        self.assertEqual(saved["items"][1]["received"], long_quantity)
        self.assertEqual(saved["items"][1]["difference"], "0")
        self.assertEqual(saved["items"][2]["received"], "0")
        self.assertEqual(saved["items"][2]["received_in_purchase_unit"], "0")
        self.assertIsNone(saved["items"][3]["received"])
        self.assertIsNone(saved["items"][3]["received_unit"])
        self.assertEqual(saved["items"][3]["difference_reason"], "未复称")

        raw_header = self.raw_header_amounts("REOPEN-PRECISION-001")
        self.assertEqual(raw_header["paid"], long_amount)
        self.assertEqual(raw_header["refund"], long_amount)
        self.assertEqual(raw_header["reimbursed"], "0.00")
        raw_items = self.raw_items("REOPEN-PRECISION-001")
        self.assertEqual([row["line_no"] for row in raw_items], [1, 2, 3, 4])
        self.assertEqual(
            [row["name"] for row in raw_items],
            ["牛肉", "高精度称重品", "半分成零实收品", "尚未复称品"],
        )
        self.assertEqual(raw_items[1]["qty"], long_quantity)
        self.assertEqual(raw_items[1]["price"], "1.005")
        self.assertEqual(raw_items[2]["received"], "0")
        self.assertIsNone(raw_items[3]["received"])
        self.assertIsNone(raw_items[3]["received_unit"])
        self.assertTrue(all(isinstance(row["qty"], str) for row in raw_items))

        self.reopen_store()
        reloaded = self.store.get_order("REOPEN-PRECISION-001")
        self.assertEqual(reloaded, saved)
        self.assertEqual(reloaded["server_received_at"], saved["server_received_at"])
        self.assertEqual(self.store.query_orders(source="精度供应商"), [saved])
        self.assertEqual(self.table_counts(), (1, 4))

        # 重开数据库后再次重试，仍返回原单，不重复入账。
        retried = self.store.submit_order(copy.deepcopy(payload))
        self.assertEqual(retried, saved)
        self.assertEqual(self.table_counts(), (1, 4))

    def test_two_half_cent_items_round_then_sum_and_persist_exactly(self):
        payload = make_simple_order(
            "HALF-CENT-001",
            items=[
                {
                    "name": "物品甲",
                    "qty": "1",
                    "unit": "件",
                    "price": "0.005",
                    "received": "1",
                    "received_unit": "件",
                },
                {
                    "name": "物品乙",
                    "qty": "1",
                    "unit": "件",
                    "price": "0.005",
                    "received": "1",
                    "received_unit": "件",
                },
            ],
            paid="0.02",
            refund="0",
            reimbursed="0.02",
        )

        created = self.store.submit_order(payload)
        self.assertEqual([item["subtotal"] for item in created["items"]], ["0.01", "0.01"])
        self.assertEqual(created["subtotal_total"], "0.02")
        self.assertEqual(created["unreimbursed"], "0.00")

        self.reopen_store()
        reloaded = self.store.get_order("HALF-CENT-001")
        self.assertEqual(reloaded, created)
        self.assertEqual(reloaded["subtotal_total"], "0.02")
        self.assertEqual(self.raw_header_amounts("HALF-CENT-001")["paid"], "0.02")


class RawAmountAndBoundaryRegressionTests(StoreTestBase):
    def _assert_raw_amount_precision_round_trip(self, order_no, field, amounts):
        payload = make_simple_order(order_no, **amounts)
        created = self.store.submit_order(payload)
        self.assertEqual(created[field], "12.34")
        self.assertEqual(self.raw_header_amounts(order_no)[field], "12.344")
        self.assertEqual(self.table_counts(), (1, 1))
        received_at = created["server_received_at"]

        self.reopen_store()
        retry_same = copy.deepcopy(payload)
        retry_same[field] = "12.3440"
        retried = self.store.submit_order(retry_same)
        self.assertEqual(retried, created)
        self.assertEqual(retried["server_received_at"], received_at)
        self.assertEqual(retried[field], "12.34")
        self.assertEqual(self.raw_header_amounts(order_no)[field], "12.344")
        self.assertEqual(self.table_counts(), (1, 1))

        conflict = copy.deepcopy(payload)
        conflict[field] = "12.341"
        with self.assertRaises(OrderConflictError):
            self.store.submit_order(conflict)
        self.assertEqual(self.store.get_order(order_no), created)
        self.assertEqual(self.raw_header_amounts(order_no)[field], "12.344")
        self.assertEqual(self.table_counts(), (1, 1))

    def test_paid_raw_precision_retry_conflict_and_accounting_rounding(self):
        self._assert_raw_amount_precision_round_trip(
            "RAW-PAID-001",
            "paid",
            {"paid": "12.344", "refund": "0", "reimbursed": "0"},
        )

    def test_refund_raw_precision_retry_conflict_and_accounting_rounding(self):
        self._assert_raw_amount_precision_round_trip(
            "RAW-REFUND-001",
            "refund",
            {"paid": "20", "refund": "12.344", "reimbursed": "0"},
        )

    def test_reimbursed_raw_precision_retry_conflict_and_accounting_rounding(self):
        self._assert_raw_amount_precision_round_trip(
            "RAW-REIMBURSED-001",
            "reimbursed",
            {"paid": "20", "refund": "0", "reimbursed": "12.344"},
        )

    def test_two_decimal_and_trailing_zero_amount_forms_are_equivalent(self):
        created = self.store.submit_order(
            make_simple_order(
                "AMOUNT-EQUIV-001",
                paid="12.34",
                refund="12.340",
                reimbursed="12.3400",
            )
        )
        self.assertEqual(
            self.raw_header_amounts("AMOUNT-EQUIV-001"),
            {"paid": "12.34", "refund": "12.34", "reimbursed": "12.34"},
        )
        retried = self.store.submit_order(
            make_simple_order(
                "AMOUNT-EQUIV-001",
                paid="12.340",
                refund="12.34",
                reimbursed="12.34000",
            )
        )
        self.assertEqual(retried, created)
        self.assertEqual(self.table_counts(), (1, 1))

        zero_created = self.store.submit_order(
            make_simple_order(
                "AMOUNT-NEG-ZERO-001",
                paid="-0.000",
                refund="-0.00",
                reimbursed="-0",
            )
        )
        self.assertEqual(zero_created["paid"], "0.00")
        self.assertEqual(zero_created["refund"], "0.00")
        self.assertEqual(zero_created["reimbursed"], "0.00")
        self.assertEqual(
            self.raw_header_amounts("AMOUNT-NEG-ZERO-001"),
            {"paid": "0.00", "refund": "0.00", "reimbursed": "0.00"},
        )
        zero_retried = self.store.submit_order(
            make_simple_order(
                "AMOUNT-NEG-ZERO-001",
                paid="0",
                refund="0.0",
                reimbursed="0.000",
            )
        )
        self.assertEqual(zero_retried, zero_created)

    def test_long_raw_amount_keeps_fraction_digits_without_rounding(self):
        raw_paid = "123456789012345678901234567.1234500"
        created = self.store.submit_order(
            make_simple_order("RAW-LONG-001", paid=raw_paid)
        )
        self.assertEqual(created["paid"], "123456789012345678901234567.12")
        self.assertEqual(
            self.raw_header_amounts("RAW-LONG-001")["paid"],
            "123456789012345678901234567.12345",
        )

    def test_invalid_offset_and_utc_overflow_rejected_without_persisting_rows(self):
        bad_values = [
            "2026-12-31T08:17:11+07:60",
            "2026-12-31T08:17:11+0760",
            "2026-12-31T08:17:11-07:60",
            "2026-12-31T08:17:11+08:00:60",
            "0001-01-01T00:00:00+08:00",
            "9999-12-31T23:59:59-08:00",
        ]
        for bad in bad_values:
            with self.subTest(purchased_at=bad):
                payload = make_simple_order("TIME-BOUNDARY-001", purchased_at=bad)
                with self.assertRaisesRegex(StoreValidationError, "purchased_at"):
                    self.store.submit_order(payload)
                self.assertEqual(self.table_counts(), (0, 0))
                self.assertIsNone(self.store.get_order("TIME-BOUNDARY-001"))
                self.assertEqual(self.store.query_orders(), [])

        created = self.store.submit_order(
            make_simple_order(
                "TIME-BOUNDARY-001",
                purchased_at="2026-12-31T08:17:11Z",
            )
        )
        self.assertEqual(created["purchased_at"], "2026-12-31T08:17:11+00:00")
        self.assertEqual(self.table_counts(), (1, 1))

    def test_min_and_max_date_query_boundaries_filter_without_overflow(self):
        self.store.submit_order(
            make_simple_order("YEAR1-MIN", purchased_at="0001-01-01T00:00:00Z")
        )
        self.store.submit_order(
            make_simple_order("YEAR1-LAST", purchased_at="0001-01-01T15:59:59.999999Z")
        )
        self.store.submit_order(
            make_simple_order("YEAR2-FIRST", purchased_at="0001-01-01T16:00:00Z")
        )
        self.store.submit_order(
            make_simple_order(
                "YEAR9999-LAST",
                purchased_at="9999-12-31T15:59:59.999999Z",
            )
        )
        self.store.submit_order(
            make_simple_order("YEAR9999-OUT", purchased_at="9999-12-31T16:00:00Z")
        )

        def order_nos(**query):
            return [order["order_no"] for order in self.store.query_orders(**query)]

        all_nos = [
            "YEAR1-MIN",
            "YEAR1-LAST",
            "YEAR2-FIRST",
            "YEAR9999-LAST",
            "YEAR9999-OUT",
        ]
        self.assertEqual(order_nos(), all_nos)
        self.assertEqual(order_nos(start_date="0001-01-01"), all_nos)
        self.assertEqual(order_nos(start_date=date(1, 1, 1)), all_nos)
        self.assertEqual(
            order_nos(end_date="9999-12-31"),
            ["YEAR1-MIN", "YEAR1-LAST", "YEAR2-FIRST", "YEAR9999-LAST"],
        )
        self.assertEqual(
            order_nos(end_date=date(9999, 12, 31)),
            ["YEAR1-MIN", "YEAR1-LAST", "YEAR2-FIRST", "YEAR9999-LAST"],
        )
        self.assertEqual(
            order_nos(start_date="0001-01-01", end_date="0001-01-01"),
            ["YEAR1-MIN", "YEAR1-LAST"],
        )
        self.assertEqual(
            order_nos(start_date="9999-12-31", end_date="9999-12-31"),
            ["YEAR9999-LAST"],
        )


class ValidationTests(StoreTestBase):
    def test_exception_hierarchy(self):
        self.assertTrue(issubclass(StoreValidationError, ValueError))
        self.assertTrue(issubclass(StoreValidationError, PurchaseStoreError))
        self.assertTrue(issubclass(OrderConflictError, PurchaseStoreError))
        self.assertFalse(issubclass(OrderConflictError, ValueError))

    def test_missing_empty_or_wrong_type_header_fields_rejected(self):
        text_fields = (
            "order_no",
            "purchaser",
            "payment_method",
            "receipt_status",
        )
        for field in text_fields:
            for bad in (None, "", "   ", 123):
                with self.subTest(field=field, value=bad):
                    payload = make_simple_order("HEADER-INVALID-001")
                    payload[field] = bad
                    with self.assertRaisesRegex(StoreValidationError, field):
                        self.store.submit_order(payload)
            with self.subTest(field=field, missing=True):
                payload = make_simple_order("HEADER-INVALID-001")
                payload.pop(field)
                with self.assertRaisesRegex(StoreValidationError, field):
                    self.store.submit_order(payload)

        for bad in (None, "", "   "):
            with self.subTest(field="purchased_at", value=bad):
                payload = make_simple_order("HEADER-INVALID-001", purchased_at=bad)
                with self.assertRaisesRegex(StoreValidationError, "purchased_at"):
                    self.store.submit_order(payload)

        for bad in (None, "", "   ", "-1", "abc", "NaN", 10.0, 10):
            with self.subTest(field="paid", value=bad):
                payload = make_simple_order("HEADER-INVALID-001", paid=bad)
                with self.assertRaisesRegex(StoreValidationError, "paid"):
                    self.store.submit_order(payload)

        for bad in (None, [], "items", {"name": "土豆"}):
            with self.subTest(field="items", value=bad):
                payload = make_simple_order("HEADER-INVALID-001", items=bad)
                with self.assertRaisesRegex(StoreValidationError, "items"):
                    self.store.submit_order(payload)

        payload = make_simple_order("HEADER-INVALID-001")
        payload.pop("items")
        with self.assertRaisesRegex(StoreValidationError, "items"):
            self.store.submit_order(payload)
        payload = make_simple_order("HEADER-INVALID-001")
        payload.pop("paid")
        with self.assertRaisesRegex(StoreValidationError, "paid"):
            self.store.submit_order(payload)

        for bad_payload in (None, [], "not-a-dict", 123):
            with self.subTest(payload=bad_payload):
                with self.assertRaises(StoreValidationError):
                    self.store.submit_order(bad_payload)

        self.assertEqual(self.table_counts(), (0, 0))

    def test_blank_source_allowed_as_unspecified(self):
        # 商家选填后 source 允许空/缺省，显式表示未指定来源，不虚构商家。
        for i, bad in enumerate((None, "", "   ")):
            payload = make_simple_order(f"HEADER-NO-SOURCE-00{i}")
            payload["source"] = bad
            detail = self.store.submit_order(payload)
            self.assertEqual(detail["source"], "")
            self.assertEqual(detail["merchant"], "")
        payload = make_simple_order("HEADER-NO-SOURCE-002")
        payload.pop("source")
        detail = self.store.submit_order(payload)
        self.assertEqual(detail["source"], "")
        payload_num = make_simple_order("HEADER-NO-SOURCE-003")
        payload_num["source"] = 123
        with self.assertRaisesRegex(StoreValidationError, "source"):
            self.store.submit_order(payload_num)

    def test_invalid_purchased_at_rejected(self):
        bad_values = [
            datetime(2026, 12, 26, 23, 30),
            "2026-12-26T23:30:00",
            "2026-12-26 23:30:00",
            "2026-12-26",
            "2026-12-26T23:30:00+08:00 extra",
            "not-a-time",
            "",
            "   ",
            date(2026, 12, 26),
            20261226,
            True,
        ]
        for bad in bad_values:
            with self.subTest(purchased_at=bad):
                payload = make_simple_order("TIME-INVALID-001", purchased_at=bad)
                with self.assertRaisesRegex(StoreValidationError, "purchased_at"):
                    self.store.submit_order(payload)
        self.assertEqual(self.table_counts(), (0, 0))

    def test_invalid_items_and_amounts_wrapped_as_store_validation_error(self):
        cases = []

        payload = make_simple_order("ITEM-INVALID-001")
        payload["items"][0]["qty"] = "0"
        cases.append(("zero_qty", payload))

        payload = make_simple_order("ITEM-INVALID-001")
        payload["items"][0]["price"] = "-0.01"
        cases.append(("negative_price", payload))

        payload = make_simple_order("ITEM-INVALID-001")
        payload["items"][0]["price"] = "NaN"
        cases.append(("nan_price", payload))

        payload = make_simple_order("ITEM-INVALID-001")
        payload["items"][0]["received"] = "-1"
        cases.append(("negative_received", payload))

        payload = make_simple_order("ITEM-INVALID-001")
        payload["items"][0].pop("name")
        cases.append(("missing_name", payload))

        payload = make_simple_order("ITEM-INVALID-001")
        payload["items"][0].pop("unit")
        cases.append(("missing_unit", payload))

        payload = make_simple_order("ITEM-INVALID-001")
        payload["items"][0]["received"] = "1"
        payload["items"][0].pop("received_unit")
        cases.append(("missing_received_unit", payload))

        payload = make_simple_order("ITEM-INVALID-001")
        payload["items"][0]["qty"] = 1.0
        cases.append(("float_qty", payload))

        cases.extend(
            [
                ("invalid_refund", make_simple_order("ITEM-INVALID-001", refund="NaN")),
                ("invalid_reimbursed", make_simple_order("ITEM-INVALID-001", reimbursed=10.0)),
                ("empty_items", make_simple_order("ITEM-INVALID-001", items=[])),
            ]
        )

        for label, payload in cases:
            with self.subTest(case=label):
                with self.assertRaises(StoreValidationError):
                    self.store.submit_order(payload)

        self.assertEqual(self.table_counts(), (0, 0))

    def test_length_limits_rejected_before_database_write(self):
        cases = []
        for field, limit in (
            ("order_no", 128),
            ("purchaser", 200),
            ("source", 200),
            ("payment_method", 200),
            ("receipt_status", 200),
        ):
            payload = make_simple_order("LENGTH-001")
            payload[field] = "测" * (limit + 1)
            cases.append((field, payload))

        payload = make_simple_order("LENGTH-001")
        payload["items"][0]["name"] = "品" * 201
        cases.append(("item_name", payload))

        payload = make_simple_order("LENGTH-001")
        payload["items"][0]["unit"] = "单" * 51
        cases.append(("item_unit", payload))

        payload = make_simple_order("LENGTH-001")
        payload["items"][0]["received_unit"] = "克" * 51
        cases.append(("received_unit", payload))

        for label, payload in cases:
            with self.subTest(case=label):
                with self.assertRaises(StoreValidationError):
                    self.store.submit_order(payload)

        self.assertEqual(self.table_counts(), (0, 0))

    def test_get_order_input_validation(self):
        for bad in (None, "", "   ", 123, "X" * 129):
            with self.subTest(order_no=bad):
                with self.assertRaises(StoreValidationError):
                    self.store.get_order(bad)
        self.assertIsNone(self.store.get_order(" 未知单号 "))


if __name__ == "__main__":
    unittest.main(verbosity=2)