import sys, tempfile, warnings, json
from pathlib import Path
warnings.filterwarnings("ignore")
sys.path.insert(0, ".")
from fastapi.testclient import TestClient
from purchase_api import create_app
tmp=tempfile.TemporaryDirectory()
app=create_app(f"sqlite+pysqlite:///{tmp.name}/t.db",require_auth=True,evidence_dir=tmp.name+"/ev",session_secret="x")
c=TestClient(app); cm=c.__enter__()
auth=app.state.auth_service
auth.create_user("admin_a","AdminA-pass-789","admin",display_name="管理员甲")
auth.create_user("buyer_a","BuyerA-pass-123","purchaser",display_name="采购员甲")
auth.create_user("buyer_b","BuyerB-pass-456","purchaser",display_name="采购员乙")
ta=c.post("/api/v1/auth/login",json={"username":"admin_a","password":"AdminA-pass-789"}).json()["token"]
tb=c.post("/api/v1/auth/login",json={"username":"buyer_a","password":"BuyerA-pass-123"}).json()["token"]
from datetime import datetime,timedelta,timezone
bj=timezone(timedelta(hours=8)); today=datetime.now(bj).date(); week=(today-timedelta(days=today.weekday())).isoformat()
pa=c.post("/api/v1/orders",json={"order_no":"PO-D1","purchaser":"采购员甲","source":"camera","merchant":"铺","purchased_at":f"{week}T09:00:00+08:00","payment_method":"个人垫付","receipt_status":"待补","items":[{"name":"白菜","qty":"10","unit":"斤","price":"10"}],"paid":"100","refund":"0","reimbursed":"0"},headers={"Authorization":f"Bearer {tb}"})
print("submit",pa.status_code,pa.text[:100])
p=c.get(f"/api/v1/admin/weekly-closings/precheck?week_start={week}",headers={"Authorization":f"Bearer {ta}"}).json()
print("blockers",p["blockers"]); print("warnings",p["warnings"]); print("can_close",p["can_close"])
cm.__exit__(None,None,None); tmp.cleanup()
