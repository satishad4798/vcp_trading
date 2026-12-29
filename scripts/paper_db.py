"""SQLite storage for the paper-trading account. Schema + small helpers."""
from __future__ import annotations

import json
import os
import sqlite3
from datetime import datetime
from pathlib import Path

ROOT = Path(os.environ.get("VCP_DATA_DIR", Path(__file__).resolve().parent.parent))
DEFAULT_DB = Path(os.environ.get("VCP_DB_PATH", ROOT / "data" / "paper" / "paper.db"))

SCHEMA = """
CREATE TABLE IF NOT EXISTS runs (
    run_date TEXT PRIMARY KEY,           -- trading date the run represents
    ts TEXT, mode TEXT,                  -- live / replay
    strategy_version TEXT, params_hash TEXT, params_json TEXT,
    market_state TEXT, bench_close REAL, universe INTEGER,
    late_run INTEGER DEFAULT 0, vol_fraction REAL,
    status TEXT, error TEXT, summary TEXT
);
CREATE TABLE IF NOT EXISTS signals (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    run_date TEXT, symbol TEXT, strategy_version TEXT, params_hash TEXT,
    action TEXT, close REAL, pivot REAL, entry REAL, stop REAL, stop_pct REAL,
    tt TEXT, rs REAL, contractions TEXT, n_contractions INTEGER, last_contraction REAL,
    vol_dryup REAL, vol_ratio REAL, base_days INTEGER, bo_days INTEGER, vcp_score INTEGER,
    market_state TEXT, note TEXT, taken INTEGER DEFAULT 0,
    -- forward outcomes (shadow tracking), filled later
    ret_5d REAL, ret_10d REAL, ret_20d REAL, mfe_20 REAL, mae_20 REAL,
    pivot_hit INTEGER, sim_outcome TEXT, outcome_done INTEGER DEFAULT 0,
    UNIQUE(run_date, symbol)
);
CREATE TABLE IF NOT EXISTS orders (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    symbol TEXT, kind TEXT, trigger REAL, stop REAL, pivot REAL,
    created TEXT, expires TEXT, status TEXT, status_date TEXT, reason TEXT,
    signal_id INTEGER, trade_id INTEGER, setup_json TEXT, strategy_version TEXT
);
CREATE TABLE IF NOT EXISTS trades (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    symbol TEXT, strategy_version TEXT, params_hash TEXT, entry_type TEXT,
    entry_date TEXT, entry_price REAL, qty_initial INTEGER, qty_open INTEGER,
    initial_stop REAL, current_stop REAL, stop_reason TEXT, pivot REAL,
    market_state TEXT, setup_json TEXT,
    status TEXT,                          -- OPEN / CLOSED
    exit_date TEXT, avg_exit_price REAL, exit_reason TEXT,
    realized_pnl REAL DEFAULT 0, fees REAL DEFAULT 0, r_multiple REAL,
    max_price REAL, min_price REAL, mfe_pct REAL, mae_pct REAL,
    holding_days INTEGER, partials INTEGER DEFAULT 0, hold_until TEXT, last_update TEXT,
    account TEXT DEFAULT 'MOCK'          -- MOCK / REAL
);
CREATE TABLE IF NOT EXISTS trade_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    run_date TEXT, trade_id INTEGER, order_id INTEGER, symbol TEXT,
    event TEXT, price REAL, qty INTEGER, cash_delta REAL DEFAULT 0, fees REAL DEFAULT 0,
    note TEXT
);
CREATE TABLE IF NOT EXISTS notifications (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    created_at TEXT,
    date_group TEXT,
    title TEXT,
    body TEXT,
    category TEXT,
    symbol TEXT,
    is_read INTEGER DEFAULT 0
);
CREATE TABLE IF NOT EXISTS reports (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    report_date TEXT,
    report_type TEXT DEFAULT 'EOD',
    title TEXT,
    summary_text TEXT,
    payload_json TEXT,
    created_at TEXT,
    UNIQUE(report_date, report_type)
);
CREATE TABLE IF NOT EXISTS ai_reviews (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    review_date TEXT, symbol TEXT, grade TEXT,          -- A+ / A / B / C / PASS
    verdict TEXT,                                        -- BUY_NOW / BUY_STOP / WAIT / HOLD / TRIM / SELL / PASS
    entry REAL, stop REAL, target REAL, size_mult REAL,  -- size_mult: fraction of the standard 1%-risk size
    conviction INTEGER, scores_json TEXT, thesis TEXT, risks TEXT, invalidation TEXT,
    catalyst TEXT,                                       -- 1-line earnings & news highlight
    UNIQUE(review_date, symbol)
);
CREATE TABLE IF NOT EXISTS ai_briefs (
    review_date TEXT PRIMARY KEY,
    market_brief TEXT,
    portfolio_advice TEXT,
    created_at TEXT
);
CREATE TABLE IF NOT EXISTS real_ai_reviews (
    review_date TEXT,
    symbol TEXT,
    action TEXT,
    action_summary TEXT,
    hold_horizon TEXT,
    volume_price_action TEXT,
    stop_plan TEXT,
    detailed_review TEXT,
    entry_price REAL,
    current_price REAL,
    pnl_pct REAL,
    created_at TEXT,
    PRIMARY KEY(review_date, symbol)
);
CREATE TABLE IF NOT EXISTS deep_ai_reviews (
    review_date TEXT,
    symbol TEXT,
    grade TEXT,
    verdict TEXT,
    target TEXT,
    setup_summary TEXT,
    volume_price_analysis TEXT,
    earnings_financials TEXT,
    news_catalysts TEXT,
    hold_exit_plan TEXT,
    failure_risk TEXT,
    detailed_report TEXT,
    created_at TEXT,
    PRIMARY KEY(review_date, symbol)
);
CREATE TABLE IF NOT EXISTS equity (
    run_date TEXT PRIMARY KEY, cash REAL, positions_value REAL, equity REAL,
    exposure_pct REAL, open_positions INTEGER, realized_pnl REAL, unrealized_pnl REAL,
    bench_close REAL
);
CREATE TABLE IF NOT EXISTS shadow_trades (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    symbol TEXT,
    setup_date TEXT,          -- Date first suggested on sam47
    trigger_date TEXT,        -- Exact date High crossed pivot (or NULL if pending)
    pivot REAL,               -- Entry trigger price
    stop REAL,                -- Initial stop-loss
    stop_pct REAL,            -- Risk % (e.g. 7.5%)
    vcp_score INTEGER,        -- VCP quality score (0-100)
    rs_rating REAL,           -- Relative strength rating
    contractions TEXT,        -- e.g. "28% -> 12% -> 6%"
    status TEXT,              -- 'PENDING', 'IN_BUY_ZONE', 'EXTENDED', 'STOPPED_OUT', 'TARGET_HIT'
    status_note TEXT,         -- Human-readable explanation
    current_price REAL,       -- Latest LTP
    current_pnl_pct REAL,     -- (LTP - pivot) / pivot * 100
    current_r REAL,           -- Current R-multiple return
    peak_gain_pct REAL,       -- Max Favorable Excursion (MFE: highest high achieved)
    max_drawdown_pct REAL,    -- Max Adverse Excursion (MAE: lowest low reached)
    exit_date TEXT,           -- Date stopped out or closed
    exit_reason TEXT,         -- 'STOP', 'TARGET_2R', 'EXPIRED_15D'
    account_held TEXT,        -- 'REAL', 'MOCK', or 'NONE'
    last_updated TEXT,
    UNIQUE(symbol, setup_date)
);
CREATE TABLE IF NOT EXISTS real_monitor_state (
    run_date TEXT,
    symbol TEXT,
    last_move_bucket INTEGER DEFAULT 0,
    last_alert_types TEXT DEFAULT '',
    last_price REAL,
    updated_at TEXT,
    PRIMARY KEY(run_date, symbol)
);
CREATE TABLE IF NOT EXISTS seen_news (
    title_hash TEXT PRIMARY KEY,
    symbol TEXT,
    title TEXT,
    link TEXT,
    pub_date TEXT,
    is_high_impact INTEGER DEFAULT 0,
    first_seen TEXT,
    sentiment TEXT,
    is_critical INTEGER DEFAULT 0,
    ai_scored INTEGER DEFAULT 0,
    dismissed INTEGER DEFAULT 0,
    scope TEXT DEFAULT 'HOLDING',
    summary TEXT DEFAULT ''
);
CREATE TABLE IF NOT EXISTS ad_hoc_checks (
    symbol TEXT PRIMARY KEY,
    checked_at TEXT,
    payload_json TEXT
);
CREATE TABLE IF NOT EXISTS meta (
    key TEXT PRIMARY KEY,
    value TEXT
);
CREATE TABLE IF NOT EXISTS symbol_meta (
    symbol TEXT PRIMARY KEY,
    company_name TEXT,
    updated_at TEXT
);
CREATE TABLE IF NOT EXISTS favorites (
    symbol TEXT PRIMARY KEY,
    added_at TEXT,
    source TEXT DEFAULT 'MANUAL',
    snapshot_json TEXT
);
CREATE TABLE IF NOT EXISTS action_log (
    symbol TEXT,
    action TEXT,
    dismissed_at TEXT,
    last_pushed_at TEXT,
    PRIMARY KEY(symbol, action)
);
CREATE TABLE IF NOT EXISTS stock_notes (
    symbol TEXT PRIMARY KEY,
    note TEXT,
    updated_at TEXT
);
CREATE TABLE IF NOT EXISTS app_error_logs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    created_at TEXT NOT NULL,
    source TEXT NOT NULL,
    message TEXT NOT NULL,
    details TEXT DEFAULT ''
);
CREATE TABLE IF NOT EXISTS price_alerts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    symbol TEXT NOT NULL,
    name TEXT DEFAULT '',
    condition TEXT NOT NULL,
    target_value REAL NOT NULL,
    baseline_price REAL DEFAULT 0.0,
    repeat_mode TEXT DEFAULT 'ONE_TIME',
    enabled INTEGER DEFAULT 1,
    is_triggered_state INTEGER DEFAULT 0,
    triggered_count INTEGER DEFAULT 0,
    last_triggered_at TEXT DEFAULT '',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS price_alert_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    alert_id INTEGER,
    symbol TEXT NOT NULL,
    alert_name TEXT DEFAULT '',
    condition TEXT NOT NULL,
    target_value REAL NOT NULL,
    triggered_price REAL NOT NULL,
    triggered_at TEXT NOT NULL,
    message TEXT DEFAULT ''
);
CREATE TABLE IF NOT EXISTS post_exit_tracking (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    trade_id INTEGER UNIQUE,
    symbol TEXT NOT NULL,
    exit_date TEXT NOT NULL,
    exit_price REAL NOT NULL,
    exit_qty INTEGER NOT NULL,
    exit_reason TEXT DEFAULT 'CLOSED',
    entry_price REAL DEFAULT 0.0,
    realized_pnl REAL DEFAULT 0.0,
    track_until TEXT NOT NULL,
    last_price REAL NOT NULL,
    high_after_exit REAL NOT NULL,
    low_after_exit REAL NOT NULL,
    high_date TEXT DEFAULT '',
    low_date TEXT DEFAULT '',
    last_checked_at TEXT DEFAULT '',
    status TEXT DEFAULT 'ACTIVE',
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS news_sources (
    source_name TEXT PRIMARY KEY,
    is_blocked INTEGER DEFAULT 0,
    seen_count INTEGER DEFAULT 0,
    last_seen TEXT DEFAULT ''
);
"""


