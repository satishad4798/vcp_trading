"""Core Autonomous Swing Trading Agent Engine (Isolated from Real/Manual Trading)."""
from __future__ import annotations

import html as html_lib
import json
import math
import sqlite3
from datetime import datetime
from pathlib import Path
import sys

SCRIPTS_DIR = Path(__file__).resolve().parent.parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import paper_db as db  # noqa: E402
from prompt_loader import load_prompt  # noqa: E402
from .agent_db import STARTING_CAPITAL, ensure_agent_schema  # noqa: E402
from .config_manager import get_active_config, reset_to_baseline  # noqa: E402
from .context_enricher import enrich_symbols_context  # noqa: E402
from .reflection_engine import call_gemini_json, reflect_on_closed_trade  # noqa: E402
from .reward_engine import evaluate_missed_watch_outcomes, get_candidate_reward_adjustment  # noqa: E402
from .sector_map import resolve_symbol_sector  # noqa: E402


def _fmt_inr(value: float) -> str:
    """Format amount with single-line Indian grouping (e.g. 1000000 -> 10,00,000)."""
    n = int(round(abs(float(value or 0.0))))
    sign = "-" if float(value or 0.0) < 0 else ""
    s = str(n)
    if len(s) <= 3:
        return f"{sign}{s}"
    last3 = s[-3:]
    rest = s[:-3]
    parts = []
    while len(rest) > 2:
        parts.insert(0, rest[-2:])
        rest = rest[:-2]
    if rest:
        parts.insert(0, rest)
    return f"{sign}{','.join(parts)},{last3}"


def _market_context_text(conn: sqlite3.Connection, market_state: str, cycle_date: str) -> str:
    """Return compact market breadth + recent MACRO alerts string."""
    parts = [f"State: `{market_state}`"]
    try:
        run = conn.execute(
            "SELECT run_date, bench_close, universe, vol_fraction FROM runs WHERE run_date<=? ORDER BY run_date DESC LIMIT 1",
            (cycle_date or "9999-12-31",),
        ).fetchone()
        if run:
            if run["bench_close"]:
                parts.append(f"Nifty: `{float(run['bench_close']):,.1f}`")
            if run["universe"]:
                parts.append(f"Universe: `{int(run['universe'])}`")
            if run["vol_fraction"] is not None and float(run["vol_fraction"]) > 0:
                parts.append(f"VolFrac: `{float(run['vol_fraction']):.2f}`")
    except sqlite3.OperationalError:
        pass
    line = " | ".join(parts)
    macro_lines: list[str] = []
    try:
        rows = conn.execute(
            """SELECT title, sentiment, is_critical, COALESCE(first_seen, pub_date, '') AS dt
               FROM seen_news
               WHERE UPPER(symbol)='MACRO' AND COALESCE(dismissed, 0)=0
               ORDER BY dt DESC LIMIT 3"""
        ).fetchall()
        for r in rows:
            dt_s = str(r["dt"] or "")[:10]
            if dt_s and cycle_date and len(cycle_date) >= 10:
                try:
                    age = (datetime.strptime(cycle_date[:10], "%Y-%m-%d").date() - datetime.strptime(dt_s, "%Y-%m-%d").date()).days
                    if age > 4 or age < -1:
                        continue
                except Exception:
                    pass
            title = html_lib.unescape(" ".join(str(r["title"] or "").split()))[:110]
            tag = "CRIT " if r["is_critical"] else ""
            sent = str(r["sentiment"] or "").upper()
            if title:
                macro_lines.append(f"  - [{tag}{sent or 'MACRO'}] {title}")
    except sqlite3.OperationalError:
        pass
    if macro_lines:
        return line + "\n  - Macro Headlines:\n" + "\n".join(macro_lines)
    return line


def _slim_news_alerts(alerts: list[dict] | None) -> list[dict]:
    out = []
    for n in (alerts or [])[:2]:
        item: dict = {"title": str(n.get("title") or "")[:140]}
        sent = str(n.get("sentiment") or "").upper()
        if sent and sent != "NEUTRAL":
            item["sentiment"] = sent
        if n.get("is_critical"):
            item["critical"] = True
        if n.get("age_days") is not None:
            item["age_d"] = int(n["age_days"])
        out.append(item)
    return out


def _days_between(start_iso: str | None, end_iso: str | None) -> int | None:
    try:
        d0 = datetime.strptime(str(start_iso or "")[:10], "%Y-%m-%d").date()
        d1 = datetime.strptime(str(end_iso or "")[:10], "%Y-%m-%d").date()
        return max(0, (d1 - d0).days)
    except Exception:
        return None


def _get_conn(data_dir: str) -> sqlite3.Connection:
    db_path = Path(data_dir) / "data" / "paper" / "paper.db"
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db_path))
    conn.row_factory = sqlite3.Row
    ensure_agent_schema(conn)
    return conn


def _latest_market_context(conn: sqlite3.Connection) -> tuple[str, str, dict[str, dict], dict[str, float]]:
    """Read-only snapshot of full Watchlist universe (latest scan + 5-day carryover + favorites)."""
    run = conn.execute("SELECT run_date, market_state FROM runs ORDER BY run_date DESC LIMIT 1").fetchone()
    run_date = run["run_date"] if run else datetime.now().strftime("%Y-%m-%d")
    market_state = run["market_state"] if run else "UNKNOWN"
    sig_rows = conn.execute(
        """SELECT symbol, action, close, pivot, entry, stop, stop_pct, rs, contractions,
                  n_contractions, last_contraction, vol_dryup, vol_ratio, base_days, bo_days, vcp_score, note
           FROM signals WHERE run_date=? ORDER BY vcp_score DESC, rs DESC""",
        (run_date,),
    ).fetchall()
    signals_map: dict[str, dict] = {}
    prices: dict[str, float] = {}

    def _add_sig(row_dict: dict) -> None:
        sym = str(row_dict.get("symbol") or "").upper()
        if not sym or sym in signals_map:
            return
        c = float(row_dict.get("close") or 0.0)
        p = float(row_dict.get("pivot") or c or 1.0)
        row_dict["ext_pct"] = round(((c - p) / p * 100.0), 2) if p > 0 and c > 0 else 0.0
        last_c = float(row_dict.get("last_contraction") or 0.0)
        row_dict["atr_pct"] = round(min(8.0, max(1.0, (last_c / 3.5) if last_c > 0 else float(row_dict.get("stop_pct") or 5.0) / 2.0)), 2)
        signals_map[sym] = row_dict
        if c > 0:
            prices[sym] = c

    for r in sig_rows:
        _add_sig(dict(r))

    # Merge valid carryover Watchlist setups from the last 5 runs inside +5% buy zone,
    # NEVER resurrecting an older BUY/WAIT-TRIGGER if the symbol has a newer WATCH/AVOID row.
    try:
        recent_dates = [r[0] for r in conn.execute("SELECT DISTINCT run_date FROM signals ORDER BY run_date DESC LIMIT 6").fetchall()]
        if len(recent_dates) > 1:
            hist_rows = conn.execute(
                """SELECT symbol, action, close, pivot, entry, stop, stop_pct, rs, contractions,
                          n_contractions, last_contraction, vol_dryup, vol_ratio, base_days, bo_days, vcp_score, note
                   FROM signals
                   WHERE run_date < ? AND run_date >= ?
                   ORDER BY run_date DESC""",
                (run_date, recent_dates[-1]),
            ).fetchall()
            seen_latest_hist: set[str] = set()
            for r in hist_rows:
                d = dict(r)
                sym_h = str(d.get("symbol") or "").upper()
                if not sym_h or sym_h in signals_map or sym_h in seen_latest_hist:
                    continue
                seen_latest_hist.add(sym_h)
                c = float(d.get("close") or 0.0)
                if c > 0 and sym_h not in prices:
                    prices[sym_h] = c
                if str(d.get("action") or "").upper() not in ("BUY", "WAIT-TRIGGER"):
                    continue
                p = float(d.get("pivot") or 0.0)
                s = float(d.get("stop") or 0.0)
                if p > 0 and s < c <= p * 1.05:
                    _add_sig(d)
    except sqlite3.OperationalError:
        pass

    # Merge starred favorites snapshots if not already in signals_map
    try:
        fav_rows = conn.execute("SELECT symbol, snapshot_json FROM favorites").fetchall()
        for fr in fav_rows:
            sym = str(fr["symbol"] or "").upper()
            if sym and sym not in signals_map and fr["snapshot_json"]:
                snap = json.loads(fr["snapshot_json"] or "{}")
                if isinstance(snap, dict) and float(snap.get("close") or 0.0) > 0:
                    snap.setdefault("symbol", sym)
                    _add_sig(snap)
    except Exception:
        pass

    if signals_map:
        ctx_map = enrich_symbols_context(conn, list(signals_map.keys()), reference_date=run_date)
        for sym, d in signals_map.items():
            if sym in ctx_map:
                d.update(ctx_map[sym])
    return run_date, market_state, signals_map, prices


