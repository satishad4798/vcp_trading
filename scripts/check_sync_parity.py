"""Parity & Sync Verification Script for VCP Trading (Android <-> Mac Webview).

Verifies:
  1. Every Python file in android/app/src/main/python/ is identical to scripts/.
  2. app_entry.get_status() satisfies the shared JSON contract used by both Android Compose UI
     and Mac scripts/web_dashboard.html.
  3. Mac background scanner (com.vcp.papertrade) is disabled and dashboard_server.py is read-only.
  4. Google Drive VCP_Sync folder status.
"""
from __future__ import annotations

import ast
import filecmp
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = ROOT / "scripts"
ANDROID_PY_DIR = ROOT / "android" / "app" / "src" / "main" / "python"

sys.path.insert(0, str(SCRIPTS_DIR))
import app_entry  # noqa: E402

REQUIRED_TOP_KEYS = {
    "initialized",
    "portfolio",
    "real_portfolio",
    "real_alerts",
    "real_news",
    "swap_suggestions",
    "holdings",
    "real_holdings",
    "open_orders",
    "executed_trades",
    "signals",
    "ad_hoc_checks",
    "shadow_tracker",
    "agent_book",
    "price_alerts",
    "price_alert_history",
}

REQUIRED_SHADOW_ITEM_KEYS = {
    "symbol",
    "pivot",
    "stop",
    "stop_pct",
    "status",
    "current_price",
    "current_pnl_pct",
    "current_r",
    "is_noise_pullback",
    "qty",
    "invested",
    "current_val",
    "pnl_amount",
    "lifecycle_events",
    "chart_path",
}

REQUIRED_SIGNAL_KEYS = {
    "symbol",
    "action",
    "close",
    "pivot",
    "stop",
    "stop_pct",
    "rank",
    "rank_score",
    "is_actionable",
    "freshness_label",
    "why_bullets",
    "cautions",
    "suggested_qty",
    "suggested_alloc",
}


def check_python_sync(fix: bool = False) -> list[str]:
    issues = []
    if not ANDROID_PY_DIR.exists():
        return [f"Missing Android Python directory: {ANDROID_PY_DIR}"]

    for dst in sorted(ANDROID_PY_DIR.glob("*.py")):
        src = SCRIPTS_DIR / dst.name
        if not src.exists():
            issues.append(f"Orphan Python file in Android bundle (missing in scripts/): {dst.name}")
            continue
        if not filecmp.cmp(src, dst, shallow=False):
            if fix:
                dst.write_bytes(src.read_bytes())
                print(f"[FIXED] Copied {src.name} -> android/app/src/main/python/{dst.name}")
            else:
                issues.append(f"Python drift detected: scripts/{src.name} != android/app/src/main/python/{dst.name}")

    # Ensure critical entrypoints exist in both
    for core in ("app_entry.py", "paper_db.py", "paper_trader.py", "prompt_loader.py", "real_monitor.py", "trade_plan.py", "vcp_analyzer.py", "yahoo_fetch.py"):
        dst = ANDROID_PY_DIR / core
        src = SCRIPTS_DIR / core
        if not dst.exists():
            if fix and src.exists():
                dst.write_bytes(src.read_bytes())
                print(f"[FIXED] Copied missing {core} to Android bundle")
            else:
                issues.append(f"Missing core Python file in Android bundle: {core}")

    # Sync autonomous_agent subpackage (scripts/autonomous_agent/*.py -> android/app/src/main/python/autonomous_agent/*.py)
    agent_src = SCRIPTS_DIR / "autonomous_agent"
    agent_dst = ANDROID_PY_DIR / "autonomous_agent"
    if agent_src.is_dir():
        for src in sorted(agent_src.glob("*.py")):
            dst = agent_dst / src.name
            if not dst.exists() or src.read_bytes() != dst.read_bytes():
                if fix:
                    agent_dst.mkdir(parents=True, exist_ok=True)
                    dst.write_bytes(src.read_bytes())
                    print(f"[FIXED] Copied autonomous_agent/{src.name} -> android/app/src/main/python/autonomous_agent/{src.name}")
                else:
                    issues.append(f"Agent package drift/missing: scripts/autonomous_agent/{src.name} != android/app/src/main/python/autonomous_agent/{src.name}")

    # Sync editable Markdown prompt templates (prompts/**/*.md -> android/app/src/main/python/prompts/**/*.md)
    prompts_src = ROOT / "prompts"
    prompts_dst = ANDROID_PY_DIR / "prompts"
    if prompts_src.is_dir():
        for src in sorted(prompts_src.rglob("*.md")):
            rel = src.relative_to(prompts_src)
            dst = prompts_dst / rel
            if not dst.exists() or src.read_bytes() != dst.read_bytes():
                if fix:
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    dst.write_bytes(src.read_bytes())
                    print(f"[FIXED] Copied prompts/{rel} -> android/app/src/main/python/prompts/{rel}")
                else:
                    issues.append(f"Prompt drift/missing: prompts/{rel} != android/app/src/main/python/prompts/{rel}")
    return issues


