"""Contextual Edge Scoreboard, Sector Cooldowns, Counterfactual Regret & Staged Sizing."""
from __future__ import annotations

import json
import sqlite3
from datetime import datetime, timedelta
from typing import Any

from .sector_map import resolve_symbol_sector


def make_setup_bucket(market_state: str, setup: dict | None = None) -> str:
    """Group setups into meaningful statistical edge buckets rather than sparse per-stock keys."""
    setup = setup or {}
    regime = (market_state or "UNKNOWN").strip().upper()
    if regime not in ("STRONG", "NEUTRAL", "WEAK"):
        regime = "OTHER"
    act = str(setup.get("action") or "").upper()
    if act == "BUY":
        act_tag = "BUY"
    elif act.startswith("BUY") and "WEAK" in act:
        act_tag = "BUY_WEAK"
    elif act == "WAIT-TRIGGER":
        act_tag = "WAIT_TRIG"
    else:
        act_tag = "WATCH_BO"
    vol = float(setup.get("vol_ratio") or 1.0)
    vol_tag = "HIGH_VOL" if vol >= 1.5 else "STD_VOL"
    return f"{regime}|{act_tag}|{vol_tag}"


def record_trade_reward(
    conn: sqlite3.Connection,
    trade: dict,
    setup: dict,
    forensic: dict,
) -> str:
    """Persist forensic reward metrics, update rolling Edge Bucket stats, and apply sector cooldowns."""
    now_iso = datetime.now().isoformat(timespec="seconds")
    r_mult = float(trade.get("r_multiple") or 0.0)
    reward = float(forensic.get("reward_score") or 0.0)
    attr_tag = str(forensic.get("attribution_tag") or "")
    sector = str(forensic.get("sector") or "BROAD").upper()
    bucket_key = make_setup_bucket(str(trade.get("market_state") or ""), setup)

    if trade.get("id"):
        conn.execute(
            """UPDATE agent_trades
               SET reward_score=?, attribution_tag=?, forensic_json=?, setup_bucket=?
               WHERE id=?""",
            (reward, attr_tag, json.dumps(forensic, default=str), bucket_key, trade["id"]),
        )

    # Update rolling Edge Bucket stats (exponential moving average alpha=0.3 after first sample)
    row = conn.execute("SELECT * FROM agent_edge_buckets WHERE bucket_key=?", (bucket_key,)).fetchone()
    is_win = 1 if float(trade.get("realized_pnl") or 0.0) > 0 else 0
    if row:
        cnt = int(row["trades_count"] or 0) + 1
        wins = int(row["win_count"] or 0) + is_win
        alpha = 1.0 / cnt if cnt <= 3 else 0.30
        avg_r = round((1.0 - alpha) * float(row["avg_r"] or 0.0) + alpha * r_mult, 2)
        avg_rew = round((1.0 - alpha) * float(row["avg_reward"] or 0.0) + alpha * reward, 2)
        exp_val = round((wins / cnt) * max(0.1, avg_r) - (1.0 - wins / cnt) * 1.0, 2)
        conn.execute(
            """UPDATE agent_edge_buckets
               SET trades_count=?, win_count=?, avg_r=?, avg_reward=?, expectancy=?, updated_at=?
               WHERE bucket_key=?""",
            (cnt, wins, avg_r, avg_rew, exp_val, now_iso, bucket_key),
        )
    else:
        conn.execute(
            """INSERT INTO agent_edge_buckets (bucket_key, trades_count, win_count, avg_r, avg_reward, expectancy, updated_at)
               VALUES (?, 1, ?, ?, ?, ?, ?)""",
            (bucket_key, is_win, round(r_mult, 2), round(reward, 2), round(r_mult, 2), now_iso),
        )

    # Apply temporary 4-day sector cooldown on SECTOR_POLICY_SHOCK (instead of breaking global filters)
    if attr_tag == "SECTOR_POLICY_SHOCK" and sector != "BROAD":
        end_dt = (datetime.now().date() + timedelta(days=4)).strftime("%Y-%m-%d")
        conn.execute(
            """INSERT INTO agent_sector_cooldowns (sector, reason, cooldown_until, severity, updated_at)
               VALUES (?, ?, ?, 1.0, ?)
               ON CONFLICT(sector) DO UPDATE SET reason=excluded.reason, cooldown_until=excluded.cooldown_until, updated_at=excluded.updated_at""",
            (sector, str(forensic.get("forensic_summary") or "Sector shock"), end_dt, now_iso),
        )
    return bucket_key


