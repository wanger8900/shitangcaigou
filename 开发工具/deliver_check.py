#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""食堂采购 · 交付前自检 / 复核工具（deliver_check.py）

一条命令完成每轮交付都要重复做的复核工作：
  1) 依赖检查 + 后端全量 unittest（写日志、解析条数与耗时）
  2) （可选）业务复验脚本：复制到 交付\\证据\\业务复验 下运行并留日志
  3) 扫描 证据\\测试日志 全部日志，识别 FAILED / FAILURES / BUILD FAILED / 空日志
  4) 交付目录卫生检查：临时文件、数据库、密钥、本机用户名路径、必备目录
  5) 生成 / 刷新 SHA-256清单.txt，并与上一轮交付清单比对（新增/修改/删除）
  6) 源码快照 ↔ 工作区源码 逐文件哈希一致性检查，列出漏拷/多拷
  7) 输出 自检报告.md + 自检报告.json + 控制台摘要；耗时追加到 开发工具\\耗时记录.jsonl

用法示例（在项目根目录执行）：
  .venv\\Scripts\\python.exe 开发工具\\deliver_check.py --delivery 采购录入返工R1交付 --prev 采购录入改版交付 --write-manifest
  .venv\\Scripts\\python.exe 开发工具\\deliver_check.py --delivery 采购录入返工R1交付 --skip-backend --out <临时目录>   # 只做静态检查，不写交付目录
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

TOOL_DIR = Path(__file__).resolve().parent
ROOT = TOOL_DIR.parent
VENV_PY = ROOT / ".venv" / "Scripts" / "python.exe"

TEXT_SUFFIXES = {".md", ".txt", ".log", ".json", ".py", ".js", ".html", ".css", ".csv", ".xml", ".kts", ".kt", ".bat", ".ps1", ".yml", ".yaml"}
SNAPSHOT_SKIP_PARTS = {"build", ".gradle", ".kotlin", ".idea", "__pycache__"}
BANNED_NAME_RE = re.compile(r"(\.pyc|\.pyo|\.tmp|\.bak|\.orig|\.swp)$|^(Thumbs\.db|\.DS_Store)$", re.I)
SECRET_NAME_RE = re.compile(r"(^\.env|\.pem$|\.key$|\.p12$|\.jks$|id_rsa)", re.I)
DB_SUFFIX = {".db", ".sqlite", ".sqlite3", ".db-wal", ".db-shm", ".sqlite3-wal", ".sqlite3-shm"}
USER_PATH_RE = re.compile(r"C:\\Users\\[^\\/\s]+", re.I)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def rel_str(p: Path, base: Path) -> str:
    return str(p.relative_to(base)).replace("/", "\\")


def fmt_size(n: int) -> str:
    if n >= 1 << 20:
        return f"{n / (1 << 20):.1f} MB"
    if n >= 1 << 10:
        return f"{n / (1 << 10):.1f} KB"
    return f"{n} B"


def tail_lines(text: str, n: int = 6) -> str:
    lines = [ln for ln in text.splitlines() if ln.strip()]
    return " | ".join(lines[-n:])[-400:]


# --------------------------------------------------------------------------- #
# 1. 后端：依赖检查 + 全量 unittest
# --------------------------------------------------------------------------- #
def run_capture(cmd, cwd: Path, log_path: Path, timeout: int):
    t0 = time.time()
    timed_out = False
    try:
        proc = subprocess.Popen(
            cmd, cwd=str(cwd), stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, encoding="utf-8", errors="replace",
        )
        try:
            out, _ = proc.communicate(timeout=timeout)
        except subprocess.TimeoutExpired:
            proc.kill()
            out, _ = proc.communicate()
            timed_out = True
        code = proc.returncode
    except Exception as exc:  # noqa: BLE001
        out, code = f"启动失败：{exc}\n", 99
    elapsed = time.time() - t0
    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_path.write_text(out or "", encoding="utf-8")
    return {"code": code, "elapsed_s": round(elapsed, 1), "timed_out": timed_out, "tail": tail_lines(out or "")}


