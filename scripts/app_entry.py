"""Unified application entrypoint for Android / Chaquopy & CLI.

Provides clean programmatic APIs that return JSON results:
  - run_daily(data_dir, date=None)
  - run_catchup(data_dir)
  - get_status(data_dir)
  - export_ai_prompt(data_dir)
  - record_ai_review(data_dir, review_json_or_text)
"""
from __future__ import annotations

import json
import math
import os
import re
import sqlite3
import sys
import traceback
from datetime import datetime, timedelta
from pathlib import Path
import pandas as pd

# Add scripts directory to sys.path
SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import chartink_fetch
import paper_db as db
import paper_report
import paper_trader as pt
import prompt_loader
import real_monitor
import trade_plan
import vcp_analyzer as va
import yahoo_fetch
from paper_trader import IST, is_trading_day


DEFAULT_CONFIG = {
    "strategy_version": "v2",
    "capital": 500000,
    "real_capital": 1000000,
    "ideal_stock_amount": 100000,
    "risk_pct": 1.0,
    "max_positions": {
        "STRONG": 5,
        "RECOVERING": 4,
        "WEAK": 5,
        "UNKNOWN": 4
    },
    "size_mult": {
        "STRONG": 1.0,
        "RECOVERING": 1.0,
        "WEAK": 0.5,
        "UNKNOWN": 0.5
    },
    "weak_vol_size_mult": 0.5,
    "max_position_pct": 25,
    "slippage_pct": 0.1,
    "costs": {
        "buy_pct": 0.12,
        "sell_pct": 0.12,
        "sell_flat": 16
    },
    "order_expiry_days": 10,
    "reentry_cooldown_days": 10,
    "intraday_volume_fraction_at_2pm": 0.65,
    "intraday_volume_profile": {
        "09:15": 0.0,
        "12:00": 0.45,
        "14:00": 0.65,
        "15:30": 1.0
    },
    "exits": {
        "breakeven_at": 0.1,
        "partial_at": 0.2,
        "partial_frac": 0.3333,
        "eight_week_rule_days": 15,
        "eight_week_hold_days": 40,
        "climax_gain_15d": 0.25,
        "failed_breakout_days": 5,
        "failed_breakout_below_pivot": 0.03,
        "trail_ema": 21
    },
    "strategy_params": {
        "MAX_FIRST_CONTRACTION": 0.35,
        "MAX_LAST_CONTRACTION": 0.12,
        "MIN_CONTRACTIONS": 2,
        "BASE_MIN_DAYS": 20,
        "BASE_MAX_DAYS": 260,
        "ZIGZAG_PCT": 0.04,
        "MAX_STOP_PCT": 0.08,
        "BUY_ZONE_PCT": 0.05,
        "BREAKOUT_VOL_MULT": 1.4
    },
    "tradingview_layout_url": "https://in.tradingview.com/chart/G4Sz7qOO/"
}


def setup_env(data_dir: str):
    """Ensure data root and subdirectories exist and configure environment paths."""
    root = Path(data_dir).resolve()
    os.environ["VCP_DATA_DIR"] = str(root)
    db_path = root / "data" / "paper" / "paper.db"
    os.environ["VCP_DB_PATH"] = str(db_path)

    (root / "data" / "paper").mkdir(parents=True, exist_ok=True)
    (root / "data" / "screener").mkdir(parents=True, exist_ok=True)
    (root / "reports").mkdir(parents=True, exist_ok=True)
    (root / "logs").mkdir(parents=True, exist_ok=True)

    # Copy / ensure complete config
    cfg_target = root / "config" / "paper.json"
    needs_write = True
    if cfg_target.exists():
        try:
            existing = json.loads(cfg_target.read_text())
            if "slippage_pct" in existing and "strategy_params" in existing:
                needs_write = False
        except Exception:
            pass
    if needs_write:
        cfg_target.parent.mkdir(parents=True, exist_ok=True)
        default_cfg = SCRIPTS_DIR.parent / "config" / "paper.json"
        if default_cfg.exists():
            cfg_target.write_text(default_cfg.read_text())
        else:
            cfg_target.write_text(json.dumps(DEFAULT_CONFIG, indent=2))

    return root


def run_daily(data_dir: str, run_date: str | None = None) -> str:
    """Execute the daily VCP analysis and paper trade run.
    Returns a JSON string containing execution summary, notification text, and status.
    """
    root = setup_env(data_dir)
    today = run_date or datetime.now(IST).strftime("%Y-%m-%d")
    db_file = root / "data" / "paper" / "paper.db"
    log_file = root / "logs" / f"{today}.log"

    try:
        # 1. Fetch Chartink screener
        screener_out = root / "data" / "screener_sam47.csv"
        try:
            df_screener = chartink_fetch.fetch("sam47")
            df_screener.to_csv(screener_out, index=False)
            df_screener.to_csv(root / "data" / "screener" / f"sam47_{today}.csv", index=False)
            screener_count = len(df_screener)
        except Exception as e:
            screener_count = 0
            # If fetch fails, check if previous screener exists
            if not screener_out.exists():
                return json.dumps({
                    "success": False,
                    "date": today,
                    "error": f"Chartink screener fetch failed: {e}",
                    "title": "VCP Run Failed",
                    "body": f"Could not fetch Chartink screener: {e}"
                })

        # Read screener list
        screener = pt.read_screener(screener_out)
        if not screener and (SCRIPTS_DIR.parent / "data" / "screener_sam47.csv").exists():
            screener = pt.read_screener(SCRIPTS_DIR.parent / "data" / "screener_sam47.csv")

        # 2. Prepare symbols and fetch historical data
        cfg = pt.load_config(root / "config" / "paper.json")
        conn = db.connect(db_file)
        syms = pt.symbols_needed(conn, screener)
        full, bench = pt.fetch(syms, "2y")
        if bench is None:
            return json.dumps({
                "success": False,
                "date": today,
                "error": "Failed to download market index (^CRSLDX). Please check your internet connection.",
                "notification_title": "VCP Run Failed",
                "notification_body": "Could not download market benchmark data."
            })

        # Determine target date: if today has no bar (weekend/holiday), use the latest available bar date
        bench_latest_date = bench.index[-1].strftime("%Y-%m-%d")
        now = datetime.now(IST)
        is_live = (run_date is None) and is_trading_day(pd.Timestamp(today)) and (bench_latest_date == today)
        target_date = today if is_live else (run_date or bench_latest_date)
        mode = "live" if is_live else "catchup"
        late = (now.time() >= pt.SESSION_CLOSE) or not is_live
        frac = pt.vol_fraction(now, cfg) if is_live else 1.0

        result_text = pt.run_day(conn, cfg, target_date, full, bench, screener, mode, frac, late)
        conn.commit()

        # 3. Generate Reports & Dashboard HTML
        cfg_file_path = str(root / "config" / "paper.json")
        paper_report.generate_reports(db_path=str(db_file), config_path=cfg_file_path, date_str=target_date, out_dir=str(root / "reports"))

        # 4. Build Structured Action Notifications (Holding Exits/Trims, Swaps, Top Picks, News)
        new_buys = []
        sells = []
        for line in result_text.splitlines():
            if "BUY " in line or "BUY_WEAKVOL" in line:
                new_buys.append(line.strip())
            elif "SELL " in line or "STOP " in line or "EXIT" in line:
                sells.append(line.strip())

        notifications_to_post = []
        status_snapshot = json.loads(get_status(str(root)))

        # A. Hourly real holdings check (stops, custom target, +/-1% moves, today news)
        try:
            rm_res = json.loads(real_monitor.run_hourly_real_monitor(str(root), include_news=True))
            notifications_to_post.extend(rm_res.get("notifications_to_post") or [])
        except Exception:
            pass

        # B. Swap suggestions (when Real Book >=80% deployed)
        swaps = status_snapshot.get("swap_suggestions") or []
        if swaps:
            sw = swaps[0]
            sw_title = f"⚖️ Swap: Close {sw['close_symbol']} → {sw['open_symbol']}"
            sw_body = sw["reason"]
            real_monitor._record_notif_db(conn, target_date, sw_title, sw_body, "SWAP", sw["open_symbol"])
            notifications_to_post.append({
                "kind": "SWAP_ALERT",
                "title": sw_title,
                "body": sw_body,
                "symbol": sw["open_symbol"],
                "tab": 1,  # Real Trades
            })

        # C. Top Actionable Picks (only if Actionable Plan has picks)
        act_picks = [s for s in (status_snapshot.get("signals") or []) if s.get("is_actionable")]
        if act_picks:
            top3 = act_picks[:3]
            picks_summary = " · ".join(
                f"#{p.get('actionable_rank') or p.get('rank')} {p['symbol']} {p['action']} @ ₹{p['close']:,.0f}"
                for p in top3
            )
            pk_title = f"🔥 {len(act_picks)} Actionable VCP Pick{'s' if len(act_picks) > 1 else ''} ({target_date})"
            pk_body = f"{picks_summary}. Market: {status_snapshot.get('portfolio', {}).get('market_state', 'UNKNOWN')}."
            real_monitor._record_notif_db(conn, target_date, pk_title, pk_body, "BUY", top3[0]["symbol"])
            notifications_to_post.append({
                "kind": "TOP_PICKS",
                "title": pk_title,
                "body": pk_body,
                "symbol": top3[0]["symbol"],
                "tab": 0,  # Plan (Actionable Plan)
            })
        conn.commit()

        notification_title = notifications_to_post[0]["title"] if notifications_to_post else f"VCP Scan Done ({target_date})"
        notification_body = notifications_to_post[0]["body"] if notifications_to_post else (
            f"0 actionable setups today ({screener_count} scanned). Market resting."
        )

        return json.dumps({
            "success": True,
            "date": target_date,
            "summary": result_text,
            "screener_count": screener_count,
            "notification_title": notification_title,
            "notification_body": notification_body,
            "notifications_to_post": notifications_to_post,
            "report_path": str(root / "reports" / "dashboard.html"),
            "new_buys": new_buys,
            "sells": sells
        })

    except Exception as e:
        err = traceback.format_exc()
        try:
            c_err = db.connect(db_file)
            db.log_app_error(c_err, "SCAN", str(e), err)
            c_err.close()
        except Exception:
            pass
        return json.dumps({
            "success": False,
            "date": today,
            "error": str(e),
            "traceback": err,
            "notification_title": "VCP Run Error",
            "notification_body": f"Run failed on {today}: {e}"
        })


def _get_real_capital(root: Path) -> float:
    cfg_file = root / "config" / "paper.json"
    if cfg_file.exists():
        try:
            cfg = json.loads(cfg_file.read_text())
            val = float(cfg.get("real_capital") or 1000000.0)
            if val >= 10000.0:
                return val
        except Exception:
            pass
    return 1000000.0


def set_real_capital(data_dir: str, capital: float) -> str:
    """Persist user's real trading capital (default ₹10L) in config/paper.json."""
    root = setup_env(data_dir)
    cfg_file = root / "config" / "paper.json"
    cfg = json.loads(cfg_file.read_text()) if cfg_file.exists() else dict(DEFAULT_CONFIG)
    cfg["real_capital"] = max(10000.0, float(capital))
    cfg_file.write_text(json.dumps(cfg, indent=2))
    return json.dumps({"success": True, "real_capital": cfg["real_capital"]})


def _get_ideal_stock_amount(root: Path, conn=None) -> float:
    if conn is not None:
        try:
            row = conn.execute("SELECT value FROM meta WHERE key='ideal_stock_amount'").fetchone()
            if row and row["value"]:
                val = float(row["value"])
                if val >= 10000.0:
                    return val
        except Exception:
            pass
    cfg_file = root / "config" / "paper.json"
    if cfg_file.exists():
        try:
            cfg = json.loads(cfg_file.read_text())
            val = float(cfg.get("ideal_stock_amount") or 100000.0)
            if val >= 10000.0:
                return val
        except Exception:
            pass
    return 100000.0


def set_ideal_stock_amount(data_dir: str, amount: float) -> str:
    """Persist user's ideal allocation per stock (default ₹1,00,000) in config/paper.json and paper.db meta."""
    root = setup_env(data_dir)
    val = max(10000.0, float(amount))
    cfg_file = root / "config" / "paper.json"
    cfg = json.loads(cfg_file.read_text()) if cfg_file.exists() else dict(DEFAULT_CONFIG)
    cfg["ideal_stock_amount"] = val
    cfg_file.write_text(json.dumps(cfg, indent=2))
    db_file = root / "data" / "paper" / "paper.db"
    if db_file.exists():
        conn = db.connect(db_file)
        conn.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('ideal_stock_amount', ?)", (str(val),))
        conn.commit()
        conn.close()
    return json.dumps({"success": True, "ideal_stock_amount": val})


def reset_trading_data(data_dir: str) -> str:
    """Backup paper.db safely, then wipe all old trades, orders, signals, runs, and shadow history to start fresh."""
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"
    backup_path = None
    if db_file.exists():
        backups_dir = root / "data" / "paper" / "backups"
        backups_dir.mkdir(parents=True, exist_ok=True)
        ts = datetime.now(IST).strftime("%Y%m%d_%H%M%S")
        backup_path = backups_dir / f"paper_pre_reset_{ts}.db"
        with sqlite3.connect(db_file) as src, sqlite3.connect(backup_path) as dst:
            src.backup(dst)
        conn = db.connect(db_file)
        for tbl in ("trade_events", "trades", "orders", "signals", "equity", "ai_reviews", "ai_briefs", "real_ai_reviews", "deep_ai_reviews", "notifications", "runs", "shadow_trades", "action_log"):
            try:
                conn.execute(f"DELETE FROM {tbl}")
            except Exception:
                pass
        conn.commit()
        conn.execute("VACUUM")
        conn.close()

    # Clear cached reports/dossier PNGs so old setups don't linger visually
    import shutil
    reports_dir = root / "reports"
    if (reports_dir / "dossier").exists():
        shutil.rmtree(reports_dir / "dossier", ignore_errors=True)
    for pattern in ("*.html", "*.md"):
        for f in reports_dir.glob(pattern):
            f.unlink(missing_ok=True)

    return json.dumps({
        "success": True,
        "backup_path": str(backup_path) if backup_path else "",
        "reset_at": datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S IST")
    })


def compute_rank_score(s: dict) -> float:
    score = 0.0
    action = s.get("action", "")
    tracker_st = s.get("tracker_status", "")
    if action == "BUY":
        score += 160
    elif tracker_st == "IN_BUY_ZONE" and s.get("is_carryover"):
        score += 135
    elif action == "WAIT-TRIGGER":
        score += 100
    elif "BUY" in action:
        score += 45  # Weak-volume BUY penalized below confirmed setups

    score += (s.get("vcp_score") or 0) * 16
    score += (s.get("rs") or 0) * 0.6
    if s.get("tt") == "8/8":
        score += 15
    vd = s.get("vol_dryup")
    if vd is not None and vd < 0.6:
        score += 10

    grade = s.get("ai_grade")
    if grade == "A+":
        score += 40
    elif grade == "A":
        score += 25
    elif grade == "B":
        score += 10
    elif grade == "C":
        score -= 15
    elif grade == "PASS":
        score -= 50

    stop_pct = s.get("stop_pct") or 8.0
    if stop_pct <= 5.0:
        score += 20
    elif stop_pct <= 6.5:
        score += 10

    # Multi-day freshness weighting: fresh breakouts beat stale ones, while A+ carryovers stay competitive
    fresh_days = s.get("freshness_days", 0)
    if fresh_days == 0:
        score += 15
    elif fresh_days == 1:
        score += 5
    elif fresh_days >= 4:
        score -= 15

    return score


def compute_shadow_tracker(conn, lookback_days: int = 60, data_root: Path | None = None) -> dict:
    """Compute and persist clean automated Shadow Book trades (confirmed VCP BUY setups only).
    Excludes WATCH, AVOID, and weak-volume rejections so Shadow Book stays realistic (max 10 open @ ₹1L = ₹10L)."""
    try:
        px_rows = conn.execute(
            "SELECT symbol, close FROM signals s WHERE run_date=(SELECT MAX(run_date) FROM signals WHERE symbol=s.symbol)"
        ).fetchall()
        prices = {r["symbol"]: r["close"] for r in px_rows}

        open_trades = {t["symbol"]: dict(t) for t in conn.execute("SELECT * FROM trades WHERE status='OPEN'").fetchall()}
        closed_trades = {t["symbol"]: dict(t) for t in conn.execute("SELECT * FROM trades WHERE status='CLOSED' ORDER BY exit_date DESC").fetchall()}

        dates = [r[0] for r in conn.execute("SELECT DISTINCT run_date FROM signals ORDER BY run_date DESC LIMIT ?", (lookback_days,)).fetchall()]
        if not dates:
            return {"summary": {"total_tracked": 0, "in_buy_zone_count": 0}, "items": []}
        min_date = dates[-1]

        signals = conn.execute("""
            SELECT * FROM signals
            WHERE run_date >= ?
            ORDER BY symbol, run_date ASC
        """, (min_date,)).fetchall()

        by_sym = {}
        for s in signals:
            sym = s["symbol"]
            if sym not in by_sym:
                by_sym[sym] = []
            by_sym[sym].append(dict(s))

        # First pass: qualify ONLY confirmed VCP BUY triggers or actual logged trades
        candidates = []
        for sym, history in by_sym.items():
            trade_open = open_trades.get(sym)
            trade_closed = closed_trades.get(sym)
            buy_bars = [h for h in history if h.get("action") == "BUY"]
            if not buy_bars and not trade_open and not trade_closed:
                continue

            entry_sig = buy_bars[0] if buy_bars else history[0]
            last = history[-1]
            pivot = entry_sig["pivot"] or last["pivot"]
            stop = entry_sig["stop"] or last["stop"]
            if not pivot or not stop:
                continue

            trigger_date = (
                trade_open["entry_date"] if trade_open
                else (trade_closed["entry_date"] if trade_closed else entry_sig["run_date"])
            )
            trigger_price = (
                trade_open["entry_price"] if trade_open
                else (trade_closed["entry_price"] if trade_closed else (entry_sig.get("close") or pivot))
            )
            qual_score = (last.get("vcp_score") or 0) * 15 + (last.get("rs") or 0) * 0.6
            candidates.append((sym, history, entry_sig, last, pivot, stop, trigger_date, trigger_price, trade_open, trade_closed, qual_score))

        # Order chronologically by trigger_date then best quality; cap concurrent open Shadow positions to 10 (₹10L cap)
        candidates.sort(key=lambda x: (x[6], -x[10]))
        active_open_slots = 0
        tracked = []

        for sym, history, entry_sig, last, pivot, stop, trigger_date, trigger_price, trade_open, trade_closed, _ in candidates:
            setup_date = history[0]["run_date"]
            stop_pct = entry_sig.get("stop_pct") or round((pivot - stop) / pivot * 100, 1)
            ltp = prices.get(sym, last.get("close") or trigger_price)

            post_trigger = [h for h in history if h["run_date"] >= trigger_date] or [last]
            all_closes = [h["close"] for h in post_trigger if h.get("close")]
            peak_close = max(all_closes) if all_closes else ltp
            min_close = min(all_closes) if all_closes else ltp

            risk_per_share = max(0.01, trigger_price - stop)
            current_pnl_pct = round((ltp - trigger_price) / trigger_price * 100, 2)
            current_r = round((ltp - trigger_price) / risk_per_share, 2)
            peak_gain_pct = round((peak_close - trigger_price) / trigger_price * 100, 2)
            max_drawdown_pct = round((min_close - trigger_price) / trigger_price * 100, 2)

            exit_date = None
            exit_reason = None

            if trade_closed:
                status = "STOPPED_OUT"
                exit_date = trade_closed["exit_date"]
                exit_reason = trade_closed["exit_reason"] or "EXIT"
                current_pnl_pct = round((trade_closed["avg_exit_price"] - trigger_price) / trigger_price * 100, 2) if trade_closed["avg_exit_price"] else -stop_pct
                current_r = trade_closed["r_multiple"] or -1.0
                status_note = f"Closed on {exit_date} ({exit_reason}) with P&L {current_pnl_pct:+.1f}% ({current_r:+.2f}R)."
            elif min_close <= stop or ltp <= stop:
                status = "STOPPED_OUT"
                exit_date = last["run_date"]
                exit_reason = "STOP_LOSS"
                current_pnl_pct = round((stop - trigger_price) / trigger_price * 100, 2)
                current_r = -1.0
                status_note = f"Triggered on {trigger_date} @ ₹{trigger_price:.2f}, stopped out at ₹{stop:.2f}."
            else:
                # Enforce realistic 10-position (₹10L) Shadow Book cap for open trades
                if active_open_slots >= 10 and not trade_open:
                    continue
                active_open_slots += 1
                if ltp <= pivot * 1.05:
                    status = "IN_BUY_ZONE"
                    if trigger_date != last["run_date"]:
                        status_note = f"Confirmed BUY on {trigger_date} @ ₹{trigger_price:.2f}. Pullback to ₹{ltp:.2f} ({current_pnl_pct:+.1f}%) — still inside safe +5% buy zone."
                    else:
                        status_note = f"Confirmed BUY on {trigger_date} @ ₹{trigger_price:.2f}. Within +5% buy zone above Stop ₹{stop:.2f}."
                else:
                    status = "EXTENDED"
                    status_note = f"Confirmed BUY on {trigger_date} @ ₹{trigger_price:.2f}. Extended {current_pnl_pct:+.1f}% above pivot — trail stop."

            account_held = "REAL" if trade_open and trade_open.get("account") == "REAL" else ("MOCK" if trade_open else ("CLOSED" if trade_closed else "NONE"))
            is_noise_pullback = (status == "IN_BUY_ZONE" and bool(trigger_date) and trigger_date != last["run_date"])

            # Standardized ₹1 Lakh sizing per Shadow trade (₹10L total capacity)
            alloc_capital = 100000.0
            qty = max(1, int(alloc_capital / trigger_price)) if trigger_price else 10
            invested = round(qty * trigger_price, 2)
            exit_fill = stop if status == "STOPPED_OUT" and not trade_closed else (trade_closed["avg_exit_price"] if trade_closed and trade_closed.get("avg_exit_price") else ltp)
            current_val = round(qty * (exit_fill if status == "STOPPED_OUT" else ltp), 2)
            pnl_amount = round(current_val - invested, 2)

            events = [
                f"1. BUY {qty} shares @ ₹{trigger_price:,.2f} on {trigger_date} (Cost ₹{invested:,.0f} · Stop ₹{stop:,.2f})"
            ]
            if peak_gain_pct >= 20.0:
                half_qty = qty // 2
                partial_pnl = round(half_qty * trigger_price * 0.20, 0)
                events.append(f"2. 50% PARTIAL PROFIT: Sold {half_qty} shares @ ₹{trigger_price * 1.20:,.2f} (+20.0% / +2R, +₹{partial_pnl:,.0f})")
                events.append(f"3. STOP ADJUST: Raised stop to Breakeven ₹{trigger_price:,.2f}")
                if status == "STOPPED_OUT":
                    events.append(f"4. EXIT: Closed remaining {qty - half_qty} shares @ ₹{exit_fill:,.2f}")
                else:
                    events.append(f"4. HOLDING: Remaining {qty - half_qty} shares active @ ₹{ltp:,.2f} ({current_pnl_pct:+.2f}%)")
            elif status == "STOPPED_OUT":
                events.append(f"2. EXIT: Closed at ₹{exit_fill:,.2f} on {exit_date or last['run_date']} ({exit_reason or 'STOP_LOSS'}, Realized P&L ₹{pnl_amount:+,.0f})")
            else:
                if peak_gain_pct >= 10.0:
                    events.append(f"2. STOP ADJUST: Peak +{peak_gain_pct:.1f}% reached — trail stop to Breakeven ₹{trigger_price:,.2f}.")
                    events.append(f"3. HOLDING: Active @ ₹{ltp:,.2f} ({current_pnl_pct:+.2f}%, {current_r:+.2f}R).")
                elif is_noise_pullback:
                    events.append(f"2. NOISE PULLBACK: Retraced to ₹{ltp:,.2f} ({current_pnl_pct:+.1f}%). Still valid in +5% Buy Zone above Stop ₹{stop:,.2f}.")
                else:
                    events.append(f"2. HOLDING: Active @ ₹{ltp:,.2f} ({current_pnl_pct:+.2f}%, {current_r:+.2f}R). Stop active at ₹{stop:,.2f}.")

            chart_path = ""
            if data_root:
                c_cand = Path(data_root) / "reports" / "dossier" / (trigger_date or setup_date) / f"{sym}_daily.png"
                if c_cand.exists():
                    chart_path = str(c_cand)
                else:
                    for d_dir in sorted((Path(data_root) / "reports" / "dossier").glob("*/"), reverse=True):
                        cand = d_dir / f"{sym}_daily.png"
                        if cand.exists():
                            chart_path = str(cand)
                            break

            item = {
                "symbol": sym,
                "setup_date": setup_date,
                "trigger_date": trigger_date,
                "pivot": round(pivot, 2),
                "stop": round(stop, 2),
                "stop_pct": round(stop_pct, 1),
                "vcp_score": last.get("vcp_score") or 0,
                "rs_rating": round(last.get("rs") or 0.0, 1),
                "contractions": last.get("contractions") or "",
                "status": status,
                "status_note": status_note,
                "current_price": round(ltp, 2),
                "current_pnl_pct": current_pnl_pct,
                "current_r": current_r,
                "peak_gain_pct": peak_gain_pct,
                "max_drawdown_pct": max_drawdown_pct,
                "exit_date": exit_date,
                "exit_reason": exit_reason,
                "account_held": account_held,
                "is_noise_pullback": is_noise_pullback,
                "alloc_capital": alloc_capital,
                "qty": qty,
                "invested": invested,
                "current_val": current_val,
                "pnl_amount": pnl_amount,
                "lifecycle_events": events,
                "days_listed": len(history),
                "chart_path": chart_path
            }
            tracked.append(item)

        # Keep shadow_trades table synchronized cleanly with valid shadow items only
        conn.execute("DELETE FROM shadow_trades")
        for item in tracked:
            try:
                conn.execute("""
                    INSERT OR REPLACE INTO shadow_trades (
                        symbol, setup_date, trigger_date, pivot, stop, stop_pct,
                        vcp_score, rs_rating, contractions, status, status_note,
                        current_price, current_pnl_pct, current_r, peak_gain_pct,
                        max_drawdown_pct, exit_date, exit_reason, account_held, last_updated
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,datetime('now'))
                """, (
                    item["symbol"], item["setup_date"], item["trigger_date"], item["pivot"], item["stop"], item["stop_pct"],
                    item["vcp_score"], item["rs_rating"], item["contractions"], item["status"], item["status_note"],
                    item["current_price"], item["current_pnl_pct"], item["current_r"], item["peak_gain_pct"],
                    item["max_drawdown_pct"], item["exit_date"], item["exit_reason"], item["account_held"]
                ))
            except Exception:
                pass
        conn.commit()

        # Sort: IN_BUY_ZONE first, then EXTENDED, then STOPPED_OUT
        status_priority = {"IN_BUY_ZONE": 1, "EXTENDED": 2, "STOPPED_OUT": 3}
        tracked.sort(key=lambda x: (status_priority.get(x["status"], 9), -x["current_pnl_pct"]))

        winners = [t for t in tracked if t["current_pnl_pct"] > 0]
        win_rate = round(len(winners) / len(tracked) * 100, 1) if tracked else 0.0
        avg_ret = round(sum(t["current_pnl_pct"] for t in tracked) / len(tracked), 2) if tracked else 0.0
        in_buy_zone_count = sum(1 for t in tracked if t["status"] == "IN_BUY_ZONE")

        summary = {
            "total_tracked": len(tracked),
            "triggered_count": len(tracked),
            "in_buy_zone_count": in_buy_zone_count,
            "pending_count": 0,
            "stopped_count": sum(1 for t in tracked if t["status"] == "STOPPED_OUT"),
            "win_rate": win_rate,
            "avg_return": avg_ret,
            "lookback_days": lookback_days,
            "min_date": min_date
        }

        return {"summary": summary, "items": tracked}
    except Exception as e:
        return {"summary": {"error": str(e)}, "items": []}