def connect(path: str | Path = DEFAULT_DB) -> sqlite3.Connection:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(path)
    conn.row_factory = sqlite3.Row
    conn.executescript(SCHEMA)
    # Safe migrations: ensure 'account' and 'target_pct' columns exist on trades
    cols = [r[1] for r in conn.execute("PRAGMA table_info(trades)").fetchall()]
    if "account" not in cols:
        conn.execute("ALTER TABLE trades ADD COLUMN account TEXT DEFAULT 'MOCK'")
    if "target_pct" not in cols:
        conn.execute("ALTER TABLE trades ADD COLUMN target_pct REAL")
    ai_cols = [r[1] for r in conn.execute("PRAGMA table_info(ai_reviews)").fetchall()]
    if "catalyst" not in ai_cols:
        conn.execute("ALTER TABLE ai_reviews ADD COLUMN catalyst TEXT")
    rai_cols = [r[1] for r in conn.execute("PRAGMA table_info(real_ai_reviews)").fetchall()]
    if "action_summary" not in rai_cols:
        conn.execute("ALTER TABLE real_ai_reviews ADD COLUMN action_summary TEXT")
    sn_cols = [r[1] for r in conn.execute("PRAGMA table_info(seen_news)").fetchall()]
    for col_name, col_def in (
        ("sentiment", "TEXT"),
        ("is_critical", "INTEGER DEFAULT 0"),
        ("ai_scored", "INTEGER DEFAULT 0"),
        ("dismissed", "INTEGER DEFAULT 0"),
        ("scope", "TEXT DEFAULT 'HOLDING'"),
        ("summary", "TEXT DEFAULT ''"),
    ):
        if col_name not in sn_cols:
            conn.execute(f"ALTER TABLE seen_news ADD COLUMN {col_name} {col_def}")
    sm_cols = [r[1] for r in conn.execute("PRAGMA table_info(symbol_meta)").fetchall()]
    if "sector" not in sm_cols:
        conn.execute("ALTER TABLE symbol_meta ADD COLUMN sector TEXT DEFAULT ''")
    if "next_earnings_date" not in sm_cols:
        conn.execute("ALTER TABLE symbol_meta ADD COLUMN next_earnings_date TEXT DEFAULT ''")
    if "earnings_updated_at" not in sm_cols:
        conn.execute("ALTER TABLE symbol_meta ADD COLUMN earnings_updated_at TEXT DEFAULT ''")
    if not conn.execute("SELECT 1 FROM news_sources LIMIT 1").fetchone():
        for default_blocked in DEFAULT_BLOCKED_NEWS_SOURCES:
            conn.execute(
                "INSERT OR IGNORE INTO news_sources(source_name, is_blocked, seen_count, last_seen) VALUES(?, 1, 0, '')",
                (default_blocked,),
            )
    # One-time backfill for REAL trades closed in the last 30 days (never re-adds manually deleted rows)
    try:
        bf_done = conn.execute("SELECT 1 FROM meta WHERE key='post_exit_backfill_v1'").fetchone()
        if not bf_done:
            from datetime import datetime, timedelta
            cutoff = (datetime.now().date() - timedelta(days=30)).strftime("%Y-%m-%d")
            recent_closed = conn.execute(
                """SELECT id, symbol, exit_date, avg_exit_price, qty_initial, exit_reason, entry_price, realized_pnl
                   FROM trades
                   WHERE account='REAL' AND status='CLOSED' AND COALESCE(exit_date, '') >= ?
                     AND COALESCE(avg_exit_price, 0) > 0 AND COALESCE(qty_initial, 0) > 0
                   ORDER BY exit_date DESC, id DESC""",
                (cutoff,),
            ).fetchall()
            seen_sym_date: set[tuple[str, str]] = set()
            for tr in recent_closed:
                key = (str(tr["symbol"] or "").upper(), str(tr["exit_date"] or "")[:10])
                if key in seen_sym_date:
                    continue
                seen_sym_date.add(key)
                enroll_post_exit_tracking(
                    conn,
                    trade_id=int(tr["id"]),
                    symbol=tr["symbol"],
                    exit_date=tr["exit_date"],
                    exit_price=float(tr["avg_exit_price"]),
                    exit_qty=int(tr["qty_initial"]),
                    exit_reason=str(tr["exit_reason"] or "CLOSED"),
                    entry_price=float(tr["entry_price"] or 0.0),
                    realized_pnl=float(tr["realized_pnl"] or 0.0),
                )
            conn.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('post_exit_backfill_v1', '1')")
            conn.commit()
    except Exception:
        pass
    return conn


