"""Local dashboard server: read-only synced mirror of Mobile VCP app at http://127.0.0.1:8765.

Architecture (Mobile as Single Source of Truth):
  - Android pushes paper.db -> Google Drive (My Drive/VCP_Sync/paper.db).
  - Mac Google Drive for Desktop syncs VCP_Sync/paper.db locally.
  - This server auto-pulls newer snapshots from VCP_Sync/paper.db into data/paper/paper.db,
    runs the EXACT same app_entry.get_status() Python engine used by Android, and serves
    scripts/web_dashboard.html as a 1:1 visual mirror.
  - Analysis triggers (/api/run-today, /api/ai-review) are disabled on Mac so there is zero
    divergence or write conflict with Mobile.
"""
from __future__ import annotations

import csv
import errno
import io
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import threading
import time
import urllib.request
from datetime import datetime
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

sys.path.insert(0, str(Path(__file__).resolve().parent))
import app_entry  # noqa: E402
from paper_trader import IST  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
REPORTS = ROOT / "reports"
DB = ROOT / "data" / "paper" / "paper.db"
BACKUPS_DIR = ROOT / "data" / "paper" / "backups"
SYNC_STATE_FILE = ROOT / "data" / "paper" / ".drive_sync_state.json"
KITE_TOKENS_FILE = ROOT / "data" / "broker" / "kite_nse_tokens.json"
WEB_DASHBOARD_HTML = SCRIPTS / "web_dashboard.html"

HOST, PORT = "127.0.0.1", 8765
ALLOWED_ORIGINS = {f"http://{HOST}:{PORT}", f"http://localhost:{PORT}"}

_SYNC_LOCK = threading.Lock()
_KITE_TOKENS_LOCK = threading.Lock()
_KITE_TOKENS_MEM: dict[str, str] = {}
_KITE_TOKENS_FETCHED_AT = 0.0


def get_kite_nse_tokens() -> dict[str, str]:
    """Return NSE tradingsymbol -> Kite instrument_token map, cached 24h locally."""
    global _KITE_TOKENS_MEM, _KITE_TOKENS_FETCHED_AT
    now = time.time()
    with _KITE_TOKENS_LOCK:
        if _KITE_TOKENS_MEM and (now - _KITE_TOKENS_FETCHED_AT) < 86400:
            return _KITE_TOKENS_MEM
        if KITE_TOKENS_FILE.exists():
            try:
                cached = json.loads(KITE_TOKENS_FILE.read_text())
                if isinstance(cached, dict) and cached.get("tokens") and (now - float(cached.get("ts") or 0)) < 86400:
                    _KITE_TOKENS_MEM = cached["tokens"]
                    _KITE_TOKENS_FETCHED_AT = float(cached.get("ts") or now)
                    return _KITE_TOKENS_MEM
            except Exception:
                pass
        try:
            req = urllib.request.Request(
                "https://api.kite.trade/instruments/NSE",
                headers={"User-Agent": "vcp-trading/1.0"},
            )
            with urllib.request.urlopen(req, timeout=10) as resp:
                raw_csv = resp.read().decode("utf-8", errors="ignore")
            tokens: dict[str, str] = {}
            for row in csv.DictReader(io.StringIO(raw_csv)):
                if row.get("exchange") == "NSE" and row.get("segment") == "NSE":
                    sym = (row.get("tradingsymbol") or "").strip().upper()
                    tok = (row.get("instrument_token") or "").strip()
                    if sym and tok:
                        tokens[sym] = tok
            if tokens:
                _KITE_TOKENS_MEM = tokens
                _KITE_TOKENS_FETCHED_AT = now
                KITE_TOKENS_FILE.parent.mkdir(parents=True, exist_ok=True)
                KITE_TOKENS_FILE.write_text(json.dumps({"ts": now, "tokens": tokens}))
                return _KITE_TOKENS_MEM
        except Exception:
            if KITE_TOKENS_FILE.exists():
                try:
                    cached = json.loads(KITE_TOKENS_FILE.read_text())
                    if isinstance(cached, dict) and cached.get("tokens"):
                        _KITE_TOKENS_MEM = cached["tokens"]
                        return _KITE_TOKENS_MEM
                except Exception:
                    pass
        return _KITE_TOKENS_MEM


