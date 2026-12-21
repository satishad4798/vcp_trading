"""Plain-English trade plan for a run date: what to do in each stock and WHY.

Built from the paper DB (signals, trades, orders, today's events, AI reviews). Used by paper_report.py
(top of reports/<date>.md and the dashboard's "Today's trade plan" card).
    python scripts/trade_plan.py [--date 2026-11-23]     # print the plan
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import paper_db as db  # noqa: E402

MARKET_TXT = {
    "STRONG": "Market is in a confirmed uptrend (Nifty 500 above rising 50 & 200-day averages) - full size OK.",
    "RECOVERING": "Market is recovering (Nifty 500 above its 50 & 200-day averages, but the 50 is still below the "
                  "200) - take only the best setups, max 4 positions.",
    "WEAK": "Market is weak (Nifty 500 below its 50-day average) - most breakouts fail now; half size or stay in cash.",
}


def _f(x, nd=2):
    return "-" if x is None else f"{x:,.{nd}f}"


def setup_reasons(s: dict) -> tuple[list[str], list[str]]:
    """Why this is (or isn't) a good VCP setup -> (positives, cautions) from a signal/setup row."""
    pos, cau = [], []
    tt = s.get("tt") or ""
    if tt == "8/8":
        pos.append("Stage-2 uptrend: passes all 8 Minervini trend-template checks (price > 50 > 150 > 200-day "
                   "averages, 200-day rising, near 52-week high).")
    elif tt:
        cau.append(f"Trend template {tt} - one check fails (usually relative strength); not a textbook leader.")
    rs = s.get("rs")
    if rs is not None:
        if rs >= 80:
            pos.append(f"Relative strength {rs:.0f} - a market leader, outperforming most stocks.")
        elif rs >= 70:
            pos.append(f"Relative strength {rs:.0f} - above the 70 minimum.")
        else:
            cau.append(f"Relative strength only {rs:.0f} (books want 70+, ideally 80+) - lagging the leaders.")
    cons = s.get("contractions")
    if isinstance(cons, str):
        cons = json.loads(cons or "[]")
    cons = cons or s.get("contractions_%") or []
    if len(cons) >= 2:
        pos.append(f"VCP base: {len(cons)} pullbacks shrinking {' -> '.join(f'{c:.0f}%' for c in cons)} over "
                   f"{s.get('base_days', '?')} days - each sell-off weaker, supply drying up.")
        if cons[-1] <= 6:
            pos.append(f"Final contraction very tight ({cons[-1]:.1f}%) - low-risk entry point.")
        elif cons[-1] > 10:
            cau.append(f"Final contraction {cons[-1]:.0f}% is loose (ideal < 6-10%).")
        if cons[0] > 30:
            cau.append(f"First pullback {cons[0]:.0f}% was deep - base is volatile.")
    vd = s.get("vol_dryup")
    if vd is not None:
        if vd < 0.6:
            pos.append(f"Volume dried up to {vd:.2f}x average in the final contraction - sellers exhausted.")
        elif vd < 0.9:
            pos.append(f"Volume below average ({vd:.2f}x) in the final contraction.")
        else:
            cau.append(f"No real volume dry-up ({vd:.2f}x average) - supply still around.")
    sp = s.get("stop_pct") or s.get("stop_%")
    if sp is not None and sp >= 7.9:
        cau.append("Stop is capped at the 8% maximum - the base's natural support is deeper, so risk is wider than ideal.")
    return pos, cau


def plan(conn, d: str, capital: float) -> dict:
    sig = {r["symbol"]: dict(r) for r in conn.execute("SELECT * FROM signals WHERE run_date=?", (d,))}
    ai = {r["symbol"]: dict(r) for r in conn.execute(
        "SELECT * FROM ai_reviews WHERE review_date=(SELECT MAX(review_date) FROM ai_reviews WHERE review_date<=?)", (d,))}
    ev = [dict(r) for r in conn.execute("SELECT * FROM trade_events WHERE run_date=? ORDER BY id", (d,))]
    run = conn.execute("SELECT market_state FROM runs WHERE run_date=?", (d,)).fetchone()
    state = run["market_state"] if run else "UNKNOWN"
    eq = conn.execute("SELECT equity FROM equity WHERE run_date=?", (d,)).fetchone()
    equity = eq["equity"] if eq else capital
    items = []

    def ai_line(sym):
        a = ai.get(sym)
        return (f"AI review ({a['review_date']}): **{a['grade']} / {a['verdict']}** - {a['thesis'] or ''}"
                if a else None)

    # 1. today's executed actions (exits first)
    for e in ev:
        sym = e["symbol"]
        if e["event"] in ("EXIT", "PARTIAL_SELL", "CLIMAX_SELL"):
            t = conn.execute("SELECT * FROM trades WHERE id=?", (e["trade_id"],)).fetchone()
            reason = (e["note"] or "").split(";")[0]
            expl = {
                "INITIAL_STOP": "Price hit the stop-loss. Rule #1: cut losses small, no hoping.",
                "BREAKEVEN_STOP": "Fell back to the breakeven stop - trade closed flat instead of letting a gain turn into a loss.",
                "FAILED_BREAKOUT": "Breakout failed - price fell back >3% below the pivot within 5 days. Failed breakouts "
                                   "rarely recover; exit early before the full stop.",
                "SMA50_BREAK": "Two closes below the 50-day average - the uptrend is damaged (O'Neil/Minervini sell rule).",
                "TRAIL_EMA21": "Closed below the 21-day EMA after a +20% run - trailing stop locks in the profit.",
            }
            why = [next((v for k, v in expl.items() if reason.startswith(k)), reason)]
            if e["event"] == "PARTIAL_SELL":
                why = [f"Up {reason.split()[0]}: book 1/3 profit (sell into strength), let the rest run with a "
                       "trailing stop."]
            if e["event"] == "CLIMAX_SELL":
                why = [f"Climax run ({reason}) - very fast gains often mark a top; sell into strength."]
            items.append({"action": "SELL" if e["event"] == "EXIT" else "SELL PART", "symbol": sym,
                          "order": f"Sell {e['qty']} @ ~{_f(e['price'])}",
                          "why": why + ([f"Trade result: {e['note'].split(';')[-1].strip()}"] if e["note"] else []),
                          "watch": [], "ai": ai_line(sym), "entry": t["entry_price"] if t else None})
        elif e["event"] == "ENTRY":
            t = conn.execute("SELECT * FROM trades WHERE id=?", (e["trade_id"],)).fetchone()
            setup = json.loads(t["setup_json"] or "{}")
            s = {**setup, **sig.get(sym, {})}
            pos, cau = setup_reasons(s)
            risk_ps = t["entry_price"] - t["initial_stop"]
            trig = {
                "BUY": f"Broke out above the pivot {_f(t['pivot'])} with strong volume - the VCP buy signal.",
                "BUY_WEAKVOL": f"Broke above the pivot {_f(t['pivot'])} but on weak volume - so only a HALF position.",
                "BUY_STOP": f"Buy-stop at the pivot was triggered on strong volume ({setup.get('fill_vol_ratio', '?')}x "
                            "projected) - breakout confirmed.",
                "KITE_SYNC": f"Synced live holding from Kite at average {_f(t['entry_price'])}.",
                "MANUAL": f"Manually logged holding at {_f(t['entry_price'])}.",
            }.get(
                t["entry_type"],
                f"Entry ({t['entry_type'] or 'UNKNOWN'}) recorded at {_f(t['entry_price'])}.",
            )
            items.append({
                "action": "BUY" if t["entry_type"] != "BUY_WEAKVOL" else "BUY (half)", "symbol": sym,
                "order": (f"Buy {t['qty_initial']} @ ~{_f(t['entry_price'])} · stop {_f(t['initial_stop'])} "
                          f"(-{(1 - t['initial_stop'] / t['entry_price']) * 100:.1f}%) · targets "
                          f"{_f(t['entry_price'] + 2 * risk_ps)} (2R) / {_f(t['entry_price'] + 3 * risk_ps)} (3R)"),
                "why": [trig] + pos, "cautions": cau,
                "watch": [f"Max buy price {_f(t['pivot'] * 1.05)} (5% above pivot) - don't chase above it.",
                          f"Sell if it closes back below {_f(t['pivot'] * 0.97)} within 5 days (failed breakout).",
                          f"At +10% ({_f(t['entry_price'] * 1.10)}) move stop to breakeven; at +20% "
                          f"({_f(t['entry_price'] * 1.20)}) sell 1/3.",
                          f"Your size: qty = (your capital x 1%) / {_f(risk_ps)} risk per share."],
                "ai": ai_line(sym)})
        elif e["event"] == "STOP_MOVE":
            items.append({"action": "MOVE STOP", "symbol": sym, "order": e["note"],
                          "why": ["Gain reached +10%: raise the stop to the buy price so this trade can no longer "
                                  "become a loss."], "watch": [], "ai": ai_line(sym)})
        elif e["event"] in ("ORDER_CANCELLED", "ORDER_EXPIRED"):
            items.append({"action": "CANCEL ORDER", "symbol": sym, "order": f"Cancel buy-stop @ {_f(e['price'])}",
                          "why": [e["note"] or ""], "watch": [], "ai": ai_line(sym)})

    acted = {i["symbol"] for i in items if i["action"] in ("SELL", "BUY", "BUY (half)")}

    # 2. holdings -> HOLD with reasons
    for t in conn.execute("SELECT * FROM trades WHERE status='OPEN' ORDER BY entry_date"):
        sym = t["symbol"]
        if sym in acted:
            continue
        px = (sig.get(sym) or {}).get("close") or t["entry_price"]
        gain = (px / t["entry_price"] - 1) * 100
        risk_ps = t["entry_price"] - t["initial_stop"]
        r = (px - t["entry_price"]) / risk_ps if risk_ps else 0
        why = [f"{gain:+.1f}% ({r:+.2f}R) since {t['entry_date']}; no sell rule triggered - stop not hit, still "
               "above the 50-day average."]
        if t["stop_reason"] == "BREAKEVEN_STOP":
            why.append("Stop already at breakeven - this trade is risk-free now.")
        if t["hold_until"]:
            why.append(f"8-week rule: gained 20%+ within 3 weeks of breakout - a possible big winner, hold until "
                       f"{t['hold_until']} unless the stop is hit.")
        watch = [f"Stop-loss {_f(t['current_stop'])} ({t['stop_reason'].replace('_', ' ').lower()}) - sell if hit."]
        if t["current_stop"] < t["entry_price"]:
            watch.append(f"At +10% ({_f(t['entry_price'] * 1.10)}) move stop to breakeven.")
        if not t["partials"]:
            watch.append(f"At +20% ({_f(t['entry_price'] * 1.20)}) sell 1/3, trail the rest on the 21-day EMA.")
        items.append({"action": "HOLD", "symbol": sym,
                      "order": f"Hold {t['qty_open']} (bought {_f(t['entry_price'])}, now ~{_f(px)})",
                      "why": why, "watch": watch, "ai": ai_line(sym)})

    # 3. pending buy-stops -> PLACE / KEEP ORDER
    for o in conn.execute("SELECT * FROM orders WHERE status='OPEN' ORDER BY created"):
        sym = o["symbol"]
        s = {**json.loads(o["setup_json"] or "{}"), **sig.get(sym, {})}
        pos, cau = setup_reasons(s)
        risk_ps = o["trigger"] - o["stop"]
        new = o["created"] == d
        items.append({
            "action": "PLACE BUY-STOP" if new else "KEEP BUY-STOP", "symbol": sym,
            "order": (f"Buy-stop (SL-M) @ {_f(o['trigger'])} · stop {_f(o['stop'])} "
                      f"(-{risk_ps / o['trigger'] * 100:.1f}%) · valid till {o['expires']}"),
            "why": [f"Setup is ready but NOT broken out yet: price {_f(s.get('close'))} is just below the pivot "
                    f"{_f(o['pivot'])}. Buy only if it breaks out - never anticipate."] + pos,
            "cautions": cau + (["Already touched the trigger on low volume - wait for a strong-volume breakout."]
                               if o["reason"] == "weak_trigger" else []),
            "watch": ["Only fills on volume >= 1.4x average; if it triggers on low volume and closes back below "
                      "the pivot, cancel.",
                      f"Cancel if price closes below {_f(o['stop'])} (setup broken) or by {o['expires']}.",
                      f"Your size: qty = (your capital x 1%) / {_f(risk_ps)} risk per share."],
            "ai": ai_line(sym)})

    # 4. valid BUY signals not taken (no slot / cash)
    held = {t["symbol"] for t in conn.execute("SELECT symbol FROM trades WHERE status='OPEN'")}
    ordered = {o["symbol"] for o in conn.execute("SELECT symbol FROM orders WHERE status='OPEN'")}
    for sym, s in sig.items():
        if s["action"] in ("BUY", "BUY (weak vol)") and sym not in held | ordered | acted:
            pos, cau = setup_reasons(s)
            items.append({"action": "SKIPPED", "symbol": sym,
                          "order": f"Valid {s['action']} at {_f(s['close'])}, stop {_f(s['stop'])} - not taken",
                          "why": ["Paper account had no free position slot (max positions for this market reached). "
                                  "If you have room, it qualifies:"] + pos,
                          "cautions": cau, "watch": [], "ai": ai_line(sym)})
    # lifecycle tag on every card: is this NEW today, or something we're already tracking?
    run_days = [r[0] for r in conn.execute("SELECT run_date FROM runs WHERE status='OK' ORDER BY run_date")]

    def day_n(since):  # trading day number since `since` (1 = that day)
        return sum(1 for x in run_days if since <= x <= d) or 1

    for i in items:
        sym, a = i["symbol"], i["action"]
        piv = (sig.get(sym) or {}).get("pivot")
        if a in ("BUY", "BUY (half)"):
            i["tag"], i["tag_txt"] = "NEW", "New trade opened today"
        elif a in ("SELL", "SELL PART", "MOVE STOP"):
            t = conn.execute("SELECT entry_date FROM trades WHERE symbol=? ORDER BY id DESC LIMIT 1", (sym,)).fetchone()
            i["tag"], i["tag_txt"] = "ACTIVE", (f"Trade opened {t['entry_date']} (day {day_n(t['entry_date'])})" if t else "")
        elif a == "HOLD":
            st = db.symbol_status(conn, sym, d, piv)
            i["tag"], i["tag_txt"] = "ACTIVE", f"Active trade since {st['since']} (day {day_n(st['since'])}) - already bought, do NOT buy again"
        elif a in ("PLACE BUY-STOP", "KEEP BUY-STOP"):
            o = conn.execute("SELECT created, pivot FROM orders WHERE symbol=? AND status='OPEN'", (sym,)).fetchone()
            h = db.setup_history(conn, sym, o["pivot"] if o else piv, d)
            if a == "PLACE BUY-STOP" and h["first_seen"] >= d:
                i["tag"], i["tag_txt"] = "NEW", "New setup today - place the order"
            elif a == "PLACE BUY-STOP":
                i["tag"], i["tag_txt"] = "REPEAT", f"Same setup seen since {h['first_seen']} - order re-placed today"
            else:
                i["tag"], i["tag_txt"] = "ORDER", f"Order already open since {o['created']} (day {day_n(o['created'])}) - nothing new to do"
        elif a == "SKIPPED":
            st = db.symbol_status(conn, sym, d, piv)
            i["tag"] = "NEW" if st["status"] == "NEW" else "REPEAT"
            i["tag_txt"] = st["text"]
        else:
            i["tag"], i["tag_txt"] = "", ""
    counts = {
        "new_buys": sum(i["action"] in ("BUY", "BUY (half)") for i in items),
        "new_orders": sum(i["action"] == "PLACE BUY-STOP" and i["tag"] == "NEW" for i in items),
        "exits": sum(i["action"] in ("SELL", "SELL PART") for i in items),
        "active": sum(i["action"] == "HOLD" for i in items) + sum(i["action"] in ("SELL PART", "MOVE STOP") for i in items),
        "orders": sum(i["action"] in ("PLACE BUY-STOP", "KEEP BUY-STOP") for i in items),
    }
    order = ["SELL", "SELL PART", "BUY", "BUY (half)", "MOVE STOP", "PLACE BUY-STOP", "HOLD", "KEEP BUY-STOP",
             "CANCEL ORDER", "SKIPPED"]
    items.sort(key=lambda i: (order.index(i["action"]), i.get("tag") == "REPEAT"))
    return {"date": d, "market_state": state, "market_txt": MARKET_TXT.get(state, ""), "equity": equity,
            "items": items, "has_ai": bool(ai), "counts": counts}


TAG_ICON = {"MINE": "👤 MINE", "NEW": "🆕 NEW", "ACTIVE": "🔵 ACTIVE", "ORDER": "⏳ ORDER OPEN", "REPEAT": "🔁 REPEAT"}


def summary_line(p: dict) -> str:
    c = p["counts"]
    return (f"**Today:** {c['new_buys']} new buy(s) · {c['new_orders']} new order(s) to place · {c['exits']} exit(s) · "
            f"{c['active']} active trade(s) to hold · {c['orders']} buy-stop order(s) open. "
            "Only **NEW** items need action; ACTIVE / ORDER OPEN / REPEAT are already being tracked.")


def to_markdown(p: dict) -> str:
    L = [f"## Today's trade plan ({p['date']})", "", f"**Market:** {p['market_txt'] or p['market_state']}", "",
         summary_line(p), ""]
    if not p["has_ai"]:
        L += ["> These are the rule-based reasons. For an expert second opinion (charts, fundamentals, news) ask "
              "Claude: *\"review today's shortlist\"* - grades then appear on each card.", ""]
    if not p["items"]:
        L.append("_Nothing to do today._")
    for i in p["items"]:
        L += [f"### {i['action']} - {i['symbol']}" + (f"  ·  {TAG_ICON.get(i['tag'], '')}" if i.get("tag") else "")]
        if i.get("tag_txt"):
            L += [f"_{i['tag_txt']}_"]
        L += [f"**Order:** {i['order']}", ""]
        if i.get("ai"):
            L += [f"🧠 {i['ai']}", ""]
        L += ["**Why:**"] + [f"- {w}" for w in i["why"] if w]
        if i.get("cautions"):
            L += ["", "**Cautions:**"] + [f"- ⚠️ {c}" for c in i["cautions"]]
        if i.get("watch"):
            L += ["", "**What to watch / exit plan:**"] + [f"- {w}" for w in i["watch"]]
        L.append("")
    L.append("_Paper-trading plan from a rules-based system - educational, not investment advice._")
    return "\n".join(L)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", default=str(db.DEFAULT_DB))
    ap.add_argument("--date")
    a = ap.parse_args()
    conn = db.connect(a.db)
    d = a.date or conn.execute("SELECT MAX(run_date) FROM runs WHERE status='OK'").fetchone()[0]
    cap = json.loads((db.ROOT / "config" / "paper.json").read_text())["capital"]
    print(to_markdown(plan(conn, d, cap)))


if __name__ == "__main__":
    main()