def _compute_strategy_analytics(
    conn,
    real_summary: dict,
    executed_trades: list[dict],
    tracker_data: dict,
    latest_by_sym: dict,
) -> dict:
    """Compute post-close Real performance & VCP Strategy edge breakdowns (by VCP score & regime)."""
    closed_real = [t for t in executed_trades if (t.get("account") or "MOCK") == "REAL"]
    partial_row = conn.execute(
        "SELECT COALESCE(SUM(realized_pnl), 0.0) FROM trades WHERE account='REAL' AND status='OPEN'"
    ).fetchone()
    partial_realized = float(partial_row[0] or 0.0) if partial_row else 0.0
    closed_realized = sum(float(t.get("realized_pnl") or 0.0) for t in closed_real)
    total_realized = round(closed_realized + partial_realized, 2)
    open_unrealized = round(float(real_summary.get("total_pnl") or 0.0), 2)
    net_total_pnl = round(total_realized + open_unrealized, 2)

    r_wins = [t for t in closed_real if float(t.get("realized_pnl") or 0.0) > 0]
    r_losses = [t for t in closed_real if float(t.get("realized_pnl") or 0.0) <= 0]
    gross_win = sum(float(t.get("realized_pnl") or 0.0) for t in r_wins)
    gross_loss = abs(sum(float(t.get("realized_pnl") or 0.0) for t in r_losses))
    r_vals = []
    for t in closed_real:
        ex_px = float(t.get("avg_exit_price") or 0.0)
        if ex_px <= 0:
            continue
        ent_px = float(t.get("entry_price") or 0.0)
        st_px = float(t.get("initial_stop") or 0.0)
        if ent_px > 0 and (st_px <= 0 or st_px >= ent_px):
            qty_i = max(1, int(t.get("qty_initial") or 1))
            r_vals.append(round(float(t.get("realized_pnl") or 0.0) / (ent_px * 0.08 * qty_i), 2))
        elif t.get("r_multiple") is not None:
            r_vals.append(float(t["r_multiple"]))
    r_days = [int(t["holding_days"]) for t in closed_real if t.get("holding_days") is not None]

    best_real = max(closed_real, key=lambda x: float(x.get("realized_pnl") or 0.0), default=None)
    worst_real = min(closed_real, key=lambda x: float(x.get("realized_pnl") or 0.0), default=None)

    real_stats = {
        "closed_count": len(closed_real),
        "win_count": len(r_wins),
        "loss_count": len(r_losses),
        "win_rate": round(len(r_wins) / len(closed_real) * 100.0, 1) if closed_real else 0.0,
        "realized_pnl": total_realized,
        "partial_realized_pnl": round(partial_realized, 2),
        "open_unrealized_pnl": open_unrealized,
        "net_total_pnl": net_total_pnl,
        "avg_win": round(gross_win / len(r_wins), 2) if r_wins else 0.0,
        "avg_loss": round(-gross_loss / len(r_losses), 2) if r_losses else 0.0,
        "profit_factor": round(gross_win / gross_loss, 2) if gross_loss > 0 else (99.0 if gross_win > 0 else 0.0),
        "avg_r": round(sum(r_vals) / len(r_vals), 2) if r_vals else 0.0,
        "avg_hold_days": round(sum(r_days) / len(r_days), 1) if r_days else 0.0,
        "best_trade": {
            "symbol": best_real["symbol"],
            "pnl": round(float(best_real.get("realized_pnl") or 0.0), 2),
            "r": best_real.get("r_multiple"),
        } if best_real else None,
        "worst_trade": {
            "symbol": worst_real["symbol"],
            "pnl": round(float(worst_real.get("realized_pnl") or 0.0), 2),
            "r": worst_real.get("r_multiple"),
        } if worst_real else None,
        "closed_trades": [
            {
                "id": t["id"],
                "symbol": t["symbol"],
                "entry_date": t["entry_date"],
                "exit_date": t["exit_date"],
                "entry_price": t["entry_price"],
                "exit_price": t["avg_exit_price"],
                "realized_pnl": t["realized_pnl"],
                "r_multiple": t["r_multiple"],
                "holding_days": t["holding_days"],
                "exit_reason": t["exit_reason"],
            }
            for t in closed_real[:30]
        ],
    }

    # Shadow VCP Strategy Analytics
    s_items = tracker_data.get("items", [])
    triggered = [x for x in s_items if x.get("status") != "PENDING"]
    s_wins = [x for x in triggered if float(x.get("current_pnl_pct") or 0.0) > 0]
    s_losses = [x for x in triggered if float(x.get("current_pnl_pct") or 0.0) <= 0]
    s_gross_win = sum(float(x.get("pnl_amount") or 0.0) for x in s_wins)
    s_gross_loss = abs(sum(float(x.get("pnl_amount") or 0.0) for x in s_losses))
    s_rs = [float(x.get("current_r") or 0.0) for x in triggered]
    s_rets = [float(x.get("current_pnl_pct") or 0.0) for x in triggered]

    by_vcp: dict[int, list[dict]] = {}
    by_reg: dict[str, list[dict]] = {}
    for x in triggered:
        vscore = int(x.get("vcp_score") or latest_by_sym.get(x["symbol"], {}).get("vcp_score") or 0)
        if vscore > 0:
            by_vcp.setdefault(vscore, []).append(x)
        reg = str(x.get("market_state") or latest_by_sym.get(x["symbol"], {}).get("market_state") or "UNKNOWN").upper()
        by_reg.setdefault(reg, []).append(x)

    def _bucket_stats(rows: list[dict]) -> dict:
        w = sum(1 for r in rows if float(r.get("current_pnl_pct") or 0.0) > 0)
        avg_ret = sum(float(r.get("current_pnl_pct") or 0.0) for r in rows) / len(rows) if rows else 0.0
        avg_rb = sum(float(r.get("current_r") or 0.0) for r in rows) / len(rows) if rows else 0.0
        return {
            "count": len(rows),
            "wins": w,
            "win_rate": round(w / len(rows) * 100.0, 1) if rows else 0.0,
            "avg_return_pct": round(avg_ret, 2),
            "avg_r": round(avg_rb, 2),
        }

    best_sh = max(triggered, key=lambda x: float(x.get("current_pnl_pct") or 0.0), default=None)
    worst_sh = min(triggered, key=lambda x: float(x.get("current_pnl_pct") or 0.0), default=None)

    s_closed = [x for x in s_items if x.get("status") == "STOPPED_OUT"]
    s_open_triggered = [x for x in s_items if x.get("status") not in ("PENDING", "STOPPED_OUT")]
    s_realized_pnl = round(sum(float(x.get("pnl_amount") or 0.0) for x in s_closed), 2)
    s_open_unrealized_pnl = round(sum(float(x.get("pnl_amount") or 0.0) for x in s_open_triggered), 2)
    s_net_total_pnl = round(s_realized_pnl + s_open_unrealized_pnl, 2)

    shadow_stats = {
        "total_setups": len(s_items),
        "triggered_count": len(triggered),
        "closed_count": len(s_closed),
        "pending_count": len(s_items) - len(triggered),
        "win_count": len(s_wins),
        "loss_count": len(s_losses),
        "win_rate": round(len(s_wins) / len(triggered) * 100.0, 1) if triggered else 0.0,
        "avg_return_pct": round(sum(s_rets) / len(s_rets), 2) if s_rets else 0.0,
        "expectancy_r": round(sum(s_rs) / len(s_rs), 2) if s_rs else 0.0,
        "profit_factor": round(s_gross_win / s_gross_loss, 2) if s_gross_loss > 0 else (99.0 if s_gross_win > 0 else 0.0),
        "realized_pnl": s_realized_pnl,
        "open_unrealized_pnl": s_open_unrealized_pnl,
        "net_total_pnl": s_net_total_pnl,
        "by_vcp_score": [{"vcp_score": k, **_bucket_stats(by_vcp[k])} for k in sorted(by_vcp.keys(), reverse=True)],
        "by_regime": [{"regime": k, **_bucket_stats(by_reg[k])} for k in ["STRONG", "RECOVERING", "WEAK", "UNKNOWN"] if k in by_reg],
        "best_setup": {
            "symbol": best_sh["symbol"],
            "pnl_pct": round(float(best_sh.get("current_pnl_pct") or 0.0), 2),
            "r": round(float(best_sh.get("current_r") or 0.0), 2),
        } if best_sh else None,
        "worst_setup": {
            "symbol": worst_sh["symbol"],
            "pnl_pct": round(float(worst_sh.get("current_pnl_pct") or 0.0), 2),
            "r": round(float(worst_sh.get("current_r") or 0.0), 2),
        } if worst_sh else None,
    }

    return {"real": real_stats, "shadow": shadow_stats}


_NIFTY50_CACHE = {"ts": 0.0, "val": (0.0, 0.0)}


def _get_nifty50_quote():
    """Return (close, chg_pct) for ^NSEI cached for 60s."""
    import time
    now = time.time()
    if now - _NIFTY50_CACHE["ts"] < 60 and _NIFTY50_CACHE["val"][0] > 0:
        return _NIFTY50_CACHE["val"]
    try:
        import yahoo_fetch
        q = yahoo_fetch.fetch_live_quotes(["^NSEI"]).get("^NSEI") or {}
        close = round(float(q.get("ltp") or q.get("close") or 0.0), 2)
        chg = round(float(q.get("chg_pct") or 0.0), 2)
        if close > 0:
            _NIFTY50_CACHE["ts"] = now
            _NIFTY50_CACHE["val"] = (close, chg)
            return (close, chg)
    except Exception:
        pass
    return _NIFTY50_CACHE["val"]


