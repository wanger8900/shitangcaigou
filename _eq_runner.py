"""O1 等价性测试子进程运行器：基线/优化版分别对同一数据集生成报告 JSON。

用法：
    python _eq_runner.py <baseline|optimized> <db_url> <evidence_dir> <out_json>
"""

from __future__ import annotations

import json
import sys
from datetime import date
from pathlib import Path

MODE, DB_URL, EVIDENCE_DIR, OUT_JSON = sys.argv[1:5]
WS = Path(__file__).resolve().parent
BASELINE_DIR = WS / "基线"
if not BASELINE_DIR.is_dir():
    # 回拷到项目根后，基线副本仍保存在隔离工作区
    BASELINE_DIR = WS / "协作交接" / "自主优化迭代" / "后端优化工作区" / "基线"

sys.path.insert(0, str(BASELINE_DIR if MODE == "baseline" else WS))

from purchase_auth import AuthService  # noqa: E402
from purchase_evidence import EvidenceService  # noqa: E402
from purchase_reweigh import PurchaseReweighStore  # noqa: E402
from purchase_stage3 import Stage3Service  # noqa: E402
from purchase_store import PurchaseStore  # noqa: E402

store = PurchaseStore(DB_URL)
auth = AuthService(store, secret_key="eq-secret", session_ttl_seconds=3600)
reweigh_store = PurchaseReweighStore(store)
evidence = EvidenceService(store, EVIDENCE_DIR, reweigh_store=reweigh_store)
stage3 = Stage3Service(
    store,
    reweigh_store,
    evidence,
    auth,
    data_dir=Path(EVIDENCE_DIR) / "stage3_data",
)

report = stage3.build_report(date(2026, 12, 1), date(2026, 12, 31))
Path(OUT_JSON).write_text(
    json.dumps(report, ensure_ascii=False, sort_keys=True, indent=1),
    encoding="utf-8",
)