def phase_backend(delivery: Path, log_dir: Path, skip: bool, timeout: int, issues: list):
    res = {"pip_check": None, "unittest": None}
    if skip:
        return res
    py = str(VENV_PY if VENV_PY.exists() else Path(sys.executable))
    # 依赖检查
    r = run_capture([py, "-m", "pip", "check"], ROOT, log_dir / "Python依赖检查.log", 120)
    ok = r["code"] == 0 and "No broken requirements" in (log_dir / "Python依赖检查.log").read_text(encoding="utf-8", errors="replace")
    r.update({"ok": ok})
    res["pip_check"] = r
    if not ok:
        issues.append({"level": "FAIL", "code": "pip_check", "msg": f"pip check 未通过：{r['tail']}"})
    # 后端全量
    r = run_capture([py, "-m", "unittest", "discover", "-v"], ROOT, log_dir / "后端全量测试.log", timeout)
    text = (log_dir / "后端全量测试.log").read_text(encoding="utf-8", errors="replace")
    m = re.search(r"Ran (\d+) tests? in ([\d.]+)s", text)
    tests = int(m.group(1)) if m else 0
    ok = (not r["timed_out"]) and r["code"] == 0 and tests > 0 and re.search(r"^OK", text, re.M) is not None
    r.update({"ok": ok, "tests": tests, "test_seconds": float(m.group(2)) if m else None, "timed_out": r["timed_out"]})
    res["unittest"] = r
    if not ok:
        reason = "超时" if r["timed_out"] else f"退出码 {r['code']}"
        issues.append({"level": "FAIL", "code": "backend_unittest", "msg": f"后端全量测试未通过（{reason}，解析到 {tests} 项）：{r['tail']}"})
    return res


# --------------------------------------------------------------------------- #
# 2. 业务复验脚本（可选）
# --------------------------------------------------------------------------- #
def phase_biz(delivery: Path, script: Path | None, timeout: int, issues: list):
    if not script:
        return None
    if not script.exists():
        issues.append({"level": "FAIL", "code": "biz_missing", "msg": f"业务复验脚本不存在：{script}"})
        return {"ok": False, "error": "script not found"}
    py = str(VENV_PY if VENV_PY.exists() else Path(sys.executable))
    dst_dir = delivery / "证据" / "业务复验"
    dst_dir.mkdir(parents=True, exist_ok=True)
    dst = dst_dir / script.name
    if script.resolve() != dst.resolve():
        shutil.copy2(script, dst)
    r = run_capture([py, "-I", "-B", "-X", "utf8", script.name], dst_dir, dst_dir / "业务复验.log", timeout)
    ok = r["code"] == 0 and not r["timed_out"]
    r.update({"ok": ok, "script": dst.name})
    if not ok:
        issues.append({"level": "FAIL", "code": "biz_verify", "msg": f"业务复验脚本未通过（退出码 {r['code']}）：{r['tail']}"})
    return r