def find_drive_sync_dir() -> Path | None:
    """Locate Google Drive for Desktop VCP_Sync folder on macOS."""
    cloud_dir = Path.home() / "Library" / "CloudStorage"
    if not cloud_dir.exists():
        return None
    matches = sorted(cloud_dir.glob("GoogleDrive-*/My Drive/VCP_Sync"))
    if matches:
        return matches[0]
    drive_roots = sorted(cloud_dir.glob("GoogleDrive-*/My Drive"))
    if drive_roots:
        target = drive_roots[0] / "VCP_Sync"
        target.mkdir(parents=True, exist_ok=True)
        return target
    return None


def _read_sync_state() -> dict:
    if SYNC_STATE_FILE.exists():
        try:
            return json.loads(SYNC_STATE_FILE.read_text())
        except Exception:
            pass
    return {}


def _write_sync_state(state: dict):
    SYNC_STATE_FILE.parent.mkdir(parents=True, exist_ok=True)
    SYNC_STATE_FILE.write_text(json.dumps(state, indent=2))


def _sync_freshness(mobile_meta: dict, now_dt: datetime) -> dict:
    today_ist = now_dt.strftime("%Y-%m-%d")
    is_weekday = now_dt.weekday() < 5
    drive_run_date = str(mobile_meta.get("last_run_date") or "")
    exported_ist = str(mobile_meta.get("exported_at_ist") or "")
    has_today_scan = drive_run_date == today_ist
    has_today_sync = has_today_scan or exported_ist.startswith(today_ist)
    return {
        "today": today_ist,
        "is_weekday": is_weekday,
        "drive_run_date": drive_run_date,
        "mobile_exported_at": exported_ist,
        "has_today_scan": has_today_scan,
        "has_today_sync": has_today_sync,
        "last_checked_at": now_dt.strftime("%Y-%m-%d %H:%M:%S IST"),
    }


def _copy_drive_file_local(src: Path, dst: Path, retries: int = 3) -> None:
    """Stream-copy from Google Drive CloudStorage to local disk before opening SQLite.

    Opening SQLite directly inside ~/Library/CloudStorage/... can hit macOS FileProvider
    'disk I/O error' when Drive replaces the file remotely; sequential read triggers clean
    hydration onto local storage. Falls back to /bin/cp if FileProvider raises EDEADLK.
    """
    last_err: Exception | None = None
    for attempt in range(retries):
        try:
            with open(src, "rb") as rf, open(dst, "wb") as wf:
                shutil.copyfileobj(rf, wf, 1024 * 1024)
            if dst.stat().st_size == 0:
                raise OSError("Copied Drive snapshot is empty (0 bytes)")
            return
        except OSError as e:
            last_err = e
            dst.unlink(missing_ok=True)
            if e.errno == errno.EDEADLK:
                cp = subprocess.run(["/bin/cp", "-f", str(src), str(dst)], capture_output=True, text=True)
                if cp.returncode == 0 and dst.exists() and dst.stat().st_size > 0:
                    return
                if cp.stderr:
                    last_err = RuntimeError(f"{e} (cp: {cp.stderr.strip()})")
            if attempt < retries - 1:
                time.sleep(0.6 * (attempt + 1))
        except Exception as e:  # noqa: BLE001
            last_err = e
            dst.unlink(missing_ok=True)
            if attempt < retries - 1:
                time.sleep(0.6 * (attempt + 1))
    hint = ""
    if isinstance(last_err, OSError) and last_err.errno == errno.EDEADLK:
        hint = " — Tip: In Finder, right-click My Drive/VCP_Sync → Offline access → Available offline"
    raise RuntimeError(f"Drive file read failed after {retries} attempts: {last_err}{hint}") from last_err