SUPPRESS_DAYS = 3


def normalize_action(raw_act: str) -> str:
    a = (raw_act or "").upper().strip()
    if a in ("EXIT", "SELL"):
        return "EXIT"
    if a in ("RAISE_STOP", "STOP_MOVE", "MOVE_STOP", "TRAIL_STOP"):
        return "RAISE_STOP"
    if a in ("PARTIAL_TRIM", "BOOK_PROFIT", "TRIM", "PARTIAL_SELL"):
        return "PARTIAL_TRIM"
    if a in ("ADD_MORE", "PYRAMID", "ADD"):
        return "ADD_MORE"
    return "HOLD"


def mark_action(conn, symbol: str, action: str, now: datetime, column: str):
    """Stamp action_log.dismissed_at or action_log.last_pushed_at."""
    assert column in ("dismissed_at", "last_pushed_at")
    conn.execute(
        f"INSERT INTO action_log(symbol, action, {column}) VALUES(?,?,?) "
        f"ON CONFLICT(symbol, action) DO UPDATE SET {column}=excluded.{column}",
        (symbol.upper(), normalize_action(action), now.strftime("%Y-%m-%d %H:%M:%S")),
    )


def is_suppressed(conn, symbol: str, action: str, now: datetime, for_push: bool = False) -> bool:
    """True if this action was dismissed (or, for pushes, already pushed) recently.
    EXIT is hidden only for the rest of the day it was dismissed, and never by an earlier push."""
    act = normalize_action(action)
    row = conn.execute("SELECT * FROM action_log WHERE symbol=? AND action=?", (symbol.upper(), act)).fetchone()
    if not row:
        return False
    stamps = [row["dismissed_at"]]
    if for_push and act != "EXIT":
        stamps.append(row["last_pushed_at"])
    days = 1 if act == "EXIT" else SUPPRESS_DAYS
    return any(s and (now.date() - datetime.strptime(s[:10], "%Y-%m-%d").date()).days < days for s in stamps)