# --------------------------------------------------------------------------- #
# 3. 日志扫描
# --------------------------------------------------------------------------- #
def scan_one_log(path: Path, base: Path):
    rel = rel_str(path, base)
    size = path.stat().st_size
    entry = {"file": rel, "size": size, "kind": "other", "result": "WARN", "summary": "", "tests": 0, "seconds": None}
    if size == 0:
        entry.update(result="FAIL", summary="空日志文件（0 字节，测试可能未执行）")
        return entry
    if size > 8 * 1024 * 1024:
        text = path.read_text(encoding="utf-8", errors="replace")[: 1 << 20]
    else:
        text = path.read_text(encoding="utf-8", errors="replace")

    # unittest
    m = re.search(r"Ran (\d+) tests? in ([\d.]+)s", text)
    if m:
        entry.update(kind="unittest", tests=int(m.group(1)), seconds=float(m.group(2)))
        if re.search(r"^OK", text, re.M):
            entry.update(result="PASS", summary=f"{m.group(1)} 项通过 / {m.group(2)}s")
        elif re.search(r"^FAILED", text, re.M):
            fm = re.search(r"^FAILED \(([^)]*)\)", text, re.M)
            entry.update(result="FAIL", summary=f"{m.group(1)} 项，失败：{fm.group(1) if fm else 'FAILED'}")
        else:
            entry.update(result="WARN", summary=f"解析到 {m.group(1)} 项但未见 OK/FAILED 结论")
        return entry

    # pip check
    if "No broken requirements" in text or "pip check" in text.lower():
        entry.update(kind="pip")
        ok = "No broken requirements" in text
        entry.update(result="PASS" if ok else "FAIL", summary="依赖完整" if ok else tail_lines(text, 3))
        return entry

    # 网页联调 / 回读
    if "WEB_E2E_OK" in text or "READBACK_OK" in text:
        entry.update(kind="web")
        bad = "Traceback (most recent call last)" in text or "AssertionError" in text
        marker = "WEB_E2E_OK" if "WEB_E2E_OK" in text else "READBACK_OK"
        entry.update(result="FAIL" if bad else "PASS", summary="已通过（" + marker + "）" if not bad else "出现异常：" + tail_lines(text, 3))
        return entry

    # Gradle 构建
    if "BUILD SUCCESSFUL" in text or "BUILD FAILED" in text:
        entry.update(kind="gradle")
        bm = re.search(r"BUILD (SUCCESSFUL|FAILED)(?: in ([^\n]+))?", text)
        ok = "BUILD SUCCESSFUL" in text and "BUILD FAILED" not in text
        entry.update(result="PASS" if ok else "FAIL", summary=f"BUILD {bm.group(1)} {bm.group(2) or ''}".strip() if bm else "")
        return entry

    # 仪器测试（adb am instrument）
    ok_matches = re.findall(r"OK \((\d+) tests?\)", text)
    if ok_matches or "INSTRUMENTATION" in text or "Time: " in text:
        entry.update(kind="instrumented")
        bad = bool(re.search(r"FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed|shortMsg=|INSTRUMENTATION_STATUS: stack=", text))
        t = sum(int(x) for x in ok_matches)
        entry.update(tests=t)
        if bad:
            entry.update(result="FAIL", summary="仪器测试失败：" + tail_lines(text, 3))
        elif t > 0:
            entry.update(result="PASS", summary=f"{t} 项通过")
        else:
            entry.update(result="WARN", summary="未解析到 OK (n test)：" + tail_lines(text, 2))
        return entry

    text = path.read_text(encoding="utf-8", errors="replace")
    stripped = text.lstrip("\ufeff").strip()
    if not stripped:
        entry.update(result="FAIL", summary="空日志文件（无内容，测试可能未执行）")
        return entry
    # 其它日志：有失败标记就判失败，有堆栈/断言就告警
    if re.search(r"FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed|Tests run:.*Failures: [1-9]|^FAILED \(", text, re.M):
        entry.update(kind="other", result="FAIL", summary=tail_lines(text, 3))
        return entry
    bad = bool(re.search(r"Traceback \(most recent call last\)|AssertionError|^FAILED\b", text, re.M))
    entry.update(kind="other", result="WARN" if bad else "INFO", summary=tail_lines(text, 2))
    return entry


def phase_scan_logs(delivery: Path, issues: list):
    log_dir = delivery / "证据" / "测试日志"
    entries = []
    if log_dir.is_dir():
        for p in sorted(log_dir.rglob("*.log")):
            if not p.is_file():
                continue
            entries.append(scan_one_log(p, delivery))
    for e in entries:
        if e["result"] == "FAIL":
            issues.append({"level": "FAIL", "code": "log_fail", "msg": f"测试日志判定失败：{e['file']}（{e['summary']}）"})
    return entries


