"""R6 管理后台静态 HTML 红线（20261228 改版信息架构）。

- 导航 id：nav-review / nav-ledger / nav-export / nav-accounts；
  页面容器：page-review / page-ledger / page-export / page-accounts。
- 登录页保留登录/密码切换按钮 login-password-toggle。
- 旧版账号新增控件（account-add-btn / account-role / account-status）已废止，不再断言。
- 财务看板口径收窄：不得出现未报销余额、累计报销、detail-unreimbursed 等字段；
  新导出说明允许出现“报销材料”。

全部使用临时 SQLite、临时照片目录和虚构数据，不访问正式数据。
"""

from __future__ import annotations

import unittest
import warnings

warnings.filterwarnings(
    "ignore",
    message=r"Using `httpx` with `starlette\.testclient` is deprecated.*",
)

from test_purchase_stage3 import Stage3ApiBase


class R6AdminUiTests(Stage3ApiBase):
    def test_admin_html_static_structure(self) -> None:
        resp = self.client.get("/admin", headers=self.headers(self.token_admin))
        self.assertEqual(resp.status_code, 200, resp.text)
        html = resp.text

        nav_ids = ["nav-review", "nav-ledger", "nav-export", "nav-accounts"]
        for nav_id in nav_ids:
            self.assertIn(f"id=\"{nav_id}\"", html)

        page_ids = ["page-review", "page-ledger", "page-export", "page-accounts"]
        for page_id in page_ids:
            self.assertIn(f"id=\"{page_id}\"", html)

        self.assertIn("id=\"login-password-toggle\"", html)

        # 已废止的旧账号控件不得再出现在静态骨架中
        for removed in ("account-add-btn", "account-role", "account-status"):
            self.assertNotIn(removed, html)

        # 财务看板口径：只禁止旧未报销/累计报销字段；“报销材料”等导出说明允许出现
        for forbidden in ("未报销余额", "累计报销", "detail-unreimbursed"):
            self.assertNotIn(forbidden, html)


if __name__ == "__main__":
    unittest.main()
