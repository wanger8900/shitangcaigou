"""第三阶段 R2 后端测试：更正通过后采购端/管理端/复称/周确认一致读到有效版本。

全部使用临时隔离 SQLite、虚构资料和本机 TestClient。
"""

from __future__ import annotations

import unittest
import warnings

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from test_purchase_stage3_r1 import R1Base, WEEK


class PurchaserEffectiveViewTests(R1Base):
    def buyer_order(self, order_no: str, token: str | None = None):
        return self.client.get(
            f"/api/v1/orders/{order_no}",
            headers=self.headers(self.token_a if token is None else token),
        )

    def buyer_reweighs(self, order_no: str, token: str | None = None):
        return self.client.get(
            f"/api/v1/orders/{order_no}/reweighs",
            headers=self.headers(self.token_a if token is None else token),
        )

    def buyer_review(self, order_no: str, token: str | None = None):
        return self.client.get(
            f"/api/v1/orders/{order_no}/review",
            headers=self.headers(self.token_a if token is None else token),
        )

    def test_pending_approved_rejected_and_resubmitted_views_match_admin_and_keep_original(self):
        order_no = "PO-R2-EFFECTIVE-001"
        original_payload = {
            "order_no": order_no,
            "purchaser": "虚构采购员甲",
            "source": "虚构城西李记牛肉铺",
            "purchased_at": "2026-12-01T09:00:00+08:00",
            "payment_method": "虚构现金",
            "receipt_status": "有票",
            "items": [{"name": "牛肉", "qty": "20", "unit": "斤", "price": "28"}],
            "paid": "560",
            "refund": "0",
            "reimbursed": "0",
            "merchant": "虚构城西李记牛肉铺",
            "difference_reason": "商家抹零",
        }
        self.submit(self.token_a, original_payload)
        self.full_beef_evidence(order_no, "R2E")
        self.assertEqual(self.confirm_old_week().status_code, 200)

        # 初始：原单生效，采购端与管理端有效值一致；所属周已确认
        initial = self.buyer_order(order_no).json()
        self.assertEqual(initial["items"][0]["qty"], "20")
        self.assertEqual(initial["items"][0]["price"], "28")
        self.assertEqual(initial["subtotal_total"], "560.00")
        self.assertEqual(initial["effective_order"]["items"][0]["qty"], "20")
        self.assertEqual(initial["effective_subtotal_total"], "560.00")
        self.assertEqual(initial["review"]["correction_status"], "none")
        self.assertEqual(initial["effective_version"], 0)
        self.assertEqual(initial["week_start"], WEEK)
        self.assertEqual(initial["weekly_confirmation"]["status"], "confirmed")

        # 提交更正申请：待审期间原值仍生效，不提前改数
        req = self.client.post(
            f"/api/v1/orders/{order_no}/review-events",
            headers=self.headers(self.token_a),
            json={
                "event_id": "R2-REQ-1",
                "action": "purchaser_correction_request",
                "reason": "虚构小票应为 18 斤 × 30 元",
                "basis": "虚构原始小票",
                "changes": {"lines": [{"line_no": 1, "qty": "18", "price": "30"}]},
            },
        )
        self.assertEqual(req.status_code, 200, req.text)
        pending_order = self.buyer_order(order_no).json()
        self.assertEqual(pending_order["effective_order"]["items"][0]["qty"], "20")
        self.assertEqual(pending_order["effective_order"]["items"][0]["price"], "28")
        self.assertEqual(pending_order["effective_subtotal_total"], "560.00")
        self.assertEqual(pending_order["review"]["correction_status"], "pending")
        self.assertIn("待管理员复核", pending_order["review"]["correction_status_label"])
        self.assertEqual(
            pending_order["review"]["pending_correction_request"]["diff"],
            [
                {"line_no": 1, "field": "qty", "before": "20", "after": "18"},
                {"line_no": 1, "field": "price", "before": "28", "after": "30"},
            ],
        )

        # 管理员驳回：采购端明确看到驳回结论与原值继续有效
        reject = self.admin_post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            {
                "event_id": "R2-REJECT-1",
                "action": "admin_correction_reject",
                "request_event_id": "R2-REQ-1",
                "reason": "虚构驳回：先按原单",
                "basis": "虚构复核依据",
            },
        )
        self.assertEqual(reject.status_code, 200, reject.text)
        rejected_order = self.buyer_order(order_no).json()
        self.assertEqual(rejected_order["effective_order"]["items"][0]["qty"], "20")
        self.assertEqual(rejected_order["effective_subtotal_total"], "560.00")
        self.assertEqual(rejected_order["review"]["correction_status"], "rejected")
        self.assertEqual(
            rejected_order["review"]["latest_rejected_correction"]["decision_reason"],
            "虚构驳回：先按原单",
        )
        self.assertIn("驳回", rejected_order["review"]["correction_status_label"])

        # 重新申请并通过：采购端、复称接口、审核接口和管理端一致为 18 × 30 = 540
        req2 = self.client.post(
            f"/api/v1/orders/{order_no}/review-events",
            headers=self.headers(self.token_a),
            json={
                "event_id": "R2-REQ-2",
                "action": "purchaser_correction_request",
                "reason": "补拍小票后再次申请：18 斤 × 30 元",
                "basis": "虚构小票已补传",
                "changes": {"lines": [{"line_no": 1, "qty": "18", "price": "30"}]},
            },
        )
        self.assertEqual(req2.status_code, 200, req2.text)
        approve = self.admin_post(
            f"/api/v1/admin/orders/{order_no}/review-events",
            {
                "event_id": "R2-APPROVE-1",
                "action": "admin_correction",
                "request_event_id": "R2-REQ-2",
                "reason": "核对虚构小票，同意更正",
                "basis": "虚构小票原件与商户确认",
            },
        )
        self.assertEqual(approve.status_code, 200, approve.text)

        buyer = self.buyer_order(order_no).json()
        admin = self.detail(order_no)
        self.assertEqual(buyer["items"][0]["qty"], "20")
        self.assertEqual(buyer["items"][0]["price"], "28")
        self.assertEqual(buyer["subtotal_total"], "560.00")
        self.assertEqual(buyer["original_subtotal_total"], "560.00")
        self.assertEqual(buyer["effective_subtotal_total"], "540.00")
        self.assertEqual(buyer["effective_order"]["items"][0]["qty"], "18")
        self.assertEqual(buyer["effective_order"]["items"][0]["price"], "30")
        self.assertEqual(buyer["effective_order"]["items"][0]["subtotal"], "540.00")
        self.assertEqual(buyer["effective_order"]["items"][0]["original_qty"], "20")
        self.assertEqual(buyer["effective_order"]["items"][0]["original_price"], "28")
        self.assertEqual(buyer["effective_order"]["subtotal_total"], admin["effective_order"]["subtotal_total"])
        self.assertEqual(buyer["effective_subtotal_total"], admin["subtotal_total"])
        self.assertEqual(buyer["review"]["correction_status"], "approved")
        self.assertIn("已通过并生效", buyer["review"]["correction_status_label"])
        self.assertEqual(buyer["effective_version"], admin["effective_order"]["effective_version"])
        latest = buyer["effective_order"]["latest_correction"]
        self.assertEqual(latest["reason"], "核对虚构小票，同意更正")
        self.assertEqual(latest["basis"], "虚构小票原件与商户确认")
        self.assertEqual(latest["actor"], "admin_a")
        self.assertEqual(
            [(ln["line_no"], ln["field"], ln["before"], ln["after"]) for ln in latest["lines"]],
            [(1, "qty", "20", "18"), (1, "price", "28", "30")],
        )
        self.assertEqual(buyer["review"]["week_start"], WEEK)
        self.assertEqual(buyer["weekly_confirmation"]["status"], "needs_reconfirmation")
        self.assertTrue(buyer["weekly_confirmation"]["needs_reconfirmation"])

        # 复称接口：原始记录仍为 20 斤基准的短收 -1；有效结果按 18 斤为多收 +1
        rw = self.buyer_reweighs(order_no).json()
        self.assertEqual(rw["items"][0]["qty"], "20")
        self.assertEqual(rw["items"][0]["difference"], "-1")
        self.assertEqual(rw["items"][0]["status"], "short")
        self.assertEqual(rw["effective_reweighs"]["items"][0]["qty"], "18")
        self.assertEqual(rw["effective_reweighs"]["items"][0]["price"], "30")
        self.assertEqual(rw["effective_reweighs"]["items"][0]["difference"], "1")
        self.assertEqual(rw["effective_reweighs"]["items"][0]["status"], "over")
        self.assertEqual(rw["effective_reweighs"]["items"][0]["status_label"], "多收")
        self.assertEqual(rw["effective_order"]["subtotal_total"], "540.00")
        self.assertEqual(rw["effective_version"], buyer["effective_version"])
        self.assertEqual(rw["original_reweighs"]["items"][0]["status"], "short")

        # 审核接口：采购人按权限读取完整有效版本、结论、原因、所属周确认
        state = self.buyer_review(order_no)
        self.assertEqual(state.status_code, 200, state.text)
        state_json = state.json()
        self.assertEqual(state_json["effective_order"]["items"][0]["qty"], "18")
        self.assertEqual(state_json["effective_order"]["subtotal_total"], "540.00")
        self.assertEqual(state_json["effective_reweighs"]["items"][0]["difference"], "1")
        self.assertEqual(state_json["correction_status"], "approved")
        self.assertEqual(state_json["weekly_confirmation_status"], "needs_reconfirmation")
        self.assertEqual(state_json["week_start"], WEEK)
        self.assertEqual(state_json["weekly_confirmation"]["week_start"], WEEK)
        self.assertEqual(state_json["owner_username"], "buyer_a")
        self.assertEqual(state_json["latest_approved_correction"]["decision_reason"], "核对虚构小票，同意更正")

        # 重复同步旧原单（幂等重传）：不得把已生效版本覆盖回 20 × 28
        replay_order = self.submit(self.token_a, original_payload)
        self.assertEqual(replay_order["order_no"], order_no)
        after_replay = self.buyer_order(order_no).json()
        self.assertEqual(after_replay["effective_order"]["items"][0]["qty"], "18")
        self.assertEqual(after_replay["effective_order"]["items"][0]["price"], "30")
        self.assertEqual(after_replay["effective_subtotal_total"], "540.00")
        self.assertEqual(after_replay["effective_version"], buyer["effective_version"])
        self.assertEqual(
            len(after_replay["effective_order"]["correction_versions"]), 1
        )
        self.assertEqual(after_replay["items"][0]["qty"], "20")

        # 重复同步复称旧版本也不生成新版本、不改变有效数据
        before_replay_rw = self.buyer_reweighs(order_no).json()
        replay_rw = self.reweigh(
            self.token_a,
            order_no,
            "RW-R2E-1",
            1,
            "9.5",
            "公斤",
            0,
            weighed_at="2026-12-01T11:00:00+08:00",
        )
        self.assertEqual(replay_rw["version"], 1)
        after_replay_rw = self.buyer_reweighs(order_no).json()
        self.assertEqual(
            after_replay_rw["items"][0]["current_version"],
            before_replay_rw["items"][0]["current_version"],
        )
        self.assertEqual(
            after_replay_rw["effective_reweighs"]["items"][0]["difference"], "1"
        )

        # 账号隔离：采购人乙、未登录均不能读取有效版本、审核结果或复称
        self.assertEqual(self.buyer_order(order_no, self.token_b).status_code, 403)
        self.assertEqual(self.buyer_reweighs(order_no, self.token_b).status_code, 403)
        self.assertEqual(self.buyer_review(order_no, self.token_b).status_code, 403)
        self.assertEqual(self.buyer_order(order_no, "").status_code, 401)
        self.assertEqual(self.buyer_reweighs(order_no, "").status_code, 401)
        self.assertEqual(self.buyer_review(order_no, "").status_code, 401)

        # 管理员按权限可读相同有效值；管理员写采购单仍被拒绝
        admin_view = self.buyer_order(order_no, self.token_admin).json()
        self.assertEqual(admin_view["effective_order"]["items"][0]["qty"], "18")
        self.assertEqual(admin_view["effective_version"], buyer["effective_version"])
        admin_rw = self.buyer_reweighs(order_no, self.token_admin).json()
        self.assertEqual(admin_rw["effective_reweighs"]["items"][0]["status"], "over")
        denied = self.client.post(
            "/api/v1/orders",
            headers=self.headers(self.token_admin),
            json=original_payload,
        )
        self.assertEqual(denied.status_code, 403)

        # 跨周补确认：更正后旧周必须明确重确认并留痕，记录最新指纹
        reconfirm = self.confirm_old_week("R2 更正后重新确认所属周")
        self.assertEqual(reconfirm.status_code, 200, reconfirm.text)
        self.assertEqual(reconfirm.json()["week_start"], WEEK)
        self.assertEqual(reconfirm.json()["confirmation_count"], 2)
        self.assertEqual(reconfirm.json()["confirmation_type"], "cross_week_reconfirmation")
        after_confirm = self.buyer_order(order_no).json()
        self.assertEqual(after_confirm["weekly_confirmation"]["status"], "confirmed")
        self.assertEqual(after_confirm["effective_order"]["items"][0]["qty"], "18")
        self.assertEqual(after_confirm["effective_order"]["items"][0]["price"], "30")


if __name__ == "__main__":
    unittest.main()