# --------------------------------------------------------------------------- #
# 4. 交付目录卫生检查
# --------------------------------------------------------------------------- #
def phase_hygiene(delivery: Path, manifest_name: str, report_names: set, issues: list):
    files = []
    for dp, dn, fn in os.walk(delivery):
        for f in fn:
            p = Path(dp) / f
            files.append(p)
    banned, secrets, db_extra, leak_files = [], [], [], []
    empty_logs = []
    total = 0
    for p in files:
        rel = rel_str(p, delivery)
        total += p.stat().st_size
        if BANNED_NAME_RE.search(p.name) or any(part == "__pycache__" for part in p.parts):
            banned.append(rel)
        if SECRET_NAME_RE.search(p.name):
            secrets.append(rel)
        if p.suffix.lower() in DB_SUFFIX or p.name.endswith((".sqlite3", ".sqlite")):
            if not any(k in rel for k in ("隔离数据", "stage3_data", "evidence")):
                db_extra.append(rel)
        if p.suffix.lower() in TEXT_SUFFIXES and p.stat().st_size <= 4 * 1024 * 1024:
            try:
                txt = p.read_text(encoding="utf-8", errors="ignore")
            except OSError:
                continue
            if USER_PATH_RE.search(txt):
                leak_files.append(rel)
        if p.suffix.lower() == ".log" and p.stat().st_size == 0:
            empty_logs.append(rel)

    for rel in banned[:20]:
        issues.append({"level": "WARN", "code": "hygiene_temp", "msg": f"交付目录含临时/缓存文件：{rel}"})
    for rel in secrets:
        issues.append({"level": "FAIL", "code": "hygiene_secret", "msg": f"交付目录疑似含密钥/凭据文件：{rel}"})
    for rel in db_extra[:20]:
        issues.append({"level": "WARN", "code": "hygiene_db", "msg": f"交付目录含数据库文件（非隔离数据目录）：{rel}"})
    if leak_files:
        issues.append({"level": "WARN", "code": "hygiene_userpath", "msg": f"{len(leak_files)} 个文本文件含本机用户路径 （如 {', '.join(leak_files[:4])}），请确认是否可外发"})

    # 必备项
    top_names = [p.name for p in delivery.iterdir()]
    required = []
    has_doc = any(re.search(r"交付说明.*\.md$|验收对照.*\.md$", n) for n in top_names)
    if not has_doc:
        issues.append({"level": "WARN", "code": "req_doc", "msg": "交付根目录未见 交付说明/验收对照 类 Markdown"})
    required.append(("交付说明.md 或 验收对照*.md", has_doc))
    has_manifest = manifest_name in top_names
    if not has_manifest:
        issues.append({"level": "WARN", "code": "req_manifest", "msg": f"交付根目录未见 {manifest_name}（可加 --write-manifest 生成）"})
    required.append((manifest_name, has_manifest))
    for name, pat in (("源码快照", "源码快照"), ("证据/测试日志", "证据"), ("截图", "截图")):
        ok = (delivery / name.split("/")[0]).exists() if "/" not in name else (delivery / "证据" / "测试日志").is_dir()
        if not ok:
            issues.append({"level": "WARN", "code": "req_dir", "msg": f"交付目录缺少 {name}"})
        required.append((name, ok))
    has_apk = any(p.suffix.lower() == ".apk" for p in delivery.rglob("*.apk"))
    if not has_apk:
        issues.append({"level": "WARN", "code": "req_apk", "msg": "交付目录内未找到 .apk 安装包"})
    required.append(("APK 安装包", has_apk))

    # 顶层构成
    top_stat = {}
    for p in files:
        rel = p.relative_to(delivery)
        key = rel.parts[0] if len(rel.parts) > 1 else "(根目录文件)"
        s = top_stat.setdefault(key, {"files": 0, "bytes": 0})
        s["files"] += 1
        s["bytes"] += p.stat().st_size
    return {
        "file_count": len(files), "total_bytes": total, "top": top_stat,
        "banned": banned, "secrets": secrets, "db_extra": db_extra,
        "user_path_files": leak_files, "required": required,
    }


# --------------------------------------------------------------------------- #
# 5. SHA-256 清单与上轮对比
# --------------------------------------------------------------------------- #
def compute_manifest(delivery: Path, exclude: set):
    out = {}
    for p in sorted(delivery.rglob("*")):
        if not p.is_file():
            continue
        rel = rel_str(p, delivery)
        if rel in exclude:
            continue
        out[rel] = sha256_file(p)
    return dict(sorted(out.items(), key=lambda kv: kv[0].casefold()))


def read_manifest(path: Path):
    m = {}
    for ln in path.read_text(encoding="utf-8", errors="replace").splitlines():
        mm = re.match(r"^([0-9a-fA-F]{64})\s{2}(.+)$", ln.strip())
        if mm:
            m[mm.group(2).replace("/", "\\")] = mm.group(1).lower()
    return m