def _filter_and_rank_candidates(
    signals_map: dict[str, dict],
    cfg: dict,
    max_candidates: int = 12,
    conn: sqlite3.Connection | None = None,
    market_state: str = "UNKNOWN",
    cycle_date: str = "",
    exclude_symbols: set[str] | None = None,
) -> list[dict]:
    """Programmatically remove noise from a 60-70 stock Watchlist, apply Edge Rewards & Sector Cooldowns, and forward top-K."""
    min_vcp = int(cfg.get("min_vcp", 3))
    min_rs = float(cfg.get("min_rs", 70.0))
    max_atr = float(cfg.get("max_atr_pct", 4.5))
    max_ext = float(cfg.get("max_extension_pct", 5.0))
    min_vol = float(cfg.get("min_vol_ratio", 1.2))
    stop_cap = float(cfg.get("stop_pct", 8.0))
    max_alloc_cap = min(10.0, float(cfg.get("max_alloc_pct", 10.0)))
    excluded = {str(s).upper() for s in (exclude_symbols or set())}

    earn_map = db.get_symbol_earnings_map(conn) if conn is not None else {}
    scored: list[tuple[float, dict]] = []
    for c in signals_map.values():
        sym_u = str(c.get("symbol") or "").upper()
        if sym_u in excluded:
            continue
        close = float(c.get("close") or 0.0)
        pivot = float(c.get("pivot") or 0.0)
        if close <= 0 or pivot <= 0:
            continue
        if c.get("critical_negative_news"):
            continue
        if str(c.get("action") or "").upper() == "AVOID":
            continue
        if str(c.get("ai_verdict") or "").upper() == "AVOID" or str(c.get("ai_grade") or "").upper() == "C":
            continue
        vcp = int(c.get("vcp_score") or 0)
        rs = float(c.get("rs") or 0.0)
        ext = float(c.get("ext_pct") if c.get("ext_pct") is not None else ((close - pivot) / pivot * 100.0))
        atr_pct = float(c.get("atr_pct") or 0.0)
        vol = float(c.get("vol_ratio") or 0.0)
        if vcp < min_vcp or rs < min_rs or atr_pct > max_atr:
            continue
        if ext < -5.0 or ext > max_ext:
            continue

        stop_px = float(c.get("stop") or 0.0)
        struct_stop_pct = round(((pivot - stop_px) / pivot * 100.0), 2) if (pivot > 0 and 0 < stop_px < pivot) else None
        reasons: list[str] = []
        if str(market_state).upper() == "WEAK":
            reasons.append("market WEAK")
        if ext < 0.0:
            reasons.append(f"ext {ext:+.2f}% < 0%")
        elif ext > max_ext:
            reasons.append(f"ext {ext:+.2f}% > {max_ext:.1f}%")
        if vol < min_vol:
            reasons.append(f"vol {vol:.2f}x < {min_vol:.1f}x")
        if atr_pct > max_atr:
            reasons.append(f"atr {atr_pct:.2f}% > {max_atr:.1f}%")
        if struct_stop_pct is not None and struct_stop_pct > stop_cap:
            reasons.append(f"stop {struct_stop_pct:.2f}% > {stop_cap:.1f}% cap")
        ed_str = (earn_map.get(sym_u) or {}).get("next_earnings_date", "") or str(c.get("next_earnings_date") or "")
        earn_td = db.trading_days_until_inclusive(cycle_date, ed_str)
        if earn_td is not None and 1 <= earn_td <= 3:
            reasons.append(f"earnings in {earn_td}d ({ed_str})")
        buy_eligible = len(reasons) == 0
        blocked_reason = "; ".join(reasons)

        score = (
            (30.0 if buy_eligible else 0.0)
            + vcp * 15.0
            + min(rs, 99.0) * 0.5
            + min(vol, 3.0) * 10.0
            + (12.0 if -1.0 <= ext <= 3.0 else 4.0)
            - atr_pct * 3.0
            + (10.0 if (c.get("positive_news") or str(c.get("ai_grade") or "").upper() in ("A+", "A")) else 0.0)
            + (20.0 if str(c.get("action") or "").upper() == "BUY" else (12.0 if str(c.get("action") or "").upper() == "WAIT-TRIGGER" else 0.0))
        )
        starter_pct = min(5.0, max_alloc_cap)
        edge_note = ""
        bucket_key = ""
        sector = ""
        if conn is not None:
            adj = get_candidate_reward_adjustment(conn, c, market_state, cycle_date, max_alloc_pct=max_alloc_cap)
            score += adj["rank_delta"]
            starter_pct = adj["starter_alloc_pct"]
            edge_note = adj["edge_note"]
            bucket_key = adj["bucket_key"]
            sector = adj["sector"]
        enriched = dict(
            c,
            filter_score=round(score, 2),
            buy_eligible=buy_eligible,
            blocked_reason=blocked_reason,
            starter_alloc_pct=starter_pct,
            setup_bucket=bucket_key,
            sector=sector,
            edge_note=edge_note,
        )
        scored.append((round(score, 2), enriched))

    scored.sort(key=lambda pair: pair[0], reverse=True)
    return [item for _, item in scored[:max_candidates]]


def _compute_equity(conn: sqlite3.Connection, prices: dict[str, float]) -> tuple[dict, float, float]:
    state = dict(conn.execute("SELECT * FROM agent_account_state WHERE id=1").fetchone())
    cash = float(state["cash"])
    open_rows = conn.execute("SELECT * FROM agent_trades WHERE status='OPEN'").fetchall()
    positions_val = 0.0
    unrealized_pnl = 0.0
    for r in open_rows:
        sym = str(r["symbol"]).upper()
        ltp = float(prices.get(sym) or r["entry_price"] or 0.0)
        qty = int(r["qty_open"] or 0)
        positions_val += ltp * qty
        unrealized_pnl += (ltp - float(r["entry_price"] or ltp)) * qty
    equity = round(cash + positions_val, 2)
    return state, equity, round(unrealized_pnl, 2)


def _close_agent_trade(
    conn: sqlite3.Connection,
    trade: dict,
    exit_price: float,
    exit_date: str,
    exit_reason: str,
    exit_reasoning: str,
    sell_qty: int | None = None,
) -> tuple[float, dict | None]:
    """Execute full close or partial profit booking on an open virtual Agent position."""
    qty_open = int(trade["qty_open"] or 0)
    qty = min(qty_open, int(sell_qty or qty_open))
    if qty <= 0 or exit_price <= 0:
        return 0.0, None
    entry_p = float(trade["entry_price"] or 0.0)
    init_stop = float(trade["initial_stop"] or entry_p * 0.95)
    per_share_risk = max(0.01, entry_p - init_stop)
    pnl = round((exit_price - entry_p) * qty, 2)
    proceeds = round(exit_price * qty, 2)
    rem_qty = qty_open - qty
    now_iso = datetime.now().isoformat(timespec="seconds")

    conn.execute("UPDATE agent_account_state SET cash = cash + ?, realized_pnl = realized_pnl + ?, updated_at = ? WHERE id=1",
                 (proceeds, pnl, now_iso))

    if rem_qty <= 0:
        total_pnl = round(float(trade.get("realized_pnl") or 0.0) + pnl, 2)
        total_qty = max(1, int(trade["qty_initial"] or qty))
        r_mult = round(total_pnl / (per_share_risk * total_qty), 2)
        conn.execute(
            """UPDATE agent_trades
               SET qty_open=0, status='CLOSED', exit_date=?, avg_exit_price=?, exit_reason=?,
                   exit_reasoning=?, realized_pnl=?, r_multiple=?, last_updated=?
               WHERE id=?""",
            (exit_date, round(exit_price, 2), exit_reason, exit_reasoning, total_pnl, r_mult, now_iso, trade["id"]),
        )
        closed_row = dict(conn.execute("SELECT * FROM agent_trades WHERE id=?", (trade["id"],)).fetchone())
        return proceeds, closed_row
    else:
        # On partial profit booking, tighten stop at least to breakeven
        new_sl = max(float(trade.get("current_stop") or 0.0), entry_p)
        conn.execute(
            """UPDATE agent_trades
               SET qty_open=?, current_stop=?, partials_taken=partials_taken+1, realized_pnl=realized_pnl+?,
                   next_step=?, last_updated=?
               WHERE id=?""",
            (rem_qty, round(new_sl, 2), pnl, f"Booked {qty} sh @ ₹{exit_price:.1f}; trailing remainder above ₹{new_sl:.1f}", now_iso, trade["id"]),
        )
        return proceeds, None