def gtt_info(setup: dict) -> dict | None:
    """Active Kite stop GTT stored in a trade's setup_json, or None."""
    gid = setup.get("kite_gtt_id")
    if not gid:
        return None
    return {
        "id": gid,
        "trigger": setup.get("kite_gtt_trigger"),
        "limit": setup.get("kite_gtt_stop"),
        "qty": setup.get("kite_gtt_qty"),
        "count": setup.get("kite_gtt_count") or 1,
        "trailing_auto": bool(setup.get("kite_gtt_trailing")),
        "trailing": bool(setup.get("kite_gtt_trailing")) or setup.get("kite_gtt_trailing_id") == gid,
    }


def trade_gtt(trade) -> dict | None:
    try:
        setup = json.loads(trade["setup_json"] or "{}")
    except Exception:
        return None
    return gtt_info(setup) if isinstance(setup, dict) else None


def cash(conn, capital: float) -> float:
    return capital + (conn.execute("SELECT COALESCE(SUM(cash_delta),0) FROM trade_events").fetchone()[0])


def log_event(conn, run_date, symbol, event, price=None, qty=None, cash_delta=0.0, fees=0.0,
              note="", trade_id=None, order_id=None):
    conn.execute("INSERT INTO trade_events(run_date,trade_id,order_id,symbol,event,price,qty,cash_delta,fees,note)"
                 " VALUES(?,?,?,?,?,?,?,?,?,?)",
                 (run_date, trade_id, order_id, symbol, event, price, qty, cash_delta, fees, note))


