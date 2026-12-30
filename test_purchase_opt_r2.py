"""自主优化迭代 R2 后端回归测试：O6 审计日志失败计数、O7 未来采购时间拒绝。

（O8 列表 week_start 参数因既有 OpenAPI/参数集合契约冻结，本轮未交付，见实施报告。）

全部使用临时 SQLite、临时照片目录与虚构数据，不访问正式数据。
运行：
    python -m unittest -v test_purchase_opt_r2.py
"""

from __future__ import annotations

import unittest
from datetime import datetime, timedelta, timezone

from purchase_api import get_audit_write_failures
from test_purchase_stage3 import Stage3ApiBase, order_payload

BEIJING = timezone(timedelta(hours=8))


class TestO6AuditWriteFailure(unittest.TestCase):
    """O6：审计日志写入失败不再静默 pass；结构化计数，主业务不受影响。"""

    def test_audit_failure_counted_and_request_survives(self) -> None:
        case = Stage3ApiBase(methodName="runTest")
        case.setUp()
        try:
            before = get_audit_write_failures()
            auth = case.app.state.auth_service

            def boom(*_args, **_kwargs):
                raise RuntimeError("虚构审计写入故障")

            auth.record_operation = boom  # type: ignore[method-assign]

            payload = order_payload(
                "PO-O6-1",
                purchased_at=datetime.now(BEIJING).replace(microsecond=0).isoformat(),
                items=[{"name": "白菜", "qty": "5", "unit": "斤", "price": "2"}],
                paid="10",
            )
            resp = case.client.post(
                "/api/v1/orders",
                json=payload,
                headers=case.headers(case.token_a),
            )
            # 主业务仍然成功：审计故障不能阻断提交。
            self.assertEqual(resp.status_code, 200, resp.text)
            self.assertGreater(get_audit_write_failures(), before)
        finally:
            case._close()


class TestO7FuturePurchasedAt(unittest.TestCase):
    """O7：晚于当前时刻 +5 分钟容差的采购时间返回 422；容差内通过。"""

    def test_within_tolerance_passes_and_beyond_rejected(self) -> None:
        case = Stage3ApiBase(methodName="runTest")
        case.setUp()
        try:
            now = datetime.now(BEIJING)

            def submit(order_no: str, when: datetime) -> int:
                payload = order_payload(
                    order_no,
                    purchased_at=when.isoformat(),
                    items=[{"name": "白菜", "qty": "5", "unit": "斤", "price": "2"}],
                    paid="10",
                )
                resp = case.client.post(
                    "/api/v1/orders",
                    json=payload,
                    headers=case.headers(case.token_a),
                )
                return resp.status_code

            # 容差内：当前时间 +2 分钟，允许提交。
            self.assertEqual(submit("PO-O7-1", now + timedelta(minutes=2)), 200)
            # 超容差：当前时间 +10 分钟，拒绝 422。
            payload = order_payload(
                "PO-O7-2",
                purchased_at=(now + timedelta(minutes=10)).isoformat(),
                items=[{"name": "萝卜", "qty": "4", "unit": "斤", "price": "2"}],
                paid="8",
            )
            resp = case.client.post(
                "/api/v1/orders",
                json=payload,
                headers=case.headers(case.token_a),
            )
            self.assertEqual(resp.status_code, 422, resp.text)
            self.assertIn("采购时间", resp.json()["detail"])
        finally:
            case._close()


if __name__ == "__main__":
    unittest.main()