def _heuristic_decide(
    market_state: str,
    cash: float,
    equity: float,
    cfg: dict,
    open_positions: list[dict],
    candidates: list[dict],
    allow_new_buys: bool = True,
) -> dict:
    """Selective swing heuristic implementing ATR limits, 5% firm SL, scale-in, and partial profits."""
    open_syms = {p["symbol"] for p in open_positions}
    max_pos = int(cfg.get("max_positions", 10))
    min_vcp = int(cfg.get("min_vcp", 3))
    min_rs = float(cfg.get("min_rs", 70.0))
    max_ext = float(cfg.get("max_extension_pct", 5.0))
    min_vol = float(cfg.get("min_vol_ratio", 1.2))
    max_atr = float(cfg.get("max_atr_pct", 4.5))
    stop_pct = float(cfg.get("stop_pct", 5.0))
    target_r = float(cfg.get("target_r", 2.5))
    scale_r = float(cfg.get("scale_in_trigger_r", 1.0))
    partial_r = float(cfg.get("partial_profit_r", 2.0))

    manage_open = []
    for p in open_positions:
        ltp = float(p.get("ltp") or p["entry_price"])
        ep = float(p["entry_price"])
        init_s = float(p["initial_stop"])
        risk = max(0.01, ep - init_s)
        cur_r = (ltp - ep) / risk
        if p.get("critical_negative_news"):
            alerts = p.get("news_alerts") or []
            headline = alerts[0].get("title", "critical negative news") if alerts else "critical negative news"
            manage_open.append({
                "symbol": p["symbol"],
                "action": "SELL",
                "new_stop": p["current_stop"],
                "target_price": p.get("target_price"),
                "next_step": f"Exit immediately on critical negative news: {headline[:60]}",
                "reasoning": f"THESIS_BROKEN: Critical negative news detected ({headline}).",
            })
        elif cur_r >= partial_r and int(p.get("partials_taken") or 0) == 0 and int(p.get("qty_open") or 0) >= 3:
            manage_open.append({
                "symbol": p["symbol"],
                "action": "PARTIAL_PROFIT",
                "new_stop": round(max(float(p["current_stop"]), ep), 2),
                "target_price": p.get("target_price"),
                "next_step": f"Book 1/3 momentum profit (+{cur_r:.1f}R); raise SL to breakeven ₹{ep:.1f}",
                "reasoning": f"Momentum hit +{cur_r:.2f}R (>= +{partial_r:.1f}R); lock partial profit & free-ride remainder.",
            })
        elif cur_r >= scale_r and int(p.get("scaled_in") or 0) == 0 and str(market_state).upper() != "WEAK":
            manage_open.append({
                "symbol": p["symbol"],
                "action": "SCALE_IN",
                "new_stop": round(max(float(p["current_stop"]), ep * 0.99), 2),
                "target_price": p.get("target_price"),
                "next_step": f"Pyramid +50% on winner (+{cur_r:.1f}R); tighten stop near ₹{ep:.1f}",
                "reasoning": f"Leader proving strength (+{cur_r:.2f}R); add 0.5x tranche with elevated stop.",
            })
        elif cur_r >= 1.2 and float(p["current_stop"]) < ep:
            manage_open.append({
                "symbol": p["symbol"],
                "action": "TRAIL_STOP",
                "new_stop": round(ep, 2),
                "target_price": p.get("target_price"),
                "next_step": f"Trail SL to breakeven ₹{ep:.1f} (+{cur_r:.1f}R reached)",
                "reasoning": f"Up +{cur_r:.2f}R; eliminate downside risk at breakeven.",
            })
        else:
            manage_open.append({
                "symbol": p["symbol"],
                "action": "HOLD",
                "new_stop": p["current_stop"],
                "target_price": p.get("target_price"),
                "next_step": f"Hold above SL ₹{float(p['current_stop']):.1f}; scale @ +{scale_r:.1f}R / partial @ +{partial_r:.1f}R",
                "reasoning": "Structure intact above firm stop-loss.",
            })

    buy_orders = []
    watchlist_updates = []
    allow_buys = allow_new_buys and str(market_state).upper() != "WEAK" and len(open_positions) < max_pos
    slots_left = max(0, min(2, max_pos - len(open_positions)))

    for c in candidates:
        sym = c["symbol"]
        if sym in open_syms:
            continue
        close = float(c.get("close") or 0.0)
        if close <= 0:
            continue
        vcp = int(c.get("vcp_score") or 0)
        rs = float(c.get("rs") or 0.0)
        ext = float(c.get("ext_pct") or 0.0)
        vol = float(c.get("vol_ratio") or 0.0)
        atr_pct = float(c.get("atr_pct") or 0.0)
        action = str(c.get("action") or "").upper()
        # Firm stop-loss ceiling: never wider than cfg["stop_pct"] (5.0% default)
        firm_floor = round(close * (1.0 - stop_pct / 100.0), 2)
        raw_stop = float(c.get("stop") or 0.0)
        stop = max(raw_stop, firm_floor) if (0 < raw_stop < close) else firm_floor
        risk = max(0.01, close - stop)
        target = round(close + risk * target_r, 2)
        if c.get("critical_negative_news"):
            continue

        cat_note = f" Earnings/News: {c['earnings_catalyst'][:90]}." if c.get("earnings_catalyst") else ""
        pivot_px = float(c.get("pivot") or close)
        pivot_confirmed = (close >= pivot_px * 0.99) if pivot_px > 0 else (ext >= -1.0)
        if allow_buys and len(buy_orders) < slots_left and pivot_confirmed and vcp >= min_vcp and rs >= min_rs and ext <= max_ext and vol >= min_vol and atr_pct <= max_atr:
            buy_orders.append({
                "symbol": sym,
                "entry_price": round(close, 2),
                "stop_price": round(stop, 2),
                "target_price": target,
                "confidence": min(95, 55 + vcp * 6 + (10 if vol >= 1.5 else 0) + (5 if c.get("positive_news") else 0)),
                "next_step": f"Firm SL ₹{stop:.1f} ({stop_pct:.1f}% max) | Scale @ +{scale_r:.1f}R | Target ₹{target:.1f}",
                "reasoning": f"Watchlist breakout ({action or 'TRIGGER'}) >=99% pivot ₹{pivot_px:.1f}: VCP {vcp}/5, RS {rs:.0f}, Vol {vol:.2f}x, ATR {atr_pct:.1f}%.{cat_note}",
            })
        elif vcp >= max(2, min_vcp - 1) and rs >= min_rs - 5 and atr_pct <= max_atr + 1.0 and len(watchlist_updates) < 6:
            piv = float(c.get("pivot") or close)
            watchlist_updates.append({
                "symbol": sym,
                "action": "READY" if (-2.0 <= ext <= max_ext) else "WATCHING",
                "trigger_price": round(piv, 2),
                "planned_stop": round(stop, 2),
                "planned_target": target,
                "next_step": f"Enter above ₹{piv:.1f} with >= {min_vol:.1f}x vol & ATR <= {max_atr:.1f}%",
                "reasoning": f"Stalking VCP {vcp}/5 (RS {rs:.0f}, ATR {atr_pct:.1f}%); awaiting clean trigger.",
            })

    summary = (
        f"Market {market_state}: {len(buy_orders)} selective entries, {len(watchlist_updates)} watched; holding ₹{cash:,.0f} cash."
        if buy_orders or open_positions
        else f"Market {market_state}: No setups cleared tuned v{cfg.get('version', 1)} filters; holding ₹{cash:,.0f} cash."
    )
    return {
        "cycle_summary": summary,
        "manage_open": manage_open,
        "buy_orders": buy_orders,
        "watchlist_updates": watchlist_updates,
    }


def _compact_candidates_json(
    candidates: list[dict],
    watchlist_by_sym: dict[str, dict] | None = None,
    cycle_date: str = "",
    target_r: float = 2.5,
    signals_map: dict[str, dict] | None = None,
    open_syms: set[str] | None = None,
) -> str:
    """Serialize unified sparse candidate JSON (merging watchlist metadata + fallen-out watchlist items)."""
    wl_map = watchlist_by_sym or {}
    sig_map = signals_map or {}
    opened = {str(s).upper() for s in (open_syms or set())}
    included: set[str] = set()
    slim = []
    for c in candidates:
        sym = str(c.get("symbol") or "").upper()
        if not sym or sym in opened:
            continue
        included.add(sym)
        pivot = float(c.get("pivot") or 0.0)
        stop = float(c.get("stop") or 0.0)
        atr_pct = float(c.get("atr_pct") or 0.0)
        stop_pct = round(((pivot - stop) / pivot * 100.0), 2) if (pivot > 0 and 0 < stop < pivot) else None
        stop_atr_mult = round(stop_pct / atr_pct, 2) if (stop_pct is not None and atr_pct > 0) else None
        target_2_5r = round(pivot + (pivot - stop) * target_r, 2) if (pivot > 0 and 0 < stop < pivot) else None
        item: dict = {
            "symbol": sym,
            "action": c.get("action"),
            "close": round(float(c.get("close") or 0.0), 2),
            "pivot": round(pivot, 2),
            "ext_pct": c.get("ext_pct"),
            "stop": round(stop, 2),
            "atr_pct": atr_pct,
            "vcp_score": c.get("vcp_score"),
            "rs": c.get("rs"),
            "vol_ratio": c.get("vol_ratio"),
            "sector": c.get("sector") or "BROAD",
        }
        if stop_pct is not None:
            item["stop_pct"] = stop_pct
        if stop_atr_mult is not None:
            item["stop_atr_mult"] = stop_atr_mult
        if target_2_5r is not None:
            item["target_r_px"] = target_2_5r
        if c.get("n_contractions") is not None:
            item["n_contractions"] = int(c["n_contractions"])
        if c.get("vol_dryup") is not None:
            item["vol_dryup"] = round(float(c["vol_dryup"]), 2)
        if c.get("base_days") is not None:
            item["base_days"] = int(c["base_days"])
        if c.get("buy_eligible") is not None:
            item["buy_eligible"] = bool(c["buy_eligible"])
            if not c["buy_eligible"] and c.get("blocked_reason"):
                item["blocked_reason"] = str(c["blocked_reason"])[:120]
        if c.get("setup_bucket"):
            item["setup_bucket"] = c["setup_bucket"]
        starter_pct = c.get("starter_alloc_pct")
        if starter_pct is not None and abs(float(starter_pct) - 5.0) >= 0.05:
            item["alloc_pct"] = round(float(starter_pct), 2)
        if c.get("edge_note"):
            item["edge_note"] = str(c["edge_note"])[:120]
        if c.get("ai_grade"):
            item["ai_grade"] = c["ai_grade"]
        if c.get("ai_verdict"):
            item["ai_verdict"] = c["ai_verdict"]
        if c.get("report_age_days") is not None:
            item["report_age_days"] = int(c["report_age_days"])
        if c.get("report_is_stale"):
            item["report_is_stale"] = True
        if c.get("earnings_catalyst"):
            item["earnings_catalyst"] = c["earnings_catalyst"]
        if c.get("critical_negative_news"):
            item["critical_negative_news"] = True
        alerts = _slim_news_alerts(c.get("news_alerts"))
        if alerts:
            item["news_alerts"] = alerts
        w = wl_map.get(sym)
        if w:
            item["on_watchlist"] = True
            item["wl_status"] = w.get("status")
            days_wl = _days_between(w.get("added_date"), cycle_date)
            if days_wl is not None:
                item["days_on_watchlist"] = days_wl
            if w.get("confidence") is not None:
                item["prev_confidence"] = int(w["confidence"])
            if w.get("reasoning"):
                item["prev_reasoning"] = str(w["reasoning"])[:120]
        slim.append(item)

    # Surface previously watched items that fell outside Top-12 so the Agent can explicitly DROP them
    for sym, w in wl_map.items():
        if sym in included or sym in opened:
            continue
        cur = sig_map.get(sym) or {}
        out_item: dict = {
            "symbol": sym,
            "on_watchlist": True,
            "outside_top12": True,
            "wl_status": w.get("status"),
        }
        days_wl = _days_between(w.get("added_date"), cycle_date)
        if days_wl is not None:
            out_item["days_on_watchlist"] = days_wl
        if w.get("confidence") is not None:
            out_item["prev_confidence"] = int(w["confidence"])
        if cur:
            if cur.get("action"):
                out_item["action"] = cur["action"]
            if cur.get("close"):
                out_item["close"] = round(float(cur["close"]), 2)
            if cur.get("pivot"):
                out_item["pivot"] = round(float(cur["pivot"]), 2)
            if cur.get("ext_pct") is not None:
                out_item["ext_pct"] = cur["ext_pct"]
            if cur.get("atr_pct") is not None:
                out_item["atr_pct"] = cur["atr_pct"]
            if cur.get("rs") is not None:
                out_item["rs"] = cur["rs"]
            if cur.get("ai_grade"):
                out_item["ai_grade"] = cur["ai_grade"]
            if cur.get("ai_verdict"):
                out_item["ai_verdict"] = cur["ai_verdict"]
            if cur.get("critical_negative_news"):
                out_item["critical_negative_news"] = True
            alerts = _slim_news_alerts(cur.get("news_alerts"))
            if alerts:
                out_item["news_alerts"] = alerts
        elif w.get("trigger_price"):
            out_item["pivot"] = round(float(w["trigger_price"]), 2)
        slim.append(out_item)
    return json.dumps(slim, separators=(",", ":"), default=str)