def phase_manifest(delivery: Path, manifest_name: str, exclude: set, write: bool, prev: Path | None, issues: list):
    cur = compute_manifest(delivery, exclude)
    manifest_path = delivery / manifest_name
    if write:
        lines = [f"{h}  {rel}" for rel, h in cur.items()]
        manifest_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    diff = None
    prev_manifest_file = (prev / manifest_name) if prev else None
    if prev and prev.is_dir():
        if prev_manifest_file and prev_manifest_file.exists():
            old = read_manifest(prev_manifest_file)
        else:
            old = compute_manifest(prev, set())
        added = sorted(set(cur) - set(old))
        removed = sorted(set(old) - set(cur))
        changed = sorted(k for k in (set(cur) & set(old)) if cur[k] != old[k])
        diff = {"prev": str(prev), "added": added, "removed": removed, "changed": changed}
    return {"count": len(cur), "total_hash": hashlib.sha256("".join(cur.values()).encode()).hexdigest()[:16], "written": bool(write), "path": rel_str(manifest_path, delivery), "diff": diff}


# --------------------------------------------------------------------------- #
# 6. 源码快照一致性
# --------------------------------------------------------------------------- #
def workspace_sources():
    out = []
    for pat in ("purchase*.py", "test_purchase*.py", "stage2_local_server.py"):
        out += [p for p in ROOT.glob(pat) if p.is_file()]
    for sub in ("web", "android/app/src", "android/gradle"):
        base = ROOT / sub
        if base.is_dir():
            for p in base.rglob("*"):
                if p.is_file() and not (set(p.relative_to(ROOT).parts) & SNAPSHOT_SKIP_PARTS):
                    out.append(p)
    for rel in ("android/build.gradle.kts", "android/settings.gradle.kts", "android/gradle.properties",
                "android/gradlew.bat", "android/gradlew", "android/app/build.gradle.kts"):
        p = ROOT / rel
        if p.is_file():
            out.append(p)
    return [p for p in out if p.is_file()]


SNAPSHOT_PREFIX_MAP = (("backend\\", ""), ("tests\\", ""))


def snap_to_workspace_rel(rel: str) -> str:
    """快照内相对路径 → 工作区相对路径（兼容 backend\\、tests\\、android\\、web\\ 以及根目录直放两种布局）。"""
    low = rel.lower()
    for pre, rep in SNAPSHOT_PREFIX_MAP:
        if low.startswith(pre):
            return rep + rel[len(pre):]
    return rel


def phase_snapshot(delivery: Path, issues: list):
    snap = delivery / "源码快照"
    if not snap.is_dir():
        return {"exists": False}
    ok, mismatch, orphan = 0, [], []
    snap_rel = set()
    for p in snap.rglob("*"):
        if not p.is_file():
            continue
        rel = rel_str(p, snap)
        ws_rel = snap_to_workspace_rel(rel)
        snap_rel.add(ws_rel.lower())
        src = ROOT / ws_rel
        if not src.is_file():
            orphan.append(rel)
            continue
        if sha256_file(src) == sha256_file(p):
            ok += 1
        else:
            mismatch.append(rel)
    # 工作区应有但快照没有的源码
    missing = []
    for p in workspace_sources():
        rel = rel_str(p, ROOT)
        if rel.lower() not in snap_rel:
            missing.append(rel)
    if mismatch:
        issues.append({"level": "FAIL", "code": "snapshot_mismatch", "msg": f"源码快照与工作区不一致 {len(mismatch)} 个：{', '.join(mismatch[:8])}"})
    if missing:
        issues.append({"level": "WARN", "code": "snapshot_missing", "msg": f"工作区源码未进快照 {len(missing)} 个：{', '.join(missing[:8])}"})
    if orphan:
        issues.append({"level": "WARN", "code": "snapshot_orphan", "msg": f"快照中有 {len(orphan)} 个文件在工作区找不到（如 {', '.join(orphan[:5])}）"})
    return {"exists": True, "same": ok, "mismatch": mismatch, "missing_in_snapshot": missing, "orphan": orphan, "snapshot_files": len(snap_rel)}