def open_trades(conn, account: str = "MOCK"):
    return conn.execute("SELECT * FROM trades WHERE status='OPEN' AND COALESCE(account,'MOCK')=? ORDER BY entry_date",
                        (account,)).fetchall()


def open_orders(conn):
    return conn.execute("SELECT * FROM orders WHERE status='OPEN' ORDER BY created").fetchall()


def dumps(o) -> str:
    return json.dumps(o, default=lambda x: x.item() if hasattr(x, "item") else str(x))


# ------------------------------------------------------------------ setup identity / lifecycle
ACTIONABLE = ("BUY", "BUY (weak vol)", "WAIT-TRIGGER")
SAME_PIVOT_TOL = 0.01  # a setup = symbol + pivot; pivots within 1% are the same base


def same_pivot(a, b) -> bool:
    return bool(a and b) and abs(a / b - 1) <= SAME_PIVOT_TOL


def setup_history(conn, symbol: str, pivot: float | None, upto: str) -> dict:
    """When was THIS setup (same symbol + pivot) first suggested, and on how many run days."""
    rows = conn.execute(f"SELECT run_date, pivot FROM signals WHERE symbol=? AND run_date<=? AND action IN "
                        f"({','.join('?' * len(ACTIONABLE))}) ORDER BY run_date",
                        (symbol, upto, *ACTIONABLE)).fetchall()
    same = [r["run_date"] for r in rows if same_pivot(r["pivot"], pivot)]
    return {"first_seen": same[0] if same else upto, "days_listed": len(set(same) | {upto})}  # incl. today once


def symbol_status(conn, symbol: str, d: str, pivot: float | None = None) -> dict:
    """Lifecycle of a symbol on date d:
    ACTIVE TRADE (held) / PENDING ORDER / ALREADY TRADED (same pivot closed before) / NEW (first suggested today)
    / REPEAT (suggested on earlier days, not taken)."""
    t = conn.execute("SELECT entry_date, entry_price FROM trades WHERE symbol=? AND status='OPEN'", (symbol,)).fetchone()
    if t:
        return {"status": "ACTIVE TRADE", "since": t["entry_date"], "text": f"Active trade since {t['entry_date']}"}
    o = conn.execute("SELECT created FROM orders WHERE symbol=? AND status='OPEN'", (symbol,)).fetchone()
    if o:
        return {"status": "PENDING ORDER", "since": o["created"], "text": f"Buy-stop order open since {o['created']}"}
    for c in conn.execute("SELECT pivot, exit_date, exit_reason, r_multiple FROM trades WHERE symbol=? AND "
                          "status='CLOSED' ORDER BY exit_date DESC", (symbol,)):
        if same_pivot(c["pivot"], pivot):
            return {"status": "ALREADY TRADED", "since": c["exit_date"],
                    "text": f"This setup was already traded (exit {c['exit_date']}, {c['exit_reason']}, "
                            f"{c['r_multiple']:+.2f}R) - needs a NEW base/pivot before buying again"}
    h = setup_history(conn, symbol, pivot, d)
    if h["first_seen"] >= d:
        return {"status": "NEW", "since": d, "text": "New setup today"}
    return {"status": "REPEAT", "since": h["first_seen"],
            "text": f"Same setup suggested since {h['first_seen']} (day {h['days_listed']} on the list) - not new"}