def _compact_open_json(open_after_sl: list[dict]) -> str:
    """Serialize compact sparse JSON for active Agent positions with full decision telemetry."""
    slim = []
    for t in open_after_sl:
        item: dict = {
            "symbol": t.get("symbol"),
            "entry_price": round(float(t.get("entry_price") or 0.0), 2),
            "ltp": round(float(t.get("ltp") or t.get("entry_price") or 0.0), 2),
            "current_stop": round(float(t.get("current_stop") or 0.0), 2),
            "initial_stop": round(float(t.get("initial_stop") or 0.0), 2),
            "invested": round(float(t.get("invested") or 0.0), 2),
            "pnl_pct": round(float(t.get("pnl_pct") or 0.0), 2),
            "holding_days": int(t.get("holding_days") or 0),
            "current_r": round(float(t.get("current_r") or 0.0), 2),
            "mfe_pct": round(float(t.get("mfe_pct") or 0.0), 2),
            "mae_pct": round(float(t.get("mae_pct") or 0.0), 2),
            "scaled_in": int(t.get("scaled_in") or 0),
            "sector": t.get("sector") or "BROAD",
        }
        if t.get("target_price"):
            item["target_price"] = round(float(t["target_price"]), 2)
        if t.get("ai_grade"):
            item["ai_grade"] = t["ai_grade"]
        if t.get("report_age_days") is not None:
            item["report_age_days"] = int(t["report_age_days"])
        if t.get("report_is_stale"):
            item["report_is_stale"] = True
        if t.get("earnings_catalyst"):
            item["earnings_catalyst"] = t["earnings_catalyst"]
        if t.get("critical_negative_news"):
            item["critical_negative_news"] = True
        alerts = _slim_news_alerts(t.get("news_alerts"))
        if alerts:
            item["news_alerts"] = alerts
        slim.append(item)
    return json.dumps(slim, separators=(",", ":"), default=str)


def _split_prompt_for_api(rendered_prompt: str) -> tuple[str | None, str]:
    """Split self-contained prompt into (system_instruction, user_payload) for Gemini API calls."""
    marker_tel = "\n## Live Portfolio State\n"
    marker_rules = "\n## Decision Rules\n"
    if marker_tel in rendered_prompt and marker_rules in rendered_prompt:
        before_tel, after_tel = rendered_prompt.split(marker_tel, 1)
        telemetry, rules = after_tel.split(marker_rules, 1)
        idx_play = before_tel.find("\n## Persistent Playbook")
        if idx_play != -1:
            role_part = before_tel[:idx_play].strip()
            playbook_part = before_tel[idx_play:].strip()
        else:
            role_part = before_tel.strip()
            playbook_part = ""
        system_txt = f"{role_part}\n\n## Decision Rules\n{rules.strip()}"
        user_txt = (f"{playbook_part}\n\n" if playbook_part else "") + f"## Live Portfolio State\n{telemetry.strip()}"
        return system_txt, user_txt
    return None, rendered_prompt


def _build_decide_prompt(
    conn: sqlite3.Connection,
    market_state: str,
    prices: dict[str, float],
    signals_map: dict[str, dict],
    cycle_date: str | None = None,
    max_stock_amount: float | None = None,
) -> str:
    """Render prompts/agent/decide.md with latest config, rules, reflections, holdings, and unified sparse candidates."""
    cfg = get_active_config(conn)
    cfg_ver = int(cfg.get("version") or 1)
    eff_date = (cycle_date or datetime.now().strftime("%Y-%m-%d"))[:10]
    state, equity, _ = _compute_equity(conn, prices)
    cash = float(state["cash"])
    start_cap = float(state.get("starting_capital") or STARTING_CAPITAL)
    max_alloc_pct = min(10.0, float(cfg.get("max_alloc_pct", 10.0)))
    if max_stock_amount is not None and float(max_stock_amount) > 0 and equity > 0:
        max_alloc_pct = min(25.0, max(1.0, (float(max_stock_amount) / equity) * 100.0))
        max_alloc_inr = float(max_stock_amount)
    else:
        max_alloc_inr = equity * (max_alloc_pct / 100.0)
    open_after_sl = [dict(r) for r in conn.execute("SELECT * FROM agent_trades WHERE status='OPEN'").fetchall()]
    open_syms = {str(p["symbol"]).upper() for p in open_after_sl}
    open_ctx = enrich_symbols_context(conn, sorted(open_syms), reference_date=eff_date)
    for p in open_after_sl:
        sym_u = str(p["symbol"]).upper()
        ep = float(p.get("entry_price") or 0.0)
        ltp = float(prices.get(sym_u) or ep)
        init_s = float(p.get("initial_stop") or ep * 0.95)
        risk = max(0.01, ep - init_s)
        qty_open = int(p.get("qty_open") or 0)
        p["ltp"] = round(ltp, 2)
        p["invested"] = round(ep * qty_open, 2)
        p["current_value"] = round(ltp * qty_open, 2)
        p["pnl_pct"] = round(((ltp - ep) / ep * 100.0), 2) if ep > 0 else 0.0
        p["current_r"] = round(((ltp - ep) / risk), 2)
        sec, _ = resolve_symbol_sector(conn, sym_u)
        p["sector"] = sec
        if sym_u in open_ctx:
            p.update(open_ctx[sym_u])
    watchlist_rows = [dict(r) for r in conn.execute("SELECT * FROM agent_watchlist WHERE status != 'DROPPED'").fetchall()]
    wl_by_sym = {str(w["symbol"]).upper(): w for w in watchlist_rows if w.get("symbol")}
    recent_refs = [dict(r) for r in conn.execute("SELECT * FROM agent_reflections ORDER BY id DESC LIMIT 5").fetchall()]
    candidates = _filter_and_rank_candidates(
        signals_map, cfg, max_candidates=12, conn=conn, market_state=market_state, cycle_date=eff_date, exclude_symbols=open_syms
    )
    rules_md = "\n".join(f"- {r}" for r in (cfg.get("learned_rules") or [])) or "- None"
    refs_md = "\n".join(
        f"- {r['symbol']} ({r.get('attribution_tag') or r['verdict']}, Reward {float(r.get('reward_score') or 0):+.1f}/10, {float(r['r_multiple']):+.2f}R): {r['lesson']}"
        for r in recent_refs
    ) or "- No closed trades yet."
    edge_rows = [dict(r) for r in conn.execute("SELECT * FROM agent_edge_buckets ORDER BY avg_reward DESC LIMIT 8").fetchall()]
    edge_md = "\n".join(
        f"- `{b['bucket_key']}`: {b['trades_count']} trades, Win {int((b['win_count']/max(1,b['trades_count']))*100)}%, Avg {float(b['avg_r']):+.2f}R, Avg Reward {float(b['avg_reward']):+.1f}/10"
        for b in edge_rows
    ) or f"- No bucket history yet (unproven setups start at 5% / ₹{_fmt_inr(equity * 0.05)} tranche)."
    cd_rows = [dict(r) for r in conn.execute("SELECT * FROM agent_sector_cooldowns WHERE cooldown_until >= ?", (eff_date,)).fetchall()]
    cd_md = "\n".join(f"- `{c['sector']}` until {c['cooldown_until']}: {c['reason'][:120]}" for c in cd_rows) or "- None active."
    return load_prompt(
        "agent/decide",
        cycle_date=eff_date,
        starting_equity=_fmt_inr(start_cap),
        max_alloc_inr=_fmt_inr(max_alloc_inr),
        market_context=_market_context_text(conn, market_state, eff_date),
        config_version=cfg_ver,
        market_state=market_state,
        equity=_fmt_inr(equity),
        cash=_fmt_inr(cash),
        open_count=len(open_after_sl),
        max_positions=cfg.get("max_positions", 10),
        risk_per_trade_pct=cfg.get("risk_per_trade_pct", 1.5),
        max_alloc_pct=round(max_alloc_pct, 1),
        stop_pct=cfg.get("stop_pct", 5.0),
        max_atr_pct=cfg.get("max_atr_pct", 4.5),
        min_vcp=cfg.get("min_vcp", 3),
        min_rs=cfg.get("min_rs", 70.0),
        max_extension_pct=cfg.get("max_extension_pct", 5.0),
        min_vol_ratio=cfg.get("min_vol_ratio", 1.2),
        target_r=cfg.get("target_r", 2.5),
        scale_in_trigger_r=cfg.get("scale_in_trigger_r", 1.0),
        partial_profit_r=cfg.get("partial_profit_r", 2.0),
        learned_rules=rules_md,
        recent_reflections=refs_md,
        edge_scoreboard=edge_md,
        sector_cooldowns=cd_md,
        open_positions_json=_compact_open_json(open_after_sl),
        agent_watchlist_json="[]",
        candidates_json=_compact_candidates_json(
            candidates,
            watchlist_by_sym=wl_by_sym,
            cycle_date=eff_date,
            target_r=float(cfg.get("target_r", 2.5)),
            signals_map=signals_map,
            open_syms=open_syms,
        ),
    )


