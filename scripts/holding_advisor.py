"""Action advice (SELL / TRIM / HOLD) on your REAL holdings, using the same book rules as the paper account.

Sources (first found wins):
  1. data/broker/portfolio_latest.json - from scripts/broker_sync.py (live Kite holdings + positions + GTT stops)
  2. data/holdings.csv                 - manual / Zerodha Console export: symbol,entry_price,qty[,entry_date,stop]
     (Console "Holdings" CSV with columns like Instrument, Qty., Avg. cost is also understood)

    python scripts/holding_advisor.py      # print advice
Used by paper_report.py for the dashboard's "My Zerodha portfolio" section.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np
import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parent))
import paper_db as db  # noqa: E402
import vcp_analyzer as va  # noqa: E402

ROOT = db.ROOT
SNAP = ROOT / "data" / "broker" / "portfolio_latest.json"
CSV = ROOT / "data" / "holdings.csv"


def _f(x, nd=2):
    return "-" if x is None or (isinstance(x, float) and np.isnan(x)) else f"{x:,.{nd}f}"


def load_portfolio() -> tuple[list[dict], dict]:
    """-> (rows, meta). rows: symbol, qty, avg, ltp, gtt_stop, kind (holding/position)."""
    if SNAP.exists():
        s = json.loads(SNAP.read_text())
        if not s.get("error"):
            stops = {}
            for g in s.get("gtts") or []:
                if (g.get("action") or "").upper() == "SELL" and (g.get("status") or "active").lower() == "active":
                    trig = g.get("trigger_price")
                    if trig:  # for OCO the first trigger is the stop leg
                        stops[g["ticker"]] = min(stops.get(g["ticker"], trig), trig)
            rows = {}
            for kind in ("holdings", "positions"):
                for h in s.get(kind) or []:
                    t = h["ticker"]
                    r = rows.setdefault(t, {"symbol": t, "qty": 0, "avg": h["average_price"], "ltp": h["current_price"],
                                            "gtt_stop": stops.get(t), "kind": kind[:-1]})
                    if kind == "positions" and r["kind"] == "holding":  # T1/intraday adds on top of a holding
                        tot = r["qty"] + h["quantity"]
                        r["avg"] = (r["avg"] * r["qty"] + h["average_price"] * h["quantity"]) / tot if tot else r["avg"]
                        r["kind"] = "holding+position"
                    r["qty"] += int(h["quantity"])
            return [r for r in rows.values() if r["qty"] > 0], {"source": "Zerodha (via trading bridge)",
                                                                "as_of": s["fetched_at"], "balance": s.get("balance")}
        meta_err = s["error"]
    else:
        meta_err = None
    if CSV.exists():
        df = pd.read_csv(CSV, comment="#")
        cols = {c.lower().strip(): c for c in df.columns}
        sym = cols.get("symbol") or cols.get("instrument") or cols.get("tradingsymbol")
        avg = cols.get("entry_price") or cols.get("avg. cost") or cols.get("average_price") or cols.get("avg cost")
        qty = cols.get("qty") or cols.get("qty.") or cols.get("quantity")
        stop = cols.get("stop")
        if sym and avg and qty:
            rows = [{"symbol": str(r[sym]).strip().replace("-BE", ""), "qty": int(r[qty]), "avg": float(r[avg]),
                     "ltp": None, "gtt_stop": float(r[stop]) if stop and not pd.isna(r[stop]) else None,
                     "kind": "holding", "entry_date": r.get(cols.get("entry_date", ""), None)}
                    for _, r in df.iterrows() if int(r[qty]) > 0]
            return rows, {"source": f"{CSV.name} (manual)", "as_of": None, "note": meta_err}
    return [], {"source": None, "note": meta_err or "no portfolio data yet"}


def advise(r: dict, df: pd.DataFrame, sig: dict | None, cfg: dict) -> dict:
    ex = cfg["exits"]
    c = df["Close"]
    px = float(r["ltp"] or c.iloc[-1])
    avg = r["avg"]
    gain = px / avg - 1
    sma50, sma200 = c.rolling(50).mean(), c.rolling(200).mean()
    ema21 = float(c.ewm(span=21).mean().iloc[-1])
    s200_rising = sma200.iloc[-1] > sma200.iloc[-22]
    run15 = float(c.iloc[-1] / c.iloc[-16] - 1) if len(c) > 16 else 0.0
    ext50 = px / sma50.iloc[-1] - 1
    tt, failed = va.trend_template(df, (sig or {}).get("rs") or 70)

    # rule-based stop for this holding
    base_stop = avg * (1 - va.MAX_STOP_PCT)
    sug_stop, stop_why = base_stop, f"8% below your average {_f(avg)}"
    if gain >= ex["breakeven_at"]:
        sug_stop, stop_why = avg, "breakeven (you are up 10%+)"
    if gain >= ex["partial_at"]:
        sug_stop, stop_why = max(avg, ema21), "21-day EMA trail (you are up 20%+)"
    your = r.get("gtt_stop")

    why, watch, cau = [], [], []
    action = "HOLD"
    if your and px <= your:
        action = "SELL"
        why.append(f"Price {_f(px)} is at/below your own stop {_f(your)} - honour it, no exceptions.")
    elif px <= sug_stop and gain < 0:
        action = "SELL"
        why.append(f"Down {gain*100:.1f}% - beyond the 7-8% max loss rule. Cut it; small losses keep you in the game.")
    elif px < sma50.iloc[-1] and c.iloc[-2] < sma50.iloc[-2] and gain < ex["partial_at"]:
        action = "SELL"
        why.append("Two closes below the 50-day average - the uptrend is broken (O'Neil/Minervini sell rule).")
    elif px < sma200.iloc[-1] and not s200_rising:
        action = "SELL"
        why.append("Below a falling 200-day average - Stage 4 decline. Don't hold losers hoping for recovery.")
    elif gain >= ex["partial_at"] and px < ema21:
        action = "SELL"
        why.append(f"Up {gain*100:.0f}% but closed below the 21-day EMA ({_f(ema21)}) - trailing stop says lock in profit.")
    elif run15 >= ex["climax_gain_15d"] or ext50 >= 0.25:
        action = "TRIM"
        why.append(f"Climax signs: +{run15*100:.0f}% in 3 weeks / {ext50*100:.0f}% above the 50-day average. "
                   "Sell 1/3-1/2 into strength.")
    elif gain >= ex["partial_at"]:
        action = "TRIM"
        why.append(f"Up {gain*100:.0f}% - book 1/3 (if not already) and let the rest run on a trailing stop.")
    else:
        why.append(f"{gain*100:+.1f}% on your average {_f(avg)}; no sell rule triggered.")
        if tt >= 7:
            why.append(f"Still a Stage-2 uptrend (trend template {tt}/8).")
        else:
            cau.append(f"Trend template only {tt}/8 ({', '.join(failed[:3])}) - not a leader; weak holdings should be "
                       "the first to go.")
        if px < ema21:
            cau.append(f"Below the 21-day EMA ({_f(ema21)}) - short-term weakness, watch closely.")

    # stop-loss hygiene
    if action in ("HOLD", "TRIM"):
        if not your:
            watch.append(f"No stop-loss GTT found in Kite - place a GTT sell at {_f(sug_stop)} ({stop_why}).")
        elif your < sug_stop * 0.995:
            watch.append(f"Raise your GTT stop from {_f(your)} to {_f(sug_stop)} ({stop_why}).")
        else:
            watch.append(f"Your stop {_f(your)} is fine (rule stop {_f(sug_stop)}, {stop_why}).")
        if gain < ex["breakeven_at"]:
            watch.append(f"At +10% ({_f(avg * 1.10)}) move the stop to breakeven {_f(avg)}.")
        if gain < ex["partial_at"]:
            watch.append(f"At +20% ({_f(avg * 1.20)}) sell 1/3, trail the rest on the 21-day EMA.")
        watch.append(f"Sell on 2 closes below the 50-day average (now {_f(sma50.iloc[-1])}).")
    if sig:
        st = (sig.get("action") or "").replace("-", " ").lower()
        why.append(f"Today's VCP scan rates it '{st}'" + (f" ({sig.get('note')})" if sig.get("note") else "") + ".")
    risk_now = max(0.0, (px - (your or sug_stop)) * r["qty"])
    return {
        "action": action, "symbol": r["symbol"],
        "order": (f"{'Sell all' if action == 'SELL' else 'Sell ~1/3 of' if action == 'TRIM' else 'Hold'} {r['qty']} "
                  f"(avg {_f(avg)}, now ~{_f(px)}, {gain*100:+.1f}%, P&L ₹{(px - avg) * r['qty']:,.0f})"),
        "why": why, "cautions": cau, "watch": watch,
        "tag": "MINE", "tag_txt": f"Your Zerodha {r['kind']} · open risk to stop ₹{risk_now:,.0f}",
        "qty": r["qty"], "avg": avg, "ltp": px, "gain_pct": gain * 100, "your_stop": your, "rule_stop": sug_stop,
    }


def advise_all(conn=None) -> tuple[list[dict], dict]:
    rows, meta = load_portfolio()
    if not rows:
        return [], meta
    cfg = json.loads((ROOT / "config" / "paper.json").read_text())
    data = va.download([r["symbol"] for r in rows])
    sig = {}
    if conn is not None:
        d = conn.execute("SELECT MAX(run_date) FROM signals").fetchone()[0]
        sig = {r["symbol"]: dict(r) for r in conn.execute("SELECT * FROM signals WHERE run_date=?", (d,))}
    out = []
    for r in rows:
        if r["symbol"] not in data:
            out.append({"action": "CHECK", "symbol": r["symbol"], "order": f"{r['qty']} @ {_f(r['avg'])}",
                        "why": ["No price data from Yahoo (ETF/SME/renamed symbol?) - review manually."],
                        "watch": [], "tag": "MINE", "tag_txt": ""})
            continue
        out.append(advise(r, data[r["symbol"]], sig.get(r["symbol"]), cfg))
    order = {"SELL": 0, "TRIM": 1, "CHECK": 2, "HOLD": 3}
    out.sort(key=lambda x: (order.get(x["action"], 9), -(x.get("gain_pct") or 0)))
    return out, meta


def main():
    items, meta = advise_all(db.connect())
    print(f"source: {meta.get('source')}  as of: {meta.get('as_of')}  {meta.get('note') or ''}")
    for i in items:
        print(f"\n{i['action']:5} {i['symbol']}: {i['order']}")
        for w in i["why"] + [f"! {c}" for c in i.get("cautions", [])] + [f"> {w}" for w in i["watch"]]:
            print("   -", w)


if __name__ == "__main__":
    main()