def sync_from_drive(force: bool = False) -> dict:
    """Pull paper.db from Google Drive VCP_Sync if newer than last pulled snapshot."""
    with _SYNC_LOCK:
        now_dt = datetime.now(IST)
        drive_dir = find_drive_sync_dir()
        if not drive_dir:
            state = _read_sync_state()
            return {
                "ok": False,
                "synced": False,
                "reason": "Google Drive CloudStorage folder not found",
                "drive_dir": None,
                "drive_db_exists": False,
                **state,
                **_sync_freshness(state.get("mobile_meta", {}), now_dt),
            }

        drive_db = drive_dir / "paper.db"
        meta_file = drive_dir / "sync_meta.json"
        mobile_meta = {}
        if meta_file.exists():
            try:
                mobile_meta = json.loads(meta_file.read_text())
            except OSError as e:
                if e.errno == errno.EDEADLK:
                    stage_meta = DB.parent / "sync_meta_stage.json"
                    cp = subprocess.run(["/bin/cp", "-f", str(meta_file), str(stage_meta)], capture_output=True, text=True)
                    if cp.returncode == 0 and stage_meta.exists():
                        try:
                            mobile_meta = json.loads(stage_meta.read_text())
                        except Exception as je:  # noqa: BLE001
                            print(f"[sync] invalid staged sync_meta.json: {je}", file=sys.stderr)
                    stage_meta.unlink(missing_ok=True)
                if not mobile_meta:
                    mobile_meta = _read_sync_state().get("mobile_meta", {})
            except Exception as e:  # noqa: BLE001
                print(f"[sync] invalid sync_meta.json: {e}", file=sys.stderr)
                mobile_meta = _read_sync_state().get("mobile_meta", {})

        if not drive_db.exists():
            state = _read_sync_state()
            return {
                "ok": False,
                "synced": False,
                "reason": "Waiting for upload from Android app to VCP_Sync/paper.db",
                "drive_dir": str(drive_dir),
                "drive_db_exists": False,
                "mobile_meta": mobile_meta,
                **state,
                **_sync_freshness(mobile_meta, now_dt),
            }

        stat = drive_db.stat()
        state = _read_sync_state()
        last_mtime = state.get("drive_mtime", 0.0)
        last_size = state.get("drive_size", 0)

        if stat.st_size == 0:
            return {
                "ok": False,
                "synced": False,
                "reason": "Google Drive paper.db is 0 bytes (upload incomplete)",
                "drive_dir": str(drive_dir),
                "drive_db_exists": True,
                "mobile_meta": mobile_meta,
                **state,
                **_sync_freshness(mobile_meta, now_dt),
            }

        if not force and DB.exists() and stat.st_mtime <= last_mtime and stat.st_size == last_size:
            return {
                "ok": True,
                "synced": False,
                "reason": "Up to date",
                "drive_dir": str(drive_dir),
                "drive_db_exists": True,
                "mobile_meta": mobile_meta,
                **state,
                **_sync_freshness(mobile_meta, now_dt),
            }

        # Stage Drive file locally first (avoids CloudStorage SQLite disk I/O error), then verify integrity
        stage_db = DB.parent / "paper_drive_stage.db"
        tmp_db = DB.parent / "paper_sync_tmp.db"
        try:
            DB.parent.mkdir(parents=True, exist_ok=True)
            _copy_drive_file_local(drive_db, stage_db)

            with sqlite3.connect(stage_db) as src:
                chk = src.execute("PRAGMA quick_check;").fetchone()
                if not chk or chk[0] != "ok":
                    raise RuntimeError(f"SQLite quick_check failed: {chk}")
                with sqlite3.connect(tmp_db) as dst:
                    src.backup(dst)
            stage_db.unlink(missing_ok=True)

            # Backup existing local DB before replacing
            if DB.exists():
                BACKUPS_DIR.mkdir(parents=True, exist_ok=True)
                ts_tag = now_dt.strftime("%Y%m%d_%H%M%S")
                backup_path = BACKUPS_DIR / f"paper_pre_sync_{ts_tag}.db"
                with sqlite3.connect(DB) as cur_src, sqlite3.connect(backup_path) as b_dst:
                    cur_src.backup(b_dst)
                # Keep only the 5 most recent sync backups
                old_backups = sorted(BACKUPS_DIR.glob("paper_pre_sync_*.db"), reverse=True)
                for ob in old_backups[5:]:
                    ob.unlink(missing_ok=True)

            os.replace(tmp_db, DB)
            now_ist = now_dt.strftime("%Y-%m-%d %H:%M:%S IST")
            new_state = {
                "drive_mtime": stat.st_mtime,
                "drive_size": stat.st_size,
                "last_pulled_at": now_ist,
                "mobile_meta": mobile_meta,
            }
            _write_sync_state(new_state)
            return {
                "ok": True,
                "synced": True,
                "reason": "Pulled latest snapshot from Google Drive",
                "drive_dir": str(drive_dir),
                "drive_db_exists": True,
                **new_state,
                **_sync_freshness(mobile_meta, now_dt),
            }
        except Exception as e:  # noqa: BLE001
            stage_db.unlink(missing_ok=True)
            if tmp_db.exists():
                tmp_db.unlink(missing_ok=True)
            return {
                "ok": False,
                "synced": False,
                "reason": f"Sync error: {e}",
                "drive_dir": str(drive_dir),
                "drive_db_exists": True,
                "mobile_meta": mobile_meta,
                **state,
                **_sync_freshness(mobile_meta, now_dt),
            }


