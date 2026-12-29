"""Isolated SQLite tables & helpers for the Autonomous Trading Agent.

Strictly separated from manual/real portfolio (`trades`, `orders`) and watchlist tables.
"""
from __future__ import annotations

import sqlite3

STARTING_CAPITAL = 1_000_000.0

AGENT_SCHEMA = """
CREATE TABLE IF NOT EXISTS agent_account_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    starting_capital REAL DEFAULT 1000000.0,
    cash REAL DEFAULT 1000000.0,
    realized_pnl REAL DEFAULT 0.0,
    peak_equity REAL DEFAULT 1000000.0,
    max_drawdown_pct REAL DEFAULT 0.0,
    last_cycle_date TEXT,
    last_cycle_summary TEXT,
    updated_at TEXT
);
CREATE TABLE IF NOT EXISTS agent_config (
    version INTEGER PRIMARY KEY AUTOINCREMENT,
    stop_pct REAL DEFAULT 5.0,
    max_atr_pct REAL DEFAULT 4.5,
    min_vcp INTEGER DEFAULT 3,
    min_rs REAL DEFAULT 70.0,
    max_extension_pct REAL DEFAULT 5.0,
    min_vol_ratio REAL DEFAULT 1.2,
    target_r REAL DEFAULT 2.5,
    scale_in_trigger_r REAL DEFAULT 1.0,
    partial_profit_r REAL DEFAULT 2.0,
    risk_per_trade_pct REAL DEFAULT 1.5,
    max_alloc_pct REAL DEFAULT 10.0,
    max_positions INTEGER DEFAULT 10,
    learned_rules_json TEXT DEFAULT '[]',
    update_reason TEXT,
    triggered_by_trade_id INTEGER,
    created_at TEXT
);
CREATE TABLE IF NOT EXISTS agent_watchlist (
    symbol TEXT PRIMARY KEY,
    status TEXT DEFAULT 'WATCHING',       -- WATCHING / READY / DROPPED
    trigger_price REAL,
    planned_stop REAL,
    planned_target REAL,
    confidence INTEGER DEFAULT 50,
    next_step TEXT,
    reasoning TEXT,
    setup_json TEXT,
    added_date TEXT,
    updated_at TEXT
);
CREATE TABLE IF NOT EXISTS agent_trades (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    symbol TEXT,
    status TEXT DEFAULT 'OPEN',           -- OPEN / CLOSED
    entry_date TEXT,
    entry_price REAL,
    qty_initial INTEGER,
    qty_open INTEGER,
    initial_stop REAL,
    current_stop REAL,
    target_price REAL,
    pivot REAL,
    market_state TEXT,
    config_version INTEGER,
    entry_reasoning TEXT,
    next_step TEXT,
    setup_json TEXT,
    exit_date TEXT,
    avg_exit_price REAL,
    exit_reason TEXT,
    exit_reasoning TEXT,
    realized_pnl REAL DEFAULT 0.0,
    r_multiple REAL DEFAULT 0.0,
    max_price REAL,
    min_price REAL,
    mfe_pct REAL DEFAULT 0.0,
    mae_pct REAL DEFAULT 0.0,
    holding_days INTEGER DEFAULT 0,
    scaled_in INTEGER DEFAULT 0,
    partials_taken INTEGER DEFAULT 0,
    last_updated TEXT
);
CREATE TABLE IF NOT EXISTS agent_decisions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    cycle_date TEXT,
    symbol TEXT,
    action TEXT,                          -- BUY / SCALE_IN / HOLD / TRAIL_STOP / PARTIAL_PROFIT / SELL / WATCH
    price REAL,
    stop_price REAL,
    target_price REAL,
    qty INTEGER DEFAULT 0,
    confidence INTEGER DEFAULT 0,
    next_step TEXT,
    reasoning TEXT,
    config_version INTEGER,
    created_at TEXT
);
CREATE TABLE IF NOT EXISTS agent_reflections (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    trade_id INTEGER,
    symbol TEXT,
    verdict TEXT,                         -- WIN_REWARD / LOSS_PENALTY / NEUTRAL
    realized_pnl REAL DEFAULT 0.0,
    r_multiple REAL DEFAULT 0.0,
    mae_pct REAL DEFAULT 0.0,
    mfe_pct REAL DEFAULT 0.0,
    lesson TEXT,
    param_deltas_json TEXT DEFAULT '{}',
    config_version_before INTEGER,
    config_version_after INTEGER,
    reward_score REAL DEFAULT 0.0,
    attribution_tag TEXT DEFAULT '',
    forensic_summary TEXT DEFAULT '',
    created_at TEXT
);
CREATE TABLE IF NOT EXISTS agent_edge_buckets (
    bucket_key TEXT PRIMARY KEY,
    trades_count INTEGER DEFAULT 0,
    win_count INTEGER DEFAULT 0,
    avg_r REAL DEFAULT 0.0,
    avg_reward REAL DEFAULT 0.0,
    expectancy REAL DEFAULT 0.0,
    updated_at TEXT
);
CREATE TABLE IF NOT EXISTS agent_sector_cooldowns (
    sector TEXT PRIMARY KEY,
    reason TEXT,
    cooldown_until TEXT,
    severity REAL DEFAULT 1.0,
    updated_at TEXT
);
CREATE TABLE IF NOT EXISTS agent_pending_lessons (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    created_at TEXT NOT NULL,
    symbol TEXT NOT NULL,
    attribution_tag TEXT DEFAULT '',
    lesson TEXT NOT NULL,
    status TEXT DEFAULT 'PENDING'
);
"""


