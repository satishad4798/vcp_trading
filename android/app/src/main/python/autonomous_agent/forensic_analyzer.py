"""Post-Trade [Buy -> Close] Forensic Attribution Engine for Autonomous Agent."""
from __future__ import annotations

import json
import sqlite3
from datetime import datetime
from typing import Any

from .sector_map import macro_headline_matches_sector, resolve_symbol_sector


def _window_stats(df, start_date: str, end_date: str) -> tuple[float | None, int]:
    """Return (period_return_pct, distribution_days) across [start_date .. end_date]."""
    if df is None or len(df) < 2:
        return None, 0
    try:
        s_dt = datetime.strptime(str(start_date)[:10], "%Y-%m-%d")
        e_dt = datetime.strptime(str(end_date)[:10], "%Y-%m-%d")
        sub = df[(df.index >= s_dt) & (df.index <= e_dt)]
        if len(sub) < 2:
            sub = df.tail(min(len(df), 5))
        c0 = float(sub["Close"].iloc[0])
        c1 = float(sub["Close"].iloc[-1])
        ret_pct = round(((c1 - c0) / c0 * 100.0), 2) if c0 > 0 else None

        avg_vol = float(df["Volume"].tail(20).mean() or 0.0) if "Volume" in df else 0.0
        dist_days = 0
        if avg_vol > 0 and "Open" in sub and "Close" in sub and "Volume" in sub:
            for _, row in sub.iterrows():
                if float(row["Close"]) < float(row["Open"]) and float(row["Volume"]) >= 1.5 * avg_vol:
                    dist_days += 1
        return ret_pct, dist_days
    except Exception:
        return None, 0


def _collect_window_news(
    conn: sqlite3.Connection,
    symbol: str,
    sector: str,
    entry_date: str,
    exit_date: str,
) -> tuple[list[dict], list[dict], list[dict]]:
    """Collect verified stock news, earnings surprises, and matching MACRO policy news during hold."""
    stock_shocks: list[dict] = []
    earnings_shocks: list[dict] = []
    macro_hits: list[dict] = []

    sym_u = (symbol or "").upper()
    e0 = str(entry_date or "")[:10]
    e1 = str(exit_date or "")[:10]

    # Query seen_news for symbol + MACRO in hold window
    try:
        rows = conn.execute(
            """SELECT symbol, title, pub_date, first_seen, sentiment, is_critical
               FROM seen_news
               WHERE UPPER(symbol) IN (?, ?, 'MACRO') AND COALESCE(dismissed, 0) = 0
               ORDER BY COALESCE(first_seen, pub_date, '') DESC LIMIT 50""",
            (sym_u, f"{sym_u}.NS"),
        ).fetchall()
    except sqlite3.OperationalError:
        rows = []

    earnings_kws = ("q1", "q2", "q3", "q4", "quarter", "result", "earnings", "pat ", "profit falls", "profit drops", "margin miss", "guidance")

    for r in rows:
        rsym = str(r["symbol"] or "").upper()
        title = str(r["title"] or "")
        sent = str(r["sentiment"] or "").upper()
        is_crit = bool(r["is_critical"])
        d_raw = str(r["first_seen"] or r["pub_date"] or "")[:10]
        if d_raw and e0 and d_raw < e0:
            continue
        if d_raw and e1 and d_raw > e1:
            continue

        if rsym == "MACRO":
            if sent == "NEGATIVE" or is_crit or macro_headline_matches_sector(title, sector):
                if macro_headline_matches_sector(title, sector):
                    macro_hits.append({"title": title, "date": d_raw, "sentiment": sent})
        else:
            low = title.lower()
            is_earn = any(ek in low for ek in earnings_kws)
            if is_earn and (sent == "NEGATIVE" or is_crit):
                earnings_shocks.append({"title": title, "date": d_raw})
            elif is_crit and sent == "NEGATIVE":
                stock_shocks.append({"title": title, "date": d_raw})

    return stock_shocks[:5], earnings_shocks[:3], macro_hits[:4]