def _rewrite_chart_urls(obj):
    """Convert local filesystem reports/dossier paths to HTTP URLs served by this server."""
    if isinstance(obj, dict):
        out = {}
        for k, v in obj.items():
            if k == "chart_path" and isinstance(v, str) and v:
                try:
                    rel = Path(v).resolve().relative_to(REPORTS.resolve())
                    out[k] = "/" + rel.as_posix()
                except Exception:
                    out[k] = ""
            else:
                out[k] = _rewrite_chart_urls(v)
        return out
    if isinstance(obj, list):
        return [_rewrite_chart_urls(x) for x in obj]
    return obj


def build_web_status(force_sync: bool = False) -> dict:
    sync_info = sync_from_drive(force=force_sync)
    raw = json.loads(app_entry.get_status(str(ROOT)))
    data = _rewrite_chart_urls(raw)
    data["sync_info"] = {
        **sync_info,
        "readonly_mirror": True,
        "source_of_truth": "Android App",
    }
    return data


def is_safe_report_path(url_path: str) -> bool:
    """Allow static GETs only inside reports/ (prevents reading paper.db, config/, .git/)."""
    clean = urlparse(url_path).path
    if not clean.startswith("/reports/"):
        return False
    rel = clean[len("/reports/"):].lstrip("/")
    if not rel:
        return False
    try:
        resolved = (REPORTS / rel).resolve()
        return resolved.is_relative_to(REPORTS.resolve())
    except Exception:
        return False