def log_app_error(conn: sqlite3.Connection, source: str, message: str, details: str = "") -> None:
    """Persist an application error (capped at last 50 entries) for Settings -> Error Logs."""
    try:
        from datetime import datetime
        now_iso = datetime.now().isoformat(timespec="seconds")
        conn.execute(
            "INSERT INTO app_error_logs (created_at, source, message, details) VALUES (?, ?, ?, ?)",
            (now_iso, str(source)[:40], str(message)[:500], str(details)[:2000]),
        )
        conn.execute(
            "DELETE FROM app_error_logs WHERE id NOT IN (SELECT id FROM app_error_logs ORDER BY id DESC LIMIT 50)"
        )
        conn.commit()
    except Exception:
        pass


def get_error_logs(conn: sqlite3.Connection, limit: int = 50) -> list[dict]:
    try:
        rows = conn.execute(
            "SELECT id, created_at, source, message, details FROM app_error_logs ORDER BY id DESC LIMIT ?",
            (int(limit),),
        ).fetchall()
        return [dict(r) for r in rows]
    except Exception:
        return []


def clear_error_logs(conn: sqlite3.Connection) -> None:
    try:
        conn.execute("DELETE FROM app_error_logs")
        conn.commit()
    except Exception:
        pass


def save_price_alert(conn: sqlite3.Connection, payload: dict) -> dict:
    from datetime import datetime
    now_iso = datetime.now().isoformat(timespec="seconds")
    sym = str(payload.get("symbol") or "").upper().strip()
    if not sym:
        raise ValueError("symbol is required")
    cond = str(payload.get("condition") or "ABOVE").upper().strip()
    if cond not in ("ABOVE", "BELOW", "PCT_UP", "PCT_DOWN"):
        raise ValueError(f"Unsupported condition: {cond}")
    target = float(payload.get("target_value") or 0.0)
    if target <= 0:
        raise ValueError("target_value must be > 0")
    baseline = float(payload.get("baseline_price") or 0.0)
    repeat_mode = str(payload.get("repeat_mode") or "ONE_TIME").upper().strip()
    if repeat_mode not in ("ONE_TIME", "REPEAT_UNTIL_OFF"):
        repeat_mode = "ONE_TIME"
    name = str(payload.get("name") or f"{sym} {cond} {target}").strip()
    enabled = 1 if payload.get("enabled", True) else 0
    alert_id = payload.get("id")
    if alert_id:
        conn.execute(
            """UPDATE price_alerts
               SET symbol=?, name=?, condition=?, target_value=?, baseline_price=?,
                   repeat_mode=?, enabled=?, is_triggered_state=0, updated_at=?
               WHERE id=?""",
            (sym, name, cond, target, baseline, repeat_mode, enabled, now_iso, int(alert_id)),
        )
        aid = int(alert_id)
    else:
        cur = conn.execute(
            """INSERT INTO price_alerts
               (symbol, name, condition, target_value, baseline_price, repeat_mode,
                enabled, is_triggered_state, triggered_count, last_triggered_at, created_at, updated_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, '', ?, ?)""",
            (sym, name, cond, target, baseline, repeat_mode, enabled, now_iso, now_iso),
        )
        aid = cur.lastrowid
    conn.commit()
    row = conn.execute("SELECT * FROM price_alerts WHERE id=?", (aid,)).fetchone()
    return dict(row) if row else {"id": aid}


def get_price_alerts(conn: sqlite3.Connection, enabled_only: bool = False) -> list[dict]:
    try:
        q = "SELECT * FROM price_alerts"
        if enabled_only:
            q += " WHERE enabled=1"
        q += " ORDER BY enabled DESC, id DESC"
        return [dict(r) for r in conn.execute(q).fetchall()]
    except Exception:
        return []


