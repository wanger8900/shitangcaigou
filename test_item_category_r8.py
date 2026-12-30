"""R8 物品分类：入站持久化、升级幂等与历史兼容隔离测试。

业务口径（2026-12-28）：
    - 工作簿实际内置分类为：水产类、肉类、米面粮油、其他；允许用户新增自定义分类。
    - 默认映射来自 item_category_defaults.json；匹配只移除物品名所有空白字符，
      保留原始物品名，不合并“廋肉/瘦肉”等不同写法。
    - 分类是附加元数据：当前不改变金额、既有订单响应、报表、导出和封账 JSON；
      历史 NULL 不批量改写，旧单升级后携带分类重试不得触发同单内容冲突。

全部使用临时 SQLite 与虚构数据，不访问正式数据。
"""

from __future__ import annotations

import sqlite3
import tempfile
import unittest
import warnings
from pathlib import Path

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from fastapi.testclient import TestClient

import item_categories
from purchase_api import create_test_app
from purchase_store import PurchaseStore

_PURCHASED_AT = "2026-12-26T10:00:00+08:00"


def _payload(order_no: str, *, category: str | None = None, name: str = "白菜") -> dict:
    item: dict = {"name": name, "qty": "10", "unit": "斤", "price": "28"}
    if category is not None:
        item["category"] = category
    return {
        "order_no": order_no,
        "purchaser": "张三",
        "source": "虚构城东菜铺",
        "merchant": "虚构城东菜铺",
        "purchased_at": _PURCHASED_AT,
        "payment_method": "个人垫付",
        "receipt_status": "待补",
        "items": [item],
        "paid": "280",
        "refund": "0",
        "reimbursed": "0",
    }