def get_status(data_dir: str) -> str:
    """Return high-level summary of paper account (equity, open trades, holdings, orders, signals)."""
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"
    if not db_file.exists():
        return json.dumps({"initialized": False})

    conn = db.connect(db_file)
    real_capital = _get_real_capital(root)
    ideal_stock_amount = _get_ideal_stock_amount(root, conn)
    last_run = conn.execute("SELECT * FROM runs ORDER BY run_date DESC LIMIT 1").fetchone()
    market_state_cur = (last_run["market_state"] if last_run and last_run["market_state"] else "UNKNOWN")
    last_equity = conn.execute("SELECT * FROM equity ORDER BY run_date DESC LIMIT 1").fetchone()
    target_date = last_run["run_date"] if last_run else datetime.now(IST).strftime("%Y-%m-%d")

    # Latest prices and signal metrics across all tracked symbols
    latest_sig_rows = conn.execute(
        "SELECT s.*, r.grade as ai_grade, r.verdict as ai_verdict, r.thesis as ai_thesis, "
        "r.target as ai_target, r.conviction as ai_conviction, r.risks as ai_risks, r.catalyst as ai_catalyst "
        "FROM signals s LEFT JOIN ai_reviews r ON s.symbol=r.symbol "
        "AND r.review_date=(SELECT MAX(review_date) FROM ai_reviews WHERE symbol=s.symbol) "
        "WHERE s.run_date=(SELECT MAX(run_date) FROM signals WHERE symbol=s.symbol)"
    ).fetchall()
    latest_by_sym = {r["symbol"]: dict(r) for r in latest_sig_rows}
    prices = {sym: r["close"] for sym, r in latest_by_sym.items() if r.get("close")}

    # Overlay freshest intraday quotes from hourly real_monitor_state for today
    today_ist = datetime.now(IST).strftime("%Y-%m-%d")
    prev_sig_rows = conn.execute(
        "SELECT s.symbol, s.close FROM signals s "
        "WHERE s.run_date = (SELECT MAX(s2.run_date) FROM signals s2 WHERE s2.symbol=s.symbol AND s2.run_date < ?)",
        (today_ist,),
    ).fetchall()
    prev_prices = {r["symbol"]: float(r["close"]) for r in prev_sig_rows if r["close"]}

    mon_rows = conn.execute(
        "SELECT r.symbol, r.last_price FROM real_monitor_state r "
        "WHERE r.last_price IS NOT NULL "
        "AND r.run_date = (SELECT MAX(r2.run_date) FROM real_monitor_state r2 WHERE r2.symbol=r.symbol AND r2.last_price IS NOT NULL)"
    ).fetchall()
    for mr in mon_rows:
        if mr["last_price"]:
            prices[mr["symbol"]] = mr["last_price"]

    # First-trigger history lookup across last 30 days (for Buy Zone & Noise Pullback badges)
    first_buy_rows = conn.execute(
        "SELECT symbol, MIN(run_date) as first_buy_date FROM signals WHERE action='BUY' GROUP BY symbol"
    ).fetchall()
    first_buy_map = {r["symbol"]: r["first_buy_date"] for r in first_buy_rows}

    # Open holdings helper
    def build_holdings(account_name: str):
        rows = conn.execute("SELECT * FROM trades WHERE status='OPEN' AND COALESCE(account,'MOCK')=? ORDER BY entry_date DESC", (account_name,)).fetchall()
        items = []
        tot_inv = 0.0
        tot_cur = 0.0
        tot_prev_cur = 0.0
        tot_day_pnl = 0.0
        tot_risk_sl = 0.0
        for t in rows:
            sym = t["symbol"]
            qty = t["qty_open"]
            entry = t["entry_price"]
            try:
                setup_d = json.loads(t["setup_json"] or "{}") if t["setup_json"] else {}
                if not isinstance(setup_d, dict):
                    setup_d = {}
            except Exception:
                setup_d = {}
            ltp = float(prices.get(sym) or setup_d.get("last_ltp") or entry)
            prev_c = float(prev_prices.get(sym) or ltp)
            inv = qty * entry
            cur = qty * ltp
            pnl = cur - inv
            pnl_pct = (ltp / entry - 1) * 100 if entry else 0
            day_pnl = (ltp - prev_c) * qty
            day_pnl_pct = ((ltp / prev_c) - 1.0) * 100.0 if prev_c > 0 else 0.0
            tot_inv += inv
            tot_cur += cur
            tot_prev_cur += prev_c * qty
            tot_day_pnl += day_pnl
            stop_val = round(t["current_stop"], 2) if t["current_stop"] else None
            risk_sl = round(max(0.0, (ltp - float(stop_val)) * qty), 2) if (stop_val and stop_val > 0) else 0.0
            tot_risk_sl += risk_sl

            # Calculate holding days dynamically if holding_days wasn't incremented by mock engine
            h_days = t["holding_days"] or 0
            if account_name == "REAL" and t["entry_date"]:
                try:
                    d0 = datetime.strptime(t["entry_date"], "%Y-%m-%d")
                    d1 = datetime.strptime(target_date, "%Y-%m-%d")
                    h_days = max(h_days, max(0, (d1 - d0).days))
                except Exception:
                    pass

            sig_info = latest_by_sym.get(sym, {})
            sym_rs = round(sig_info.get("rs") or 0.0, 1)
            sym_vcp = sig_info.get("vcp_score") or 0
            sym_act = sig_info.get("action") or ""
            target_pct = t["target_pct"] if "target_pct" in t.keys() and t["target_pct"] is not None else None
            try:
                setup_d = json.loads(t["setup_json"] or "{}") if t["setup_json"] else {}
                if not isinstance(setup_d, dict):
                    setup_d = {}
            except Exception:
                setup_d = {}
            cached_ema21 = float(setup_d.get("ema21") or 0.0)
            cached_swing_low = float(setup_d.get("swing_low") or 0.0)
            peak_px = max(float(t["max_price"] or 0.0), ltp, entry)
            ai_t_row = conn.execute(
                "SELECT target FROM deep_ai_reviews WHERE symbol=? ORDER BY review_date DESC LIMIT 1",
                (sym,),
            ).fetchone()
            ai_target_px = 0.0
            if ai_t_row and ai_t_row["target"] is not None:
                m_t = re.search(r"[\d,]+(?:\.\d+)?", str(ai_t_row["target"]))
                if m_t:
                    try:
                        ai_target_px = float(m_t.group(0).replace(",", ""))
                    except Exception:
                        ai_target_px = 0.0

            tech_trail = max(cached_ema21, cached_swing_low * 0.99) if (pnl_pct >= 10.0 and (cached_ema21 > 0 or cached_swing_low > 0)) else 0.0
            peak_floor = round(peak_px * 0.92, 2) if pnl_pct >= 15.0 else 0.0
            step5_floor = round(entry * 0.97, 2) if (pnl_pct >= 5.0 and stop_val and stop_val < entry * 0.97) else 0.0
            best_trail = round(min(ltp * 0.98, max(tech_trail, peak_floor, step5_floor)), 2) if ltp > 0 else 0.0

            advice = ""
            advice_type = "HOLD"
            if stop_val and ltp <= stop_val:
                advice = f"EXIT NOW: LTP ₹{ltp:,.2f} breached stop ₹{stop_val:,.2f}."
                advice_type = "EXIT"
            elif sym_act == "SELL":
                advice = "EXIT SIGNAL: Trend/50-SMA break detected."
                advice_type = "EXIT"
            elif target_pct is not None and float(target_pct) > 0 and pnl_pct >= float(target_pct):
                advice = f"TARGET HIT: Up {pnl_pct:+.1f}% (target +{float(target_pct):.1f}%). Book profit or raise stop."
                advice_type = "TRIM"
            elif ai_target_px > entry and ltp >= ai_target_px:
                advice = f"AI TARGET HIT: LTP ₹{ltp:,.2f} reached AI target ₹{ai_target_px:,.0f}. Book partial or trail stop."
                advice_type = "TRIM"
            elif pnl_pct >= 20.0 and (not stop_val or stop_val < entry):
                advice = f"TRIM 50%: Up {pnl_pct:+.1f}% (+2R target hit). Raise stop to breakeven ₹{entry:,.2f}."
                advice_type = "TRIM"
            elif pnl_pct >= 10.0 and stop_val and stop_val < entry:
                advice = f"RAISE STOP: Up {pnl_pct:+.1f}% — trail stop to breakeven ₹{entry:,.2f}."
                advice_type = "STOP_MOVE"
            elif stop_val and pnl_pct >= 5.0 and best_trail >= stop_val * 1.05:
                sl_gain_pct = (best_trail / stop_val - 1.0) * 100.0
                advice = f"TRAIL PROFIT: Up {pnl_pct:+.1f}% — raise stop ₹{stop_val:,.2f} → ₹{best_trail:,.2f} (+{sl_gain_pct:.1f}% above current SL)."
                advice_type = "STOP_MOVE"
            elif (
                account_name == "REAL"
                and ideal_stock_amount > 0
                and inv < ideal_stock_amount * 0.85
                and pnl_pct >= 3.0
                and (not stop_val or ltp > stop_val)
                and (sym_rs >= 65.0 or sym_act in ("BUY", "WAIT-TRIGGER"))
                and market_state_cur != "CORRECTION"
            ):
                headroom = max(0.0, ideal_stock_amount - inv)
                add_qty = int(headroom // ltp) if ltp > 0 else 0
                if headroom >= 5000.0 and add_qty >= 1:
                    advice = f"ADD MORE: Invested ₹{inv:,.0f} vs ₹{ideal_stock_amount:,.0f} ideal — add up to ~₹{headroom:,.0f} ({add_qty} qty) on strength."
                    advice_type = "ADD_MORE"

            gtt = db.gtt_info(setup_d) if account_name == "REAL" else None
            if gtt and gtt["trailing"]:
                if advice_type == "STOP_MOVE":
                    advice, advice_type = "", "HOLD"
                elif advice_type == "TRIM":
                    for tail in (" or raise stop", " or trail stop", f" Raise stop to breakeven ₹{entry:,.2f}."):
                        advice = advice.replace(tail, "")

            items.append({
                "id": t["id"],
                "symbol": sym,
                "qty": qty,
                "avg": round(entry, 2),
                "invested": round(inv, 2),
                "ltp": round(ltp, 2),
                "pnl": round(pnl, 2),
                "pnl_pct": round(pnl_pct, 2),
                "day_pnl": round(day_pnl, 2),
                "day_pnl_pct": round(day_pnl_pct, 2),
                "stop": stop_val,
                "risk_to_sl": risk_sl,
                "target_pct": round(float(target_pct), 1) if target_pct is not None else None,
                "gtt": gtt,
                "stop_type": t["stop_reason"],
                "days": h_days,
                "entry_date": t["entry_date"],
                "account": account_name,
                "rs": sym_rs,
                "vcp_score": sym_vcp,
                "advice": advice,
                "advice_type": advice_type,
            })
        pnl_tot = tot_cur - tot_inv
        pnl_pct_tot = (pnl_tot / tot_inv * 100) if tot_inv else 0.0
        day_pnl_pct_tot = (tot_day_pnl / tot_prev_cur * 100.0) if tot_prev_cur > 0 else 0.0
        summary = {
            "total_invested": round(tot_inv, 2),
            "total_current": round(tot_cur, 2),
            "total_pnl": round(pnl_tot, 2),
            "total_pnl_pct": round(pnl_pct_tot, 2),
            "day_pnl": round(tot_day_pnl, 2),
            "day_pnl_pct": round(day_pnl_pct_tot, 2),
            "open_risk_inr": round(tot_risk_sl, 2),
            "open_positions": len(items)
        }
        return items, summary

    mock_holdings, mock_summary = build_holdings("MOCK")
    real_holdings, real_summary = build_holdings("REAL")
    real_deployed_pct = round((real_summary["total_invested"] / real_capital * 100), 1) if real_capital > 0 else 0.0
    real_avail_cash = round(max(0.0, real_capital - real_summary["total_invested"]), 2)
    real_summary["capital"] = round(real_capital, 2)
    real_summary["ideal_stock_amount"] = round(ideal_stock_amount, 2)
    real_summary["deployed_pct"] = real_deployed_pct
    real_summary["available_cash"] = real_avail_cash
    real_summary["open_risk_pct"] = round((real_summary.get("open_risk_inr", 0.0) / real_capital * 100.0), 2) if real_capital > 0 else 0.0
    held_real_syms = {h["symbol"] for h in real_holdings}

    # Open orders
    open_orders = [dict(o) for o in db.open_orders(conn)]

    # Closed executed trades
    closed_rows = conn.execute("SELECT * FROM trades WHERE status='CLOSED' ORDER BY exit_date DESC").fetchall()
    executed_trades = []
    for c in closed_rows:
        tid = c["id"]
        evs = conn.execute("SELECT run_date, event, price, qty, note, cash_delta FROM trade_events WHERE trade_id=? ORDER BY id", (tid,)).fetchall()
        setup = json.loads(c["setup_json"]) if c["setup_json"] else {}
        executed_trades.append({
            "id": tid,
            "symbol": c["symbol"],
            "account": c["account"] if "account" in c.keys() else "MOCK",
            "entry_type": c["entry_type"],
            "entry_date": c["entry_date"],
            "entry_price": round(c["entry_price"], 2),
            "exit_date": c["exit_date"],
            "avg_exit_price": round(c["avg_exit_price"], 2) if c["avg_exit_price"] else None,
            "exit_reason": c["exit_reason"],
            "realized_pnl": round(c["realized_pnl"], 2) if c["realized_pnl"] else 0.0,
            "r_multiple": round(c["r_multiple"], 2) if c["r_multiple"] is not None else None,
            "holding_days": c["holding_days"],
            "partials": c["partials"],
            "max_gain_pct": round(c["mfe_pct"], 1) if c["mfe_pct"] else None,
            "max_loss_pct": round(c["mae_pct"], 1) if c["mae_pct"] else None,
            "setup": setup,
            "events": [dict(e) for e in evs]
        })

    # Merge today's signals + valid carryover setups from the last 5 trading runs
    run_dates_desc = [r[0] for r in conn.execute("SELECT DISTINCT run_date FROM signals ORDER BY run_date DESC LIMIT 6").fetchall()]
    latest_sig_date = run_dates_desc[0] if run_dates_desc else target_date
    signals_by_sym = {}

    if run_dates_desc:
        today_rows = conn.execute("""
            SELECT s.*, r.grade as ai_grade, r.verdict as ai_verdict, r.thesis as ai_thesis,
                   r.target as ai_target, r.conviction as ai_conviction, r.risks as ai_risks, r.catalyst as ai_catalyst
            FROM signals s
            LEFT JOIN ai_reviews r ON s.symbol = r.symbol
                AND r.review_date = (SELECT MAX(review_date) FROM ai_reviews WHERE symbol = s.symbol)
            WHERE s.run_date = ?
        """, (latest_sig_date,)).fetchall()
        for r in today_rows:
            d = dict(r)
            d["freshness_days"] = 0
            d["is_carryover"] = False
            signals_by_sym[d["symbol"]] = d

        # Carryover scan: recent BUY / WAIT-TRIGGER setups not seen today that remain valid inside +5% buy zone
        if len(run_dates_desc) > 1:
            hist_rows = conn.execute("""
                SELECT s.*, r.grade as ai_grade, r.verdict as ai_verdict, r.thesis as ai_thesis,
                       r.target as ai_target, r.conviction as ai_conviction, r.risks as ai_risks, r.catalyst as ai_catalyst
                FROM signals s
                LEFT JOIN ai_reviews r ON s.symbol = r.symbol
                    AND r.review_date = (SELECT MAX(review_date) FROM ai_reviews WHERE symbol = s.symbol)
                WHERE s.run_date < ? AND s.run_date >= ? AND s.action IN ('BUY', 'WAIT-TRIGGER')
                ORDER BY s.run_date DESC
            """, (latest_sig_date, run_dates_desc[-1])).fetchall()
            date_index = {d_str: idx for idx, d_str in enumerate(run_dates_desc)}
            carry_missing = [
                r["symbol"] for r in hist_rows
                if r["symbol"] not in signals_by_sym and r["symbol"] not in held_real_syms
            ]
            if carry_missing:
                try:
                    live_carry = yahoo_fetch.fetch_live_quotes(list(dict.fromkeys(carry_missing)))
                    for csym, cq in (live_carry or {}).items():
                        if cq and cq.get("ltp"):
                            prices[csym] = float(cq["ltp"])
                except Exception:
                    pass
            for r in hist_rows:
                sym = r["symbol"]
                if sym in signals_by_sym or sym in held_real_syms:
                    continue
                d = dict(r)
                ltp = float(prices.get(sym, d.get("close") or 0.0) or 0.0)
                pivot = float(d.get("pivot") or 0.0)
                stop = float(d.get("stop") or 0.0)
                if pivot > 0 and stop > 0 and stop < ltp <= pivot * 1.05 and ltp >= pivot * 0.97:
                    d["close"] = ltp
                    d["freshness_days"] = date_index.get(d["run_date"], 1)
                    d["is_carryover"] = True
                    signals_by_sym[sym] = d
                elif sym not in signals_by_sym and ltp > 0:
                    d["close"] = ltp
                    d["action"] = "AVOID"
                    d["is_carryover"] = False
                    signals_by_sym[sym] = d

    signals = list(signals_by_sym.values())

    try:
        plan_data = trade_plan.plan(conn, latest_sig_date, real_capital)
        plan_by_sym = {item["symbol"]: item for item in plan_data.get("items", [])}
    except Exception:
        plan_by_sym = {}

    # Clean Shadow Book (confirmed VCP BUY setups only, max 10 concurrent @ ₹1L = ₹10L)
    tracker_data = compute_shadow_tracker(conn, 60, data_root=root)
    tracker_by_sym = {item["symbol"]: item for item in tracker_data.get("items", [])}

    risk_budget = real_capital * 0.01  # 1% of configured real capital
    max_pos_cap = min(real_capital * 0.25, float(ideal_stock_amount or 0.0)) if float(ideal_stock_amount or 0.0) > 0 else (real_capital * 0.25)

    for s in signals:
        sym = s["symbol"]
        tp_item = plan_by_sym.get(sym)
        if tp_item:
            s["order_spec"] = tp_item.get("order")
            # Strip misleading legacy 5-slot paper-account messages
            raw_why = tp_item.get("why") or []
            s["why_bullets"] = [
                w for w in raw_why
                if "paper account" not in w.lower() and "free position slot" not in w.lower()
            ]
            if not s["why_bullets"]:
                pos, _ = trade_plan.setup_reasons(s)
                s["why_bullets"] = pos
            s["cautions"] = tp_item.get("cautions") or []
            s["tag"] = tp_item.get("tag")
            raw_txt = tp_item.get("tag_txt") or ""
            s["tag_txt"] = "" if "paper account" in raw_txt.lower() else raw_txt
        else:
            pos, cau = trade_plan.setup_reasons(s)
            s["order_spec"] = f"{s.get('action')} @ {s.get('close')} · Stop {s.get('stop')}"
            s["why_bullets"] = pos
            s["cautions"] = cau
            s["tag"] = "CARRYOVER" if s.get("is_carryover") else "WATCH"
            s["tag_txt"] = f"Carryover from {s.get('run_date')} — still inside safe buy zone" if s.get("is_carryover") else (s.get("note") or "")

        # Map tracker / first-trigger performance & noise pullback info
        tr = tracker_by_sym.get(sym)
        close_px = s.get("close") or 0.0
        pivot_px = s.get("pivot") or 0.0
        stop_px = s.get("stop") or 0.0
        if tr:
            s["first_trigger_date"] = tr.get("trigger_date")
            s["first_trigger_price"] = tr.get("pivot")
            s["yield_since_trigger"] = tr.get("current_pnl_pct", 0.0)
            s["yield_r"] = tr.get("current_r", 0.0)
            s["tracker_status"] = tr.get("status")
            s["is_noise_pullback"] = tr.get("is_noise_pullback", False)
        elif sym in first_buy_map and pivot_px > 0 and close_px > stop_px:
            f_date = first_buy_map[sym]
            s["first_trigger_date"] = f_date
            s["first_trigger_price"] = pivot_px
            s["yield_since_trigger"] = round((close_px - pivot_px) / pivot_px * 100, 2)
            s["yield_r"] = round((close_px - pivot_px) / max(0.01, pivot_px - stop_px), 2)
            s["tracker_status"] = "IN_BUY_ZONE" if close_px <= pivot_px * 1.05 else "EXTENDED"
            s["is_noise_pullback"] = (s["tracker_status"] == "IN_BUY_ZONE" and f_date != latest_sig_date)

        # Freshness badge text for UI
        if s.get("is_noise_pullback"):
            s["freshness_label"] = f"NOISE PULLBACK ({s.get('freshness_days', 1)}d)"
        elif s.get("is_carryover"):
            s["freshness_label"] = f"CARRYOVER ({s.get('freshness_days', 1)}d)"
        else:
            s["freshness_label"] = "NEW TODAY"

        # Chart thumbnail check
        chart_file = root / "reports" / "dossier" / target_date / f"{sym}_daily.png"
        if not chart_file.exists():
            for d_dir in sorted((root / "reports" / "dossier").glob("*/"), reverse=True):
                cand = d_dir / f"{sym}_daily.png"
                if cand.exists():
                    chart_file = cand
                    break
        if chart_file.exists():
            s["chart_path"] = str(chart_file)

        s["rank_score"] = round(compute_rank_score(s), 1)
        per_share_risk = max(1.0, close_px - stop_px)
        raw_qty = max(1, math.floor(risk_budget / per_share_risk))
        cap_qty = max(1, math.floor(max_pos_cap / max(1.0, close_px)))
        s["suggested_qty"] = min(raw_qty, cap_qty)
        s["suggested_alloc"] = round(s["suggested_qty"] * close_px, 2)

    # Sort signals Strongest to Weakest (unified across today + valid carryovers)
    signals.sort(key=lambda x: x["rank_score"], reverse=True)

    # Enrich every Shadow Book item with exact Trade Plan & AI fields (1:1 collapsed panel in UI)
    signals_by_sym = {s["symbol"]: s for s in signals}
    ai_latest_rows = conn.execute(
        "SELECT r.* FROM ai_reviews r "
        "WHERE r.review_date = (SELECT MAX(review_date) FROM ai_reviews WHERE symbol = r.symbol)"
    ).fetchall()
    ai_latest_map = {r["symbol"]: dict(r) for r in ai_latest_rows}
    plan_fields = (
        "action", "tt", "vol_dryup", "vol_ratio", "base_days", "order_spec",
        "why_bullets", "cautions", "suggested_qty", "suggested_alloc",
        "freshness_label", "tag_txt", "ai_grade", "ai_verdict", "ai_thesis",
        "ai_risks", "ai_catalyst", "ai_target", "ai_conviction", "rank_score",
    )
    for item in tracker_data.get("items", []):
        sym = item["symbol"]
        src = signals_by_sym.get(sym)
        if not src:
            sig_fb = latest_by_sym.get(sym)
            if sig_fb:
                pos, cau = trade_plan.setup_reasons(sig_fb)
                close_fb = sig_fb.get("close") or item.get("current_price") or 0.0
                stop_fb = sig_fb.get("stop") or item.get("stop") or 0.0
                per_risk = max(1.0, close_fb - stop_fb)
                qty_fb = min(max(1, math.floor(risk_budget / per_risk)), max(1, math.floor(max_pos_cap / max(1.0, close_fb))))
                ai_r = ai_latest_map.get(sym) or {}
                src = {
                    **sig_fb,
                    "order_spec": f"{sig_fb.get('action')} @ ₹{close_fb:,.2f} · Stop ₹{stop_fb:,.2f}",
                    "why_bullets": pos,
                    "cautions": cau,
                    "suggested_qty": qty_fb,
                    "suggested_alloc": round(qty_fb * close_fb, 2),
                    "freshness_label": item.get("status", ""),
                    "tag_txt": item.get("status_note", ""),
                    "ai_grade": ai_r.get("grade"),
                    "ai_verdict": ai_r.get("verdict"),
                    "ai_thesis": ai_r.get("thesis"),
                    "ai_risks": ai_r.get("risks"),
                    "ai_catalyst": ai_r.get("catalyst"),
                    "ai_target": ai_r.get("target"),
                    "ai_conviction": ai_r.get("conviction"),
                    "rank_score": round(compute_rank_score(sig_fb), 1),
                }
        if src:
            for k in plan_fields:
                if k in src and src[k] is not None:
                    item[k] = src[k]

    # Attach cached next earnings dates + 3-trading-day warnings (Mon-Fri inclusive) + stop_diff_pct
    earn_map = db.get_symbol_earnings_map(conn)
    today_ist_d = datetime.now(IST).date()
    for s in signals:
        ed = (earn_map.get(str(s.get("symbol") or "").upper()) or {}).get("next_earnings_date", "")
        s["next_earnings_date"] = ed
        s["earnings_trading_days"] = db.trading_days_until_inclusive(today_ist_d, ed)
    sector_meta_map: dict[str, str] = {}
    try:
        for sr in conn.execute("SELECT symbol, sector FROM symbol_meta").fetchall():
            if sr["sector"]:
                sector_meta_map[str(sr["symbol"]).upper()] = str(sr["sector"]).strip()
    except Exception:
        pass
    try:
        from autonomous_agent.sector_map import resolve_symbol_sector as _resolve_sec
    except Exception:
        _resolve_sec = lambda _c, s: (sector_meta_map.get(s, "BROAD") or "BROAD", "^NSEI")

    sector_totals: dict[str, float] = {}
    for h in real_holdings:
        ed = (earn_map.get(str(h.get("symbol") or "").upper()) or {}).get("next_earnings_date", "")
        h["next_earnings_date"] = ed
        h["earnings_trading_days"] = db.trading_days_until_inclusive(today_ist_d, ed)
        h_stop = float(h.get("stop") or h.get("current_stop") or 0.0)
        h_ltp = float(h.get("ltp") or 0.0)
        h["stop_diff_pct"] = round(((h_stop - h_ltp) / h_ltp) * 100.0, 1) if (h_stop > 0 and h_ltp > 0) else None
        h_pnl_pct = float(h.get("pnl_pct") or 0.0)
        if h_pnl_pct < 10.0:
            h["next_milestone"] = f"+10% BE (+{10.0 - h_pnl_pct:.1f}%)"
        elif h_pnl_pct < 20.0:
            h["next_milestone"] = f"+20% Trim (+{20.0 - h_pnl_pct:.1f}%)"
        else:
            h["next_milestone"] = "Trail 21-EMA / 50-SMA"
        sym_u = str(h.get("symbol") or "").upper()
        try:
            sec_res = _resolve_sec(conn, sym_u)
            sec = sec_res[0] if isinstance(sec_res, (tuple, list)) else str(sec_res or "BROAD")
        except Exception:
            sec = sector_meta_map.get(sym_u, "BROAD") or "BROAD"
        h["sector"] = sec
        sector_totals[sec] = sector_totals.get(sec, 0.0) + float(h.get("invested") or 0.0)

    tot_inv_sec = sum(sector_totals.values())
    real_summary["top_sectors"] = [
        {
            "sector": sec,
            "invested": round(amt, 2),
            "pct": round((amt / tot_inv_sec) * 100.0, 1) if tot_inv_sec > 0 else 0.0,
        }
        for sec, amt in sorted(sector_totals.items(), key=lambda kv: kv[1], reverse=True)[:4]
    ]

    # Strict Top-6 Focus Cap for Actionable Plan (demotes weak-volume, earnings-soon & lower-ranked setups to Watchlist)
    actionable_count = 0
    for i, s in enumerate(signals, 1):
        s["rank"] = i
        act = s.get("action", "")
        in_held = s["symbol"] in held_real_syms
        etd = s.get("earnings_trading_days")
        earn_soon = etd is not None and 1 <= int(etd) <= 3
        eligible = (
            not in_held
            and not earn_soon
            and (
                act == "BUY"
                or (s.get("is_carryover") and s.get("tracker_status") == "IN_BUY_ZONE")
                or (act == "WAIT-TRIGGER" and (s.get("vcp_score") or 0) >= 3 and (s.get("rs") or 0) >= 75 and (s.get("stop_pct") or 99) <= 8.0)
            )
        )
        if eligible and actionable_count < 6:
            actionable_count += 1
            s["is_actionable"] = True
            s["actionable_rank"] = actionable_count
            s["is_top_pick"] = (actionable_count <= 3)
        else:
            s["is_actionable"] = False
            s["actionable_rank"] = None
            s["is_top_pick"] = False

    # Build Real Portfolio Advisories & Capital Swap Suggestions (at >=80% of Real Capital or low cash)
    real_alerts = []
    # Surface capital-protection SELL GTT anomalies persisted during last successful Kite GTT sync
    try:
        anom_row = conn.execute("SELECT value FROM meta WHERE key='gtt_anomalies_json'").fetchone()
        if anom_row and anom_row[0]:
            for anom in json.loads(anom_row[0]) or []:
                if isinstance(anom, dict) and anom.get("symbol") and anom.get("type"):
                    real_alerts.append({
                        "symbol": str(anom["symbol"]).upper(),
                        "trade_id": 0,
                        "type": str(anom["type"]),
                        "message": str(anom.get("message") or ""),
                    })
    except Exception:
        pass
    for h in real_holdings:
        etd = h.get("earnings_trading_days")
        if etd is not None and 1 <= int(etd) <= 3 and not db.is_suppressed(conn, h["symbol"], "EXIT", datetime.now(IST)):
            ed_lbl = h.get("next_earnings_date", "")
            day_lbl = "today" if int(etd) == 1 else f"in {etd} trading days ({ed_lbl})"
            real_alerts.append({
                "symbol": h["symbol"],
                "trade_id": h["id"],
                "type": "EXIT",
                "message": f"⚠️ Earnings {day_lbl} — review or close to avoid earnings gap risk.",
            })
        if h.get("advice") and not db.is_suppressed(conn, h["symbol"], h["advice_type"], datetime.now(IST)):
            real_alerts.append({
                "symbol": h["symbol"],
                "trade_id": h["id"],
                "type": h["advice_type"],
                "message": h["advice"],
            })

    swap_suggestions = []
    top_candidates = [
        s for s in signals
        if s.get("is_actionable") and s.get("symbol") not in held_real_syms
        and (s.get("action") == "BUY" or s.get("tracker_status") == "IN_BUY_ZONE" or s.get("actionable_rank", 99) <= 3)
    ][:3]

    if real_holdings and top_candidates:
        top_pick = top_candidates[0]
        needs_capital = (real_deployed_pct >= 80.0) or (real_avail_cash < top_pick["suggested_alloc"])
        if needs_capital:
            # Find weakest laggard holdings eligible for rotation
            ranked_holdings = []
            for h in real_holdings:
                sig_h = latest_by_sym.get(h["symbol"], {})
                h_rank = compute_rank_score(sig_h) if sig_h else (80.0 + h["pnl_pct"])
                is_laggard = (h["days"] >= 7 and h["pnl_pct"] < 3.0) or (0 < h.get("rs", 0) < 70)
                score_gap = top_pick["rank_score"] - h_rank
                if is_laggard or score_gap >= 60.0:
                    ranked_holdings.append((h["pnl_pct"], h.get("rs", 70), h_rank, score_gap, h))
            ranked_holdings.sort(key=lambda x: (x[0], x[1], x[2]))

            for idx, (_, _, _, score_gap, weak_h) in enumerate(ranked_holdings[:2]):
                pick = top_candidates[min(idx, len(top_candidates) - 1)]
                why_weak = []
                if weak_h["days"] >= 7 and weak_h["pnl_pct"] < 3.0:
                    why_weak.append(f"stalled {weak_h['pnl_pct']:+.1f}% in {weak_h['days']}d")
                elif weak_h["pnl_pct"] < 0:
                    why_weak.append(f"in drawdown ({weak_h['pnl_pct']:+.1f}%)")
                if 0 < weak_h.get("rs", 0) < 70:
                    why_weak.append(f"weak RS {weak_h['rs']:.0f}")
                if not why_weak:
                    why_weak.append(f"lower setup score (gap {score_gap:.0f} pts)")

                swap_suggestions.append({
                    "close_symbol": weak_h["symbol"],
                    "close_trade_id": weak_h["id"],
                    "close_pnl_pct": weak_h["pnl_pct"],
                    "close_days": weak_h["days"],
                    "close_rs": weak_h.get("rs", 0),
                    "freed_capital": round(weak_h["qty"] * weak_h["ltp"], 0),
                    "open_symbol": pick["symbol"],
                    "open_action": pick.get("action", ""),
                    "open_rank": pick.get("actionable_rank") or pick.get("rank"),
                    "open_rs": round(pick.get("rs") or 0, 0),
                    "open_vcp_score": pick.get("vcp_score") or 0,
                    "open_price": pick.get("close") or 0,
                    "reason": (
                        f"Capital {real_deployed_pct:.0f}% deployed (₹{real_avail_cash:,.0f} free). "
                        f"{weak_h['symbol']} ({', '.join(why_weak)}) → Rotate ₹{weak_h['qty'] * weak_h['ltp']:,.0f} "
                        f"into #{pick.get('actionable_rank') or pick.get('rank')} {pick['symbol']} "
                        f"({pick.get('action')}, VCP {pick.get('vcp_score')}/5, RS {pick.get('rs') or 0:.0f})."
                    )
                })

    # Count unread notifications + fetch recent notifications for Mac & mobile mirror
    unread_count = conn.execute("SELECT COUNT(*) FROM notifications WHERE is_read=0").fetchone()[0]
    notif_rows = conn.execute(
        "SELECT id, created_at, date_group, title, body, category, symbol, is_read "
        "FROM notifications ORDER BY created_at DESC, id DESC LIMIT 100"
    ).fetchall()
    notifications_list = [dict(nr) for nr in notif_rows]

    # Recent high-impact/actionable news for held REAL stocks (from seen_news; NEUTRAL lives in all_news)
    cname_map = {
        r["symbol"].upper(): r["company_name"]
        for r in conn.execute("SELECT symbol, company_name FROM symbol_meta").fetchall()
        if r["company_name"]
    }
    real_news = []
    if held_real_syms:
        placeholders = ",".join("?" for _ in held_real_syms)
        news_rows = conn.execute(
            f"SELECT title_hash, symbol, title, link, pub_date, is_high_impact, first_seen, "
            f"sentiment, COALESCE(is_critical,0) AS is_critical, COALESCE(ai_scored,0) AS ai_scored, "
            f"COALESCE(scope,'HOLDING') AS scope, COALESCE(summary,'') AS summary "
            f"FROM seen_news WHERE symbol IN ({placeholders}) AND COALESCE(dismissed,0)=0 ORDER BY first_seen DESC LIMIT 50",
            tuple(held_real_syms),
        ).fetchall()
        for nr in news_rows:
            item = dict(nr)
            raw_t = str(item.get("title") or "")
            raw_lnk = str(item.get("link") or "")
            if db.is_news_source_blocked(conn, raw_t) or db.is_news_source_blocked(conn, raw_lnk):
                continue
            sym_u = str(item.get("symbol") or "").upper()
            if not real_monitor._headline_matches_symbol(sym_u, raw_t, company_name=cname_map.get(sym_u, "")):
                continue
            sent = item.get("sentiment") or real_monitor.classify_news_sentiment(raw_t)
            is_crit = bool(item.get("is_critical"))
            if not is_crit and sent not in ("POSITIVE", "NEGATIVE"):
                continue
            item["sentiment"] = sent
            item["is_critical"] = is_crit
            item["ai_scored"] = bool(item.get("ai_scored"))
            item["source"] = raw_t.rsplit(" - ", 1)[1].strip() if " - " in raw_t else ""
            real_news.append(item)

    # Full 7-day rolling Stock News Feed (all sentiments across Holdings, Plan, Watchlist, Favourites)
    cutoff_7d_news = (datetime.now(IST) - timedelta(days=7)).strftime("%Y-%m-%d %H:%M:%S")
    all_news_rows = conn.execute(
        "SELECT title_hash, symbol, title, link, pub_date, is_high_impact, first_seen, "
        "sentiment, COALESCE(is_critical,0) AS is_critical, COALESCE(ai_scored,0) AS ai_scored, "
        "COALESCE(scope,'HOLDING') AS scope, COALESCE(summary,'') AS summary "
        "FROM seen_news WHERE (first_seen IS NULL OR first_seen >= ?) AND COALESCE(dismissed,0)=0 "
        "ORDER BY first_seen DESC LIMIT 120",
        (cutoff_7d_news,),
    ).fetchall()
    all_news = []
    for nr in all_news_rows:
        item = dict(nr)
        raw_t = str(item.get("title") or "")
        sym_u = str(item.get("symbol") or "").upper()
        if not real_monitor._headline_matches_symbol(sym_u, raw_t, company_name=cname_map.get(sym_u, "")):
            continue
        item["sentiment"] = item.get("sentiment") or real_monitor.classify_news_sentiment(raw_t)
        item["is_critical"] = bool(item.get("is_critical"))
        item["ai_scored"] = bool(item.get("ai_scored"))
        item["source"] = raw_t.rsplit(" - ", 1)[1].strip() if " - " in raw_t else ""
        all_news.append(item)

    # Sticky critical news alerts across Holdings, Plan, and Watchlist until dismissed
    critical_news_alerts = _load_active_critical_news(conn, cname_map)

    # Recent single-stock ad-hoc checks
    adhoc_rows = conn.execute("SELECT symbol, checked_at, payload_json FROM ad_hoc_checks ORDER BY checked_at DESC LIMIT 10").fetchall()
    ad_hoc_checks = []
    for ar in adhoc_rows:
        try:
            p = json.loads(ar["payload_json"])
            p["checked_at"] = ar["checked_at"]
            ad_hoc_checks.append(p)
        except Exception:
            pass

    ai_brief_row = conn.execute(
        "SELECT review_date, market_brief, portfolio_advice, created_at FROM ai_briefs ORDER BY review_date DESC LIMIT 1"
    ).fetchone()
    real_ai_rows = conn.execute(
        "SELECT r.* FROM real_ai_reviews r "
        "WHERE r.review_date = (SELECT MAX(review_date) FROM real_ai_reviews WHERE symbol = r.symbol) "
        "ORDER BY r.review_date DESC, r.symbol"
    ).fetchall()
    real_ai_map = {r["symbol"]: dict(r) for r in real_ai_rows}

    for h in real_holdings:
        ai_r = real_ai_map.get(h["symbol"])
        if ai_r and (h.get("gtt") or {}).get("trailing"):
            _mark_trailing_review(ai_r)
        h["ai_review"] = ai_r
        if h.get("advice_type") == "EXIT":
            h["effective_action"] = "EXIT"
        elif ai_r:
            h["effective_action"] = db.normalize_action(ai_r.get("action"))
        else:
            h["effective_action"] = db.normalize_action(h.get("advice_type"))
    deep_ai_rows = conn.execute(
        "SELECT d.* FROM deep_ai_reviews d "
        "WHERE d.review_date = (SELECT MAX(review_date) FROM deep_ai_reviews WHERE symbol = d.symbol) "
        "ORDER BY d.review_date DESC, d.symbol"
    ).fetchall()
    today_dt = datetime.now().date()
    deep_ai_map = {}
    for r in deep_ai_rows:
        d = dict(r)
        rdate_str = str(d.get("review_date") or "").strip()
        age_days = None
        if rdate_str:
            try:
                age_days = max(0, (today_dt - datetime.strptime(rdate_str[:10], "%Y-%m-%d").date()).days)
            except Exception:
                age_days = None
        d["review_age_days"] = age_days
        d["is_stale"] = bool(age_days is not None and age_days >= 5)
        d["freshness"] = (
            "STALE" if (age_days is not None and age_days >= 5)
            else ("AGING" if (age_days is not None and age_days >= 3) else "FRESH")
        )
        deep_ai_map[r["symbol"]] = d
    fav_rows = conn.execute("SELECT symbol, added_at, source, snapshot_json FROM favorites ORDER BY added_at DESC").fetchall()
    fav_syms = {str(r["symbol"]).upper() for r in fav_rows}
    note_rows = conn.execute("SELECT symbol, note FROM stock_notes").fetchall()
    note_map = {str(r["symbol"]).upper(): str(r["note"] or "") for r in note_rows if str(r["note"] or "").strip()}

    def _attach_fav_note(obj: dict):
        sym_u = str(obj.get("symbol") or "").upper()
        obj["is_favorite"] = sym_u in fav_syms
        obj["user_note"] = note_map.get(sym_u, "")
        if not obj.get("company_name") and cname_map.get(sym_u):
            obj["company_name"] = cname_map[sym_u]

    for h in real_holdings:
        _attach_fav_note(h)
    for h in mock_holdings:
        _attach_fav_note(h)
    agent_open_syms: set[str] = set()
    agent_watch_syms: set[str] = set()
    try:
        for ar in conn.execute("SELECT symbol FROM agent_trades WHERE status='OPEN'").fetchall():
            agent_open_syms.add(str(ar["symbol"]).upper())
        for aw in conn.execute("SELECT symbol FROM agent_watchlist WHERE COALESCE(status, '') != 'DROPPED'").fetchall():
            agent_watch_syms.add(str(aw["symbol"]).upper())
    except Exception:
        pass
    for s in signals:
        s["deep_ai"] = deep_ai_map.get(s["symbol"])
        sym_u = str(s.get("symbol") or "").upper()
        s["in_agent_open"] = sym_u in agent_open_syms
        s["in_agent_watch"] = sym_u in agent_watch_syms and sym_u not in agent_open_syms
        s["in_agent"] = sym_u in agent_open_syms or sym_u in agent_watch_syms
        s["in_real"] = sym_u in held_real_syms
        s_close = float(s.get("close") or 0.0)
        s_pivot = float(s.get("pivot") or 0.0)
        s_vol = float(s.get("vol_ratio") or 0.0)
        s_act = str(s.get("action") or "").upper()
        s["pivot_gap_pct"] = round(((s_close - s_pivot) / s_pivot) * 100.0, 1) if (s_close > 0 and s_pivot > 0) else None
        if s_act == "BUY":
            s["waiting_for"] = "Ready: Breakout + Vol confirmed" if s_vol >= 1.5 else f"Ready: Above Pivot (Vol {s_vol:.1f}x)"
        elif s_pivot > 0 and s_close < s_pivot:
            s["waiting_for"] = f"Waiting: Pivot ₹{s_pivot:,.1f} break + Vol ≥1.5x" if s_vol < 1.5 else f"Waiting: Price break above Pivot ₹{s_pivot:,.1f}"
        elif s_vol < 1.5:
            s["waiting_for"] = f"Waiting: Breakout Vol ≥1.5x (now {s_vol:.1f}x)"
        else:
            s["waiting_for"] = "Ready near Pivot"
        _attach_fav_note(s)
    for item in tracker_data.get("items", []):
        item["deep_ai"] = deep_ai_map.get(item["symbol"])
        _attach_fav_note(item)
    for ac in ad_hoc_checks:
        _attach_fav_note(ac)

    sig_by_sym = {str(s.get("symbol") or "").upper(): s for s in signals}
    favorites_list = []
    for fr in fav_rows:
        fsym = str(fr["symbol"] or "").upper()
        if fsym in sig_by_sym:
            fcard = dict(sig_by_sym[fsym])
        else:
            try:
                fcard = json.loads(fr["snapshot_json"] or "{}") if fr["snapshot_json"] else {}
                if not isinstance(fcard, dict):
                    fcard = {}
            except Exception:
                fcard = {}
            fcard["symbol"] = fsym
            if fsym in prices and prices[fsym]:
                fcard["close"] = prices[fsym]
            fcard.setdefault("action", "WATCH")
            fcard.setdefault("deep_ai", deep_ai_map.get(fsym))
        fcard["fav_source"] = fr["source"] or "MANUAL"
        fcard["fav_added_at"] = fr["added_at"] or ""
        _attach_fav_note(fcard)
        favorites_list.append(fcard)

    strategy_analytics = _compute_strategy_analytics(conn, real_summary, executed_trades, tracker_data, latest_by_sym)
    try:
        from autonomous_agent.agent_engine import get_agent_book_status
        agent_book = get_agent_book_status(conn, prices)
    except Exception:
        agent_book = None
    price_alerts_list = db.get_price_alerts(conn, enabled_only=False)
    for al in price_alerts_list:
        sym_u = str(al.get("symbol") or "").upper()
        al["ltp"] = float(prices.get(sym_u) or al.get("baseline_price") or 0.0)
    price_alert_history_list = db.get_price_alert_history(conn, limit=100)
    today_dt = datetime.now(IST).date()
    post_exit_list = []
    for pe in db.get_post_exit_tracking(conn, active_only=False):
        ex_px = float(pe.get("exit_price") or 0.0)
        qty_ex = int(pe.get("exit_qty") or 0)
        cur_px = float(pe.get("last_price") or ex_px)
        hi_px = float(pe.get("high_after_exit") or cur_px)
        lo_px = float(pe.get("low_after_exit") or cur_px)
        chg_pct = round(((cur_px - ex_px) / ex_px * 100.0), 2) if ex_px > 0 else 0.0
        hi_pct = round(((hi_px - ex_px) / ex_px * 100.0), 2) if ex_px > 0 else 0.0
        lo_pct = round(((lo_px - ex_px) / ex_px * 100.0), 2) if ex_px > 0 else 0.0
        delta_inr = round((cur_px - ex_px) * qty_ex, 2)
        try:
            ex_dt = datetime.strptime(str(pe.get("exit_date") or "")[:10], "%Y-%m-%d").date()
            elapsed = max(0, (today_dt - ex_dt).days)
        except Exception:
            elapsed = 0
        days_elapsed = min(30, elapsed)
        days_left = max(0, 30 - elapsed)
        if chg_pct <= -3.0:
            verdict = "GOOD EXIT"
        elif chg_pct >= 5.0:
            verdict = "SOLD EARLY"
        else:
            verdict = "FLAT"
        post_exit_list.append({
            **pe,
            "days_elapsed": days_elapsed,
            "days_left": days_left,
            "change_pct": chg_pct,
            "delta_inr": delta_inr,
            "high_pct": hi_pct,
            "low_pct": lo_pct,
            "verdict": verdict,
        })
    conn.close()

    n50_close, n50_chg = _get_nifty50_quote()

    return json.dumps({
        "initialized": True,
        "last_run": dict(last_run) if last_run else None,
        "equity": dict(last_equity) if last_equity else None,
        "unread_notifications": unread_count,
        "notifications": notifications_list,
        "price_alerts": price_alerts_list,
        "price_alert_history": price_alert_history_list,
        "notification_prefs": real_monitor.load_notification_prefs(root),
        "strategy_analytics": strategy_analytics,
        "portfolio": {
            "total_invested": mock_summary["total_invested"],
            "total_current": mock_summary["total_current"],
            "total_pnl": mock_summary["total_pnl"],
            "total_pnl_pct": mock_summary["total_pnl_pct"],
            "cash": round(last_equity["cash"], 2) if last_equity else 0.0,
            "equity": round(last_equity["equity"], 2) if last_equity else mock_summary["total_current"],
            "exposure_pct": round(last_equity["exposure_pct"], 1) if last_equity else 0.0,
            "open_positions": mock_summary["open_positions"],
            "bench_close": round(last_run["bench_close"], 2) if last_run and last_run["bench_close"] else 0.0,
            "nifty50_close": n50_close,
            "nifty50_chg_pct": n50_chg,
            "market_state": last_run["market_state"] if last_run else "UNKNOWN",
            "run_date": last_run["run_date"] if last_run else ""
        },
        "real_portfolio": real_summary,
        "real_alerts": real_alerts,
        "real_news": real_news,
        "all_news": all_news,
        "critical_news_alerts": critical_news_alerts,
        "swap_suggestions": swap_suggestions,
        "holdings": mock_holdings,
        "real_holdings": real_holdings,
        "post_exit_tracking": post_exit_list,
        "real_ai_reviews": list(real_ai_map.values()),
        "deep_ai_reviews": deep_ai_map,
        "open_orders": open_orders,
        "executed_trades": executed_trades,
        "signals": signals,
        "favorites": favorites_list,
        "ai_brief": {**dict(ai_brief_row), "advice_bullets": _advice_bullets(ai_brief_row["portfolio_advice"])} if ai_brief_row else None,
        "ad_hoc_checks": ad_hoc_checks,
        "shadow_tracker": tracker_data,
        "agent_book": agent_book,
        "dashboard_path": str(root / "reports" / "dashboard.html")
    }, default=str)


def get_notification_prefs(data_dir: str) -> str:
    root = setup_env(data_dir)
    return json.dumps(real_monitor.load_notification_prefs(root))


def toggle_favorite(data_dir: str, symbol: str, source: str = "MANUAL", snapshot_json: str = "") -> str:
    """Toggle a stock in/out of favorites (wishlist), storing snapshot_json for off-scan fallback."""
    sym = str(symbol or "").strip().upper()
    if not sym:
        return json.dumps({"success": False, "error": "Missing symbol"})
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    exists = conn.execute("SELECT 1 FROM favorites WHERE symbol=?", (sym,)).fetchone()
    if exists:
        conn.execute("DELETE FROM favorites WHERE symbol=?", (sym,))
        is_fav = False
    else:
        now_ts = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S")
        conn.execute(
            "INSERT OR REPLACE INTO favorites(symbol, added_at, source, snapshot_json) VALUES(?,?,?,?)",
            (sym, now_ts, str(source or "MANUAL").upper(), str(snapshot_json or "")),
        )
        is_fav = True
    conn.commit()
    conn.close()
    return json.dumps({"success": True, "symbol": sym, "is_favorite": is_fav})


def save_stock_note(data_dir: str, symbol: str, note: str) -> str:
    """Save or clear a per-symbol custom user note shared across all tabs."""
    sym = str(symbol or "").strip().upper()
    if not sym:
        return json.dumps({"success": False, "error": "Missing symbol"})
    clean_note = str(note or "").strip()
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    if not clean_note:
        conn.execute("DELETE FROM stock_notes WHERE symbol=?", (sym,))
    else:
        now_ts = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S")
        conn.execute(
            "INSERT OR REPLACE INTO stock_notes(symbol, note, updated_at) VALUES(?,?,?)",
            (sym, clean_note, now_ts),
        )
    conn.commit()
    conn.close()
    return json.dumps({"success": True, "symbol": sym, "note": clean_note})


def dismiss_critical_news(data_dir: str, title_hash: str) -> str:
    """Mark a sticky critical news alert as dismissed in seen_news."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    conn.execute("UPDATE seen_news SET dismissed=1 WHERE title_hash=?", (str(title_hash or "").strip(),))
    conn.commit()
    conn.close()
    return json.dumps({"success": True, "title_hash": title_hash})


def fetch_symbol_key_news(data_dir: str, symbol: str) -> str:
    """On-demand zero-AI key news refresh for a single stock; returns high-impact POSITIVE/NEGATIVE/CRITICAL news."""
    sym_u = str(symbol or "").strip().upper()
    if not sym_u:
        return json.dumps({"success": False, "error": "Missing symbol", "news": []})
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    cnames = real_monitor._get_or_update_company_names(conn, [sym_u])
    cname = cnames.get(sym_u, "")
    try:
        real_monitor.fetch_stock_news_today(conn, sym_u, scope="PLAN", critical_only=False, company_name=cname)
    except Exception:
        pass
    cutoff_7d = (datetime.now(IST) - timedelta(days=7)).strftime("%Y-%m-%d %H:%M:%S")
    rows = conn.execute(
        "SELECT title_hash, symbol, title, link, pub_date, is_high_impact, first_seen, "
        "sentiment, COALESCE(is_critical,0) AS is_critical, COALESCE(scope,'PLAN') AS scope, COALESCE(summary,'') AS summary "
        "FROM seen_news WHERE symbol=? AND (first_seen IS NULL OR first_seen >= ?) AND COALESCE(dismissed,0)=0 "
        "ORDER BY first_seen DESC LIMIT 30",
        (sym_u, cutoff_7d),
    ).fetchall()
    conn.close()
    key_news = []
    for nr in rows:
        item = dict(nr)
        raw_t = str(item.get("title") or "")
        if not real_monitor._headline_matches_symbol(sym_u, raw_t, company_name=cname):
            continue
        sent = item.get("sentiment") or real_monitor.classify_news_sentiment(raw_t)
        is_crit = bool(item.get("is_critical"))
        if not is_crit and sent not in ("POSITIVE", "NEGATIVE"):
            continue
        item["sentiment"] = sent
        item["is_critical"] = is_crit
        item["source"] = raw_t.rsplit(" - ", 1)[1].strip() if " - " in raw_t else ""
        key_news.append(item)
    return json.dumps({"success": True, "symbol": sym_u, "company_name": cname, "news": key_news}, default=str)


def set_notification_prefs(
    data_dir: str,
    notify_ai_hold: bool = False,
    intraday_move_step_pct: int = 2,
    include_news: bool = True,
    show_news_banners: bool = True,
) -> str:
    root = setup_env(data_dir)
    prefs = real_monitor.save_notification_prefs(
        root,
        notify_ai_hold,
        intraday_move_step_pct,
        include_news,
        show_news_banners,
    )
    return json.dumps(prefs)


def _load_active_critical_news(conn: sqlite3.Connection, cname_map: dict[str, str] | None = None) -> list[dict]:
    """Load undismissed sticky critical news items with normalized metadata."""
    if cname_map is None:
        cname_map = {
            r["symbol"].upper(): r["company_name"]
            for r in conn.execute("SELECT symbol, company_name FROM symbol_meta").fetchall()
            if r["company_name"]
        }
    crit_rows = conn.execute(
        "SELECT title_hash, symbol, title, link, pub_date, first_seen, sentiment, "
        "COALESCE(ai_scored,0) AS ai_scored, COALESCE(scope,'HOLDING') AS scope, COALESCE(summary,'') AS summary "
        "FROM seen_news WHERE COALESCE(is_critical,0)=1 AND COALESCE(dismissed,0)=0 "
        "ORDER BY first_seen DESC LIMIT 30"
    ).fetchall()
    out = []
    for cr in crit_rows:
        citem = dict(cr)
        raw_t = str(citem.get("title") or "")
        raw_lnk = str(citem.get("link") or "")
        if db.is_news_source_blocked(conn, raw_t) or db.is_news_source_blocked(conn, raw_lnk):
            continue
        sym_u = str(citem.get("symbol") or "").upper()
        if not real_monitor._headline_matches_symbol(sym_u, raw_t, company_name=cname_map.get(sym_u, "")):
            continue
        citem["sentiment"] = citem.get("sentiment") or real_monitor.classify_news_sentiment(raw_t)
        citem["ai_scored"] = bool(citem.get("ai_scored"))
        citem["source"] = raw_t.rsplit(" - ", 1)[1].strip() if " - " in raw_t else ""
        out.append(citem)
    return out


def get_notifications(data_dir: str) -> str:
    """Return all notifications grouped by date plus undismissed sticky critical alerts."""
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"
    conn = db.connect(db_file)

    rows = conn.execute("SELECT * FROM notifications ORDER BY created_at DESC, id DESC").fetchall()
    unread = conn.execute("SELECT COUNT(*) FROM notifications WHERE is_read=0").fetchone()[0]
    critical_news = _load_active_critical_news(conn)

    grouped = {}
    for r in rows:
        d = r["date_group"]
        if d not in grouped:
            grouped[d] = []
        grouped[d].append(dict(r))

    return json.dumps({
        "unread_count": unread,
        "grouped": grouped,
        "critical_news": critical_news,
    }, default=str)


def mark_notification_read(data_dir: str, notif_id: int) -> str:
    """Mark a specific notification as read."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    conn.execute("UPDATE notifications SET is_read=1 WHERE id=?", (notif_id,))
    conn.commit()
    return json.dumps({"success": True})


def mark_all_notifications_read(data_dir: str) -> str:
    """Mark all notifications as read."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    conn.execute("UPDATE notifications SET is_read=1 WHERE is_read=0")
    conn.commit()
    return json.dumps({"success": True})


def add_real_trade(data_dir: str, symbol: str, entry_date: str, entry_price: float, qty: int, stop: float, setup_json: str = "", target_pct: float | None = None) -> str:
    """Log a real trade taken by the user (with optional custom profit target %)."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    today = entry_date or datetime.now(IST).strftime("%Y-%m-%d")
    t_pct = float(target_pct) if target_pct is not None and float(target_pct) > 0 else None

    cur = conn.execute(
        "INSERT INTO trades(symbol,strategy_version,params_hash,entry_type,entry_date,entry_price,qty_initial,"
        "qty_open,initial_stop,current_stop,stop_reason,pivot,market_state,setup_json,status,realized_pnl,fees,"
        "max_price,min_price,mfe_pct,mae_pct,holding_days,last_update,account,target_pct) VALUES"
        "(?,'v2','real','REAL_MANUAL',?,?,?,?,?,?,'INITIAL_STOP',?,'STRONG',?,'OPEN',0,0,?,?,0,0,0,?,'REAL',?)",
        (symbol, today, entry_price, qty, qty, stop, stop, stop, setup_json, entry_price, entry_price, today, t_pct)
    )
    tid = cur.lastrowid
    db.log_event(conn, today, symbol, "ENTRY", entry_price, qty, note=f"REAL trade logged: {qty}@{entry_price}", trade_id=tid)

    target_txt = f" Target +{t_pct:.1f}%." if t_pct else ""
    conn.execute(
        "INSERT INTO notifications(created_at, date_group, title, body, category, symbol, is_read) VALUES(?,?,?,?,?,?,0)",
        (datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S"), today, f"Real Trade Added: {symbol}",
         f"Bought {qty} shares @ ₹{entry_price:,.2f}. Initial stop at ₹{stop:,.2f}.{target_txt}", "BUY", symbol)
    )
    conn.commit()
    return json.dumps({"success": True, "trade_id": tid})


def update_real_trade(data_dir: str, trade_id: int, new_stop: float, target_pct: float | None = None) -> str:
    """Update trailing stop-loss and/or custom profit target % for an open REAL trade."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    t = conn.execute("SELECT * FROM trades WHERE id=?", (trade_id,)).fetchone()
    if not t:
        return json.dumps({"success": False, "error": "Trade not found"})

    today = datetime.now(IST).strftime("%Y-%m-%d")
    t_pct = float(target_pct) if target_pct is not None and float(target_pct) > 0 else None
    conn.execute(
        "UPDATE trades SET current_stop=?, stop_reason='MANUAL_TRAIL', target_pct=?, last_update=? WHERE id=?",
        (float(new_stop), t_pct, today, trade_id)
    )
    db.log_event(conn, today, t["symbol"], "STOP_MOVE", float(new_stop), None,
                 note=f"Updated stop ₹{t['current_stop']} -> ₹{new_stop}" + (f", target +{t_pct:.1f}%" if t_pct else ""),
                 trade_id=trade_id)
    conn.commit()
    return json.dumps({"success": True})


def partial_sell_real_trade(data_dir: str, trade_id: int, sell_qty: int, sell_price: float, reason: str = "PARTIAL_PROFIT") -> str:
    """Sell partial quantity of an open REAL trade (e.g. 50% at +20%) and keep remaining shares active."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    t = conn.execute("SELECT * FROM trades WHERE id=?", (trade_id,)).fetchone()
    if not t:
        return json.dumps({"success": False, "error": "Trade not found"})

    qty_open = int(t["qty_open"] or 0)
    if sell_qty >= qty_open:
        return close_real_trade(data_dir, trade_id, "", sell_price, reason)

    today = datetime.now(IST).strftime("%Y-%m-%d")
    pnl_part = (sell_price - float(t["entry_price"])) * sell_qty
    new_open = qty_open - sell_qty
    new_realized = float(t["realized_pnl"] or 0.0) + pnl_part
    new_partials = int(t["partials"] or 0) + 1

    conn.execute(
        "UPDATE trades SET qty_open=?, partials=?, realized_pnl=?, last_update=? WHERE id=?",
        (new_open, new_partials, new_realized, today, trade_id)
    )
    db.log_event(conn, today, t["symbol"], "PARTIAL_SELL", sell_price, sell_qty,
                 note=f"Sold {sell_qty} shares @ ₹{sell_price:,.2f} ({reason}): +₹{pnl_part:,.0f}, {new_open} shares remain",
                 trade_id=trade_id)
    conn.execute(
        "INSERT INTO notifications(created_at, date_group, title, body, category, symbol, is_read) VALUES(?,?,?,?,?,?,0)",
        (datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S"), today, f"Partial Profit: {t['symbol']}",
         f"Sold {sell_qty} @ ₹{sell_price:,.2f} (P&L ₹{pnl_part:+,.0f}). {new_open} shares remaining.", "SELL", t["symbol"])
    )
    conn.commit()
    return json.dumps({"success": True, "qty_remaining": new_open, "partial_pnl": round(pnl_part, 2)})


def close_real_trade(data_dir: str, trade_id: int, exit_date: str, exit_price: float, reason: str) -> str:
    """Close an open real trade."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    today = exit_date or datetime.now(IST).strftime("%Y-%m-%d")

    t = conn.execute("SELECT * FROM trades WHERE id=?", (trade_id,)).fetchone()
    if not t:
        return json.dumps({"success": False, "error": "Trade not found"})

    pnl_final = (exit_price - t["entry_price"]) * t["qty_open"] + float(t["realized_pnl"] or 0.0)
    entry_p = float(t["entry_price"] or 0.0)
    init_stop = float(t["initial_stop"] or 0.0)
    risk_per_sh = (entry_p - init_stop) if (0 < init_stop < entry_p) else (entry_p * 0.08)
    init_risk = risk_per_sh * max(1, int(t["qty_initial"] or 1))
    r_mult = round(pnl_final / init_risk, 2) if init_risk > 0 else None

    conn.execute(
        "UPDATE trades SET status='CLOSED', exit_date=?, avg_exit_price=?, exit_reason=?, realized_pnl=?, r_multiple=?, qty_open=0, last_update=? WHERE id=?",
        (today, exit_price, reason, pnl_final, r_mult, today, trade_id)
    )
    db.log_event(conn, today, t["symbol"], "EXIT", exit_price, t["qty_open"], note=f"REAL trade exit ({reason}): pnl ₹{pnl_final:,.2f}", trade_id=trade_id)
    if str(t["account"] if "account" in t.keys() else "REAL").upper() == "REAL":
        db.enroll_post_exit_tracking(
            conn,
            trade_id=int(trade_id),
            symbol=t["symbol"],
            exit_date=today,
            exit_price=float(exit_price),
            exit_qty=int(t["qty_open"] or t["qty_initial"] or 0),
            exit_reason=reason,
            entry_price=float(t["entry_price"] or 0.0),
            realized_pnl=float(pnl_final),
        )

    conn.execute(
        "INSERT INTO notifications(created_at, date_group, title, body, category, symbol, is_read) VALUES(?,?,?,?,?,?,0)",
        (datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S"), today, f"Real Trade Closed: {t['symbol']}",
         f"Exited @ ₹{exit_price:,.2f} ({reason}). Realized P&L: ₹{pnl_final:+,.2f} ({r_mult:+.2f}R).", "SELL", t["symbol"])
    )
    conn.commit()
    return json.dumps({"success": True})


def _load_gtts(gtts_json: str):
    """Kite GTT list, or None when the fetch failed."""
    try:
        raw = json.loads(gtts_json or "null")
    except Exception:
        return None
    if isinstance(raw, dict):
        raw = raw.get("data")
    return raw if isinstance(raw, list) else None


def _has_trailing(node) -> bool:
    """Kite has no documented trailing field, so look for any non-empty key mentioning 'trail'."""
    if isinstance(node, dict):
        return any(
            ("trail" in str(k).lower() and v not in (None, False, 0, "", "0", "false", {}, [])) or _has_trailing(v)
            for k, v in node.items()
        )
    if isinstance(node, list):
        return any(_has_trailing(x) for x in node)
    return False


def _stop_gtts(raw_gtts, symbol: str, ltp: float) -> list[dict]:
    """Active stop-loss SELL GTTs for symbol, highest trigger first. Triggers above LTP are targets."""
    out = []
    for g in raw_gtts or []:
        if str(g.get("status", "")).lower() != "active":
            continue
        cond = g.get("condition") or {}
        if str(cond.get("tradingsymbol") or "").strip().upper() != symbol:
            continue
        sells = [o for o in g.get("orders") or [] if str(o.get("transaction_type", "")).upper() == "SELL"]
        trigs = [float(x) for x in (cond.get("trigger_values") or []) if x]
        if not sells or not trigs:
            continue
        trig = min(trigs)
        two_leg = len(trigs) > 1 or str(g.get("type") or "").lower() == "two-leg"
        if not two_leg and ltp > 0 and trig > ltp:
            continue
        prices = [float(o.get("price") or 0.0) for o in sells if float(o.get("price") or 0.0) > 0]
        out.append({
            "gtt_id": g.get("id"),
            "trigger": round(trig, 2),
            "stop": round(min(prices) if prices else trig, 2),
            "qty": int(sells[0].get("quantity") or 0),
            "trailing": _has_trailing(g),
            "two_leg": two_leg,
            "keys": sorted(set(g) | set(cond) | set(sells[0]) | set(g.get("meta") or {})),
        })
    return sorted(out, key=lambda x: -x["trigger"])


def _audit_sell_gtts(raw_gtts, kite_map: dict[str, dict]) -> list[dict]:
    """Audit ALL active SELL GTTs (stop, target, OCO, trailing) against held quantities to protect capital."""
    by_sym: dict[str, dict] = {}
    for g in raw_gtts or []:
        if str(g.get("status", "")).lower() != "active":
            continue
        cond = g.get("condition") or {}
        sym = str(cond.get("tradingsymbol") or "").strip().upper()
        if not sym:
            continue
        sells = [o for o in g.get("orders") or [] if str(o.get("transaction_type", "")).upper() == "SELL"]
        if not sells:
            continue
        # Within a single two-leg OCO GTT, legs are mutually exclusive so count max leg qty once
        leg_qty = max(int(o.get("quantity") or 0) for o in sells)
        bucket = by_sym.setdefault(sym, {"count": 0, "total_qty": 0})
        bucket["count"] += 1
        bucket["total_qty"] += leg_qty

    anomalies: list[dict] = []
    for sym in sorted(by_sym):
        info = by_sym[sym]
        cnt = int(info["count"])
        total_qty = int(info["total_qty"])
        held_qty = int((kite_map.get(sym) or {}).get("qty") or 0)
        if held_qty <= 0:
            anomalies.append({
                "symbol": sym,
                "type": "ORPHAN_GTT",
                "message": f"🚨 ORPHAN GTT: {sym} has SELL GTT (qty {total_qty}) with no holding. Cancel in Kite.",
            })
        elif total_qty > held_qty:
            anomalies.append({
                "symbol": sym,
                "type": "OVER_QTY_GTT",
                "message": f"⚠️ OVER-QTY GTT: {sym} SELL GTT qty {total_qty} > held qty {held_qty}. Adjust in Kite.",
            })
        if cnt >= 2:
            anomalies.append({
                "symbol": sym,
                "type": "DUPLICATE_GTT",
                "message": f"⚠️ DUPLICATE GTT: {sym} has {cnt} active SELL GTTs on the same stock. Review in Kite.",
            })
    return anomalies


def _set_gtt_setup(setup: dict, ginfo: dict | None):
    """Write (or clear) the Kite stop GTT fields of a trade's setup dict."""
    for k in ("id", "stop", "trigger", "qty", "count", "trailing"):
        setup.pop(f"kite_gtt_{k}", None)
    if ginfo:
        setup["kite_gtt_id"] = ginfo["gtt_id"]
        for k in ("stop", "trigger", "qty", "count", "trailing"):
            setup[f"kite_gtt_{k}"] = ginfo.get(k)


def plan_gtt_update(data_dir: str, symbol: str, ltp: float, gtts_json: str) -> str:
    """Decide from freshly fetched Kite GTTs whether a stop update must CREATE, MODIFY or BLOCK."""
    sym = symbol.strip().upper()

    def block(msg):
        return json.dumps({"action": "BLOCK", "error": msg})

    raw = _load_gtts(gtts_json)
    if raw is None:
        return block("Could not read your GTTs from Kite, so nothing was changed. Try again.")
    stops = _stop_gtts(raw, sym, float(ltp))
    if not stops:
        return json.dumps({"action": "CREATE"})
    if len(stops) > 1:
        return block(f"{sym} has {len(stops)} active stop GTTs. Delete the extras in Kite first, then update.")
    g = stops[0]
    if g["two_leg"]:
        return block(f"{sym} has a two-leg (OCO) GTT. Edit it in Kite.")
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    manual = any(
        (db.trade_gtt(t) or {}).get("id") == g["gtt_id"] and db.trade_gtt(t)["trailing"]
        for t in db.open_trades(conn, "REAL") if t["symbol"] == sym
    )
    conn.close()
    if g["trailing"] or manual:
        return block(f"{sym} has a trailing GTT. Edit it in Kite so trailing is not lost.")
    return json.dumps({"action": "MODIFY", "gtt_id": g["gtt_id"]})


def _edit_setup(data_dir: str, trade_id: int, edit) -> str:
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    t = conn.execute("SELECT * FROM trades WHERE id=?", (trade_id,)).fetchone()
    if not t:
        conn.close()
        return json.dumps({"success": False, "error": "Trade not found"})
    try:
        setup = json.loads(t["setup_json"] or "{}")
        if not isinstance(setup, dict):
            setup = {}
    except Exception:
        setup = {}
    edit(setup)
    conn.execute("UPDATE trades SET setup_json=? WHERE id=?", (json.dumps(setup), trade_id))
    conn.commit()
    conn.close()
    return json.dumps({"success": True})


def record_gtt(data_dir: str, trade_id: int, gtt_id: int, trigger: float, limit: float, qty: int) -> str:
    """Save the GTT just created/modified on Kite so the next update targets the same id."""
    ginfo = {"gtt_id": int(gtt_id), "trigger": float(trigger), "stop": float(limit), "qty": int(qty), "count": 1}
    res = _edit_setup(data_dir, trade_id, lambda s: _set_gtt_setup(s, ginfo))
    if json.loads(res)["success"]:
        return update_real_trade(data_dir, trade_id, float(limit), _target_pct(data_dir, trade_id))
    return res


def _target_pct(data_dir: str, trade_id: int):
    conn = db.connect(Path(data_dir) / "data" / "paper" / "paper.db")
    row = conn.execute("SELECT target_pct FROM trades WHERE id=?", (trade_id,)).fetchone()
    conn.close()
    return row["target_pct"] if row else None


def set_gtt_trailing(data_dir: str, trade_id: int, enabled: bool) -> str:
    """User marks the current GTT as trailing. Tied to the GTT id, so it lapses when that GTT is replaced."""
    def edit(s):
        s["kite_gtt_trailing_id"] = s.get("kite_gtt_id") if enabled else None
    return _edit_setup(data_dir, trade_id, edit)


def dismiss_real_action(data_dir: str, symbol: str, action: str) -> str:
    """Hide this stock + action for a few days (see paper_db.is_suppressed)."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    db.mark_action(conn, symbol, action, datetime.now(IST), "dismissed_at")
    conn.commit()
    conn.close()
    return json.dumps({"success": True})


def _advice_text(raw) -> str:
    """AI advice may arrive as a list of bullets or as plain text."""
    if isinstance(raw, list):
        raw = "\n".join(str(x) for x in raw)
    return str(raw or "").strip()


def _advice_bullets(text: str | None) -> list[str]:
    """One bullet per line; a single paragraph is split into sentences."""
    lines = [ln for ln in (text or "").replace("\\n", "\n").splitlines() if ln.strip()]
    if len(lines) == 1:
        lines = re.split(r"(?<!\bRs\.)(?<=[.!?;])\s+(?=[A-Z₹])", lines[0])
    return [b for b in (re.sub(r"^\s*(?:[-•*]|\d+[.)])\s+", "", ln).strip() for ln in lines) if b]


def _mark_trailing_review(review: dict):
    """A trailing GTT moves the stop by itself, so a Raise Stop verdict becomes Hold."""
    if db.normalize_action(review.get("action")) == "RAISE_STOP":
        review["action"] = "HOLD"
        review["action_summary"] = ""
        review["stop_plan"] = "Trailing GTT active in Kite"


def sync_kite_holdings(
    data_dir: str,
    holdings_json: str,
    gtts_json: str = "null",
    trades_json: str = "null",
) -> str:
    """Sync live Zerodha Kite CNC holdings, active SELL GTT stops, and same-day executed SELL fills into Real Trades (account='REAL').
    gtts_json "null" means the GTT fetch failed: last known GTT state is kept.
    trades_json "null" means same-day /trades fetch failed or unavailable: falls back to LTP estimate on close."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    today = datetime.now(IST).strftime("%Y-%m-%d")

    try:
        raw_holdings = json.loads(holdings_json or "[]")
        if isinstance(raw_holdings, dict):
            raw_holdings = raw_holdings.get("data", [])
    except Exception as e:
        return json.dumps({"success": False, "error": f"Invalid holdings JSON: {e}"})

    raw_gtts = _load_gtts(gtts_json)

    # Aggregate same-day executed CNC SELL fills (weighted average handles chunked sells)
    sell_fills: dict[str, dict] = {}
    if trades_json and str(trades_json).strip().lower() != "null":
        try:
            raw_trades = json.loads(trades_json)
            if isinstance(raw_trades, dict):
                raw_trades = raw_trades.get("data", [])
            if isinstance(raw_trades, list):
                for trd in raw_trades:
                    if not isinstance(trd, dict):
                        continue
                    if str(trd.get("transaction_type") or "").strip().upper() != "SELL":
                        continue
                    prod = str(trd.get("product") or "CNC").strip().upper()
                    if prod and prod != "CNC":
                        continue
                    sym_t = str(trd.get("tradingsymbol") or "").strip().upper()
                    qty_t = int(trd.get("quantity") or 0)
                    px_t = float(trd.get("average_price") or trd.get("price") or 0.0)
                    if not sym_t or qty_t <= 0 or px_t <= 0:
                        continue
                    ts_raw = str(trd.get("fill_timestamp") or trd.get("order_timestamp") or "")[:10]
                    fill_date = ts_raw if len(ts_raw) == 10 and ts_raw[4] == "-" else today
                    prev = sell_fills.get(sym_t)
                    if prev:
                        tot_q = prev["qty"] + qty_t
                        tot_v = prev["value"] + qty_t * px_t
                        sell_fills[sym_t] = {
                            "qty": tot_q,
                            "value": tot_v,
                            "avg_price": round(tot_v / tot_q, 2),
                            "exit_date": max(prev["exit_date"], fill_date),
                        }
                    else:
                        sell_fills[sym_t] = {
                            "qty": qty_t,
                            "value": qty_t * px_t,
                            "avg_price": round(px_t, 2),
                            "exit_date": fill_date,
                        }
        except Exception:
            sell_fills = {}

    kite_map: dict[str, dict] = {}
    for h in raw_holdings or []:
        sym = str(h.get("tradingsymbol") or "").strip().upper()
        if not sym:
            continue
        qty = int(h.get("quantity") or 0) + int(h.get("t1_quantity") or 0)
        if qty <= 0:
            continue
        avg = float(h.get("average_price") or h.get("last_price") or 0.0)
        ltp = float(h.get("last_price") or avg)
        if avg <= 0:
            continue
        if sym in kite_map:
            prev = kite_map[sym]
            tot_qty = prev["qty"] + qty
            w_avg = (prev["qty"] * prev["avg"] + qty * avg) / max(1, tot_qty)
            kite_map[sym] = {"qty": tot_qty, "avg": round(w_avg, 2), "ltp": round(ltp, 2)}
        else:
            kite_map[sym] = {"qty": qty, "avg": round(avg, 2), "ltp": round(ltp, 2)}

    open_rows = conn.execute(
        "SELECT * FROM trades WHERE account='REAL' AND status='OPEN'"
    ).fetchall()
    open_by_sym = {r["symbol"]: r for r in open_rows}

    gtt_map = {}
    for sym, kd in kite_map.items():
        stops = _stop_gtts(raw_gtts, sym, kd["ltp"])
        if stops:
            gtt_map[sym] = {**stops[0], "count": len(stops)}
            print(f"[GTT] {sym} trailing={stops[0]['trailing']} keys={stops[0]['keys']}")

    if raw_gtts is not None:
        gtt_anomalies = _audit_sell_gtts(raw_gtts, kite_map)
        conn.execute(
            "INSERT OR REPLACE INTO meta(key, value) VALUES('gtt_anomalies_json', ?)",
            (json.dumps(gtt_anomalies),),
        )

    added, updated, closed = [], [], []

    for sym, kd in kite_map.items():
        ginfo = gtt_map.get(sym)
        if sym in open_by_sym:
            tr = open_by_sym[sym]
            try:
                setup = json.loads(tr["setup_json"] or "{}")
                if not isinstance(setup, dict):
                    setup = {}
            except Exception:
                setup = {}
            setup["source"] = setup.get("source") or "KITE"
            setup["last_ltp"] = kd["ltp"]
            if raw_gtts is not None:
                _set_gtt_setup(setup, ginfo)

            new_qty = kd["qty"]
            new_avg = kd["avg"] if kd["avg"] > 0 else float(tr["entry_price"])
            new_stop = float(tr["current_stop"] or 0.0)
            if ginfo and ginfo["stop"] > 0 and ginfo["stop"] < kd["ltp"]:
                new_stop = ginfo["stop"]

            conn.execute(
                "UPDATE trades SET qty_open=?, entry_price=?, current_stop=?, setup_json=?, last_update=? WHERE id=?",
                (new_qty, new_avg, new_stop, json.dumps(setup), today, tr["id"]),
            )
            updated.append(sym)
        else:
            init_stop = ginfo["stop"] if (ginfo and 0 < ginfo["stop"] < kd["avg"] * 1.05) else round(kd["avg"] * 0.92, 2)
            setup = {"source": "KITE", "synced_at": today, "last_ltp": kd["ltp"]}
            _set_gtt_setup(setup, ginfo)
            cur = conn.execute(
                "INSERT INTO trades(symbol,strategy_version,params_hash,entry_type,entry_date,entry_price,qty_initial,"
                "qty_open,initial_stop,current_stop,stop_reason,pivot,market_state,setup_json,status,realized_pnl,fees,"
                "max_price,min_price,mfe_pct,mae_pct,holding_days,last_update,account) VALUES"
                "(?,'v2','real','KITE_SYNC',?,?,?,?,?,?,'KITE_GTT_OR_8PCT',?,'STRONG',?,'OPEN',0,0,?,?,0,0,0,?,'REAL')",
                (sym, today, kd["avg"], kd["qty"], kd["qty"], init_stop, init_stop, init_stop,
                 json.dumps(setup), kd["ltp"], kd["ltp"], today),
            )
            db.log_event(conn, today, sym, "ENTRY", kd["avg"], kd["qty"],
                         note=f"Synced from Kite: {kd['qty']}@{kd['avg']}", trade_id=cur.lastrowid)
            added.append(sym)

    for sym, tr in open_by_sym.items():
        if sym not in kite_map and (kite_map or sym in sell_fills):
            setup_d = {}
            try:
                setup_d = json.loads(tr["setup_json"] or "{}")
            except Exception:
                pass
            fill = sell_fills.get(sym)
            if fill and fill["avg_price"] > 0:
                exit_p = float(fill["avg_price"])
                exit_dt = str(fill.get("exit_date") or today)
                setup_d["exit_price_source"] = "KITE_TRADE"
                price_label = f"Kite trade fill @ ₹{exit_p:.2f}"
            else:
                exit_p = float(setup_d.get("last_ltp") or tr["max_price"] or tr["entry_price"] or 0.0)
                exit_dt = today
                setup_d["exit_price_source"] = "ESTIMATED_LTP"
                price_label = f"est. @ ₹{exit_p:.2f}"
            entry_p = float(tr["entry_price"] or exit_p or 0.0)
            init_stop = float(tr["initial_stop"] or 0.0)
            risk_per_sh = (entry_p - init_stop) if (entry_p > init_stop > 0) else (entry_p * 0.08)
            rpnl = round((exit_p - entry_p) * int(tr["qty_open"] or 0), 2)
            rmult = round((exit_p - entry_p) / max(0.01, risk_per_sh), 2) if risk_per_sh > 0 else 0.0
            conn.execute(
                "UPDATE trades SET status='CLOSED', exit_date=?, avg_exit_price=?, exit_reason='KITE_SOLD', qty_open=0, realized_pnl=?, r_multiple=?, setup_json=?, last_update=? WHERE id=?",
                (exit_dt, exit_p, rpnl, rmult, json.dumps(setup_d), today, tr["id"]),
            )
            db.log_event(conn, exit_dt, sym, "EXIT", exit_p, tr["qty_open"],
                         note=f"Closed by Kite Holdings sync ({price_label}, P&L ₹{rpnl:+,.0f})", trade_id=tr["id"])
            db.enroll_post_exit_tracking(
                conn,
                trade_id=int(tr["id"]),
                symbol=sym,
                exit_date=exit_dt,
                exit_price=float(exit_p),
                exit_qty=int(tr["qty_open"] or tr["qty_initial"] or 0),
                exit_reason="KITE_SOLD",
                entry_price=float(entry_p),
                realized_pnl=float(rpnl),
            )
            closed.append(sym)

    if added or closed:
        summary_parts = []
        if added:
            summary_parts.append(f"Added: {', '.join(added)}")
        if closed:
            summary_parts.append(f"Closed: {', '.join(closed)}")
        conn.execute(
            "INSERT INTO notifications(created_at, date_group, title, body, category, symbol, is_read) VALUES(?,?,?,?,?,?,0)",
            (datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S"), today, "Kite Holdings Synced",
             " • ".join(summary_parts), "BUY", added[0] if added else (closed[0] if closed else "")),
        )

    conn.commit()
    conn.close()
    return json.dumps({
        "success": True,
        "added": added,
        "updated": updated,
        "closed": closed,
        "total_kite": len(kite_map),
    })


def analyze_single_stock(data_dir: str, symbol: str) -> str:
    """Run live Minervini VCP & Trend Template check on ANY NSE ticker (outside sam47 screener too)."""
    root = setup_env(data_dir)
    sym = symbol.strip().upper().replace(".NS", "").replace(".BO", "")
    if not sym:
        return json.dumps({"success": False, "error": "Enter a valid NSE symbol (e.g. HAL, TRENT)"})

    data = yahoo_fetch.download([sym, "^CRSLDX"], period="2y", max_workers=4)
    df = data.get(sym)
    bench = data.get("^CRSLDX")
    if df is None or len(df) < 120:
        return json.dumps({"success": False, "error": f"Insufficient NSE data for '{sym}'. Check ticker spelling."})

    market_state = va.market_state_from(bench)
    market_ok = market_state in ("STRONG", "RECOVERING", "UNKNOWN")

    # Compute RS relative to Nifty 500 benchmark spread (avoids single-item percentile=100 distortion)
    s_rs = va.rs_score(df["Close"])
    b_rs = va.rs_score(bench["Close"]) if bench is not None else 0.0
    spread = (s_rs - b_rs) if (s_rs == s_rs and b_rs == b_rs) else 0.0
    rs_pct = max(5.0, min(99.0, 60.0 + spread * 100.0))

    real_capital = _get_real_capital(root)
    dec = va.decide(sym, df, rs_pct, real_capital, 1.0, market_ok)

    # Convert decision dict into ranked-card schema matching Actionable Plan
    cons = dec.get("contractions_%") or []
    sig_row = {
        "symbol": sym,
        "action": dec.get("action"),
        "close": dec.get("close"),
        "pivot": dec.get("pivot"),
        "entry": dec.get("entry"),
        "stop": dec.get("stop"),
        "stop_pct": dec.get("stop_%"),
        "tt": dec.get("tt"),
        "rs": dec.get("rs"),
        "contractions": json.dumps(cons),
        "vol_dryup": dec.get("vol_dryup"),
        "vol_today": dec.get("vol_today"),
        "base_days": dec.get("base_days"),
        "vcp_score": dec.get("vcp_score"),
        "note": dec.get("note") or "",
        "market_state": market_state,
    }
    pos, cau = trade_plan.setup_reasons(sig_row)
    sig_row["why_bullets"] = pos
    sig_row["cautions"] = cau
    sig_row["order_spec"] = f"{sig_row['action']} @ ₹{sig_row['entry'] or sig_row['close']} · Stop ₹{sig_row['stop']} ({sig_row['stop_pct']}%)"

    risk_budget = real_capital * 0.01
    max_pos_cap = real_capital * 0.25
    close_px = float(sig_row.get("close") or 1.0)
    stop_px = float(sig_row.get("stop") or 0.0)
    per_share_risk = max(1.0, close_px - stop_px)
    sig_row["suggested_qty"] = min(max(1, math.floor(risk_budget / per_share_risk)), max(1, math.floor(max_pos_cap / max(1.0, close_px))))
    sig_row["suggested_alloc"] = round(sig_row["suggested_qty"] * close_px, 2)
    sig_row["rank_score"] = round(compute_rank_score(sig_row), 1)

    # Check if AI grade exists in ai_reviews
    conn = db.connect(root / "data" / "paper" / "paper.db")
    rev = conn.execute(
        "SELECT grade, verdict, thesis, target, conviction, risks, catalyst FROM ai_reviews WHERE symbol=? ORDER BY review_date DESC LIMIT 1",
        (sym,),
    ).fetchone()
    if rev:
        sig_row["ai_grade"] = rev["grade"]
        sig_row["ai_verdict"] = rev["verdict"]
        sig_row["ai_thesis"] = rev["thesis"]
        sig_row["ai_target"] = rev["target"]
        sig_row["ai_conviction"] = rev["conviction"]
        sig_row["ai_risks"] = rev["risks"]
        sig_row["ai_catalyst"] = rev["catalyst"]

    now_ist = datetime.now(IST).strftime("%Y-%m-%d %H:%M IST")
    conn.execute(
        "INSERT OR REPLACE INTO ad_hoc_checks(symbol, checked_at, payload_json) VALUES(?,?,?)",
        (sym, now_ist, json.dumps(sig_row, default=str)),
    )
    conn.commit()
    conn.close()

    return json.dumps({"success": True, "stock": sig_row}, default=str)


def export_ai_prompt(data_dir: str, symbols_csv: str = "") -> str:
    """Generate structured VCP review prompt for Actionable Plan shortlist (or specific single symbol)."""
    root = setup_env(data_dir)
    today = datetime.now(IST).strftime("%Y-%m-%d")

    status = json.loads(get_status(str(root)))
    all_signals = status.get("signals") or []
    ad_hoc = status.get("ad_hoc_checks") or []

    req_syms = {s.strip().upper() for s in symbols_csv.split(",") if s.strip()} if symbols_csv else set()
    if req_syms:
        candidates = [s for s in all_signals if s["symbol"].upper() in req_syms]
        seen = {c["symbol"].upper() for c in candidates}
        for ah in ad_hoc:
            if ah["symbol"].upper() in req_syms and ah["symbol"].upper() not in seen:
                candidates.append(ah)
    else:
        # Strictly shortlist ONLY Actionable Plan items (Top <= 6)
        candidates = [s for s in all_signals if s.get("is_actionable")]

    stock_lines = []
    for s in candidates:
        stock_lines.append(
            f"- {s['symbol']}: Action={s.get('action')}, Tag={s.get('freshness_label', 'TODAY')}, "
            f"Close=₹{s.get('close')}, Pivot=₹{s.get('pivot')}, Stop=₹{s.get('stop')} ({s.get('stop_pct')}%), "
            f"RS={s.get('rs')}, VCP={s.get('vcp_score')}/5, TT={s.get('tt')}, "
            f"Contractions={s.get('contractions')}, VolDryUp={s.get('vol_dryup')}x"
            + (f", YieldSinceTrigger={s.get('yield_since_trigger'):+.1f}%" if s.get("first_trigger_date") else "")
        )
    stocks_text = "\n".join(stock_lines) if stock_lines else "No Actionable Plan candidates currently shortlisted."

    real_holdings = status.get("real_holdings") or []
    real_port = status.get("real_portfolio") or {}
    real_lines = []
    for h in real_holdings:
        real_lines.append(
            f"- {h['symbol']}: Entry=₹{h.get('avg')}, LTP=₹{h.get('ltp')}, "
            f"P&L={h.get('pnl_pct', 0):+.1f}%, Stop=₹{h.get('stop')}, Days={h.get('days', 0)}"
        )
    real_text = (
        f"Open Real Holdings (Deployed {real_port.get('deployed_pct', 0):.0f}% of ₹{real_port.get('capital', 1000000):,.0f}):\n"
        + "\n".join(real_lines)
        if real_lines else "Open Real Holdings: None"
    )

    port = status.get("portfolio") or {}
    market_state = port.get("market_state", "UNKNOWN")
    bench_close = port.get("bench_close", 0.0)
    scope_label = f"selected stock(s): {', '.join(sorted(req_syms))}" if req_syms else "today's Actionable Plan shortlist"
    prompt = prompt_loader.load_prompt(
        "plan_review",
        today=today,
        market_state=market_state,
        bench_close=bench_close,
        scope_label=scope_label,
        stocks_text=stocks_text,
        real_text=real_text,
    )
    return prompt


def _extract_ai_payload(text: str):
    """Extract JSON object ({stocks, market_brief, portfolio_advice}) or legacy list from AI output."""
    # 1. Check fenced ```json ... ``` or ``` ... ``` blocks from last to first
    blocks = re.findall(r"```(?:json)?\s*\n(.*?)```", text, re.DOTALL)
    for block in reversed(blocks):
        cleaned = block.strip()
        try:
            obj = json.loads(cleaned)
            if isinstance(obj, (dict, list)):
                return obj
        except json.JSONDecodeError:
            continue

    # 2. Scan for outermost JSON object with "stocks", or JSON list of dicts
    decoder = json.JSONDecoder()
    for i, ch in enumerate(text):
        if ch in ("{", "["):
            try:
                obj, _ = decoder.raw_decode(text[i:])
                if isinstance(obj, dict) and ("stocks" in obj or "holdings" in obj or "detailed_report" in obj or "symbol" in obj):
                    return obj
                if isinstance(obj, list) and (not obj or isinstance(obj[0], dict)):
                    return obj
            except json.JSONDecodeError:
                continue
    return json.loads(text.strip())


def record_ai_review(data_dir: str, review_text: str) -> str:
    """Parse JSON block from AI output and record grades + brief into SQLite."""
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"
    today = datetime.now(IST).strftime("%Y-%m-%d")

    try:
        payload = _extract_ai_payload(review_text)
        market_brief = ""
        portfolio_advice = ""
        if isinstance(payload, dict):
            grades = payload.get("stocks") or []
            market_brief = str(payload.get("market_brief") or "").strip()
            portfolio_advice = _advice_text(payload.get("portfolio_advice"))
        elif isinstance(payload, list):
            grades = payload
        else:
            return json.dumps({"success": False, "error": "JSON must be an object with stocks[] or a list of grades"})

        conn = db.connect(db_file)
        if market_brief or portfolio_advice:
            now_ts = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S IST")
            conn.execute(
                "INSERT INTO ai_briefs(review_date, market_brief, portfolio_advice, created_at) "
                "VALUES(?,?,?,?) "
                "ON CONFLICT(review_date) DO UPDATE SET "
                "market_brief=excluded.market_brief, portfolio_advice=excluded.portfolio_advice, created_at=excluded.created_at",
                (today, market_brief, portfolio_advice, now_ts),
            )

        count = 0
        for g in grades:
            sym = g.get("symbol")
            if not sym:
                continue
            catalyst = str(g.get("catalyst") or "").strip()[:160]
            try:
                conv_val = min(5, max(1, int(g.get("conviction") or 3)))
            except Exception:
                conv_val = 3
            conn.execute(
                "INSERT INTO ai_reviews(review_date, symbol, grade, verdict, entry, stop, target, conviction, thesis, risks, catalyst) "
                "VALUES(?,?,?,?,?,?,?,?,?,?,?) "
                "ON CONFLICT(review_date, symbol) DO UPDATE SET "
                "grade=excluded.grade, verdict=excluded.verdict, entry=excluded.entry, stop=excluded.stop, "
                "target=excluded.target, conviction=excluded.conviction, thesis=excluded.thesis, risks=excluded.risks, catalyst=excluded.catalyst",
                (today, sym, g.get("grade", "B"), g.get("verdict", "WAIT"),
                 g.get("entry"), g.get("stop"), g.get("target"), conv_val,
                 g.get("thesis", ""), g.get("risks", ""), catalyst)
            )
            count += 1
        conn.commit()

        # Rebuild report with updated AI grades
        cfg_file_path = str(root / "config" / "paper.json")
        paper_report.generate_reports(db_path=str(db_file), config_path=cfg_file_path, date_str=today, out_dir=str(root / "reports"))

        return json.dumps({"success": True, "recorded_count": count})
    except Exception as e:
        return json.dumps({"success": False, "error": str(e)})


def _compute_stock_volume_ma_context(df, ltp: float) -> str:
    """Compute concise MA distances, volume ratios, and 10D accumulation/distribution stats."""
    if df is None or len(df) < 20:
        return "Volume/MA stats unavailable"
    cl = df["Close"].astype(float)
    hi = df["High"].astype(float)
    lo = df["Low"].astype(float)
    vo = df["Volume"].astype(float)
    ema21 = float(cl.ewm(span=21, adjust=False).mean().iloc[-1])
    sma50 = float(cl.rolling(min(50, len(cl))).mean().iloc[-1])
    sma200 = float(cl.rolling(min(200, len(cl))).mean().iloc[-1])
    avg_vol20 = float(vo.tail(20).mean() or 1.0)
    avg_vol5 = float(vo.tail(5).mean() or 0.0)
    last_vol = float(vo.iloc[-1] or 0.0)
    high20 = float(hi.tail(20).max())
    pullback_pct = ((ltp - high20) / high20 * 100.0) if high20 else 0.0
    close_diff = cl.diff().tail(10)
    vol_tail = vo.tail(10)
    up_days = int(((close_diff > 0) & (vol_tail >= avg_vol20)).sum())
    down_days = int(((close_diff < 0) & (vol_tail >= avg_vol20)).sum())
    rng5 = ((hi.tail(5).max() - lo.tail(5).min()) / ltp * 100.0) if ltp else 0.0
    return (
        f"vs 21-EMA ₹{ema21:,.2f} ({(ltp/ema21 - 1)*100:+.1f}%), vs 50-SMA ₹{sma50:,.2f} ({(ltp/sma50 - 1)*100:+.1f}%), "
        f"vs 200-SMA ₹{sma200:,.2f} ({(ltp/sma200 - 1)*100:+.1f}%), "
        f"LastVol/20DAvg={last_vol/avg_vol20:.2f}x, 5DVol/20DAvg={avg_vol5/avg_vol20:.2f}x, "
        f"Last 10d heavy-vol up/down days={up_days} up / {down_days} down, "
        f"Pullback from 20D high={pullback_pct:+.1f}%, 5D price range={rng5:.1f}%"
    )


def _trailing_prompt_note(trade) -> str:
    g = db.trade_gtt(trade)
    if not g or not g["trailing"]:
        return ""
    trig = f" (trigger ₹{float(g['trigger']):,.2f})" if g["trigger"] else ""
    return f", TrailingGTT=ACTIVE{trig}, do NOT suggest RAISE_STOP"


def export_real_ai_prompt(data_dir: str, symbols_csv: str = "") -> str:
    """Build rich holding-management prompt for open REAL trades using live price/volume action & news."""
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"
    if not db_file.exists():
        return ""
    conn = db.connect(db_file)
    real_rows = db.open_trades(conn, "REAL")
    req_syms = {s.strip().upper() for s in symbols_csv.split(",") if s.strip()} if symbols_csv else set()
    if req_syms:
        real_rows = [r for r in real_rows if r["symbol"].upper() in req_syms]
    if not real_rows:
        conn.close()
        return ""

    today = datetime.now(IST).strftime("%Y-%m-%d")
    today_dt = datetime.strptime(today, "%Y-%m-%d")
    ideal_amt = _get_ideal_stock_amount(root, conn)
    syms = sorted({r["symbol"] for r in real_rows})
    quotes = yahoo_fetch.fetch_live_quotes(syms)
    hist_map = yahoo_fetch.download(syms, period="3mo")

    holding_blocks = []
    for r in real_rows:
        sym = r["symbol"]
        qty = int(r["qty_open"] or 0)
        entry = float(r["entry_price"] or 0.0)
        stop = float(r["current_stop"] or 0.0)
        target_pct = r["target_pct"] if "target_pct" in r.keys() and r["target_pct"] is not None else None
        q = quotes.get(sym) or {}
        df = hist_map.get(sym)

        ltp = float(q.get("ltp") or (df["Close"].iloc[-1] if df is not None and len(df) else entry))
        intraday_pct = float(q.get("intraday_pct") or 0.0)
        pnl_pct = ((ltp / entry) - 1.0) * 100.0 if entry else 0.0
        pnl_inr = (ltp - entry) * qty
        invested_inr = entry * qty
        alloc_pct = (invested_inr / ideal_amt * 100.0) if ideal_amt > 0 else 100.0
        headroom_inr = max(0.0, ideal_amt - invested_inr)
        add_qty = int(headroom_inr // ltp) if ltp > 0 else 0
        alloc_line = (
            f"IdealStockAlloc=₹{ideal_amt:,.0f} ({alloc_pct:.0f}% filled) | AddHeadroom=₹{headroom_inr:,.0f} (~{add_qty} qty @ LTP)"
            if invested_inr < ideal_amt * 0.85 and headroom_inr >= 5000.0
            else f"IdealStockAlloc=₹{ideal_amt:,.0f} ({alloc_pct:.0f}% filled) — DO NOT suggest ADD_MORE"
        )
        stop_dist_pct = ((ltp - stop) / ltp * 100.0) if ltp and stop else 0.0
        try:
            days_held = max(0, (today_dt - datetime.strptime(r["entry_date"], "%Y-%m-%d")).days) if r["entry_date"] else 0
        except Exception:
            days_held = int(r["holding_days"] or 0)

        vol_line = _compute_stock_volume_ma_context(df, ltp)
        if df is not None and len(df) >= 20:
            try:
                cl_s = df["Close"].astype(float)
                lo_s = df["Low"].astype(float)
                ema21_c = round(float(cl_s.ewm(span=21, adjust=False).mean().iloc[-1]), 2)
                swing_c = round(float(lo_s.tail(15).min()), 2)
                sd = json.loads(r["setup_json"] or "{}") if r["setup_json"] else {}
                if isinstance(sd, dict):
                    sd["ema21"] = ema21_c
                    sd["swing_low"] = swing_c
                    conn.execute("UPDATE trades SET setup_json=? WHERE id=?", (json.dumps(sd), r["id"]))
            except Exception:
                pass

        news_rows = conn.execute(
            "SELECT title, pub_date FROM seen_news WHERE symbol=? ORDER BY first_seen DESC LIMIT 3",
            (sym,),
        ).fetchall()
        news_str = "; ".join(f"{nr['title'].rsplit(' - ', 1)[0]} ({nr['pub_date']})" for nr in news_rows) or "No recent cached news"

        holding_blocks.append(
            f"- {sym}: BuyPrice=₹{entry:,.2f} (BuyDate={r['entry_date']}, DaysHeld={days_held}d), "
            f"Qty={qty} (Invested ₹{invested_inr:,.0f}), LTP=₹{ltp:,.2f} (Today {intraday_pct:+.2f}%), "
            f"Overall P&L={pnl_pct:+.2f}% (₹{pnl_inr:+,.0f}), CurrentStop=₹{stop:,.2f} ({stop_dist_pct:.1f}% cushion), "
            + alloc_line
            + (f", CustomTarget=+{float(target_pct):.1f}%" if target_pct else "")
            + _trailing_prompt_note(r)
            + f"\n  Price & Volume Action: {vol_line}\n  Recent News: {news_str}"
        )

    conn.commit()
    conn.close()
    holdings_text = "\n".join(holding_blocks)
    return prompt_loader.load_prompt(
        "holdings_review",
        today=today,
        ideal_stock_amount=f"{ideal_amt:,.0f}",
        holdings_text=holdings_text,
    )


def record_real_ai_review(data_dir: str, review_text: str) -> str:
    """Save Real Holdings AI review into real_ai_reviews & notifications; return notifications_to_post."""
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"
    today = datetime.now(IST).strftime("%Y-%m-%d")
    now_ts = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S IST")

    try:
        payload = _extract_ai_payload(review_text)
        items = payload.get("holdings") if isinstance(payload, dict) else payload
        if not isinstance(items, list):
            return json.dumps({"success": False, "error": "JSON must contain holdings[] list"})

        conn = db.connect(db_file)
        portfolio_summary = _advice_text(payload.get("portfolio_summary")) if isinstance(payload, dict) else ""
        if portfolio_summary:
            conn.execute(
                "INSERT INTO ai_briefs(review_date, market_brief, portfolio_advice, created_at) "
                "VALUES(?, '', ?, ?) "
                "ON CONFLICT(review_date) DO UPDATE SET "
                "portfolio_advice=excluded.portfolio_advice, created_at=excluded.created_at",
                (today, portfolio_summary, now_ts),
            )
        real_rows = db.open_trades(conn, "REAL")
        real_by_sym = {r["symbol"]: dict(r) for r in real_rows}
        syms = [r["symbol"] for r in real_rows]
        quotes = yahoo_fetch.fetch_live_quotes(syms) if syms else {}

        prefs = real_monitor.load_notification_prefs(root)
        notify_hold = bool(prefs.get("notify_ai_hold", False))
        count = 0
        notifications_to_post = []
        for h in items:
            sym = str(h.get("symbol") or "").upper().strip()
            if not sym:
                continue
            tr = real_by_sym.get(sym, {})
            if tr and (db.trade_gtt(tr) or {}).get("trailing"):
                _mark_trailing_review(h)
            entry = float(tr.get("entry_price") or 0.0)
            ltp = float((quotes.get(sym) or {}).get("ltp") or entry)
            pnl_pct = round(((ltp / entry) - 1.0) * 100.0, 2) if entry else 0.0
            action = str(h.get("action") or "HOLD").upper().strip()
            action_summary = str(h.get("action_summary") or "").strip()
            horizon = str(h.get("hold_horizon") or "").strip()
            vp = str(h.get("volume_price_action") or "").strip()
            stop_plan = str(h.get("stop_plan") or "").strip()
            detail = str(h.get("detailed_review") or "").strip()

            conn.execute(
                "INSERT INTO real_ai_reviews(review_date, symbol, action, action_summary, hold_horizon, volume_price_action, stop_plan, detailed_review, entry_price, current_price, pnl_pct, created_at) "
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?) "
                "ON CONFLICT(review_date, symbol) DO UPDATE SET "
                "action=excluded.action, action_summary=excluded.action_summary, hold_horizon=excluded.hold_horizon, "
                "volume_price_action=excluded.volume_price_action, stop_plan=excluded.stop_plan, "
                "detailed_review=excluded.detailed_review, entry_price=excluded.entry_price, "
                "current_price=excluded.current_price, pnl_pct=excluded.pnl_pct, created_at=excluded.created_at",
                (today, sym, action, action_summary, horizon, vp, stop_plan, detail, entry, ltp, pnl_pct, now_ts),
            )

            now_dt = datetime.now(IST)
            should_notify = (action != "HOLD") or notify_hold
            if action != "HOLD" and db.is_suppressed(conn, sym, action, now_dt, for_push=True):
                should_notify = False
            if should_notify:
                if action != "HOLD":
                    db.mark_action(conn, sym, action, now_dt, "last_pushed_at")
                notif_title = f"🤖 AI Review: {sym} → {action} ({pnl_pct:+.1f}%)"
                parts = []
                if action_summary:
                    parts.append(action_summary)
                if stop_plan and action in ("EXIT", "SELL", "RAISE_STOP"):
                    parts.append(f"🛡 Stop Plan: {stop_plan}")
                if horizon:
                    parts.append(f"⏱ Hold Till: {horizon}")
                if vp and vp.lower() not in ("normal", "normal / no anomaly", "healthy", "none", "n/a"):
                    parts.append(f"📊 Vol/Price: {vp}")
                if detail:
                    parts.append("———")
                    parts.append(detail)
                notif_body = "\n".join(parts)

                exists = conn.execute(
                    "SELECT 1 FROM notifications WHERE date_group=? AND title=? AND category='REAL_AI'",
                    (today, notif_title),
                ).fetchone()
                if not exists:
                    conn.execute(
                        "INSERT INTO notifications(created_at, date_group, title, body, category, symbol, is_read) "
                        "VALUES(?,?,?,?,'REAL_AI',?,0)",
                        (now_ts, today, notif_title, notif_body, sym),
                    )
                else:
                    conn.execute(
                        "UPDATE notifications SET body=?, created_at=?, is_read=0 WHERE date_group=? AND title=? AND category='REAL_AI'",
                        (notif_body, now_ts, today, notif_title),
                    )

                is_neg_action = action in ("EXIT", "SELL")
                notifications_to_post.append({
                    "kind": "NEGATIVE_ALERT" if is_neg_action else "REAL_AI_REVIEW",
                    "group": "negative" if is_neg_action else "real_ai",
                    "title": notif_title,
                    "body": notif_body,
                    "symbol": sym,
                    "category": "REAL_AI",
                    "tab": 1,
                })
            count += 1

        conn.commit()
        conn.close()
        return json.dumps({
            "success": True,
            "recorded_count": count,
            "notifications_to_post": notifications_to_post,
        })
    except Exception as e:
        return json.dumps({"success": False, "error": str(e)})


def export_deep_ai_prompt(data_dir: str, symbol: str) -> str:
    """Build deep single-stock VCP + fundamentals + previous earnings + news research prompt."""
    sym = symbol.upper().strip()
    if not sym:
        return ""
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"
    today = datetime.now(IST).strftime("%Y-%m-%d")

    sig_info = {}
    market_state = "UNKNOWN"
    cached_news = []
    ctx_parts: list[str] = []
    if db_file.exists():
        conn = db.connect(db_file)
        row = conn.execute(
            "SELECT * FROM signals WHERE symbol=? ORDER BY run_date DESC LIMIT 1",
            (sym,),
        ).fetchone()
        if row:
            sig_info = dict(row)
        lr = conn.execute("SELECT market_state FROM runs ORDER BY run_date DESC LIMIT 1").fetchone()
        if lr:
            market_state = lr["market_state"] or "UNKNOWN"
        nr = conn.execute(
            "SELECT title, pub_date, first_seen FROM seen_news WHERE symbol=? AND COALESCE(dismissed,0)=0 ORDER BY COALESCE(first_seen, pub_date, '') DESC LIMIT 12",
            (sym,),
        ).fetchall()
        cname = str(sig_info.get("company_name") or "")
        cutoff_3d = (datetime.now() - timedelta(days=3)).strftime("%Y-%m-%d")
        cached_news = []
        for r in nr:
            raw_t = str(r["title"] or "")
            d_str = str(r["first_seen"] or r["pub_date"] or "")[:10]
            if d_str and d_str < cutoff_3d:
                continue
            if not real_monitor._headline_matches_symbol(sym, raw_t, company_name=cname):
                continue
            cached_news.append(f"{raw_t.rsplit(' - ', 1)[0]} ({r['pub_date']})")
            if len(cached_news) >= 5:
                break
        try:
            real_r = conn.execute(
                "SELECT entry_price, current_stop FROM trades WHERE symbol=? AND account='REAL' AND status='OPEN' LIMIT 1",
                (sym,),
            ).fetchone()
            if real_r:
                ctx_parts.append(f"Held in Real Portfolio (Entry ₹{real_r['entry_price']}, SL ₹{real_r['current_stop']})")
        except Exception:
            pass
        try:
            ag_r = conn.execute(
                "SELECT entry_price, current_stop FROM agent_trades WHERE symbol=? AND status='OPEN' LIMIT 1",
                (sym,),
            ).fetchone()
            if ag_r:
                ctx_parts.append(f"Held in Agent Book (Entry ₹{ag_r['entry_price']}, SL ₹{ag_r['current_stop']})")
            else:
                aw_r = conn.execute(
                    "SELECT status FROM agent_watchlist WHERE symbol=? AND COALESCE(status,'') != 'DROPPED' LIMIT 1",
                    (sym,),
                ).fetchone()
                if aw_r:
                    ctx_parts.append(f"On Agent Watchlist ({aw_r['status']})")
        except Exception:
            pass
        try:
            meta_r = conn.execute("SELECT sector, next_earnings_date FROM symbol_meta WHERE symbol=?", (sym,)).fetchone()
            sec = str(meta_r["sector"] or "").strip() if meta_r else ""
            if sec:
                cd_r = conn.execute(
                    "SELECT cooldown_until, reason FROM agent_sector_cooldowns WHERE sector=? AND cooldown_until >= ?",
                    (sec, today),
                ).fetchone()
                if cd_r:
                    ctx_parts.append(f"Sector Cooldown active for {sec} until {cd_r['cooldown_until']} ({cd_r['reason']})")
                else:
                    ctx_parts.append(f"Sector: {sec}")
            ed = str(meta_r["next_earnings_date"] or "").strip() if meta_r else ""
            if ed:
                etd = db.trading_days_until_inclusive(datetime.now(IST).date(), ed)
                if etd is not None and 1 <= etd <= 5:
                    ctx_parts.append(f"Earnings in {etd} trading days ({ed})")
        except Exception:
            pass
        conn.close()

    _, df = yahoo_fetch.fetch_symbol_chart(sym, period="1y")
    quotes = yahoo_fetch.fetch_live_quotes([sym])
    q = quotes.get(sym) or {}
    ltp = float(q.get("ltp") or (df["Close"].iloc[-1] if df is not None and len(df) else (sig_info.get("close") or 0.0)))
    vol_line = _compute_stock_volume_ma_context(df, ltp)
    vcp = va.find_vcp(df) if df is not None and len(df) >= 30 else {}
    pivot = sig_info.get("pivot") or round(float(vcp.get("pivot") or ltp), 2)
    stop = sig_info.get("stop") or round(float(vcp.get("last_low") or ltp * 0.92), 2)
    stop_pct = sig_info.get("stop_pct") or (round((pivot - stop) / pivot * 100, 1) if pivot else 8.0)

    news_str = "; ".join(cached_news) if cached_news else "Fetch fresh corporate/NSE news via web search."
    agent_ctx_str = "; ".join(ctx_parts) if ctx_parts else "Not currently held in Real or Agent books; no active sector cooldown."
    return prompt_loader.load_prompt(
        "deep_stock_report",
        sym=sym,
        today=today,
        market_state=market_state,
        ltp_str=f"{ltp:,.2f}",
        intraday_pct_str=f"{q.get('intraday_pct', 0):+.2f}%",
        pivot_str=f"{pivot:,.2f}",
        stop_str=f"{stop:,.2f}",
        stop_pct=stop_pct,
        vcp_score=sig_info.get("vcp_score") or vcp.get("score", "-"),
        rs=sig_info.get("rs", "-"),
        tt=sig_info.get("tt", "-"),
        contractions=sig_info.get("contractions") or vcp.get("contractions", []),
        vol_dryup=sig_info.get("vol_dryup") or vcp.get("vol_dryup", "-"),
        vol_line=vol_line,
        agent_portfolio_context=agent_ctx_str,
        news_str=news_str,
    )


def get_stale_deep_ai_targets(data_dir: str, max_count: int = 6) -> str:
    """Return prioritized stale symbols for background Deep AI sync (Watchlist excluded)."""
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"
    if not db_file.exists():
        return json.dumps({"success": True, "targets": []})

    conn = db.connect(db_file)
    today_d = datetime.now(IST).date()
    rev_dates: dict[str, str] = {}
    try:
        for r in conn.execute(
            "SELECT symbol, MAX(review_date) AS rd FROM deep_ai_reviews GROUP BY symbol"
        ).fetchall():
            if r["symbol"] and r["rd"]:
                rev_dates[str(r["symbol"]).upper()] = str(r["rd"])[:10]
    except Exception:
        pass

    def _age_days(sym_u: str) -> int | None:
        rd = rev_dates.get(sym_u)
        if not rd:
            return None
        try:
            return (today_d - datetime.strptime(rd, "%Y-%m-%d").date()).days
        except Exception:
            return None

    candidates: list[tuple[str, str, int]] = []
    try:
        for r in conn.execute("SELECT symbol FROM trades WHERE account='REAL' AND status='OPEN'").fetchall():
            candidates.append((str(r["symbol"]).upper(), "REAL_HOLDING", 2))
    except Exception:
        pass
    try:
        for r in conn.execute("SELECT symbol FROM agent_trades WHERE status='OPEN'").fetchall():
            candidates.append((str(r["symbol"]).upper(), "AGENT_HOLDING", 2))
        for r in conn.execute("SELECT symbol FROM agent_watchlist WHERE COALESCE(status,'') != 'DROPPED'").fetchall():
            candidates.append((str(r["symbol"]).upper(), "AGENT_WATCH", 2))
    except Exception:
        pass
    try:
        lr = conn.execute("SELECT MAX(run_date) AS rd FROM signals").fetchone()
        latest_rd = lr["rd"] if lr and lr["rd"] else None
        if latest_rd:
            for r in conn.execute(
                "SELECT symbol FROM signals WHERE run_date=? AND action IN ('BUY', 'WAIT-TRIGGER') "
                "ORDER BY vcp_score DESC, rs DESC, symbol LIMIT 5",
                (latest_rd,),
            ).fetchall():
                candidates.append((str(r["symbol"]).upper(), "TOP5_PLAN", 2))
    except Exception:
        pass
    try:
        for r in conn.execute("SELECT symbol FROM favorites ORDER BY added_at DESC").fetchall():
            candidates.append((str(r["symbol"]).upper(), "FAVOURITE", 5))
    except Exception:
        pass
    conn.close()

    seen: set[str] = set()
    targets: list[dict] = []
    for sym_u, bucket, max_age in candidates:
        if not sym_u or sym_u in seen:
            continue
        seen.add(sym_u)
        age = _age_days(sym_u)
        if age is None or age >= max_age:
            targets.append({"symbol": sym_u, "bucket": bucket, "age_days": age})
            if len(targets) >= int(max_count):
                break
    return json.dumps({"success": True, "targets": targets})


def record_deep_ai_review(data_dir: str, symbol: str, review_text: str) -> str:
    """Parse and persist deep single-stock AI research report into deep_ai_reviews."""
    sym = symbol.upper().strip()
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"
    today = datetime.now(IST).strftime("%Y-%m-%d")
    now_ts = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S IST")
    try:
        payload = _extract_ai_payload(review_text)
        if isinstance(payload, list) and payload:
            payload = payload[0]
        if not isinstance(payload, dict):
            return json.dumps({"success": False, "error": "Expected JSON object for deep AI report"})
        row_sym = str(payload.get("symbol") or sym).upper().strip()
        raw_target = payload.get("target")
        clean_target = ""
        if raw_target is not None:
            m_t = re.search(r"(\d[\d,]*(?:\.\d+)?)", str(raw_target))
            if m_t:
                try:
                    clean_target = str(round(float(m_t.group(1).replace(",", "")), 2))
                except Exception:
                    clean_target = str(raw_target).strip()
            else:
                clean_target = str(raw_target).strip()
        record = {
            "review_date": today,
            "symbol": row_sym,
            "grade": str(payload.get("grade") or "B").strip(),
            "verdict": str(payload.get("verdict") or "WAIT").strip(),
            "target": clean_target,
            "setup_summary": str(payload.get("setup_summary") or "").strip(),
            "volume_price_analysis": str(payload.get("volume_price_analysis") or "").strip(),
            "earnings_financials": str(payload.get("earnings_financials") or "").strip(),
            "news_catalysts": str(payload.get("news_catalysts") or "").strip(),
            "hold_exit_plan": str(payload.get("hold_exit_plan") or "").strip(),
            "failure_risk": str(payload.get("failure_risk") or "").strip(),
            "detailed_report": str(payload.get("detailed_report") or "").strip(),
            "created_at": now_ts,
        }
        conn = db.connect(db_file)
        conn.execute(
            "INSERT INTO deep_ai_reviews(review_date, symbol, grade, verdict, target, setup_summary, "
            "volume_price_analysis, earnings_financials, news_catalysts, hold_exit_plan, failure_risk, detailed_report, created_at) "
            "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) "
            "ON CONFLICT(review_date, symbol) DO UPDATE SET "
            "grade=excluded.grade, verdict=excluded.verdict, target=excluded.target, "
            "setup_summary=excluded.setup_summary, volume_price_analysis=excluded.volume_price_analysis, "
            "earnings_financials=excluded.earnings_financials, news_catalysts=excluded.news_catalysts, "
            "hold_exit_plan=excluded.hold_exit_plan, failure_risk=excluded.failure_risk, "
            "detailed_report=excluded.detailed_report, created_at=excluded.created_at",
            tuple(record[k] for k in (
                "review_date", "symbol", "grade", "verdict", "target", "setup_summary",
                "volume_price_analysis", "earnings_financials", "news_catalysts",
                "hold_exit_plan", "failure_risk", "detailed_report", "created_at"
            )),
        )
        conn.commit()
        conn.close()
        return json.dumps({"success": True, "review": record})
    except Exception as e:
        return json.dumps({"success": False, "error": str(e)})


def get_stock_chart_data(data_dir: str, symbol: str, range_key: str = "6mo") -> str:
    """Return candlestick, VCP contraction zones, and volume spike data (zero moving averages)."""
    sym = symbol.upper().strip()
    if not sym:
        return json.dumps({"success": False, "error": "Missing symbol"})
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"

    sig_pivot = 0.0
    sig_stop = 0.0
    if db_file.exists():
        conn = db.connect(db_file)
        row = conn.execute(
            "SELECT pivot, stop FROM signals WHERE symbol=? ORDER BY run_date DESC LIMIT 1",
            (sym,),
        ).fetchone()
        if row:
            sig_pivot = float(row["pivot"] or 0.0)
            sig_stop = float(row["stop"] or 0.0)
        conn.close()

    if range_key in ("1d", "5d"):
        import requests as _req
        ticker = sym if sym.startswith("^") else f"{sym}.NS"
        itv = "5m" if range_key == "1d" else "15m"
        url = f"{yahoo_fetch.BASE_URL}/{ticker}?range={range_key}&interval={itv}"
        try:
            r = _req.get(url, headers={"User-Agent": yahoo_fetch.USER_AGENT}, timeout=12)
            r.raise_for_status()
            res = (r.json().get("chart", {}).get("result") or [None])[0]
            if not res:
                return json.dumps({"success": False, "error": f"No intraday data for {sym}"})
            meta = res.get("meta") or {}
            ts_list = res.get("timestamp") or []
            q = (res.get("indicators", {}).get("quote") or [{}])[0]
            vols = [float(v or 0) for v in (q.get("volume") or [])]
            nonzero_v = [v for v in vols if v > 0]
            avg_v = (sum(nonzero_v) / len(nonzero_v)) if nonzero_v else 1.0
            candles = []
            for idx, ts_val in enumerate(ts_list):
                o = (q.get("open") or [])[idx]
                h = (q.get("high") or [])[idx]
                l = (q.get("low") or [])[idx]
                c = (q.get("close") or [])[idx]
                v = vols[idx] if idx < len(vols) else 0.0
                if o is None or h is None or l is None or c is None:
                    continue
                t_str = datetime.fromtimestamp(ts_val, IST).strftime("%d %b %H:%M")
                vr = round(v / avg_v, 2) if avg_v > 0 else 0.0
                candles.append({
                    "t": t_str,
                    "o": round(float(o), 2),
                    "h": round(float(h), 2),
                    "l": round(float(l), 2),
                    "c": round(float(c), 2),
                    "v": int(v),
                    "vol_ratio": vr,
                    "is_spike": bool(vr >= 1.8),
                })
            return json.dumps({
                "success": True,
                "symbol": sym,
                "mode": range_key,
                "ltp": round(float(meta.get("regularMarketPrice") or (candles[-1]["c"] if candles else 0)), 2),
                "prev_close": round(float(meta.get("previousClose") or meta.get("chartPreviousClose") or 0), 2),
                "pivot": sig_pivot,
                "stop": sig_stop,
                "contractions": [],
                "candles": candles[-120:],
            })
        except Exception as e:
            return json.dumps({"success": False, "error": f"Intraday chart error: {e}"})

    # Daily Chart (6M VCP default, plus 1Y, 2Y, 5Y, All/Max — highlighted contractions + volume spikes, NO MAs)
    range_norm = range_key.lower().strip()
    if range_norm == "all":
        range_norm = "max"
    daily_ranges = {
        "6mo": ("1y", 130, "vcp"),
        "1y": ("2y", 252, "1y"),
        "2y": ("5y", 504, "2y"),
        "5y": ("5y", 1260, "5y"),
        "max": ("max", 0, "max"),
    }
    fetch_period, bar_limit, out_mode = daily_ranges.get(range_norm, ("1y", 130, "vcp"))

    _, df = yahoo_fetch.fetch_symbol_chart(sym, period=fetch_period)
    if df is None or len(df) < 30:
        return json.dumps({"success": False, "error": f"No historical chart data found for {sym}"})

    vcp = va.find_vcp(df.iloc[-252:] if len(df) > 252 else df)
    pivot = sig_pivot or round(float(vcp.get("pivot") or 0.0), 2)
    stop = sig_stop or round(float(vcp.get("last_low") or 0.0), 2)

    avg_vol50_series = df["Volume"].rolling(50, min_periods=10).mean()
    view = df.iloc[-bar_limit:] if bar_limit > 0 else df
    view_dates = {idx.strftime("%Y-%m-%d") for idx in view.index}
    candles = []
    for idx, row in view.iterrows():
        avg_v = float(avg_vol50_series.loc[idx] or 0.0)
        v = float(row["Volume"] or 0.0)
        vr = round(v / avg_v, 2) if avg_v > 0 else 0.0
        candles.append({
            "t": idx.strftime("%Y-%m-%d"),
            "o": round(float(row["Open"]), 2),
            "h": round(float(row["High"]), 2),
            "l": round(float(row["Low"]), 2),
            "c": round(float(row["Close"]), 2),
            "v": int(v),
            "vol_ratio": vr,
            "is_spike": bool(vr >= 1.4),
        })

    # Keep only contractions that overlap the visible window (or clamp start_date to first visible bar)
    first_date = candles[0]["t"] if candles else ""
    last_date = candles[-1]["t"] if candles else ""
    contractions = []
    for cw in (vcp.get("contraction_windows") or []):
        sd = cw["start_date"]
        ed = cw["end_date"]
        if ed < first_date or sd > last_date:
            continue
        if sd not in view_dates and sd < first_date:
            sd = first_date
        contractions.append({**cw, "start_date": sd})

    return json.dumps({
        "success": True,
        "symbol": sym,
        "mode": out_mode,
        "ltp": candles[-1]["c"] if candles else 0.0,
        "pivot": round(pivot, 2),
        "stop": round(stop, 2),
        "vcp_score": int(vcp.get("score") or 0),
        "contractions": contractions,
        "candles": candles,
    })


def export_db_snapshot(data_dir: str, out_path: str) -> str:
    """Create a consistent SQLite backup snapshot of paper.db safe for syncing to Google Drive."""
    root = setup_env(data_dir)
    db_file = root / "data" / "paper" / "paper.db"
    if not db_file.exists():
        return json.dumps({"ok": False, "error": "paper.db does not exist yet"})
    out = Path(out_path)
    out.parent.mkdir(parents=True, exist_ok=True)
    if out.exists():
        out.unlink()
    with sqlite3.connect(db_file) as src, sqlite3.connect(out) as dst:
        src.backup(dst)
    last_run = None
    with sqlite3.connect(out) as c:
        c.row_factory = sqlite3.Row
        row = c.execute("SELECT run_date, market_state FROM runs ORDER BY run_date DESC LIMIT 1").fetchone()
        if row:
            last_run = dict(row)
    return json.dumps({
        "ok": True,
        "path": str(out),
        "size_bytes": out.stat().st_size,
        "last_run_date": last_run["run_date"] if last_run else "",
        "market_state": last_run["market_state"] if last_run else ""
    })


def generate_eod_report(data_dir: str, send_push: bool = False) -> str:
    """Generate and persist the End-of-Day Market, Portfolio & Movers report."""
    from datetime import datetime, timedelta
    status = json.loads(get_status(data_dir))
    if not status.get("initialized"):
        return json.dumps({"ok": False, "error": "Database not initialized"})

    p = status.get("portfolio") or {}
    real_p = status.get("real_portfolio") or {}
    holdings = status.get("real_holdings") or []
    signals = status.get("signals") or []
    news_items = status.get("news_feed") or []

    today = datetime.now().strftime("%Y-%m-%d")
    n50_close = p.get("nifty50_close") or p.get("bench_close") or 0.0
    n50_chg = float(p.get("nifty50_chg_pct") or 0.0)
    regime = p.get("market_state") or "UNKNOWN"

    # Portfolio movers & near-stop
    sorted_h = sorted(holdings, key=lambda x: float(x.get("day_pnl_pct") or x.get("pnl_pct") or 0.0), reverse=True)
    top_h_gainer = sorted_h[0] if sorted_h else None
    top_h_loser = sorted_h[-1] if len(sorted_h) > 1 else None
    near_stops = [
        {"symbol": h.get("symbol"), "ltp": h.get("ltp"), "stop": h.get("stop")}
        for h in holdings
        if h.get("ltp") and h.get("stop") and float(h["ltp"]) > 0
        and ((float(h["ltp"]) - float(h["stop"])) / float(h["ltp"]) * 100.0) <= 3.0
    ]

    # Watchlist / Plan movers
    sig_with_chg = [s for s in signals if s.get("day_chg_pct") is not None or s.get("chg_pct") is not None]
    for s in sig_with_chg:
        if s.get("_chg") is None:
            s["_chg"] = float(s.get("day_chg_pct") if s.get("day_chg_pct") is not None else (s.get("chg_pct") or 0.0))
    sig_sorted = sorted(sig_with_chg, key=lambda s: s["_chg"], reverse=True)
    top_gainers = [{"symbol": s.get("symbol"), "close": s.get("close"), "chg_pct": round(s["_chg"], 2)} for s in sig_sorted[:3]]
    top_losers = [{"symbol": s.get("symbol"), "close": s.get("close"), "chg_pct": round(s["_chg"], 2)} for s in sig_sorted[-3:][::-1]]
    vol_breakouts = [
        {"symbol": s.get("symbol"), "close": s.get("close"), "vol_ratio": round(float(s.get("vol_ratio") or 0.0), 2)}
        for s in signals if float(s.get("vol_ratio") or 0.0) >= 1.5
    ][:5]

    key_news = [
        {"symbol": n.get("symbol"), "title": n.get("title"), "sentiment": n.get("sentiment")}
        for n in news_items if str(n.get("impact") or "").upper() in ("CRITICAL", "HIGH")
    ][:5]

    day_pnl = float(real_p.get("day_pnl") or 0.0)
    day_pct = float(real_p.get("day_pnl_pct") or 0.0)
    title = f"EOD Report • {today}"
    summary_parts = [f"Nifty 50 {n50_close:,.2f} ({n50_chg:+.2f}%) • {regime}"]
    if holdings:
        summary_parts.append(f"Portfolio Day: ₹{day_pnl:+,.0f} ({day_pct:+.2f}%)")
    if top_h_gainer:
        g_pct = float(top_h_gainer.get("day_pnl_pct") or top_h_gainer.get("pnl_pct") or 0.0)
        summary_parts.append(f"Top Holding: {top_h_gainer.get('symbol')} ({g_pct:+.2f}%)")
    summary_text = " | ".join(summary_parts)

    payload = {
        "report_date": today,
        "market": {"nifty50_close": n50_close, "nifty50_chg_pct": n50_chg, "regime": regime},
        "portfolio": {
            "day_pnl": day_pnl,
            "day_pnl_pct": day_pct,
            "top_gainer": {"symbol": top_h_gainer.get("symbol"), "pct": round(float(top_h_gainer.get("day_pnl_pct") or top_h_gainer.get("pnl_pct") or 0.0), 2)} if top_h_gainer else None,
            "top_loser": {"symbol": top_h_loser.get("symbol"), "pct": round(float(top_h_loser.get("day_pnl_pct") or top_h_loser.get("pnl_pct") or 0.0), 2)} if top_h_loser else None,
            "near_stops": near_stops,
        },
        "movers": {"top_gainers": top_gainers, "top_losers": top_losers, "vol_breakouts": vol_breakouts},
        "key_news": key_news,
    }

    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    now_iso = datetime.now().isoformat(timespec="seconds")
    cutoff = (datetime.now() - timedelta(days=30)).strftime("%Y-%m-%d")
    conn.execute("DELETE FROM reports WHERE report_date < ?", (cutoff,))
    conn.execute(
        """INSERT INTO reports (report_date, report_type, title, summary_text, payload_json, created_at)
           VALUES (?, 'EOD', ?, ?, ?, ?)
           ON CONFLICT(report_date, report_type) DO UPDATE SET
             title=excluded.title, summary_text=excluded.summary_text,
             payload_json=excluded.payload_json, created_at=excluded.created_at""",
        (today, title, summary_text, json.dumps(payload), now_iso),
    )
    if send_push:
        conn.execute(
            """INSERT INTO notifications (created_at, date_group, title, body, category, symbol, is_read)
               VALUES (?, ?, ?, ?, 'EOD_REPORT', 'REPORT', 0)""",
            (now_iso, today, title, summary_text),
        )
    conn.commit()
    conn.close()
    return json.dumps({"ok": True, "title": title, "summary_text": summary_text, "payload": payload})


def get_reports(data_dir: str) -> str:
    """Return EOD reports, strategy analytics, and AI advice history."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    rows = conn.execute(
        "SELECT id, report_date, report_type, title, summary_text, payload_json, created_at FROM reports ORDER BY report_date DESC LIMIT 30"
    ).fetchall()
    eod_reports = []
    for r in rows:
        d = dict(r)
        try:
            d["payload"] = json.loads(d.pop("payload_json") or "{}")
        except Exception:
            d["payload"] = {}
        eod_reports.append(d)

    briefs = [
        dict(r)
        for r in conn.execute(
            "SELECT review_date, market_brief, portfolio_advice, created_at FROM ai_briefs ORDER BY review_date DESC LIMIT 15"
        ).fetchall()
    ]
    conn.close()

    status = json.loads(get_status(data_dir))
    return json.dumps({
        "ok": True,
        "eod_reports": eod_reports,
        "strategy_analytics": status.get("strategy_analytics") or {},
        "ai_advice_history": briefs,
    })


def run_agent_daily(data_dir: str, gemini_api_key: str = "", run_date: str | None = None) -> str:
    """Run one daily cycle of the isolated Autonomous Trading Agent."""
    root = setup_env(data_dir)
    cfg_file = root / "config" / "paper.json"
    cfg = json.loads(cfg_file.read_text()) if cfg_file.exists() else dict(DEFAULT_CONFIG)
    cap = float(cfg.get("real_capital") or _get_real_capital(root))
    max_stock = float(cfg.get("ideal_stock_amount") or _get_ideal_stock_amount(root))
    from autonomous_agent.agent_engine import run_agent_cycle
    try:
        res_str = run_agent_cycle(
            str(root),
            run_date=run_date,
            gemini_api_key=gemini_api_key,
            starting_capital=cap,
            max_stock_amount=max_stock,
        )
        try:
            parsed = json.loads(res_str)
            if isinstance(parsed, dict) and not parsed.get("ok"):
                conn = db.connect(root / "data" / "paper" / "paper.db")
                db.log_app_error(conn, "AGENT", str(parsed.get("error") or "Agent run failed"), res_str)
                conn.close()
        except Exception:
            pass
        return res_str
    except Exception as exc:
        import traceback
        try:
            conn = db.connect(root / "data" / "paper" / "paper.db")
            db.log_app_error(conn, "AGENT", str(exc), traceback.format_exc())
            conn.close()
        except Exception:
            pass
        return json.dumps({"ok": False, "error": str(exc)})


def get_error_logs(data_dir: str) -> str:
    """Return recent application error logs as JSON."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    logs = db.get_error_logs(conn, limit=50)
    conn.close()
    return json.dumps({"ok": True, "logs": logs})


def clear_error_logs(data_dir: str) -> str:
    """Clear stored application error logs."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    db.clear_error_logs(conn)
    conn.close()
    return json.dumps({"ok": True})


def review_agent_lesson(data_dir: str, lesson_id: int, approve: bool) -> str:
    """Approve or reject a pending Autonomous Agent lesson."""
    root = setup_env(data_dir)
    from autonomous_agent.agent_engine import review_pending_lesson
    return json.dumps(review_pending_lesson(str(root), int(lesson_id), bool(approve)))


def export_agent_prompt_text(data_dir: str) -> str:
    """Render the Autonomous Agent decision prompt for manual paste into Claude Code / external LLM."""
    root = setup_env(data_dir)
    from autonomous_agent.agent_engine import export_agent_prompt
    return export_agent_prompt(str(root))


def export_tradingview_watchlist(data_dir: str) -> str:
    """Export all stocks grouped into TradingView ### sections with NSE: prefixes (deduped)."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    seen: set[str] = set()

    def _clean(sym: str) -> str:
        return str(sym or "").replace(".NS", "").replace(".BO", "").strip().upper()

    def _collect(syms: list[str]) -> list[str]:
        out: list[str] = []
        for raw in syms:
            s = _clean(raw)
            if s and s not in seen:
                seen.add(s)
                out.append(s)
        return out

    # 1. Portfolio (open Real holdings)
    real_rows = conn.execute(
        "SELECT DISTINCT symbol FROM trades WHERE account='REAL' AND status='OPEN' ORDER BY symbol"
    ).fetchall()
    portfolio_syms = _collect([r["symbol"] for r in real_rows])

    # 2. Actionable & 3. Watch (latest scan date)
    last_run = conn.execute("SELECT run_date FROM runs ORDER BY run_date DESC LIMIT 1").fetchone()
    run_date = last_run["run_date"] if last_run else ""
    actionable_raw: list[str] = []
    watch_raw: list[str] = []
    if run_date:
        sig_rows = conn.execute(
            "SELECT symbol, action FROM signals WHERE run_date=? ORDER BY vcp_score DESC, rs DESC, symbol",
            (run_date,),
        ).fetchall()
        for r in sig_rows:
            act = str(r["action"] or "").upper()
            if act in ("BUY", "WAIT-TRIGGER"):
                actionable_raw.append(r["symbol"])
            else:
                watch_raw.append(r["symbol"])
    actionable_syms = _collect(actionable_raw)
    watch_syms = _collect(watch_raw)

    # 4. Agent (open + active watched)
    agent_raw: list[str] = []
    for q in (
        "SELECT DISTINCT symbol FROM agent_trades WHERE status='OPEN' ORDER BY symbol",
        "SELECT DISTINCT symbol FROM agent_watchlist WHERE status != 'DROPPED' ORDER BY confidence DESC, symbol",
    ):
        try:
            agent_raw.extend(r["symbol"] for r in conn.execute(q).fetchall())
        except Exception:
            pass
    agent_syms = _collect(agent_raw)

    # 5. Favourites (any starred stock not already listed above)
    fav_raw: list[str] = []
    try:
        fav_raw = [r["symbol"] for r in conn.execute("SELECT symbol FROM favorites ORDER BY symbol").fetchall()]
    except Exception:
        pass
    fav_syms = _collect(fav_raw)
    conn.close()

    groups = [
        ("PORTFOLIO", portfolio_syms),
        ("ACTIONABLE", actionable_syms),
        ("WATCH", watch_syms),
        ("AGENT", agent_syms),
        ("FAVOURITES", fav_syms),
    ]
    lines: list[str] = []
    sections_count: dict[str, int] = {}
    for label, syms in groups:
        if not syms:
            continue
        sections_count[label] = len(syms)
        lines.append(f"###{label}")
        lines.append(",".join(f"NSE:{s}" for s in syms))

    return json.dumps({
        "ok": True,
        "text": "\n".join(lines),
        "count": len(seen),
        "sections": sections_count,
    })


def apply_agent_prompt_response(data_dir: str, response_text: str) -> str:
    """Apply pasted Claude Code / external LLM JSON decision onto the virtual Agent Book."""
    root = setup_env(data_dir)
    from autonomous_agent.agent_engine import apply_agent_response
    return apply_agent_response(str(root), response_text)


def reset_agent_book(data_dir: str) -> str:
    """Reset the isolated Agent Book back to ₹10,00,000 baseline."""
    root = setup_env(data_dir)
    from autonomous_agent.agent_engine import reset_agent_book as _reset
    return _reset(str(root))


def save_price_alert(data_dir: str, alert_json: str) -> str:
    """Create or update a Kite-style price alert."""
    root = setup_env(data_dir)
    payload = json.loads(alert_json) if isinstance(alert_json, str) else dict(alert_json)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    try:
        al = db.save_price_alert(conn, payload)
        return json.dumps({"ok": True, "alert": al})
    except Exception as exc:
        return json.dumps({"ok": False, "error": str(exc)})
    finally:
        conn.close()


def toggle_price_alert(data_dir: str, alert_id: int, enabled: bool) -> str:
    """Enable or pause a price alert."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    db.toggle_price_alert(conn, int(alert_id), bool(enabled))
    conn.close()
    return json.dumps({"ok": True})


def delete_price_alert(data_dir: str, alert_id: int) -> str:
    """Delete a configured price alert."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    db.delete_price_alert(conn, int(alert_id))
    conn.close()
    return json.dumps({"ok": True})


def get_price_alerts(data_dir: str) -> str:
    """Return configured price alerts and trigger history."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    alerts = db.get_price_alerts(conn)
    history = db.get_price_alert_history(conn)
    conn.close()
    return json.dumps({"ok": True, "alerts": alerts, "history": history})


def get_news_sources(data_dir: str) -> str:
    """Return all tracked unique news sources and their blocklist state."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    sources = db.get_news_sources(conn)
    conn.close()
    return json.dumps({"ok": True, "sources": sources})


def set_news_source_blocked(data_dir: str, source_name: str, blocked: bool) -> str:
    """Block or allow a news source by publisher/domain name."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    db.set_news_source_blocked(conn, str(source_name or ""), bool(blocked))
    sources = db.get_news_sources(conn)
    conn.close()
    return json.dumps({"ok": True, "sources": sources})


def delete_post_exit_tracking(data_dir: str, track_id: int) -> str:
    """Delete a post-exit 30-day tracker entry without removing the closed trade."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    db.delete_post_exit_tracking(conn, int(track_id))
    conn.close()
    return json.dumps({"ok": True})


def refresh_post_exit_prices(data_dir: str) -> str:
    """Fetch live Yahoo quotes for active post-exit tracked symbols and update DB silently."""
    root = setup_env(data_dir)
    conn = db.connect(root / "data" / "paper" / "paper.db")
    active = db.get_post_exit_tracking(conn, active_only=True)
    syms = sorted({str(pe["symbol"]).upper() for pe in active if pe.get("symbol")})
    updated = 0
    if syms:
        today = datetime.now(IST).strftime("%Y-%m-%d")
        now_ts = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S")
        quotes = yahoo_fetch.fetch_live_quotes(syms)
        for pe in active:
            sym = str(pe["symbol"]).upper()
            q = quotes.get(sym)
            ltp = float((q or {}).get("ltp") or 0.0)
            if ltp > 0:
                db.update_post_exit_price(conn, int(pe["id"]), ltp, today, now_ts)
                updated += 1
        conn.commit()
    conn.close()
    return json.dumps({"ok": True, "updated": updated})


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["status", "run", "prompt"])
    parser.add_argument("--dir", default=str(SCRIPTS_DIR.parent))
    parser.add_argument("--date", default=None)
    args = parser.parse_args()

    if args.action == "status":
        print(get_status(args.dir))
    elif args.action == "run":
        print(run_daily(args.dir, args.date))
    elif args.action == "prompt":
        print(export_ai_prompt(args.dir))