def toggle_price_alert(conn: sqlite3.Connection, alert_id: int, enabled: bool) -> None:
    from datetime import datetime
    now_iso = datetime.now().isoformat(timespec="seconds")
    conn.execute(
        "UPDATE price_alerts SET enabled=?, is_triggered_state=0, updated_at=? WHERE id=?",
        (1 if enabled else 0, now_iso, int(alert_id)),
    )
    conn.commit()


def delete_price_alert(conn: sqlite3.Connection, alert_id: int) -> None:
    conn.execute("DELETE FROM price_alerts WHERE id=?", (int(alert_id),))
    conn.commit()


def get_price_alert_history(conn: sqlite3.Connection, limit: int = 100) -> list[dict]:
    try:
        rows = conn.execute(
            "SELECT * FROM price_alert_history ORDER BY id DESC LIMIT ?",
            (int(limit),),
        ).fetchall()
        return [dict(r) for r in rows]
    except Exception:
        return []


def enroll_post_exit_tracking(
    conn: sqlite3.Connection,
    trade_id: int,
    symbol: str,
    exit_date: str,
    exit_price: float,
    exit_qty: int,
    exit_reason: str = "CLOSED",
    entry_price: float = 0.0,
    realized_pnl: float = 0.0,
    days: int = 30,
) -> None:
    from datetime import datetime, timedelta
    sym = str(symbol or "").upper().strip()
    px = float(exit_price or 0.0)
    qty = int(exit_qty or 0)
    if not sym or px <= 0 or qty <= 0:
        return
    try:
        ex_dt = datetime.strptime(str(exit_date)[:10], "%Y-%m-%d").date()
    except Exception:
        ex_dt = datetime.now().date()
    ex_str = ex_dt.strftime("%Y-%m-%d")
    until_str = (ex_dt + timedelta(days=int(days))).strftime("%Y-%m-%d")
    now_iso = datetime.now().isoformat(timespec="seconds")
    conn.execute(
        """INSERT OR IGNORE INTO post_exit_tracking
           (trade_id, symbol, exit_date, exit_price, exit_qty, exit_reason, entry_price, realized_pnl,
            track_until, last_price, high_after_exit, low_after_exit, high_date, low_date,
            last_checked_at, status, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?)""",
        (
            int(trade_id), sym, ex_str, round(px, 2), qty, str(exit_reason or "CLOSED"),
            round(float(entry_price or 0.0), 2), round(float(realized_pnl or 0.0), 2),
            until_str, round(px, 2), round(px, 2), round(px, 2), ex_str, ex_str, now_iso, now_iso,
        ),
    )


def get_post_exit_tracking(conn: sqlite3.Connection, active_only: bool = False) -> list[dict]:
    try:
        q = "SELECT * FROM post_exit_tracking"
        if active_only:
            q += " WHERE status='ACTIVE'"
        q += " ORDER BY CASE WHEN status='ACTIVE' THEN 0 ELSE 1 END, exit_date DESC, id DESC"
        return [dict(r) for r in conn.execute(q).fetchall()]
    except Exception:
        return []


def update_post_exit_price(
    conn: sqlite3.Connection,
    track_id: int,
    ltp: float,
    today_iso: str,
    now_ts: str,
) -> None:
    px = float(ltp or 0.0)
    if px <= 0:
        return
    row = conn.execute("SELECT * FROM post_exit_tracking WHERE id=?", (int(track_id),)).fetchone()
    if not row or row["status"] != "ACTIVE":
        return
    high_px = float(row["high_after_exit"] or px)
    low_px = float(row["low_after_exit"] or px)
    high_dt = str(row["high_date"] or today_iso)
    low_dt = str(row["low_date"] or today_iso)
    if px >= high_px:
        high_px = px
        high_dt = today_iso
    if low_px <= 0 or px <= low_px:
        low_px = px
        low_dt = today_iso
    new_status = "DONE" if str(today_iso)[:10] >= str(row["track_until"] or "")[:10] else "ACTIVE"
    conn.execute(
        """UPDATE post_exit_tracking
           SET last_price=?, high_after_exit=?, low_after_exit=?, high_date=?, low_date=?,
               last_checked_at=?, status=?
           WHERE id=?""",
        (round(px, 2), round(high_px, 2), round(low_px, 2), high_dt, low_dt, now_ts, new_status, int(track_id)),
    )


def delete_post_exit_tracking(conn: sqlite3.Connection, track_id: int) -> None:
    conn.execute("DELETE FROM post_exit_tracking WHERE id=?", (int(track_id),))
    conn.commit()


DEFAULT_BLOCKED_NEWS_SOURCES = (
    "scanx.trade",
    "univest",
    "매일경제",
    "chosunbiz",
)