def check_shared_contract() -> list[str]:
    issues = []
    raw = app_entry.get_status(str(ROOT))
    data = json.loads(raw)
    if not data.get("initialized"):
        print("[WARN] Local paper.db not initialized yet; skipping item-level contract checks.")
        return issues

    missing_top = REQUIRED_TOP_KEYS - set(data.keys())
    if missing_top:
        issues.append(f"app_entry.get_status() missing top-level keys: {sorted(missing_top)}")

    st_items = (data.get("shadow_tracker") or {}).get("items") or []
    if st_items:
        missing_shadow = REQUIRED_SHADOW_ITEM_KEYS - set(st_items[0].keys())
        if missing_shadow:
            issues.append(f"shadow_tracker.items missing keys: {sorted(missing_shadow)}")

    signals = data.get("signals") or []
    if signals:
        missing_sig = REQUIRED_SIGNAL_KEYS - set(signals[0].keys())
        if missing_sig:
            issues.append(f"signals[] missing keys: {sorted(missing_sig)}")
    return issues


def check_mac_mirror_mode() -> list[str]:
    issues = []
    # 1. Check launchd com.vcp.papertrade is unloaded
    try:
        out = subprocess.check_output(["launchctl", "list"], text=True)
        if "com.vcp.papertrade" in out:
            issues.append("Mac scheduler com.vcp.papertrade is still loaded in launchctl (should be unloaded so Mobile is source of truth).")
    except Exception:
        pass

    # 2. Check web_dashboard.html exists
    if not (SCRIPTS_DIR / "web_dashboard.html").exists():
        issues.append("Missing scripts/web_dashboard.html")

    # 3. Check dashboard_server.py exposes /api/app-status and disables /api/run-today
    srv_src = (SCRIPTS_DIR / "dashboard_server.py").read_text()
    if "/api/app-status" not in srv_src:
        issues.append("scripts/dashboard_server.py missing /api/app-status shared endpoint")
    if "readonly_mirror" not in srv_src:
        issues.append("scripts/dashboard_server.py not configured in readonly_mirror mode")
    return issues


def check_python_syntax() -> list[str]:
    issues = []
    for p in sorted(SCRIPTS_DIR.rglob("*.py")):
        try:
            ast.parse(p.read_text(encoding="utf-8"), filename=str(p))
        except SyntaxError as e:
            issues.append(f"Python syntax error in {p.relative_to(ROOT)}:{e.lineno}: {e.msg}")
    return issues


def check_kotlin_python_bridge() -> list[str]:
    issues = []
    kt_dir = ROOT / "android" / "app" / "src" / "main"
    if not kt_dir.exists():
        return issues

    py_funcs: dict[str, set[str]] = {}
    for p in SCRIPTS_DIR.rglob("*.py"):
        mod = ".".join(p.relative_to(SCRIPTS_DIR).with_suffix("").parts)
        try:
            tree = ast.parse(p.read_text(encoding="utf-8"))
        except SyntaxError:
            continue
        names = {n.name for n in ast.walk(tree) if isinstance(n, ast.FunctionDef)}
        py_funcs[mod] = names
        py_funcs.setdefault(p.stem, set()).update(names)

    for kf in sorted(kt_dir.rglob("*.kt")):
        txt = kf.read_text(encoding="utf-8")
        mods = dict(re.findall(r'val\s+(\w+)\s*=\s*\w+\.getModule\("([^"]+)"\)', txt))
        for var, fn in re.findall(r'(\w+)\.callAttr\("([^"]+)"', txt):
            mod = mods.get(var)
            if mod and mod in py_funcs and fn not in py_funcs[mod]:
                issues.append(f"Broken Kotlin->Python bridge in {kf.relative_to(ROOT)}: {mod}.{fn}() does not exist")
        for mod, fn in re.findall(r'getModule\("([^"]+)"\)\.callAttr\("([^"]+)"', txt):
            if mod in py_funcs and fn not in py_funcs[mod]:
                issues.append(f"Broken Kotlin->Python bridge in {kf.relative_to(ROOT)}: {mod}.{fn}() does not exist")
    return issues