def evaluate_missed_watch_outcomes(
    conn: sqlite3.Connection,
    prices: dict[str, float],
    cycle_date: str,
) -> float:
    """Measure 5-10d counterfactual returns on passed Watchlist stocks to check missed-opportunity regret."""
    try:
        ref_dt = datetime.strptime(cycle_date[:10], "%Y-%m-%d").date()
        cutoff = (ref_dt - timedelta(days=5)).strftime("%Y-%m-%d")
        rows = conn.execute(
            """SELECT symbol, trigger_price, added_date
               FROM agent_watchlist
               WHERE status != 'DROPPED' AND added_date <= ? AND COALESCE(passed_eval_date, '') = '' AND trigger_price > 0""",
            (cutoff,),
        ).fetchall()
    except Exception:
        return 0.0

    rets: list[float] = []
    for r in rows:
        sym = str(r["symbol"]).upper()
        trig = float(r["trigger_price"] or 0.0)
        ltp = float(prices.get(sym) or 0.0)
        if trig > 0 and ltp > 0:
            ret_pct = round(((ltp - trig) / trig * 100.0), 2)
            rets.append(ret_pct)
            conn.execute(
                "UPDATE agent_watchlist SET counterfactual_ret_pct=?, passed_eval_date=? WHERE symbol=?",
                (ret_pct, cycle_date, sym),
            )
    if not rets:
        # Also read recent evaluated outcomes to compute rolling regret signal
        try:
            recent = conn.execute(
                "SELECT counterfactual_ret_pct FROM agent_watchlist WHERE counterfactual_ret_pct IS NOT NULL ORDER BY passed_eval_date DESC LIMIT 10"
            ).fetchall()
            rets = [float(x[0]) for x in recent if x[0] is not None]
        except Exception:
            pass
    return round(sum(rets) / len(rets), 2) if rets else 0.0


def get_candidate_reward_adjustment(
    conn: sqlite3.Connection,
    candidate: dict,
    market_state: str,
    cycle_date: str,
    max_alloc_pct: float = 10.0,
) -> dict[str, Any]:
    """Return candidate rank modifier, staged allocation tranche% (5% starter -> 10% proven), & cooldown status."""
    sym = str(candidate.get("symbol") or "").upper()
    sector, _ = resolve_symbol_sector(conn, sym)
    bucket_key = make_setup_bucket(market_state, candidate)

    starter_pct = min(5.0, max_alloc_pct)  # Default staged starter chunk = 5% (₹50k on ₹10L)
    rank_delta = 0.0
    edge_note = ""
    cooldown_active = False

    try:
        cd = conn.execute(
            "SELECT reason, cooldown_until FROM agent_sector_cooldowns WHERE sector=? AND cooldown_until >= ?",
            (sector, cycle_date[:10]),
        ).fetchone()
        if cd:
            cooldown_active = True
            rank_delta -= 18.0
            starter_pct = min(3.5, starter_pct)
            edge_note = f"{sector} cooldown active until {cd['cooldown_until']}"
    except sqlite3.OperationalError:
        pass

    try:
        b = conn.execute("SELECT * FROM agent_edge_buckets WHERE bucket_key=?", (bucket_key,)).fetchone()
        if b and int(b["trades_count"] or 0) >= 3:
            avg_rew = float(b["avg_reward"] or 0.0)
            avg_r = float(b["avg_r"] or 0.0)
            if avg_rew >= 2.0 and avg_r > 0 and not cooldown_active:
                starter_pct = min(10.0, max_alloc_pct)  # Proven edge unlocks full 10% (₹1L)
                rank_delta += min(12.0, avg_rew * 1.5)
                edge_note = f"Proven edge {bucket_key} (Rew {avg_rew:+.1f})"
            elif avg_rew <= -2.5:
                starter_pct = min(3.5, max_alloc_pct)  # Shrink weak bucket tranche
                rank_delta -= min(15.0, abs(avg_rew) * 1.5)
                edge_note = f"Throttled edge {bucket_key} (Rew {avg_rew:+.1f})"
    except sqlite3.OperationalError:
        pass

    return {
        "bucket_key": bucket_key,
        "sector": sector,
        "starter_alloc_pct": round(starter_pct, 2),
        "rank_delta": round(rank_delta, 2),
        "cooldown_active": cooldown_active,
        "edge_note": edge_note,
    }


def should_run_batch_tune(conn: sqlite3.Connection, batch_size: int = 3) -> tuple[bool, list[dict]]:
    """Run global parameter tuning only every `batch_size` closed trades to avoid overfitting to 1 trade."""
    try:
        cnt = conn.execute("SELECT COUNT(*) FROM agent_reflections").fetchone()[0]
        total_after_current = int(cnt or 0) + 1
        if total_after_current % batch_size != 0:
            return False, []
        recent = [
            dict(r) for r in conn.execute("SELECT * FROM agent_reflections ORDER BY id DESC LIMIT ?", (batch_size - 1,)).fetchall()
        ]
        return True, recent
    except sqlite3.OperationalError:
        return False, []