def normalize_news_source(raw: str) -> str:
    s = (raw or "").strip()
    if not s:
        return ""
    s = s.lower()
    for pfx in ("https://", "http://", "www."):
        if s.startswith(pfx):
            s = s[len(pfx):]
    return s.split("/", 1)[0].strip()


def record_news_source(conn: sqlite3.Connection, source_name: str, seen_at: str = "") -> bool:
    """Record a seen news publisher/source and return True if currently blocked."""
    src = normalize_news_source(source_name)
    if not src:
        return False
    conn.execute(
        """INSERT INTO news_sources(source_name, is_blocked, seen_count, last_seen)
           VALUES(?, 0, 1, ?)
           ON CONFLICT(source_name) DO UPDATE SET
               seen_count = COALESCE(seen_count, 0) + 1,
               last_seen = CASE WHEN excluded.last_seen != '' THEN excluded.last_seen ELSE last_seen END""",
        (src, seen_at or ""),
    )
    return is_news_source_blocked(conn, src)


def is_news_source_blocked(conn: sqlite3.Connection, source_name: str) -> bool:
    src = normalize_news_source(source_name)
    if not src:
        return False
    rows = conn.execute("SELECT source_name FROM news_sources WHERE is_blocked=1").fetchall()
    for r in rows:
        pat = normalize_news_source(r["source_name"] if hasattr(r, "keys") else r[0])
        if pat and (src == pat or pat in src):
            return True
    return False


def get_news_sources(conn: sqlite3.Connection) -> list[dict]:
    rows = conn.execute(
        "SELECT source_name, is_blocked, seen_count, last_seen FROM news_sources "
        "ORDER BY is_blocked DESC, seen_count DESC, source_name ASC"
    ).fetchall()
    return [dict(r) for r in rows]


def set_news_source_blocked(conn: sqlite3.Connection, source_name: str, blocked: bool) -> None:
    src = normalize_news_source(source_name)
    if not src:
        return
    conn.execute(
        """INSERT INTO news_sources(source_name, is_blocked, seen_count, last_seen)
           VALUES(?, ?, 0, '')
           ON CONFLICT(source_name) DO UPDATE SET is_blocked=excluded.is_blocked""",
        (src, 1 if blocked else 0),
    )
    conn.commit()


def trading_days_until_inclusive(today_date, target_date_str: str) -> int | None:
    """Count Mon-Fri trading days inclusively from today_date to target_date_str.
    Mon -> Mon = 1, Mon -> Tue = 2, Mon -> Wed = 3, Fri -> Mon = 2, Fri -> Tue = 3.
    Returns None if target_date_str is empty/invalid or in the past.
    """
    from datetime import date, timedelta
    raw = str(target_date_str or "").strip()[:10]
    if not raw:
        return None
    try:
        target = date.fromisoformat(raw)
    except Exception:
        return None
    if isinstance(today_date, str):
        try:
            today_d = date.fromisoformat(today_date[:10])
        except Exception:
            return None
    else:
        today_d = today_date
    if target < today_d:
        return None
    count = 0
    cur = today_d
    while cur <= target:
        if cur.weekday() < 5:  # Mon=0 .. Fri=4
            count += 1
        cur += timedelta(days=1)
    return count if count > 0 else None


def save_symbol_earnings(conn: sqlite3.Connection, symbol: str, next_earnings_date: str, updated_at: str) -> None:
    sym = (symbol or "").strip().upper()
    if not sym:
        return
    ed = str(next_earnings_date or "").strip()[:10]
    conn.execute(
        """INSERT INTO symbol_meta(symbol, company_name, updated_at, next_earnings_date, earnings_updated_at)
           VALUES(?, '', '', ?, ?)
           ON CONFLICT(symbol) DO UPDATE SET
               next_earnings_date=excluded.next_earnings_date,
               earnings_updated_at=excluded.earnings_updated_at""",
        (sym, ed, updated_at),
    )


def get_symbol_earnings_map(conn: sqlite3.Connection) -> dict[str, dict]:
    try:
        rows = conn.execute(
            "SELECT symbol, next_earnings_date, earnings_updated_at FROM symbol_meta"
        ).fetchall()
        return {
            str(r["symbol"]).upper(): {
                "next_earnings_date": str(r["next_earnings_date"] or "").strip()[:10],
                "earnings_updated_at": str(r["earnings_updated_at"] or "").strip(),
            }
            for r in rows
            if r["symbol"]
        }
    except Exception:
        return {}