def check_compose_dialog_scopes() -> list[str]:
    issues = []
    screens_dir = ROOT / "android" / "app" / "src" / "main" / "kotlin" / "com" / "vcp" / "trading" / "ui" / "screens"
    if not screens_dir.exists():
        return issues

    top_level_modals = (
        "confirmingDismissAlert?.let",
        "editingNoteFor?.let",
        "alertingStock?.let",
        "viewingChartFor?.let",
        "showReportsDialog)",
        "showAddRealDialog)",
        "editingRealTrade?.let",
        "partialSellingTrade?.let",
        "closingTrade?.let",
        "selectedHolding?.let",
        "selectedShadowItem?.let",
        "showCreateAlert)",
        "editingAlert?.let",
        "showPasteDialog)",
        "showResetConfirm)",
        "showSingleStockDialog)",
        "viewingDeepAiFor?.let",
    )

    for kf in sorted(screens_dir.glob("*.kt")):
        depth = 0
        in_str = False
        esc = False
        for i, line in enumerate(kf.read_text(encoding="utf-8").splitlines(), 1):
            stripped = line.strip()
            if any(tok in stripped for tok in top_level_modals) and depth != 1:
                issues.append(
                    f"Compose modal scope error in {kf.name}:{i} (depth={depth}, expected 1): {stripped[:70]}"
                )
            for ch in line:
                if esc:
                    esc = False
                    continue
                if ch == "\\":
                    esc = True
                    continue
                if ch == '"':
                    in_str = not in_str
                    continue
                if not in_str:
                    if ch == "{":
                        depth += 1
                    elif ch == "}":
                        depth -= 1
        if depth != 0:
            issues.append(f"Unbalanced braces in {kf.name}: end_depth={depth}")
    return issues


def check_webview_js_syntax() -> list[str]:
    issues = []
    html_path = SCRIPTS_DIR / "web_dashboard.html"
    if not html_path.exists():
        return issues
    scripts = re.findall(r"<script>(.*?)</script>", html_path.read_text(encoding="utf-8"), re.S)
    if not scripts:
        return ["No <script> block found in scripts/web_dashboard.html"]

    node_bin = shutil.which("node")
    if not node_bin:
        if os.environ.get("CI"):
            issues.append("node binary not found in CI environment for web_dashboard.html JS syntax check")
        else:
            print("[WARN] node not found on PATH; skipping web_dashboard.html JS syntax check.")
        return issues

    with tempfile.NamedTemporaryFile(suffix=".js", mode="w", encoding="utf-8", delete=False) as tf:
        tf.write("\n".join(scripts))
        tmp_name = tf.name
    try:
        res = subprocess.run([node_bin, "--check", tmp_name], capture_output=True, text=True)
        if res.returncode != 0:
            err = (res.stderr or res.stdout).strip()
            issues.append(f"JavaScript syntax error in scripts/web_dashboard.html: {err}")
    finally:
        Path(tmp_name).unlink(missing_ok=True)
    return issues


def main():
    fix = "--fix" in sys.argv
    all_issues = []
    all_issues.extend(check_python_syntax())
    all_issues.extend(check_python_sync(fix=fix))
    all_issues.extend(check_shared_contract())
    all_issues.extend(check_mac_mirror_mode())
    all_issues.extend(check_kotlin_python_bridge())
    all_issues.extend(check_compose_dialog_scopes())
    all_issues.extend(check_webview_js_syntax())

    drive_matches = list((Path.home() / "Library" / "CloudStorage").glob("GoogleDrive-*/My Drive/VCP_Sync"))
    drive_msg = str(drive_matches[0]) if drive_matches else "Not found"
    print(f"Google Drive VCP_Sync folder: {drive_msg}")

    if all_issues:
        print("\nSYNC PARITY FAILURES:")
        for issue in all_issues:
            print(f"  - {issue}")
        sys.exit(1)

    print("ALL SYNC PARITY CHECKS PASSED (scripts <-> Android Python <-> Mac Webview).")


if __name__ == "__main__":
    main()