def export_agent_prompt(data_dir: str) -> str:
    """Return rendered Agent decision prompt for manual paste into Claude Code / external LLM."""
    conn = _get_conn(data_dir)
    ctx_date, market_state, signals_map, prices = _latest_market_context(conn)
    prompt = _build_decide_prompt(conn, market_state, prices, signals_map, cycle_date=ctx_date)
    conn.close()
    return prompt


def apply_agent_response(data_dir: str, response_text: str, run_date: str | None = None) -> str:
    """Parse external LLM / Claude Code JSON output and execute it on the virtual Agent Book."""
    import re
    cleaned = re.sub(r"^```(?:json)?\s*|\s*```$", "", (response_text or "").strip())
    m = re.search(r"\{.*\}", cleaned, re.S)
    try:
        plan = json.loads(m.group(0) if m else cleaned)
    except Exception as exc:
        return json.dumps({"ok": False, "error": f"Invalid JSON response: {exc}"})
    if not isinstance(plan, dict):
        return json.dumps({"ok": False, "error": "Expected JSON object with manage_open / buy_orders / watchlist_updates"})
    return run_agent_cycle(data_dir, run_date=run_date, override_plan=plan)


def run_agent_cycle(
    data_dir: str,
    run_date: str | None = None,
    gemini_api_key: str = "",
    override_plan: dict | None = None,
    starting_capital: float | None = None,
    max_stock_amount: float | None = None,
) -> str:
    """Execute one daily autonomous swing evaluation + closed-trade reflection loop."""
    conn = _get_conn(data_dir)
    if starting_capital is not None and float(starting_capital) > 0:
        trade_cnt = conn.execute("SELECT COUNT(*) FROM agent_trades").fetchone()[0]
        if int(trade_cnt or 0) == 0:
            cap_val = float(starting_capital)
            conn.execute(
                "UPDATE agent_account_state SET starting_capital=?, cash=?, peak_equity=? WHERE id=1",
                (cap_val, cap_val, cap_val),
            )
    ctx_date, market_state, signals_map, prices = _latest_market_context(conn)
    cycle_date = run_date or datetime.now().strftime("%Y-%m-%d") or ctx_date
    now_iso = datetime.now().isoformat(timespec="seconds")

    try:
        import yahoo_fetch
        missing = [
            r["symbol"] for r in conn.execute("SELECT symbol FROM agent_trades WHERE status='OPEN'").fetchall()
            if r["symbol"] not in prices
        ]
        if missing:
            live_q = yahoo_fetch.fetch_live_quotes(missing)
            for s, q in live_q.items():
                ltp = float(q.get("ltp") or q.get("close") or 0.0)
                if ltp > 0:
                    prices[s] = ltp
    except Exception:
        pass

    # Phase 1: Update open positions, enforce hard SL / Target hits, reflect on closures
    notifications_to_post: list[dict] = []

    def _emit_notif(sym: str, title: str, body: str, is_negative: bool = False) -> None:
        notifications_to_post.append({
            "kind": "AGENT_TRADE",
            "group": "negative" if is_negative else "agent",
            "category": "AGENT_TRADE",
            "symbol": sym,
            "title": title,
            "body": body,
            "tab": 2,
        })
        try:
            conn.execute(
                "INSERT INTO notifications (created_at, date_group, title, body, category, symbol, is_read) VALUES (?, ?, ?, ?, 'AGENT_TRADE', ?, 0)",
                (now_iso, cycle_date, title, body, sym),
            )
        except sqlite3.OperationalError:
            pass

    newly_closed: list[dict] = []
    reflections_created: list[dict] = []
    open_rows = [dict(r) for r in conn.execute("SELECT * FROM agent_trades WHERE status='OPEN'").fetchall()]
    for t in open_rows:
        sym = str(t["symbol"]).upper()
        ltp = float(prices.get(sym) or t["entry_price"] or 0.0)
        entry_p = float(t["entry_price"] or ltp)
        max_p = max(float(t.get("max_price") or entry_p), ltp)
        min_p = min(float(t.get("min_price") or entry_p), ltp)
        mfe_pct = round(((max_p - entry_p) / entry_p * 100.0), 2) if entry_p > 0 else 0.0
        mae_pct = round(((min_p - entry_p) / entry_p * 100.0), 2) if entry_p > 0 else 0.0
        try:
            d0 = datetime.strptime(str(t["entry_date"])[:10], "%Y-%m-%d")
            d1 = datetime.strptime(cycle_date[:10], "%Y-%m-%d")
            days = max(0, (d1 - d0).days)
        except Exception:
            days = int(t.get("holding_days") or 0)
        conn.execute(
            "UPDATE agent_trades SET max_price=?, min_price=?, mfe_pct=?, mae_pct=?, holding_days=?, last_updated=? WHERE id=?",
            (max_p, min_p, mfe_pct, mae_pct, days, now_iso, t["id"]),
        )
        t.update({"max_price": max_p, "min_price": min_p, "mfe_pct": mfe_pct, "mae_pct": mae_pct, "holding_days": days})

        cur_stop = float(t.get("current_stop") or 0.0)
        target_p = float(t.get("target_price") or 0.0)
        if ltp > 0 and cur_stop > 0 and ltp <= cur_stop:
            _, closed = _close_agent_trade(
                conn, t, ltp, cycle_date, "STOP_HIT",
                f"Firm SL triggered at ₹{ltp:.2f} (SL ₹{cur_stop:.2f})."
            )
            if closed:
                newly_closed.append(closed)
                pnl_val = float(closed.get("realized_pnl") or 0.0)
                _emit_notif(
                    sym,
                    f"🛑 Agent SL Exit: {sym}",
                    f"Closed at ₹{ltp:.2f} (SL ₹{cur_stop:.2f}) • P&L ₹{pnl_val:+,.0f} ({closed.get('r_multiple', 0):+.2f}R)",
                    is_negative=True,
                )
        elif ltp > 0 and target_p > 0 and ltp >= target_p:
            _, closed = _close_agent_trade(
                conn, t, ltp, cycle_date, "TARGET_HIT",
                f"Target profit ratio ₹{target_p:.2f} achieved at ₹{ltp:.2f}."
            )
            if closed:
                newly_closed.append(closed)
                pnl_val = float(closed.get("realized_pnl") or 0.0)
                _emit_notif(
                    sym,
                    f"🎯 Agent Target Hit: {sym}",
                    f"Closed at ₹{ltp:.2f} • P&L ₹{pnl_val:+,.0f} ({closed.get('r_multiple', 0):+.2f}R)",
                    is_negative=(pnl_val < 0),
                )

    for closed_t in newly_closed:
        ref = reflect_on_closed_trade(conn, closed_t, gemini_api_key=gemini_api_key)
        reflections_created.append(ref)

    # Phase 2: Load freshly tuned config + recent reflections -> Agent Decide
    cfg = get_active_config(conn)
    cfg_ver = int(cfg.get("version") or 1)
    state, equity, _ = _compute_equity(conn, prices)
    cash = float(state["cash"])
    same_day_rerun = (str(state.get("last_cycle_date") or "") == cycle_date) and (override_plan is None)
    open_after_sl = [dict(r) for r in conn.execute("SELECT * FROM agent_trades WHERE status='OPEN'").fetchall()]
    open_ctx = enrich_symbols_context(conn, [str(p["symbol"]).upper() for p in open_after_sl], reference_date=cycle_date)
    for p in open_after_sl:
        sym_u = str(p["symbol"]).upper()
        ep = float(p.get("entry_price") or 0.0)
        ltp = float(prices.get(sym_u) or ep)
        init_s = float(p.get("initial_stop") or ep * 0.95)
        risk = max(0.01, ep - init_s)
        qty_open = int(p.get("qty_open") or 0)
        p["ltp"] = round(ltp, 2)
        p["invested"] = round(ep * qty_open, 2)
        p["current_value"] = round(ltp * qty_open, 2)
        p["pnl_pct"] = round(((ltp - ep) / ep * 100.0), 2) if ep > 0 else 0.0
        p["current_r"] = round(((ltp - ep) / risk), 2)
        if sym_u in open_ctx:
            p.update(open_ctx[sym_u])

    watchlist_rows = [dict(r) for r in conn.execute("SELECT * FROM agent_watchlist WHERE status != 'DROPPED'").fetchall()]
    recent_refs = [dict(r) for r in conn.execute("SELECT * FROM agent_reflections ORDER BY id DESC LIMIT 5").fetchall()]
    evaluate_missed_watch_outcomes(conn, prices, cycle_date)
    open_syms_set = {str(p["symbol"]).upper() for p in open_after_sl}
    candidates = _filter_and_rank_candidates(
        signals_map, cfg, max_candidates=12, conn=conn, market_state=market_state, cycle_date=cycle_date, exclude_symbols=open_syms_set
    )

    ai_plan = override_plan
    decision_source = "CLAUDE_OVERRIDE" if override_plan is not None else "GEMINI_AI"
    if ai_plan is None:
        if not (gemini_api_key or "").strip():
            conn.commit()
            conn.close()
            return json.dumps({
                "ok": False,
                "error": "Gemini API key is not configured. Add your Gemini API key in Settings to run the Autonomous Agent.",
            })
        prompt = _build_decide_prompt(
            conn, market_state, prices, signals_map, cycle_date=cycle_date, max_stock_amount=max_stock_amount
        )
        sys_inst, usr_prompt = _split_prompt_for_api(prompt)
        ai_plan = call_gemini_json(gemini_api_key, usr_prompt, system_instruction=sys_inst)
        if not (isinstance(ai_plan, dict) and ("buy_orders" in ai_plan or "manage_open" in ai_plan)):
            from autonomous_agent.reflection_engine import get_last_gemini_error
            err_detail = get_last_gemini_error()
            conn.commit()
            conn.close()
            return json.dumps({
                "ok": False,
                "error": f"Gemini AI call failed: {err_detail}" if err_detail else "Gemini AI call failed or returned invalid JSON. Please check your API key/network and retry.",
            })

    plan = ai_plan
    if same_day_rerun:
        plan = dict(plan)
        plan["buy_orders"] = []
        prev_sum = str(state.get("last_cycle_summary") or "").strip()
        hhmm = now_iso[11:16] if len(now_iso) >= 16 else ""
        if prev_sum and "Same-day re-check" not in prev_sum:
            # Strip previous re-check suffix before appending latest timestamp
            base_sum = prev_sum.split(" • Re-checked ")[0].strip()
            plan["cycle_summary"] = f"{base_sum} • Re-checked {hhmm} ({len(open_after_sl)} open)"
        else:
            plan["cycle_summary"] = (
                f"Same-day re-check ({cycle_date} {hhmm}): re-evaluated {len(open_after_sl)} active positions; skipped duplicate buys."
            )

    # Apply manage_open decisions (HOLD / TRAIL_STOP / SCALE_IN / PARTIAL_PROFIT / TRIM / SELL)
    open_by_sym = {str(p["symbol"]).upper(): p for p in open_after_sl}
    state, equity, _ = _compute_equity(conn, prices)
    max_alloc_pct = min(10.0, float(cfg.get("max_alloc_pct", 10.0)))
    if max_stock_amount is not None and float(max_stock_amount) > 0 and equity > 0:
        max_alloc_pct = min(25.0, max(1.0, (float(max_stock_amount) / equity) * 100.0))
    for m in (plan.get("manage_open") or []):
        sym = str(m.get("symbol") or "").upper()
        trade = open_by_sym.get(sym)
        if not trade:
            continue
        act = str(m.get("action") or "HOLD").upper()
        ltp = float(prices.get(sym) or trade["entry_price"])
        next_step = str(m.get("next_step") or "")
        reasoning = str(m.get("reasoning") or "")
        if act == "SELL":
            _, closed = _close_agent_trade(conn, trade, ltp, cycle_date, "THESIS_BROKEN", reasoning or "Agent exited position.")
            if closed:
                reflections_created.append(reflect_on_closed_trade(conn, closed, gemini_api_key=gemini_api_key))
                pnl_val = float(closed.get("realized_pnl") or 0.0)
                _emit_notif(
                    sym,
                    f"🚪 Agent Exit: {sym}",
                    f"Sold at ₹{ltp:.2f} • P&L ₹{pnl_val:+,.0f} • {reasoning[:120]}",
                    is_negative=(pnl_val <= 0),
                )
        elif act in ("TRIM", "PARTIAL_PROFIT"):
            part_qty = max(1, int(trade["qty_open"]) // 3)
            _close_agent_trade(conn, trade, ltp, cycle_date, "PARTIAL_PROFIT", reasoning, sell_qty=part_qty)
            _emit_notif(
                sym,
                f"💰 Agent Partial Profit: {sym}",
                f"Booked {part_qty} sh @ ₹{ltp:.2f}; stop trailed toward breakeven.",
                is_negative=False,
            )
        elif act == "SCALE_IN" and int(trade.get("scaled_in") or 0) == 0:
            state_now, eq_now, _ = _compute_equity(conn, prices)
            avail_cash = float(state_now["cash"])
            cur_val = int(trade["qty_open"]) * ltp
            headroom = max(0.0, min(avail_cash, eq_now * (max_alloc_pct / 100.0) - cur_val))
            add_qty = min(max(1, int(trade["qty_initial"])), int(math.floor(headroom / max(0.01, ltp))))
            if add_qty > 0 and add_qty * ltp <= avail_cash:
                add_cost = round(add_qty * ltp, 2)
                total_qty = int(trade["qty_open"]) + add_qty
                new_avg = round(((int(trade["qty_open"]) * float(trade["entry_price"])) + add_cost) / total_qty, 2)
                new_sl = round(max(float(trade["current_stop"] or 0.0), float(m.get("new_stop") or trade["entry_price"])), 2)
                conn.execute("UPDATE agent_account_state SET cash = cash - ?, updated_at=? WHERE id=1", (add_cost, now_iso))
                conn.execute(
                    "UPDATE agent_trades SET qty_open=?, entry_price=?, current_stop=?, scaled_in=1, next_step=?, last_updated=? WHERE id=?",
                    (total_qty, new_avg, new_sl, next_step or f"Scaled +{add_qty} sh @ ₹{ltp:.1f}; SL ₹{new_sl:.1f}", now_iso, trade["id"]),
                )
                _emit_notif(
                    sym,
                    f"📈 Agent Scaled In: {sym}",
                    f"Added +{add_qty} sh @ ₹{ltp:.2f} (Total {total_qty} sh, SL ₹{new_sl:.1f}).",
                    is_negative=False,
                )
        elif act == "TRAIL_STOP" and m.get("new_stop"):
            ns = float(m["new_stop"])
            if ns > float(trade["current_stop"] or 0.0) and ns < ltp:
                conn.execute("UPDATE agent_trades SET current_stop=?, next_step=?, last_updated=? WHERE id=?",
                             (round(ns, 2), next_step, now_iso, trade["id"]))
        elif next_step:
            conn.execute("UPDATE agent_trades SET next_step=?, last_updated=? WHERE id=?",
                         (next_step, now_iso, trade["id"]))
        last_dec = conn.execute(
            "SELECT action, next_step FROM agent_decisions WHERE cycle_date=? AND symbol=? ORDER BY id DESC LIMIT 1",
            (cycle_date, sym),
        ).fetchone()
        if not (last_dec and last_dec["action"] == act and (last_dec["next_step"] or "") == next_step):
            conn.execute(
                """INSERT INTO agent_decisions (cycle_date, symbol, action, price, stop_price, target_price, qty, confidence, next_step, reasoning, config_version, decision_source, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, 80, ?, ?, ?, ?, ?)""",
                (cycle_date, sym, act, round(ltp, 2), float(m.get("new_stop") or trade["current_stop"]), float(m.get("target_price") or trade["target_price"] or 0),
                 int(trade["qty_open"]), next_step, reasoning, cfg_ver, decision_source, now_iso),
            )

    # Apply autonomous BUY decisions enforcing firm 5% SL, 1.5% capital risk & max allocation
    state, equity, _ = _compute_equity(conn, prices)
    cash = float(state["cash"])
    risk_pct = float(cfg.get("risk_per_trade_pct", 1.5))
    stop_pct_cap = float(cfg.get("stop_pct", 5.0))
    max_atr_cap = float(cfg.get("max_atr_pct", 4.5))
    max_ext_cap = float(cfg.get("max_extension_pct", 5.0))
    min_vol_cap = float(cfg.get("min_vol_ratio", 1.2))
    open_syms_now = {r["symbol"] for r in conn.execute("SELECT symbol FROM agent_trades WHERE status='OPEN'").fetchall()}
    buys_executed = []

    # Refresh live Yahoo quotes for buy_orders so entries always use today's traded price (never stale AI price)
    live_buy_quotes: dict[str, float] = {}
    buy_syms_req = sorted({
        str(b.get("symbol") or "").upper()
        for b in (plan.get("buy_orders") or [])
        if str(b.get("symbol") or "").upper() and str(b.get("symbol") or "").upper() not in open_syms_now
    })
    if buy_syms_req:
        try:
            import yahoo_fetch
            fetched_bq = yahoo_fetch.fetch_live_quotes(buy_syms_req)
            for s, q in (fetched_bq or {}).items():
                ltp_q = float((q or {}).get("ltp") or (q or {}).get("close") or 0.0)
                if ltp_q > 0:
                    live_buy_quotes[str(s).upper()] = ltp_q
                    prices[str(s).upper()] = ltp_q
        except Exception:
            pass

    for b in (plan.get("buy_orders") or []):
        if str(market_state).upper() == "WEAK":
            continue
        sym = str(b.get("symbol") or "").upper()
        if not sym or sym in open_syms_now:
            continue
        sym_ctx = signals_map.get(sym) or enrich_symbols_context(conn, [sym]).get(sym, {})
        if sym_ctx.get("critical_negative_news"):
            continue
        if b.get("confidence") is not None:
            try:
                if int(b["confidence"]) < 75:
                    continue
            except Exception:
                continue
        if sym in signals_map:
            ext_val = float(sym_ctx.get("ext_pct") if sym_ctx.get("ext_pct") is not None else 0.0)
            vol_val = float(sym_ctx.get("vol_ratio") or 0.0)
            atr_val = float(sym_ctx.get("atr_pct") or 0.0)
            if ext_val < 0.0 or ext_val > max_ext_cap:
                continue
            if vol_val < min_vol_cap or atr_val > max_atr_cap:
                continue
        if len(open_syms_now) >= int(cfg.get("max_positions", 10)):
            break
        # Prefer today's live quote -> latest scan price -> AI entry_price fallback
        entry_p = float(live_buy_quotes.get(sym) or prices.get(sym) or b.get("entry_price") or 0.0)
        if entry_p <= 0:
            continue
        # Re-verify live price against pivot when a live quote was fetched
        if sym in live_buy_quotes and sym in signals_map:
            piv_live = float(sym_ctx.get("pivot") or 0.0)
            if piv_live > 0:
                live_ext = (entry_p - piv_live) / piv_live * 100.0
                if live_ext < 0.0 or live_ext > max_ext_cap:
                    continue
        firm_floor = round(entry_p * (1.0 - stop_pct_cap / 100.0), 2)
        raw_stop = float(b.get("stop_price") or 0.0)
        stop_p = max(raw_stop, firm_floor) if (0 < raw_stop < entry_p) else firm_floor
        per_share_risk = max(0.01, entry_p - stop_p)
        risk_rupees = equity * (risk_pct / 100.0)
        qty_by_risk = int(math.floor(risk_rupees / per_share_risk))
        setup_info = signals_map.get(sym) or {}
        tranche_pct = float(setup_info.get("starter_alloc_pct") or min(5.0, max_alloc_pct))
        tranche_pct = min(max_alloc_pct, max(3.5, tranche_pct))
        max_alloc_rupees = min(cash, equity * (tranche_pct / 100.0))
        qty_by_alloc = int(math.floor(max_alloc_rupees / entry_p))
        qty = min(qty_by_risk, qty_by_alloc)
        if qty <= 0:
            continue
        cost = round(qty * entry_p, 2)
        if cost > cash:
            continue
        target_p = float(b.get("target_price") or round(entry_p + per_share_risk * float(cfg.get("target_r", 2.5)), 2))
        next_step = str(b.get("next_step") or f"Starter {tranche_pct:.0f}% • SL ₹{stop_p:.1f}; scale @ +{cfg.get('scale_in_trigger_r', 1.0):.1f}R toward 10%")
        reasoning = str(b.get("reasoning") or "Autonomous high-conviction entry.")

        conn.execute("UPDATE agent_account_state SET cash = cash - ?, updated_at = ? WHERE id=1", (cost, now_iso))
        cash = round(cash - cost, 2)
        conn.execute(
            """INSERT INTO agent_trades
               (symbol, status, entry_date, entry_price, qty_initial, qty_open, initial_stop, current_stop,
                target_price, pivot, market_state, config_version, entry_reasoning, next_step, setup_json,
                max_price, min_price, mfe_pct, mae_pct, holding_days, scaled_in, partials_taken, setup_bucket, starter_tranche_pct, decision_source, last_updated)
               VALUES (?, 'OPEN', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0.0, 0.0, 0, 0, 0, ?, ?, ?, ?)""",
            (sym, cycle_date, round(entry_p, 2), qty, qty, round(stop_p, 2), round(stop_p, 2), round(target_p, 2),
             float(setup_info.get("pivot") or entry_p), market_state, cfg_ver, reasoning, next_step,
             json.dumps(setup_info, default=str), round(entry_p, 2), round(entry_p, 2),
             str(setup_info.get("setup_bucket") or ""), tranche_pct, decision_source, now_iso),
        )
        conn.execute("DELETE FROM agent_watchlist WHERE symbol=?", (sym,))
        conn.execute(
            """INSERT INTO agent_decisions (cycle_date, symbol, action, price, stop_price, target_price, qty, confidence, next_step, reasoning, config_version, decision_source, created_at)
               VALUES (?, ?, 'BUY', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            (cycle_date, sym, round(entry_p, 2), round(stop_p, 2), round(target_p, 2), qty, int(b.get("confidence") or 75),
             next_step, reasoning, cfg_ver, decision_source, now_iso),
        )
        open_syms_now.add(sym)
        buys_executed.append({"symbol": sym, "qty": qty, "entry": round(entry_p, 2), "stop": round(stop_p, 2)})
        _emit_notif(
            sym,
            f"🤖 Agent Bought: {sym}",
            f"{qty} sh @ ₹{entry_p:.2f} (Invested ₹{cost:,.0f}) • SL ₹{stop_p:.2f} • Target ₹{target_p:.2f}",
            is_negative=False,
        )

    # Update isolated Agent Watchlist
    for w in (plan.get("watchlist_updates") or []):
        sym = str(w.get("symbol") or "").upper()
        if not sym or sym in open_syms_now:
            continue
        w_act = str(w.get("action") or "WATCHING").upper()
        if w_act == "DROP":
            conn.execute("UPDATE agent_watchlist SET status='DROPPED', reasoning=?, updated_at=? WHERE symbol=?",
                         (str(w.get("reasoning") or ""), now_iso, sym))
            continue
        setup_info = signals_map.get(sym) or {}
        conn.execute(
            """INSERT INTO agent_watchlist
               (symbol, status, trigger_price, planned_stop, planned_target, confidence, next_step, reasoning, setup_json, added_date, updated_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT(symbol) DO UPDATE SET
                 status=excluded.status, trigger_price=excluded.trigger_price, planned_stop=excluded.planned_stop,
                 planned_target=excluded.planned_target, confidence=excluded.confidence, next_step=excluded.next_step,
                 reasoning=excluded.reasoning, setup_json=excluded.setup_json, updated_at=excluded.updated_at""",
            (sym, w_act, float(w.get("trigger_price") or setup_info.get("pivot") or 0),
             float(w.get("planned_stop") or setup_info.get("stop") or 0),
             float(w.get("planned_target") or 0), int(w.get("confidence") or 65),
             str(w.get("next_step") or ""), str(w.get("reasoning") or ""),
             json.dumps(setup_info, default=str), cycle_date, now_iso),
        )

    state, final_equity, _ = _compute_equity(conn, prices)
    peak = max(float(state.get("peak_equity") or STARTING_CAPITAL), final_equity)
    dd = round(((final_equity - peak) / peak * 100.0), 2) if peak > 0 else 0.0
    max_dd = min(float(state.get("max_drawdown_pct") or 0.0), dd)
    src_tag = (
        "[Gemini AI]" if decision_source == "GEMINI_AI"
        else ("[Claude Override]" if decision_source == "CLAUDE_OVERRIDE" else "[Local Heuristic]")
    )
    raw_summary = str(plan.get("cycle_summary") or f"Cycle {cycle_date} complete.")
    cycle_summary = raw_summary if raw_summary.startswith("[") else f"{src_tag} {raw_summary}"
    if override_plan is not None and str(state.get("last_cycle_date") or "") == cycle_date:
        prev_sum = str(state.get("last_cycle_summary") or "").strip()
        hhmm = now_iso[11:16] if len(now_iso) >= 16 else ""
        if prev_sum and prev_sum != cycle_summary:
            cycle_summary = f"{prev_sum} | {src_tag} ({hhmm}): {raw_summary}"
    conn.execute(
        "UPDATE agent_account_state SET peak_equity=?, max_drawdown_pct=?, last_cycle_date=?, last_cycle_summary=?, updated_at=? WHERE id=1",
        (peak, max_dd, cycle_date, cycle_summary, now_iso),
    )
    conn.commit()
    conn.close()
    return json.dumps({
        "ok": True,
        "cycle_date": cycle_date,
        "decision_source": decision_source,
        "summary": cycle_summary,
        "buys": buys_executed,
        "closed": len(newly_closed),
        "reflections": reflections_created,
        "notifications_to_post": notifications_to_post,
        "config_version": cfg_ver,
    })


def reset_agent_book(data_dir: str) -> str:
    """Reset the isolated Agent Book back to baseline config & ₹10,00,000 virtual cash."""
    conn = _get_conn(data_dir)
    now_iso = datetime.now().isoformat(timespec="seconds")
    conn.execute("DELETE FROM agent_trades")
    conn.execute("DELETE FROM agent_watchlist")
    conn.execute("DELETE FROM agent_decisions")
    conn.execute("DELETE FROM agent_reflections")
    conn.execute("DELETE FROM agent_edge_buckets")
    conn.execute("DELETE FROM agent_sector_cooldowns")
    conn.execute(
        """UPDATE agent_account_state
           SET cash=?, realized_pnl=0.0, peak_equity=?, max_drawdown_pct=0.0,
               last_cycle_date='', last_cycle_summary='Reset to ₹10,00,000 baseline.', updated_at=?
           WHERE id=1""",
        (STARTING_CAPITAL, STARTING_CAPITAL, now_iso),
    )
    cfg = reset_to_baseline(conn)
    conn.close()
    return json.dumps({"ok": True, "config_version": cfg.get("version", 1)})


def get_agent_book_status(conn: sqlite3.Connection, prices: dict[str, float]) -> dict:
    """Return full isolated Agent Book payload for Android & Mac Webview UI."""
    ensure_agent_schema(conn)
    state, equity, unrealized_pnl = _compute_equity(conn, prices)
    cash = float(state["cash"])
    start_cap = float(state.get("starting_capital") or STARTING_CAPITAL)
    total_pnl = round(equity - start_cap, 2)
    total_pnl_pct = round((total_pnl / start_cap * 100.0), 2) if start_cap > 0 else 0.0
    deployed = round(equity - cash, 2)
    deployed_pct = round((deployed / equity * 100.0), 1) if equity > 0 else 0.0

    open_rows = [dict(r) for r in conn.execute("SELECT * FROM agent_trades WHERE status='OPEN' ORDER BY entry_date DESC, id DESC").fetchall()]
    for t in open_rows:
        sym = str(t["symbol"]).upper()
        ltp = float(prices.get(sym) or t["entry_price"] or 0.0)
        ep = float(t["entry_price"] or ltp)
        qty = int(t["qty_open"] or 0)
        init_s = float(t["initial_stop"] or ep * 0.95)
        risk = max(0.01, ep - init_s)
        t["ltp"] = round(ltp, 2)
        t["invested"] = round(ep * qty, 2)
        t["current_value"] = round(ltp * qty, 2)
        t["unrealized_pnl"] = round((ltp - ep) * qty, 2)
        t["pnl_pct"] = round(((ltp - ep) / ep * 100.0), 2) if ep > 0 else 0.0
        t["current_r"] = round(((ltp - ep) / risk), 2)

    closed_rows = [dict(r) for r in conn.execute("SELECT * FROM agent_trades WHERE status='CLOSED' ORDER BY exit_date DESC, id DESC LIMIT 30").fetchall()]
    wins = sum(1 for r in closed_rows if float(r.get("realized_pnl") or 0.0) > 0)
    win_rate = round((wins / len(closed_rows) * 100.0), 1) if closed_rows else 0.0
    avg_r = round(sum(float(r.get("r_multiple") or 0.0) for r in closed_rows) / len(closed_rows), 2) if closed_rows else 0.0

    watchlist_rows = [dict(r) for r in conn.execute("SELECT * FROM agent_watchlist WHERE status != 'DROPPED' ORDER BY confidence DESC, updated_at DESC").fetchall()]
    for w in watchlist_rows:
        sym = str(w["symbol"]).upper()
        w["ltp"] = round(float(prices.get(sym) or w.get("trigger_price") or 0.0), 2)

    reflections = [dict(r) for r in conn.execute("SELECT * FROM agent_reflections ORDER BY id DESC LIMIT 20").fetchall()]
    avg_reward = round(
        sum(float(r.get("reward_score") or 0.0) for r in closed_rows) / len(closed_rows), 2
    ) if closed_rows else 0.0
    edge_buckets = [dict(r) for r in conn.execute("SELECT * FROM agent_edge_buckets ORDER BY avg_reward DESC, trades_count DESC LIMIT 12").fetchall()]
    today_iso = datetime.now().strftime("%Y-%m-%d")
    sector_cooldowns = [dict(r) for r in conn.execute("SELECT * FROM agent_sector_cooldowns WHERE cooldown_until >= ? ORDER BY cooldown_until DESC", (today_iso,)).fetchall()]
    decisions = [dict(r) for r in conn.execute("SELECT * FROM agent_decisions ORDER BY id DESC LIMIT 30").fetchall()]
    agent_syms = sorted({str(t["symbol"]).upper() for t in open_rows} | {str(w["symbol"]).upper() for w in watchlist_rows})
    agent_ctx = enrich_symbols_context(conn, agent_syms, reference_date=today_iso) if agent_syms else {}
    critical_news_alerts: list[dict] = []
    for sym_u, ctx in agent_ctx.items():
        if ctx.get("critical_negative_news") or (ctx.get("news_alerts") or []):
            for n in (ctx.get("news_alerts") or [])[:2]:
                critical_news_alerts.append({
                    "symbol": sym_u,
                    "title": n.get("title", ""),
                    "sentiment": n.get("sentiment", "NEUTRAL"),
                    "is_critical": bool(ctx.get("critical_negative_news")),
                    "scope": "OPEN" if any(str(t["symbol"]).upper() == sym_u for t in open_rows) else "WATCH",
                })
    last_c_date = str(state.get("last_cycle_date") or "")
    action_items = [
        d for d in decisions
        if (not last_c_date or str(d.get("cycle_date") or "") == last_c_date)
        and str(d.get("action") or "").upper() in ("BUY", "SCALE_IN", "PARTIAL_PROFIT", "TRIM", "TRAIL_STOP", "SELL")
    ][:8]
    cfg = get_active_config(conn)
    cfg_hist = [dict(r) for r in conn.execute(
        "SELECT version, stop_pct, max_atr_pct, min_vcp, min_rs, max_extension_pct, target_r, scale_in_trigger_r, partial_profit_r, update_reason, created_at FROM agent_config ORDER BY version DESC LIMIT 10"
    ).fetchall()]

    pending_lessons = []
    try:
        pending_lessons = [
            dict(r) for r in conn.execute(
                "SELECT id, created_at, symbol, attribution_tag, lesson FROM agent_pending_lessons WHERE status='PENDING' ORDER BY id DESC LIMIT 15"
            ).fetchall()
        ]
    except sqlite3.OperationalError:
        pass
    return {
        "summary": {
            "starting_capital": start_cap,
            "equity": equity,
            "cash": round(cash, 2),
            "deployed": deployed,
            "deployed_pct": deployed_pct,
            "total_pnl": total_pnl,
            "total_pnl_pct": total_pnl_pct,
            "realized_pnl": round(float(state.get("realized_pnl") or 0.0), 2),
            "unrealized_pnl": unrealized_pnl,
            "max_drawdown_pct": round(float(state.get("max_drawdown_pct") or 0.0), 2),
            "open_count": len(open_rows),
            "closed_count": len(closed_rows),
            "win_rate": win_rate,
            "avg_r": avg_r,
            "avg_reward": avg_reward,
            "last_cycle_date": state.get("last_cycle_date") or "",
            "last_cycle_summary": state.get("last_cycle_summary") or "",
        },
        "config": cfg,
        "config_history": cfg_hist,
        "open_positions": open_rows,
        "watchlist": watchlist_rows,
        "closed_trades": closed_rows,
        "reflections": reflections,
        "edge_buckets": edge_buckets,
        "sector_cooldowns": sector_cooldowns,
        "recent_decisions": decisions,
        "critical_news_alerts": critical_news_alerts,
        "action_items": action_items,
        "pending_lessons": pending_lessons,
    }


def review_pending_lesson(data_dir: str, lesson_id: int, approve: bool) -> dict:
    """Approve (merge into active learned_rules capped at 8) or reject a pending lesson."""
    conn = _get_conn(data_dir)
    row = conn.execute("SELECT * FROM agent_pending_lessons WHERE id=?", (int(lesson_id),)).fetchone()
    if not row:
        conn.close()
        return {"ok": False, "error": "Lesson not found"}
    if approve:
        cfg = get_active_config(conn)
        rules = list(cfg.get("learned_rules") or [])
        lesson_txt = str(row["lesson"]).strip()
        if lesson_txt and lesson_txt not in rules:
            rules.insert(0, lesson_txt)
        conn.execute(
            "UPDATE agent_config SET learned_rules_json=? WHERE version=?",
            (json.dumps(rules[:8]), int(cfg.get("version") or 1)),
        )
        conn.execute("UPDATE agent_pending_lessons SET status='APPROVED' WHERE id=?", (int(lesson_id),))
    else:
        conn.execute("UPDATE agent_pending_lessons SET status='REJECTED' WHERE id=?", (int(lesson_id),))
    conn.commit()
    conn.close()
    return {"ok": True}