def analyze_closed_trade(
    conn: sqlite3.Connection,
    trade: dict,
    setup: dict | None = None,
) -> dict[str, Any]:
    """Perform 3-layer [Buy -> Close] forensic attribution & compute Reward Score (-10..+10)."""
    setup = setup or {}
    sym = str(trade.get("symbol") or "").upper()
    entry_date = str(trade.get("entry_date") or "")[:10]
    exit_date = str(trade.get("exit_date") or "")[:10] or datetime.now().strftime("%Y-%m-%d")
    entry_p = float(trade.get("entry_price") or 0.0)
    init_s = float(trade.get("initial_stop") or entry_p * 0.95)
    stop_pct = round(((entry_p - init_s) / entry_p * 100.0), 2) if entry_p > 0 and init_s > 0 else 5.0
    r_mult = float(trade.get("r_multiple") or 0.0)
    mfe_pct = float(trade.get("mfe_pct") or 0.0)
    mae_pct = float(trade.get("mae_pct") or 0.0)
    mfe_r = round(mfe_pct / max(1.0, stop_pct), 2)
    giveback_r = round(max(0.0, mfe_r - r_mult), 2)
    days = int(trade.get("holding_days") or 0)
    exit_reason = str(trade.get("exit_reason") or "").upper()

    sector, sector_idx = resolve_symbol_sector(conn, sym)

    stock_ret, sector_ret, nifty_ret, dist_days = None, None, None, 0
    try:
        import yahoo_fetch
        _, s_df = yahoo_fetch.fetch_symbol_chart(sym, period="3mo")
        _, n_df = yahoo_fetch.fetch_symbol_chart("^NSEI", period="3mo")
        stock_ret, dist_days = _window_stats(s_df, entry_date, exit_date)
        nifty_ret, _ = _window_stats(n_df, entry_date, exit_date)
        if sector_idx and sector_idx != "^NSEI":
            _, sec_df = yahoo_fetch.fetch_symbol_chart(sector_idx, period="3mo")
            sector_ret, _ = _window_stats(sec_df, entry_date, exit_date)
        else:
            sector_ret = nifty_ret
    except Exception:
        pass

    # Check if market regime flipped WEAK during hold in runs table
    regime_flipped_weak = False
    try:
        weak_hit = conn.execute(
            "SELECT 1 FROM runs WHERE run_date > ? AND run_date <= ? AND UPPER(market_state)='WEAK' LIMIT 1",
            (entry_date, exit_date),
        ).fetchone()
        regime_flipped_weak = bool(weak_hit)
    except sqlite3.OperationalError:
        pass

    stock_shocks, earnings_shocks, macro_hits = _collect_window_news(conn, sym, sector, entry_date, exit_date)

    # Root Cause Attribution Classification
    if r_mult >= 0.8:
        attribution_tag = "ALPHA_WINNER"
    elif mfe_r >= 1.5 and r_mult < 0.8:
        attribution_tag = "EARLY_EXIT_GIVEBACK"
    elif r_mult < 0:
        sector_dropped = (sector_ret is not None and sector_ret <= -2.0) or (
            bool(macro_hits) and (sector_ret is None or sector_ret <= -1.0)
        )
        nifty_dropped = (nifty_ret is not None and nifty_ret <= -2.0) or regime_flipped_weak
        if earnings_shocks or stock_shocks:
            attribution_tag = "EARNINGS_NEWS_SHOCK"
        elif sector_dropped and not (nifty_ret is not None and nifty_ret <= -2.5):
            attribution_tag = "SECTOR_POLICY_SHOCK"
        elif nifty_dropped:
            attribution_tag = "MARKET_REGIME_DRAG"
        else:
            attribution_tag = "WEAK_SETUP_FAILURE"
    else:
        attribution_tag = "NEUTRAL_SCRATCH"

    # Multi-component Reward Score (-10.0 to +10.0)
    outcome_pts = max(-6.0, min(6.0, r_mult * 2.5))
    if r_mult > 0:
        capture_pts = min(2.5, (r_mult / max(1.0, mfe_r)) * 2.5)
    elif giveback_r >= 1.5:
        capture_pts = -1.5
    elif r_mult >= -1.1:
        capture_pts = 0.5  # Honored stop cleanly without catastrophic gap slippage
    else:
        capture_pts = -1.5

    ext_pct = float(setup.get("ext_pct") or 0.0)
    atr_pct = float(setup.get("atr_pct") or 3.0)
    if ext_pct <= 2.5 and atr_pct <= 4.0 and r_mult >= 0:
        discipline_pts = 1.5
    elif ext_pct > 3.5:
        discipline_pts = -1.5
    else:
        discipline_pts = 0.0

    raw_score = outcome_pts + capture_pts + discipline_pts
    if raw_score < 0:
        if attribution_tag == "MARKET_REGIME_DRAG":
            raw_score *= 0.35
        elif attribution_tag == "SECTOR_POLICY_SHOCK":
            raw_score *= 0.45
        elif attribution_tag == "EARNINGS_NEWS_SHOCK":
            raw_score *= 0.55
        elif attribution_tag == "EARLY_EXIT_GIVEBACK":
            raw_score = max(-4.5, min(-1.5, raw_score * 0.6))
    reward_score = round(max(-10.0, min(10.0, raw_score)), 2)

    parts = [f"{attribution_tag} (Reward {reward_score:+.1f}/10, {r_mult:+.2f}R in {days}d)"]
    if nifty_ret is not None or sector_ret is not None:
        sec_str = f"{sector} {sector_ret:+.1f}%" if sector_ret is not None else sector
        nif_str = f"Nifty {nifty_ret:+.1f}%" if nifty_ret is not None else "Nifty -"
        parts.append(f"Benchmarks: {sec_str} | {nif_str}")
    if earnings_shocks:
        parts.append(f"News/Earnings: {earnings_shocks[0]['title'][:80]}")
    elif stock_shocks:
        parts.append(f"Stock Shock: {stock_shocks[0]['title'][:80]}")
    elif macro_hits:
        parts.append(f"Macro/Policy: {macro_hits[0]['title'][:80]}")
    if giveback_r >= 1.5:
        parts.append(f"Giveback {giveback_r:.1f}R from MFE +{mfe_pct:.1f}%")

    return {
        "symbol": sym,
        "sector": sector,
        "sector_index": sector_idx,
        "attribution_tag": attribution_tag,
        "reward_score": reward_score,
        "outcome_pts": round(outcome_pts, 2),
        "capture_pts": round(capture_pts, 2),
        "discipline_pts": round(discipline_pts, 2),
        "mfe_r": mfe_r,
        "giveback_r": giveback_r,
        "stock_ret_pct": stock_ret,
        "sector_ret_pct": sector_ret,
        "nifty_ret_pct": nifty_ret,
        "distribution_days": dist_days,
        "regime_flipped_weak": regime_flipped_weak,
        "earnings_shocks": earnings_shocks,
        "stock_shocks": stock_shocks,
        "macro_hits": macro_hits,
        "exit_reason": exit_reason,
        "forensic_summary": " • ".join(parts),
    }