def _ensure_column(conn: sqlite3.Connection, table: str, col: str, ddl: str) -> None:
    cols = {r[1] for r in conn.execute(f"PRAGMA table_info({table})").fetchall()}
    if col not in cols:
        conn.execute(f"ALTER TABLE {table} ADD COLUMN {col} {ddl}")


def ensure_agent_schema(conn: sqlite3.Connection) -> None:
    """Create isolated agent tables, migrate columns safely, and initialize baseline state."""
    conn.executescript(AGENT_SCHEMA)
    _ensure_column(conn, "agent_config", "max_atr_pct", "REAL DEFAULT 4.5")
    _ensure_column(conn, "agent_config", "scale_in_trigger_r", "REAL DEFAULT 1.0")
    _ensure_column(conn, "agent_config", "partial_profit_r", "REAL DEFAULT 2.0")
    _ensure_column(conn, "agent_trades", "scaled_in", "INTEGER DEFAULT 0")
    _ensure_column(conn, "agent_trades", "partials_taken", "INTEGER DEFAULT 0")
    _ensure_column(conn, "agent_trades", "reward_score", "REAL")
    _ensure_column(conn, "agent_trades", "attribution_tag", "TEXT DEFAULT ''")
    _ensure_column(conn, "agent_trades", "forensic_json", "TEXT DEFAULT '{}'")
    _ensure_column(conn, "agent_trades", "setup_bucket", "TEXT DEFAULT ''")
    _ensure_column(conn, "agent_trades", "starter_tranche_pct", "REAL DEFAULT 5.0")
    _ensure_column(conn, "agent_trades", "decision_source", "TEXT DEFAULT 'GEMINI_AI'")
    _ensure_column(conn, "agent_decisions", "decision_source", "TEXT DEFAULT 'GEMINI_AI'")
    _ensure_column(conn, "agent_reflections", "reward_score", "REAL DEFAULT 0.0")
    _ensure_column(conn, "agent_reflections", "attribution_tag", "TEXT DEFAULT ''")
    _ensure_column(conn, "agent_reflections", "forensic_summary", "TEXT DEFAULT ''")
    _ensure_column(conn, "agent_watchlist", "counterfactual_ret_pct", "REAL")
    _ensure_column(conn, "agent_watchlist", "passed_eval_date", "TEXT DEFAULT ''")

    row = conn.execute("SELECT id FROM agent_account_state WHERE id=1").fetchone()
    if not row:
        conn.execute(
            """INSERT INTO agent_account_state
               (id, starting_capital, cash, realized_pnl, peak_equity, max_drawdown_pct, last_cycle_date, last_cycle_summary, updated_at)
               VALUES (1, ?, ?, 0.0, ?, 0.0, '', 'Initialized virtual ₹10,00,000 Agent Book.', datetime('now'))""",
            (STARTING_CAPITAL, STARTING_CAPITAL, STARTING_CAPITAL),
        )
    cfg = conn.execute("SELECT * FROM agent_config ORDER BY version DESC LIMIT 1").fetchone()
    if not cfg:
        conn.execute(
            """INSERT INTO agent_config
               (stop_pct, max_atr_pct, min_vcp, min_rs, max_extension_pct, min_vol_ratio, target_r,
                scale_in_trigger_r, partial_profit_r, risk_per_trade_pct, max_alloc_pct, max_positions,
                learned_rules_json, update_reason, created_at)
               VALUES (8.0, 4.5, 3, 70.0, 5.0, 1.2, 2.5, 1.0, 2.0, 1.5, 10.0, 10, ?, 'Baseline firm risk (8% SL ceiling, 1.5% risk sizing, 5% starter -> 10% cap)', datetime('now'))""",
            ('["Firm 8% stop-loss ceiling & max 1.5% capital risk per trade (sizing scales down on wider stops).", "Reject erratic stocks above ATR% threshold; enter 5% starter tranche and scale in at +1.0R up to 10%."]',),
        )
    else:
        already_migrated = conn.execute(
            "SELECT 1 FROM agent_config WHERE update_reason LIKE '%8% SL ceiling%' LIMIT 1"
        ).fetchone()
        if not already_migrated and float(cfg["stop_pct"] or 5.0) <= 5.0:
            raw_rules = str(cfg["learned_rules_json"] or "[]").replace("5% stop-loss ceiling", "8% stop-loss ceiling")
            conn.execute(
                """INSERT INTO agent_config
                   (stop_pct, max_atr_pct, min_vcp, min_rs, max_extension_pct, min_vol_ratio, target_r,
                    scale_in_trigger_r, partial_profit_r, risk_per_trade_pct, max_alloc_pct, max_positions,
                    learned_rules_json, update_reason, created_at)
                   VALUES (8.0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'Raise stop_pct ceiling from 5% to 8% SL ceiling (1.5% risk sizing controls loss)', datetime('now'))""",
                (
                    cfg["max_atr_pct"], cfg["min_vcp"], cfg["min_rs"], cfg["max_extension_pct"],
                    cfg["min_vol_ratio"], cfg["target_r"], cfg["scale_in_trigger_r"], cfg["partial_profit_r"],
                    cfg["risk_per_trade_pct"], cfg["max_alloc_pct"], cfg["max_positions"], raw_rules,
                ),
            )

    # One-time cleanup: remove stale AZAD virtual trade entered on 2026-12-29 at Dec 22 price (2865.1)
    stale_azad = conn.execute(
        """SELECT id, qty_open, entry_price FROM agent_trades
           WHERE symbol='AZAD' AND status='OPEN' AND entry_date='2026-12-29'
             AND ABS(entry_price - 2865.1) < 0.01 AND qty_open=17"""
    ).fetchall()
    if stale_azad:
        total_refund = 0.0
        for row in stale_azad:
            total_refund += round(float(row["qty_open"]) * float(row["entry_price"]), 2)
            conn.execute("DELETE FROM agent_trades WHERE id=?", (row["id"],))
        conn.execute(
            """DELETE FROM agent_decisions
               WHERE symbol='AZAD' AND cycle_date='2026-12-29' AND action='BUY'
                 AND ABS(price - 2865.1) < 0.01"""
        )
        conn.execute(
            "UPDATE agent_account_state SET cash = ROUND(cash + ?, 2), updated_at = datetime('now') WHERE id = 1",
            (round(total_refund, 2),),
        )
    conn.commit()