# --------------------------------------------------------------------------- #
# 7. 报告
# --------------------------------------------------------------------------- #
def write_reports(delivery: Path, out_dir: Path, result: dict):
    issues = result["issues"]
    fails = [i for i in issues if i["level"] == "FAIL"]
    warns = [i for i in issues if i["level"] == "WARN"]
    out_dir.mkdir(parents=True, exist_ok=True)
    md = []
    md.append("# 交付自检报告（deliver_check 自动生成）\n")
    md.append(f"- 生成时间：{result['generated_at']}")
    md.append(f"- 交付目录：`{delivery}`")
    md.append(f"- 总耗时：{result['elapsed_s']} 秒")
    md.append(f"- 结论：**FAIL {len(fails)} / WARN {len(warns)}**\n")

    md.append("## 一、测试与复核\n")
    md.append("| 项目 | 结果 | 详情 |\n|---|---|---|")
    b = result["phases"].get("backend") or {}
    if b.get("pip_check"):
        p = b["pip_check"]
        md.append(f"| pip check 依赖检查 | {'通过' if p.get('ok') else '失败'} | {p.get('tail', '')[:120]} |")
    if b.get("unittest"):
        u = b["unittest"]
        md.append(f"| 后端全量 unittest | {'通过' if u.get('ok') else '失败'} | {u.get('tests', '?')} 项 / {u.get('test_seconds', '?')}s / 退出码 {u.get('code')} |")
    biz = result["phases"].get("biz")
    if biz:
        md.append(f"| 业务复验（{biz.get('script', '')}） | {'通过' if biz.get('ok') else '失败'} | 退出码 {biz.get('code')} / {biz.get('elapsed_s', '?')}s |")
    md.append("")
    logs = result["phases"].get("logs") or []
    md.append("### 证据日志扫描（证据\\测试日志）\n")
    if logs:
        md.append("| 日志 | 类型 | 结果 | 摘要 |\n|---|---|---|---|")
        for e in logs:
            md.append(f"| {e['file'].split(chr(92))[-1]} | {e['kind']} | {e['result']} | {str(e['summary']).replace('|', '/')[:140]} |")
    else:
        md.append("（未找到测试日志）")
    md.append("")

    hy = result["phases"].get("hygiene") or {}
    md.append("## 二、交付目录构成\n")
    if hy:
        md.append(f"共 {hy['file_count']} 个文件，{fmt_size(hy['total_bytes'])}。\n")
        md.append("| 顶层项 | 文件数 | 大小 |\n|---|---|---|")
        for k, v in sorted(hy["top"].items(), key=lambda kv: -kv[1]["bytes"]):
            md.append(f"| {k} | {v['files']} | {fmt_size(v['bytes'])} |")
        md.append("")
        md.append("### 卫生检查\n")
        md.append(f"- 临时/缓存文件：{len(hy['banned'])} 个")
        md.append(f"- 密钥/凭据文件：{len(hy['secrets'])} 个")
        md.append(f"- 非隔离目录数据库文件：{len(hy['db_extra'])} 个")
        md.append(f"- 含本机用户路径的文本文件：{len(hy['user_path_files'])} 个")
        for name, ok in hy["required"]:
            md.append(f"- 必备项 {name}：{'有' if ok else '缺'}")
        md.append("")

    mm = result["phases"].get("manifest") or {}
    md.append("## 三、SHA-256 清单\n")
    md.append(f"- 文件数：{mm.get('count')}；{'已写入' if mm.get('written') else '未写入'} `{mm.get('path', '')}`")
    d = mm.get("diff")
    if d:
        md.append(f"- 与上一轮 `{d['prev']}` 对比：新增 {len(d['added'])}，修改 {len(d['changed'])}，删除 {len(d['removed'])}")
        for label, key in (("新增", "added"), ("修改", "changed"), ("删除", "removed")):
            rows = d[key]
            if rows:
                md.append(f"  - {label}：{', '.join(rows[:40])}{' …' if len(rows) > 40 else ''}")
    md.append("")

    sn = result["phases"].get("snapshot") or {}
    md.append("## 四、源码快照一致性\n")
    if sn.get("exists"):
        md.append(f"- 快照文件数：{sn['snapshot_files']}；与工作区一致：{sn['same']}；不一致：{len(sn['mismatch'])}；工作区有未进快照：{len(sn['missing_in_snapshot'])}；快照多余：{len(sn['orphan'])}")
        if sn["mismatch"]:
            md.append(f"- 不一致：{', '.join(sn['mismatch'][:30])}")
        if sn["missing_in_snapshot"]:
            md.append(f"- 未进快照：{', '.join(sn['missing_in_snapshot'][:30])}")
    else:
        md.append("- 未找到 `源码快照` 目录")
    md.append("")

    md.append("## 五、问题清单\n")
    if not issues:
        md.append("无。")
    for i in issues:
        md.append(f"- [{i['level']}] `{i['code']}` {i['msg']}")
    md.append("")

    md.append("## 六、耗时记录\n")
    for k, v in result["timings"].items():
        md.append(f"- {k}：{v}s")
    md.append("")

    md.append("## 七、回填摘要草稿（自动生成，需人工核对后使用）\n")
    md.append("```")
    if b.get("unittest"):
        u = b["unittest"]
        md.append(f"后端全量 unittest {'通过' if u.get('ok') else '未通过'}：{u.get('tests')} 项 / {u.get('test_seconds')}s；pip check {'通过' if (b.get('pip_check') or {}).get('ok') else '未通过'}。")
    if logs:
        kinds = {}
        for e in logs:
            kinds.setdefault(e["kind"], [0, 0])
            if e["result"] == "PASS":
                kinds[e["kind"]][0] += 1
            elif e["result"] == "FAIL":
                kinds[e["kind"]][1] += 1
        parts = [f"{k} 通过{v[0]}失败{v[1]}" for k, v in kinds.items()]
        md.append("日志扫描：" + "；".join(parts) + "。")
    md.append(f"交付目录 {hy.get('file_count', '?')} 个文件 / {fmt_size(hy.get('total_bytes', 0))}；自检 FAIL {len(fails)} / WARN {len(warns)}。")
    md.append("```\n")

    (out_dir / "自检报告.md").write_text("\n".join(md), encoding="utf-8")
    (out_dir / "自检报告.json").write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")