class Handler(SimpleHTTPRequestHandler):
    def __init__(self, *a, **kw):
        super().__init__(*a, directory=str(REPORTS), **kw)

    def log_message(self, *a):  # quiet
        pass

    def _json(self, obj, code=200):
        body = json.dumps(obj, default=str).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _html(self, path: Path):
        body = path.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def end_headers(self):
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "SAMEORIGIN")
        if self.path.endswith(".html") or self.path == "/":
            self.send_header("Cache-Control", "no-store")
        super().end_headers()

    def do_GET(self):
        try:
            self._handle_get()
        except Exception as exc:
            self._json({"ok": False, "error": str(exc)}, 500)

    def _handle_get(self):
        if self.path in ("/", "", "/dashboard.html", "/index.html"):
            if WEB_DASHBOARD_HTML.exists():
                return self._html(WEB_DASHBOARD_HTML)
        if self.path.startswith("/api/app-status"):
            return self._json(build_web_status(force_sync=False))
        if self.path.startswith("/api/check-stock"):
            qs = parse_qs(urlparse(self.path).query)
            sym = (qs.get("symbol") or [""])[0]
            return self._json(json.loads(app_entry.analyze_single_stock(str(ROOT), sym)))
        if self.path.startswith("/api/chart-data"):
            qs = parse_qs(urlparse(self.path).query)
            sym = (qs.get("symbol") or [""])[0]
            rng = (qs.get("range") or ["6mo"])[0]
            return self._json(json.loads(app_entry.get_stock_chart_data(str(ROOT), sym, rng)))
        if self.path.startswith("/api/kite-tokens"):
            return self._json({"tokens": get_kite_nse_tokens()})
        if self.path.startswith("/api/deep-prompt"):
            qs = parse_qs(urlparse(self.path).query)
            sym = (qs.get("symbol") or [""])[0]
            return self._json({"success": True, "symbol": sym.upper(), "prompt": app_entry.export_deep_ai_prompt(str(ROOT), sym)})
        if self.path.startswith("/api/reports"):
            return self._json(json.loads(app_entry.get_reports(str(ROOT))))
        if self.path.startswith("/api/error-logs"):
            return self._json(json.loads(app_entry.get_error_logs(str(ROOT))))
        if self.path.startswith("/api/alerts"):
            return self._json(json.loads(app_entry.get_price_alerts(str(ROOT))))
        if self.path.startswith("/api/agent/prompt"):
            return self._json({"ok": True, "prompt": app_entry.export_agent_prompt_text(str(ROOT))})
        if self.path.startswith("/api/export-tv-watchlist"):
            payload = json.loads(app_entry.export_tradingview_watchlist(str(ROOT)))
            if "save=1" in self.path and payload.get("ok") and payload.get("text"):
                out_path = ROOT / "reports" / "vcp_tradingview_watchlist.txt"
                out_path.parent.mkdir(parents=True, exist_ok=True)
                out_path.write_text(payload["text"], encoding="utf-8")
                payload["saved_path"] = str(out_path)
            return self._json(payload)
        if self.path.startswith("/api/status"):
            sync_info = sync_from_drive(force=False)
            return self._json({
                "server": True,
                "readonly_mirror": True,
                "today": datetime.now(IST).strftime("%Y-%m-%d"),
                "sync": sync_info,
            })
        if is_safe_report_path(self.path):
            return super().do_GET()
        return self._json({"error": "not found"}, 404)

    def do_POST(self):
        try:
            self._handle_post()
        except Exception as exc:
            self._json({"ok": False, "error": str(exc)}, 500)

    def _handle_post(self):
        origin = self.headers.get("Origin")
        if self.headers.get("X-VCP") != "1" or (origin and origin not in ALLOWED_ORIGINS):
            return self._json({"error": "forbidden"}, 403)
        if self.path == "/api/sync-drive":
            return self._json(build_web_status(force_sync=True))
        if self.path == "/api/reports/generate":
            return self._json(json.loads(app_entry.generate_eod_report(str(ROOT), send_push=False)))
        if self.path == "/api/error-logs/clear":
            return self._json(json.loads(app_entry.clear_error_logs(str(ROOT))))
        if self.path == "/api/agent/run":
            return self._json(json.loads(app_entry.run_agent_daily(str(ROOT))))
        if self.path == "/api/agent/review-lesson":
            length = int(self.headers.get("Content-Length") or 0)
            raw_body = self.rfile.read(length).decode("utf-8") if length > 0 else "{}"
            body = json.loads(raw_body) if raw_body.strip() else {}
            return self._json(json.loads(app_entry.review_agent_lesson(str(ROOT), int(body.get("id") or 0), bool(body.get("approve", True)))))
        if self.path == "/api/agent/apply":
            length = int(self.headers.get("Content-Length") or 0)
            raw_body = self.rfile.read(length).decode("utf-8") if length > 0 else "{}"
            try:
                body = json.loads(raw_body)
            except Exception:
                body = {}
            resp_txt = str(body.get("response_text") or "")
            return self._json(json.loads(app_entry.apply_agent_prompt_response(str(ROOT), resp_txt)))
        if self.path == "/api/agent/reset":
            return self._json(json.loads(app_entry.reset_agent_book(str(ROOT))))
        if self.path in ("/api/alerts/save", "/api/alerts/toggle", "/api/alerts/delete"):
            length = int(self.headers.get("Content-Length") or 0)
            raw_body = self.rfile.read(length).decode("utf-8") if length > 0 else "{}"
            try:
                body = json.loads(raw_body)
            except Exception:
                body = {}
            if self.path == "/api/alerts/save":
                return self._json(json.loads(app_entry.save_price_alert(str(ROOT), json.dumps(body))))
            if self.path == "/api/alerts/toggle":
                return self._json(json.loads(app_entry.toggle_price_alert(str(ROOT), int(body.get("id") or 0), bool(body.get("enabled", True)))))
            return self._json(json.loads(app_entry.delete_price_alert(str(ROOT), int(body.get("id") or 0))))
        if self.path in ("/api/run-today", "/api/ai-review", "/api/sync-broker"):
            return self._json({
                "disabled": True,
                "error": "Mac webview is a read-only mirror. Run scans & trades from your Android app.",
            }, 403)
        return self._json({"error": "not found"}, 404)


def _bg_sync_loop():
    """Keep Mac local DB warm in the background whenever Drive receives a newer snapshot."""
    while True:
        try:
            sync_from_drive(force=False)
        except Exception as e:  # noqa: BLE001
            print(f"[bg_sync] error: {e}", file=sys.stderr)
        time.sleep(60)


def main():
    os.chdir(ROOT)
    REPORTS.mkdir(exist_ok=True)
    sync_from_drive(force=False)
    threading.Thread(target=_bg_sync_loop, daemon=True).start()
    srv = ThreadingHTTPServer((HOST, PORT), Handler)
    print(f"dashboard (read-only mobile mirror): http://{HOST}:{PORT}/")
    srv.serve_forever()


if __name__ == "__main__":
    main()