class ItemCategoryR8Tests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.addCleanup(self._tmp.cleanup)
        root = Path(self._tmp.name)
        self.db_path = root / "category_r8.db"
        self.db_url = f"sqlite+pysqlite:///{self.db_path.as_posix()}"
        self.app = create_test_app(self.db_url)
        self._cm = TestClient(self.app)
        self.client = self._cm.__enter__()
        self.addCleanup(self._close)

    def _close(self) -> None:
        self._cm.__exit__(None, None, None)

    def _submit(self, payload: dict):
        return self.client.post("/api/v1/orders", json=payload)

    def _detail(self, order_no: str) -> dict:
        resp = self.client.get(f"/api/v1/orders/{order_no}")
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    def _count_items(self) -> int:
        with sqlite3.connect(self.db_path) as conn:
            row = conn.execute("SELECT COUNT(*) FROM purchase_order_items").fetchone()
            return int(row[0])

    def _stored_category(self, order_no: str, line_no: int = 1):
        with sqlite3.connect(self.db_path) as conn:
            row = conn.execute(
                """
                SELECT i.category
                FROM purchase_order_items i
                JOIN purchase_orders o ON o.id = i.purchase_order_id
                WHERE o.order_no = ? AND i.line_no = ?
                """,
                (order_no, line_no),
            ).fetchone()
        self.assertIsNotNone(row, f"未找到 {order_no} 第 {line_no} 行")
        return row[0]

    # ---- 默认映射字典 ----

    def test_default_dictionary_size_and_builtin_category_counts(self) -> None:
        self.assertEqual(item_categories.UNIQUE_ITEM_COUNT, 380)
        self.assertEqual(len(item_categories._MAPPING), 380)
        self.assertEqual(
            item_categories.ROW_COUNTS,
            {"水产类": 153, "肉类": 181, "米面粮油": 99, "其他": 2539},
        )
        self.assertEqual(
            set(item_categories.BUILTIN_CATEGORIES),
            {"水产类", "肉类", "米面粮油", "其他"},
        )

    def test_whitespace_and_newline_normalization_matches(self) -> None:
        self.assertEqual(
            item_categories.default_category_for_name("猪肠\n（半熟）"),
            "其他",
        )
        self.assertEqual(item_categories.normalize_name("猪肠\n（半熟）"), "猪肠（半熟）")
        self.assertEqual(item_categories.normalize_name("大　米 线"), "大米线")

    def test_synonym_keys_kept_separate_and_both_meat(self) -> None:
        self.assertEqual(item_categories.default_category_for_name("廋肉"), "肉类")
        self.assertEqual(item_categories.default_category_for_name("瘦肉"), "肉类")
        self.assertNotEqual(
            item_categories.normalize_name("廋肉"),
            item_categories.normalize_name("瘦肉"),
        )

    def test_historical_null_resolver_uses_dictionary_without_writeback(self) -> None:
        self.assertEqual(
            item_categories.resolve_category(None, "瘦肉"),
            "肉类",
        )
        self.assertEqual(
            item_categories.resolve_category("员工福利", "瘦肉"),
            "员工福利",
        )
        self.assertEqual(item_categories.resolve_category(None, "虚构新物品"), "其他")

    # ---- 入站与持久化 ----

    def test_known_category_persisted_and_amount_unchanged(self) -> None:
        resp = self._submit(_payload("PO-R8-MEAT", category="肉类", name="牛肉"))
        self.assertEqual(resp.status_code, 200, resp.text)
        self.assertEqual(self._stored_category("PO-R8-MEAT"), "肉类")

        detail = self._detail("PO-R8-MEAT")
        item = detail["items"][0]
        # 当前订单响应保持历史字段集合，不直接暴露新增分类；金额不受影响。
        self.assertNotIn("category", item)
        self.assertEqual(item["subtotal"], "280.00")
        self.assertEqual(detail["subtotal_total"], "280.00")
        self.assertEqual(detail["paid"], "280.00")
        self.assertEqual(detail["refund"], "0.00")
        self.assertEqual(detail["reimbursed"], "0.00")
        self.assertEqual(detail["unreimbursed"], "280.00")

    def test_custom_category_is_accepted(self) -> None:
        resp = self._submit(
            _payload("PO-R8-CUSTOM", name="虚构新式酱料", category="员工福利")
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        self.assertEqual(self._stored_category("PO-R8-CUSTOM"), "员工福利")

    def test_omitted_and_blank_category_store_null(self) -> None:
        omitted = self._submit(_payload("PO-R8-NULL", name="虚构新式酱料"))
        self.assertEqual(omitted.status_code, 200, omitted.text)
        self.assertIsNone(self._stored_category("PO-R8-NULL"))

        blank = self._submit(_payload("PO-R8-BLANK", category="   "))
        self.assertEqual(blank.status_code, 200, blank.text)
        self.assertIsNone(self._stored_category("PO-R8-BLANK"))

        empty = self._submit(_payload("PO-R8-EMPTY", category=""))
        self.assertEqual(empty.status_code, 200, empty.text)
        self.assertIsNone(self._stored_category("PO-R8-EMPTY"))

    def test_legacy_payload_without_category_is_idempotent(self) -> None:
        payload = _payload("PO-R8-LEGACY")
        resp = self._submit(payload)
        self.assertEqual(resp.status_code, 200, resp.text)
        first_received_at = self._detail("PO-R8-LEGACY")["server_received_at"]

        retry = self._submit(payload)
        self.assertEqual(retry.status_code, 200, retry.text)
        self.assertEqual(retry.json()["server_received_at"], first_received_at)
        self.assertEqual(self._count_items(), 1)
        self.assertIsNone(self._stored_category("PO-R8-LEGACY"))

    def test_legacy_null_category_retry_with_new_client_category_is_idempotent(self) -> None:
        # 旧客户端/升级前请求未带分类，服务端历史行保持 NULL。
        legacy_payload = _payload("PO-R8-UPGRADE", name="牛肉")
        legacy_payload["items"][0].pop("category", None)
        first = self._submit(legacy_payload)
        self.assertEqual(first.status_code, 200, first.text)
        first_received_at = first.json()["server_received_at"]

        # 新安卓端重试同一响应丢失请求时自动补带分类；金额与其他字段不变。
        retry = self._submit(_payload("PO-R8-UPGRADE", category="肉类", name="牛肉"))
        self.assertEqual(retry.status_code, 200, retry.text)
        self.assertEqual(retry.json()["server_received_at"], first_received_at)
        self.assertEqual(retry.json()["items"][0]["subtotal"], "280.00")
        self.assertEqual(self._count_items(), 1)

        # 兼容重试不批量改写历史 NULL；展示/导出需要时由解析函数按字典回填。
        self.assertIsNone(self._stored_category("PO-R8-UPGRADE"))

    def test_existing_non_null_category_change_still_conflicts(self) -> None:
        first = self._submit(_payload("PO-R8-CONFLICT", category="肉类", name="牛肉"))
        self.assertEqual(first.status_code, 200, first.text)

        conflict = self._submit(
            _payload("PO-R8-CONFLICT", category="米面粮油", name="牛肉")
        )
        self.assertEqual(conflict.status_code, 409, conflict.text)
        self.assertEqual(self._stored_category("PO-R8-CONFLICT"), "肉类")
        self.assertEqual(self._count_items(), 1)

    def test_category_validation_rules(self) -> None:
        too_long = self._submit(_payload("PO-R8-LONG", category="甲" * 21))
        self.assertEqual(too_long.status_code, 422, too_long.text)
        self.assertEqual(self._count_items(), 0)

        non_string = self._submit(_payload("PO-R8-TYPE", category=123))
        self.assertEqual(non_string.status_code, 422, non_string.text)

    def test_historical_null_category_amounts_normal(self) -> None:
        store = PurchaseStore(self.db_url)
        try:
            legacy = _payload("PO-R8-HIST")
            legacy["items"][0].pop("category", None)
            store.submit_order(legacy)
            detail = store.get_order("PO-R8-HIST")
        finally:
            store.close()

        item = detail["items"][0]
        self.assertNotIn("category", item)
        self.assertEqual(item["subtotal"], "280.00")
        self.assertEqual(detail["subtotal_total"], "280.00")
        self.assertEqual(detail["paid"], "280.00")
        self.assertEqual(detail["refund"], "0.00")
        self.assertEqual(detail["reimbursed"], "0.00")
        self.assertIsNone(self._stored_category("PO-R8-HIST"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