# --------------------------------------------------------------------------- #
def main():
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:  # noqa: BLE001
        pass
    ap = argparse.ArgumentParser(description="食堂采购 · 交付前自检/复核工具")
    ap.add_argument("--delivery", required=True, help="本轮交付目录（相对项目根或绝对路径）")
    ap.add_argument("--prev", default="", help="上一轮交付目录（用于清单差异对比）")
    ap.add_argument("--biz-script", default="", help="业务复验脚本路径（复制到 交付\\证据\\业务复验 后运行）")
    ap.add_argument("--skip-backend", action="store_true", help="跳过 pip check 与后端全量测试")
    ap.add_argument("--write-manifest", action="store_true", help="生成/刷新 交付\\SHA-256清单.txt")
    ap.add_argument("--out", default="", help="报告输出目录（默认 交付\\证据）")
    ap.add_argument("--no-timing-log", action="store_true", help="不往 开发工具\\耗时记录.jsonl 追加记录")
    ap.add_argument("--timeout", type=int, default=1800, help="后端全量测试超时秒数（默认 1800）")
    args = ap.parse_args()

    t_all = time.time()
    delivery = Path(args.delivery)
    if not delivery.is_absolute():
        delivery = ROOT / args.delivery
    if not delivery.is_dir():
        print(f"交付目录不存在：{delivery}")
        return 2
    prev = None
    if args.prev:
        prev = Path(args.prev)
        if not prev.is_absolute():
            prev = ROOT / prev
        if not prev.is_dir():
            prev = None
    out_dir = Path(args.out) if args.out else (delivery / "证据")
    if args.out and not out_dir.is_absolute():
        out_dir = ROOT / args.out

    issues = []
    timings = {}
    result = {"generated_at": datetime.now().strftime("%Y-%m-%d %H:%M:%S"), "delivery": str(delivery),
              "elapsed_s": 0, "issues": issues, "phases": {}, "timings": timings}

    # 1 后端
    t0 = time.time()
    result["phases"]["backend"] = phase_backend(delivery, delivery / "证据" / "测试日志", args.skip_backend, args.timeout, issues)
    timings["后端口令(pip check + unittest)"] = round(time.time() - t0, 1)

    # 2 业务复验
    t0 = time.time()
    if args.biz_script:
        bs = Path(args.biz_script)
        if not bs.is_absolute():
            bs = ROOT / bs
        result["phases"]["biz"] = phase_biz(delivery, bs, 1200, issues)
        timings["业务复验"] = round(time.time() - t0, 1)

    # 3 日志扫描
    t0 = time.time()
    result["phases"]["logs"] = phase_scan_logs(delivery, issues)
    timings["日志扫描"] = round(time.time() - t0, 1)

    # 4 哈希清单（先于卫生检查，这样 --write-manifest 后必备项即为“有”）
    manifest_name = "SHA-256清单.txt"
    report_rel = set()
    try:
        if out_dir.resolve().is_relative_to(delivery.resolve()):
            rdir = out_dir.resolve().relative_to(delivery.resolve())
            if str(rdir) == ".":
                report_rel = {"自检报告.md", "自检报告.json"}
            else:
                report_rel = {(rdir / "自检报告.md").as_posix().replace("/", "\\"), (rdir / "自检报告.json").as_posix().replace("/", "\\")}
    except Exception:  # noqa: BLE001
        pass
    t0 = time.time()
    exclude = {manifest_name} | report_rel
    result["phases"]["manifest"] = phase_manifest(delivery, manifest_name, exclude, args.write_manifest, prev, issues)
    timings["SHA-256 清单"] = round(time.time() - t0, 1)

    # 5 卫生检查（先于报告写入，避免把报告算进统计）
    t0 = time.time()
    result["phases"]["hygiene"] = phase_hygiene(delivery, manifest_name, report_rel, issues)
    timings["卫生检查"] = round(time.time() - t0, 1)

    # 6 快照一致性
    t0 = time.time()
    result["phases"]["snapshot"] = phase_snapshot(delivery, issues)
    timings["快照一致性"] = round(time.time() - t0, 1)

    result["elapsed_s"] = round(time.time() - t_all, 1)
    write_reports(delivery, out_dir, result)

    if not args.no_timing_log:
        rec = {"ts": result["generated_at"], "delivery": delivery.name, "elapsed_s": result["elapsed_s"], "timings": timings,
               "fail": sum(1 for i in issues if i["level"] == "FAIL"), "warn": sum(1 for i in issues if i["level"] == "WARN")}
        with open(TOOL_DIR / "耗时记录.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")

    fails = [i for i in issues if i["level"] == "FAIL"]
    warns = [i for i in issues if i["level"] == "WARN"]
    print(f"== 交付自检完成: {delivery.name}  ({result['elapsed_s']}s)")
    b = result["phases"]["backend"]
    if b.get("unittest"):
        u = b["unittest"]
        print(f"   后端全量 unittest: {'OK' if u['ok'] else 'FAIL'}  {u['tests']} 项 / {u['test_seconds']}s")
    if b.get("pip_check"):
        print(f"   pip check: {'OK' if b['pip_check']['ok'] else 'FAIL'}")
    logs = result["phases"]["logs"]
    if logs:
        npass = sum(1 for e in logs if e["result"] == "PASS")
        nfail = sum(1 for e in logs if e["result"] == "FAIL")
        nwarn = sum(1 for e in logs if e["result"] == "WARN")
        print(f"   日志扫描: {len(logs)} 份 -> 通过 {npass} / 失败 {nfail} / 待看 {nwarn}")
        for e in logs:
            if e["result"] in ("FAIL", "WARN"):
                print(f"     [{e['result']}] {e['file']} :: {e['summary'][:120]}")
    hy = result["phases"]["hygiene"]
    print(f"   交付目录: {hy['file_count']} 文件 / {fmt_size(hy['total_bytes'])}")
    mm = result["phases"]["manifest"]
    print(f"   SHA-256 清单: {mm['count']} 条, {'已写入' if mm['written'] else '未写入'}" + (f", 与上轮差异 新增{len(mm['diff']['added'])}/修改{len(mm['diff']['changed'])}/删除{len(mm['diff']['removed'])}" if mm.get("diff") else ""))
    sn = result["phases"]["snapshot"]
    if sn.get("exists"):
        print(f"   快照一致性: 一致 {sn['same']} / 不一致 {len(sn['mismatch'])} / 未进快照 {len(sn['missing_in_snapshot'])}")
    print(f"   结论: FAIL {len(fails)} / WARN {len(warns)}")
    for i in issues:
        print(f"   - [{i['level']}] {i['msg']}")
    print(f"   报告: {out_dir / '自检报告.md'}")
    return 0 if not fails else 1


if __name__ == "__main__":
    raise SystemExit(main())