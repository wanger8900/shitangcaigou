"""R5 返工：整周收件/本人确认状态与筛选范围命中数分离判定的后端回归测试。

覆盖场景：
- 已确认整周但所选日期无单：不得计入整周未交；
- 来源筛选无匹配：不得计入整周未交；
- 真正整周未收：仍计入未收并给出未收提示；
- 收到资料但待采购人确认：预检阻塞文案为中文，机器状态码保留在结构化字段；
- 一段跨两周：跨周流水列入跨周清单，不误计入本周单据，也不据此误判未收；
- 来源隔离：筛选只返回对应来源单据；
- 金额链：728 − 28 − 500 余 200，补齐 200 报销并封 V2 后，V1 仍欠 200、V2 为 0；
  历史封账快照重导字节不变，不写入范围外单据。

全部使用临时 SQLite、临时照片目录和虚构数据，不访问正式数据。
"""

from __future__ import annotations

import hashlib
import io
import json
import unittest
import warnings
import zipfile
from decimal import Decimal

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from openpyxl import load_workbook

from test_purchase_stage3 import Stage3ApiBase, order_payload

WEEK = "2026-12-07"
WEEK_END = "2026-12-13"


class R5WeekScopeBase(Stage3ApiBase):
    def submit_order(
        self,
        token: str,
        order_no: str,
        *,
        source: str = "",
        day: str,
        paid: str = "728",
        merchant: str = "虚构便民菜铺",
        name: str = "白菜",
    ) -> dict:
        payload = order_payload(
            order_no,
            source=source,
            merchant=merchant,
            purchased_at=f"{day}T09:00:00+08:00",
            items=[{"name": name, "qty": "10", "unit": "斤", "price": "28"}],
            paid=paid,
            refund="0",
            reimbursed="0",
        )
        return self.submit(token, payload)

    def add_finance(
        self,
        order_no: str,
        entry_id: str,
        entry_type: str,
        amount: str,
        *,
        entry_date: str,
        basis: str = "R5 虚构流水依据",
    ):
        return self.admin_post(
            f"/api/v1/admin/orders/{order_no}/finance/entries",
            {
                "entry_id": entry_id,
                "entry_type": entry_type,
                "amount": amount,
                "entry_date": entry_date,
                "basis": basis,
                "note": "",
            },
        )

    def dashboard(self, query: str) -> dict:
        resp = self.client.get(
            f"/api/v1/admin/dashboard?{query}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.json()

    @staticmethod
    def buyer_row(dash: dict, username: str) -> dict:
        return next(p for p in dash["purchasers"] if p["username"] == username)

    def export_excel(self, query: str) -> bytes:
        resp = self.client.get(
            f"/api/v1/admin/exports/excel?{query}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.content

    def export_photos(self, query: str) -> bytes:
        resp = self.client.get(
            f"/api/v1/admin/exports/photos.zip?{query}",
            headers=self.headers(self.token_admin),
        )
        self.assertEqual(resp.status_code, 200, resp.text)
        return resp.content


class ConfirmedWeekZeroScopeHitTests(R5WeekScopeBase):
    def test_confirmed_buyer_zero_day_or_zero_source_not_unreceived(self):
        # 甲 12-08 有未指定来源 A2、乙店 B2，整周已确认
        self.submit_order(self.token_a, "PO-R5-A2", source="", day="2026-12-08")
        self.submit_order(
            self.token_a, "PO-R5-B2", source="乙店", day="2026-12-08", merchant="乙店"
        )
        self.upload(self.token_a, "PO-R5-A2", "A2-PAY", "payment", taken_at="2026-12-08T09:00:00+08:00")
        self.upload(self.token_a, "PO-R5-B2", "B2-PAY", "payment", taken_at="2026-12-08T09:00:00+08:00")
        self.assertEqual(self.confirm_week(self.token_a, WEEK).status_code, 200)

        week = self.dashboard(f"week_start={WEEK}")
        a_week = self.buyer_row(week, "buyer_a")
        b_week = self.buyer_row(week, "buyer_b")
        # 整周、全部来源：甲已收到且已确认；乙真正未收
        self.assertTrue(a_week["has_data"])
        self.assertTrue(a_week["received"])
        self.assertTrue(a_week["submission_confirmed"])
        self.assertIn("buyer_b", week["summary"]["unreceived_purchasers"])
        self.assertNotIn("buyer_a", week["summary"]["unreceived_purchasers"])
        self.assertEqual(b_week["status"], "not_received")
        self.assertEqual(
            b_week["scope_message"],
            "本周尚未收到采购员乙的资料。未收到不等于没有采购。",
        )

        # 所选日期 12-09 无单：整周仍按已收到/已确认判断，不计入未收
        day_only = self.dashboard("start_date=2026-12-09&end_date=2026-12-09")
        a_day = self.buyer_row(day_only, "buyer_a")
        self.assertTrue(a_day["has_data"])
        self.assertTrue(a_day["received"])
        self.assertFalse(a_day["received_in_scope"])
        self.assertTrue(a_day["submission_confirmed"])
        self.assertNotIn("buyer_a", day_only["summary"]["unreceived_purchasers"])
        self.assertEqual(
            a_day["scope_message"],
            "所选日期没有符合条件的采购单。本周资料已收到，采购人已确认。",
        )

        # 无匹配来源：整周仍按已收到判断，不计入未收
        no_source = self.dashboard(f"week_start={WEEK}&source=不存在的虚构店")
        a_none = self.buyer_row(no_source, "buyer_a")
        self.assertTrue(a_none["has_data"])
        self.assertFalse(a_none["received_in_scope"])
        self.assertNotIn("buyer_a", no_source["summary"]["unreceived_purchasers"])
        self.assertEqual(a_none["scope_message"], "所选期间该来源没有采购单。")

        # 来源隔离：乙店只返回 B2
        by_shop = self.dashboard(f"week_start={WEEK}&source=乙店")
        self.assertEqual([o["order_no"] for o in by_shop["orders"]], ["PO-R5-B2"])

        # Excel：所选日期 12-09 不得出现甲“未收到”记录
        excel = self.export_excel("start_date=2026-12-09&end_date=2026-12-09")
        wb = load_workbook(io.BytesIO(excel))
        conflicts = [
            str(cell)
            for sheet in wb
            for row in sheet.iter_rows(values_only=True)
            for cell in row
            if cell and "buyer_a" in str(cell) and "未收到" in str(cell)
        ]
        self.assertEqual(conflicts, [])

        # 照片 ZIP：乙店范围只打包 B2，不泄漏其它来源单据
        zip_bytes = self.export_photos(f"week_start={WEEK}&source=乙店")
        with zipfile.ZipFile(io.BytesIO(zip_bytes)) as zf:
            manifest = json.loads(zf.read("manifest.json"))
        self.assertEqual([f["order_no"] for f in manifest["files"]], ["PO-R5-B2"])


class ReceivedUnconfirmedAndCrossWeekTests(R5WeekScopeBase):
    def test_unconfirmed_chinese_label_cross_week_flow_not_order(self):
        # 丙收到资料但尚未确认
        self.app.state.auth_service.create_user(
            "buyer_c", "BuyerC-pass-789", "purchaser", display_name="采购员丙"
        )
        self.token_c = self.login("buyer_c", "BuyerC-pass-789")["token"]
        self.submit_order(self.token_c, "PO-R5-C1", source="丙铺", day="2026-12-09", paid="100")

        # 甲上一周的单，报销流水落在本周：跨周流水，不算本周单据
        self.submit_order(
            self.token_a, "PO-R5-D1", source="上周铺", day="2026-11-30", paid="300"
        )
        self.add_finance(
            "PO-R5-D1",
            "FIN-R5-D1-REIMB",
            "reimbursement",
            "300",
            entry_date="2026-12-08",
        )

        pre = self.client.get(
            f"/api/v1/admin/weekly-closings/precheck?week_start={WEEK}",
            headers=self.headers(self.token_admin),
        ).json()
        unconfirmed = next(
            u for u in pre["unconfirmed_purchasers"] if u["username"] == "buyer_c"
        )
        # 机器状态码保留在结构化字段，供旧客户端/安卓兼容
        self.assertEqual(unconfirmed["status"], "received_unconfirmed")
        blocker = next(b for b in pre["blockers"] if "buyer_c" in b)
        # 用户可见预检文案必须是中文，不得出现内部状态码
        self.assertIn("资料已收到，待采购人确认", blocker)
        self.assertNotIn("received_unconfirmed", blocker)

        dash = self.dashboard(f"week_start={WEEK}")
        cross_nos = [e["order_no"] for e in dash["cross_week_entries"]]
        self.assertIn("PO-R5-D1", cross_nos)
        week_nos = [o["order_no"] for o in dash["orders"]]
        self.assertNotIn("PO-R5-D1", week_nos)

        c_row = self.buyer_row(dash, "buyer_c")
        self.assertEqual(c_row["status"], "received_unconfirmed")
        self.assertTrue(c_row["received"])
        self.assertTrue(c_row["received_in_scope"])


class MoneyChainClosingSnapshotTests(R5WeekScopeBase):
    def test_money_chain_v1_still_owed_v2_settled_and_snapshot_immutable(self):
        self.submit_order(self.token_a, "PO-R5-M1", source="", day="2026-12-08", name="牛肉")
        self.add_finance(
            "PO-R5-M1", "FIN-R5-M1-REF", "refund", "28", entry_date="2026-12-08"
        )
        self.add_finance(
            "PO-R5-M1", "FIN-R5-M1-REIMB", "reimbursement", "500", entry_date="2026-12-08"
        )

        dash = self.dashboard(f"week_start={WEEK}")
        m1 = next(o for o in dash["orders"] if o["order_no"] == "PO-R5-M1")
        self.assertEqual(m1["unreimbursed"], "200.00")
        self.assertFalse(m1["settled"])

        self.assertEqual(self.confirm_week(self.token_a, WEEK).status_code, 200)
        v1 = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": WEEK,
                "note": "R5 金额链 v1",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        ).json()
        self.assertEqual(v1["version"], 1)
        v1_bytes_before = self.export_excel(f"closing_id={v1['closing_id']}")

        # 补齐 200 报销后封 V2
        self.add_finance(
            "PO-R5-M1", "FIN-R5-M1-REIMB2", "reimbursement", "200", entry_date="2026-12-08"
        )
        v2 = self.admin_post(
            "/api/v1/admin/weekly-closings",
            {
                "week_start": WEEK,
                "note": "R5 金额链 v2",
                "acknowledge_issues": True,
                "acknowledge_unreceived": True,
            },
        ).json()
        self.assertEqual(v2["version"], 2)

        # V1 重导字节不变，快照仍记录欠 200、未结清
        v1_bytes_after = self.export_excel(f"closing_id={v1['closing_id']}")
        self.assertEqual(
            hashlib.sha256(v1_bytes_before).hexdigest(),
            hashlib.sha256(v1_bytes_after).hexdigest(),
        )
        wb1 = load_workbook(io.BytesIO(v1_bytes_after))
        rows1 = [
            r for r in list(wb1["垫付报销"].iter_rows(values_only=True))[1:] if r[1] == "PO-R5-M1"
        ]
        self.assertTrue(
            any(Decimal(str(r[15])) == Decimal("200.00") and r[16] == "未结清" for r in rows1),
            rows1,
        )

        # V2 未报销为 0、已结清
        v2_bytes = self.export_excel(f"closing_id={v2['closing_id']}")
        wb2 = load_workbook(io.BytesIO(v2_bytes))
        rows2 = [
            r for r in list(wb2["垫付报销"].iter_rows(values_only=True))[1:] if r[1] == "PO-R5-M1"
        ]
        self.assertTrue(
            any(Decimal(str(r[15])) == Decimal("0.00") and r[16] == "已结清" for r in rows2),
            rows2,
        )


if __name__ == "__main__":
    unittest.main()
