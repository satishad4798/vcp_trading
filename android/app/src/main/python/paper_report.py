"""Daily markdown report + self-contained HTML dashboard for the paper account.

    python scripts/paper_report.py                # latest run date
    python scripts/paper_report.py --date 2026-11-23 --db path/to.db
Writes reports/<date>.md and reports/dashboard.html
"""
from __future__ import annotations

import argparse
import html
import json
import os
import shutil
import sys
from pathlib import Path

import numpy as np
import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parent))
import paper_analyze as pa  # noqa: E402
import paper_db as db  # noqa: E402
import trade_plan as tp  # noqa: E402


def latest_prices(conn) -> dict:
    """Last close per symbol from the most recent signal row (signals cover open names too)."""
    rows = conn.execute("SELECT symbol, close FROM signals s WHERE run_date=(SELECT MAX(run_date) FROM signals "
                        "WHERE symbol=s.symbol)").fetchall()
    return {r[0]: r[1] for r in rows}


def open_positions(conn) -> pd.DataFrame:
    px = latest_prices(conn)
    rows = []
    for t in db.open_trades(conn):
        p = px.get(t["symbol"], t["entry_price"])
        risk = t["entry_price"] - t["initial_stop"]
        rows.append({"symbol": t["symbol"], "entry_date": t["entry_date"], "entry": t["entry_price"],
                     "qty": t["qty_open"], "ltp": round(p, 2), "pnl_%": round((p / t["entry_price"] - 1) * 100, 1),
                     "unreal_R": round((p - t["entry_price"]) / risk, 2) if risk else None,
                     "stop": t["current_stop"], "stop_type": t["stop_reason"], "days": t["holding_days"],
                     "hold_until": t["hold_until"] or ""})
    return pd.DataFrame(rows)


def daily_markdown(conn, d: str, capital: float) -> str:
    run = conn.execute("SELECT * FROM runs WHERE run_date=?", (d,)).fetchone()
    eq = conn.execute("SELECT * FROM equity WHERE run_date=?", (d,)).fetchone()
    ev = pd.read_sql_query("SELECT symbol,event,price,qty,round(cash_delta) cash,note FROM trade_events "
                           "WHERE run_date=? AND event NOT IN ('ORDER_TRIGGER_WEAK') ORDER BY id", conn, params=(d,))
    orders = pd.read_sql_query("SELECT symbol,trigger,stop,created,expires,COALESCE(reason,'') note FROM orders "
                               "WHERE status='OPEN' ORDER BY created", conn)
    sig = pd.read_sql_query("SELECT symbol,action,close,pivot,entry,stop,stop_pct,tt,rs,vcp_score,note FROM signals "
                            "WHERE run_date=? AND action IN ('BUY','BUY (weak vol)','WAIT-TRIGGER') "
                            "ORDER BY action, vcp_score DESC", conn, params=(d,))
    m = pa.core_metrics(*pa.load(conn)[:1], pd.read_sql_query("SELECT * FROM equity", conn), capital)
    pos = open_positions(conn)
    L = [f"# Paper trading - {d}", ""]
    if run:
        timing = "late/EOD run" if run["late_run"] else f"intraday, vol frac {run['vol_fraction']:.2f}"
        L.append(f"**Market (Nifty 500):** {run['market_state']}  ·  strategy {run['strategy_version']} "
                 f"({run['params_hash']})  ·  {timing}")
    if eq:
        L += ["", f"**Equity:** Rs{eq['equity']:,.0f} ({(eq['equity']/capital-1)*100:+.2f}%)  ·  cash Rs{eq['cash']:,.0f}"
                  f"  ·  invested {eq['exposure_pct']:.0f}%  ·  open {eq['open_positions']}  ·  "
                  f"Nifty 500 since start {fmtp(m.get('bench_return_pct'))}"]
    L += ["", tp.to_markdown(tp.plan(conn, d, capital)), "", "---", "", "# Details"]
    L += ["", "## Today's activity (raw events)", ev.to_markdown(index=False) if len(ev) else "_No orders, fills or exits._"]
    L += ["", "## Open positions", pos.to_markdown(index=False) if len(pos) else "_None._"]
    L += ["", "## Pending buy-stop orders", orders.to_markdown(index=False) if len(orders) else "_None._"]
    L += ["", "## Today's actionable signals", sig.to_markdown(index=False) if len(sig) else "_None._"]
    if m.get("closed"):
        L += ["", "## Closed-trade stats to date",
              f"{m['closed']} trades · win rate {m['win_rate']:.0f}% · expectancy {m['expectancy_R']:+.2f}R · "
              f"profit factor {pa.fmt(m['profit_factor'], 2)} · net Rs{m['net_pnl']:,.0f} · max DD {m['max_dd_pct']:.1f}%"]
    return "\n".join(L) + "\n"


def fmtp(x):
    return "-" if x is None else f"{x:+.2f}%"


# ------------------------------------------------------------------ dashboard
def table_html(df: pd.DataFrame, num_cols=()) -> str:
    if df is None or not len(df):
        return '<p class="muted">None yet.</p>'
    head = "".join(f"<th class='{'num' if c in num_cols else ''}'>{html.escape(str(c))}</th>" for c in df.columns)
    body = []
    for _, r in df.iterrows():
        cells = []
        for c in df.columns:
            v = r[c]
            if isinstance(v, float):
                v = "" if np.isnan(v) else f"{v:,.2f}"
            cells.append(f"<td class='{'num' if c in num_cols else ''}'>{html.escape(str(v))}</td>")
        body.append("<tr>" + "".join(cells) + "</tr>")
    return f"<div class='tw'><table><thead><tr>{head}</tr></thead><tbody>{''.join(body)}</tbody></table></div>"


BADGE = {"BUY": "good", "BUY (half)": "good", "SELL": "crit", "SELL PART": "crit", "MOVE STOP": "info",
         "PLACE BUY-STOP": "warn", "KEEP BUY-STOP": "warn", "HOLD": "neutral", "CANCEL ORDER": "neutral",
         "SKIPPED": "neutral", "TRIM": "warn", "CHECK": "neutral"}


def tv_symbol(sym: str) -> str:
    """TradingView NSE ticker: '&' and '-' become '_' (e.g. J&KBANK -> J_KBANK, BAJAJ-AUTO -> BAJAJ_AUTO)."""
    return sym.replace("&", "_").replace("-", "_")


def latest_chart(out: Path, sym: str) -> str | None:
    """Newest dossier daily chart for a symbol, as a path relative to the page's folder `out`."""
    for d in sorted((db.ROOT / "reports" / "dossier").glob("*/"), reverse=True):
        if (d / f"{sym}_daily.png").exists():
            return os.path.relpath(d / f"{sym}_daily.png", out)
    return None


def cards_html(items: list[dict], out: Path, tv_url: str, id_prefix: str = "plan") -> str:
    """Render action cards (shared by the trade plan and My Zerodha portfolio)."""
    esc = lambda x: html.escape(str(x)).replace("**", "")  # noqa: E731
    ul = lambda xs, cls="": "".join(f"<li class='{cls}'>{esc(x)}</li>" for x in xs if x)  # noqa: E731
    cards = []
    for i in items:
        ai = f"<div class='ai'>AI: {esc(i['ai'])}</div>" if i.get("ai") else ""
        extra = ""
        if i.get("cautions") or i.get("watch"):
            label = "Stop-loss & what to watch" if id_prefix == "mine" else "Cautions & exit plan"
            extra = (f"<details{' open' if id_prefix == 'mine' else ''}><summary>{label}</summary><ul>"
                     f"{ul(i.get('cautions', []), 'cau')}{ul(i.get('watch', []))}</ul></details>")
        sym = i["symbol"]
        chart = latest_chart(out, sym)
        dos = Path(chart).parent / "dossier.html" if chart else None
        img = (f"<a href='{chart}' target='_blank' title='Open full-size chart'><img class='thumb' loading='lazy' "
               f"src='{chart}' alt='{esc(sym)} daily chart with pivot and stop'></a>") if chart else \
              "<div class='nochart muted'>No chart yet (run stock_dossier.py)</div>"
        tvlink = f"{tv_url}?symbol=NSE%3A{tv_symbol(sym)}"
        btns = (f"<div class='btns'><a class='btn' href='{tvlink}' target='_blank' rel='noopener'>TradingView &#8599;</a>"
                f"<button class='btn' data-tv='BSE:{tv_symbol(sym)}'>Live chart</button>"
                + (f"<a class='btn' href='{dos}' target='_blank'>Dossier</a>" if dos and (out / dos).resolve().exists() else "")
                + "</div><div class='tvbox' hidden></div>")
        tag = (f"<span class='tag tag-{i['tag'].lower()}' title='{esc(i.get('tag_txt', ''))}'>"
               f"{esc(tp.TAG_ICON.get(i['tag'], i['tag']))}</span>") if i.get("tag") else ""
        life = f"<div class='life'>{esc(i['tag_txt'])}</div>" if i.get("tag_txt") else ""
        cards.append(f"<div class='pc{' dim' if i.get('tag') in ('REPEAT', 'ORDER') else ''}' id='{id_prefix}-{esc(sym)}'>"
                     f"<div class='ph'><span class='badge {BADGE.get(i['action'], 'neutral')}'>"
                     f"{esc(i['action'])}</span><b>{esc(sym)}</b>{tag}</div>{life}<div class='po'>{esc(i['order'])}</div>"
                     f"{img}{btns}{ai}<ul class='why'>{ul(i['why'])}</ul>{extra}</div>")
    return "".join(cards)


def plan_html(conn, d: str | None, capital: float, out: Path | None = None, tv_url: str | None = None) -> str:
    if not d:
        return ""
    out = out or db.ROOT / "reports"
    tv_url = tv_url or "https://in.tradingview.com/chart/"
    p = tp.plan(conn, d, capital)
    esc = lambda x: html.escape(str(x)).replace("**", "")  # noqa: E731
    cards = cards_html(p["items"], out, tv_url, "plan")
    hint = ("" if p["has_ai"] else "<p class='muted'>Rule-based reasons. For an expert second opinion ask Claude "
            "<i>\"review today's shortlist\"</i>; AI grades then appear on each card.</p>")
    return (f"<div class='card plan' id='plan'><h2>Today's trade plan - {d}</h2><p>{esc(p['market_txt'])}</p>"
            f"<p class='sumline'>{esc(tp.summary_line(p))}</p>{hint}"
            f"<div class='pgrid'>{cards or '<p class=muted>Nothing to do today.</p>'}</div>"
            f"<p class='muted'>Full reasons: <a href='latest.html'>latest report</a></p></div>")


def mine_html(conn, out: Path, tv_url: str) -> str:
    """'My Zerodha portfolio': your real holdings with SELL / TRIM / HOLD + reasons."""
    import holding_advisor as ha
    esc = html.escape
    try:
        items, meta = ha.advise_all(conn)
    except Exception as e:  # never break the dashboard over the broker section
        items, meta = [], {"note": f"advisor error: {e}"}
    head = "<div class='card plan' id='mine'><h2>My Zerodha portfolio</h2>"
    if not items:
        note = esc(meta.get("note") or "No portfolio loaded yet.")
        return (head + f"<p>{note}</p><p class='muted'>Load it with <b>Sync my Zerodha portfolio</b> (Actions, needs the "
                "trading-bridge server up and Kite logged in today) or put a Zerodha Console holdings export / "
                "<code>symbol,entry_price,qty,stop</code> CSV at <code>data/holdings.csv</code>.</p></div>")
    n = {k: sum(i["action"] == k for i in items) for k in ("SELL", "TRIM", "HOLD", "CHECK")}
    val = sum((i.get("ltp") or 0) * (i.get("qty") or 0) for i in items)
    pnl = sum(((i.get("ltp") or 0) - (i.get("avg") or 0)) * (i.get("qty") or 0) for i in items)
    rows = "".join(
        f"<tr><td><a href='#mine-{esc(i['symbol'])}'>{esc(i['symbol'])}</a></td><td><span class='badge "
        f"{BADGE.get(i['action'], 'neutral')}'>{esc(i['action'])}</span></td><td class='num'>{i.get('qty', '')}</td>"
        f"<td class='num'>{ha._f(i.get('avg'))}</td><td class='num'>{ha._f(i.get('ltp'))}</td>"
        f"<td class='num'>{ha._f(i.get('gain_pct'), 1)}%</td><td class='num'>{ha._f(i.get('your_stop'))}</td>"
        f"<td class='num'>{ha._f(i.get('rule_stop'))}</td><td>{esc((i['why'] or [''])[0])}</td></tr>" for i in items)
    table = ("<div class='tw'><table><thead><tr><th>Stock</th><th>Action</th><th class='num'>Qty</th>"
             "<th class='num'>Avg</th><th class='num'>LTP</th><th class='num'>P&amp;L %</th><th class='num'>Your stop</th>"
             f"<th class='num'>Rule stop</th><th>Main reason</th></tr></thead><tbody>{rows}</tbody></table></div>")
    src = f"Source: {esc(meta.get('source') or '?')}" + (f" · as of {esc(meta['as_of'])}" if meta.get("as_of") else "")
    if meta.get("note"):
        src += f" · <b>{esc(meta['note'])}</b>"
    return (head + f"<p class='sumline'>{len(items)} positions · value ₹{val:,.0f} · P&amp;L ₹{pnl:,.0f} · "
            f"{n['SELL']} SELL · {n['TRIM']} TRIM · {n['HOLD']} HOLD</p><p class='muted'>{src}. Advice uses the same "
            "book rules as the paper account (7-8% max loss, breakeven at +10%, 1/3 at +20%, 21-EMA trail, 50-day "
            "and Stage-4 exits). Read-only: nothing is ever sent to your broker.</p>"
            f"{table}<div class='pgrid' style='margin-top:10px'>{cards_html(items, out, tv_url, 'mine')}</div></div>")


def dashboard_html(conn, capital: float) -> str:
    trades, signals, equity, events, orders = pa.load(conn)
    m = pa.core_metrics(trades, equity, capital)
    eq = equity.sort_values("run_date")
    series = {"dates": eq["run_date"].tolist(),
              "equity": (eq["equity"] / capital * 100).round(2).tolist(),
              "bench": (eq["bench_close"] / eq["bench_close"].iloc[0] * 100).round(2).tolist() if len(eq) else [],
              "dd": ((eq["equity"] / eq["equity"].cummax() - 1) * 100).round(2).tolist()}
    closed = trades[trades.status == "CLOSED"].sort_values("exit_date")
    series["r"] = [{"label": f"{r.symbol} {r.exit_date}", "r": r.r_multiple, "reason": r.exit_reason}
                   for r in closed.itertuples()]
    pos = open_positions(conn)
    pend = orders[orders.status == "OPEN"][["symbol", "trigger", "stop", "created", "expires"]]
    log = closed[["symbol", "entry_type", "entry_date", "entry_price", "exit_date", "avg_exit_price", "exit_reason",
                  "realized_pnl", "r_multiple", "mfe_pct", "mae_pct", "holding_days"]].iloc[::-1]
    ev = events.sort_values("id", ascending=False).head(60)[["run_date", "symbol", "event", "price", "qty", "note"]]
    ev = ev[ev.event != "ORDER_TRIGGER_WEAK"]
    sb = pa.shadow_breakdowns(signals)
    tb = pa.trade_breakdowns(trades)

    def tile(label, value, sub=""):
        return f"<div class='tile'><div class='tl'>{label}</div><div class='tv'>{value}</div><div class='ts'>{sub}</div></div>"

    tiles = "".join([
        tile("Equity", f"₹{m.get('equity', capital):,.0f}", f"{m.get('return_pct', 0):+.2f}% since start"),
        tile("Nifty 500, same period", fmtp(m.get("bench_return_pct")), f"{m.get('days', 0)} trading days"),
        tile("Max drawdown", f"{m.get('max_dd_pct', 0):.1f}%", f"avg invested {m.get('exposure_avg_pct', 0):.0f}%"),
        tile("Closed trades", f"{m.get('closed', 0)}", f"{m.get('open', 0)} open"),
        tile("Win rate", f"{m['win_rate']:.0f}%" if "win_rate" in m else "–",
             f"avg win {m['avg_win_R']:+.2f}R · loss {m['avg_loss_R']:+.2f}R" if "win_rate" in m else ""),
        tile("Expectancy", f"{m['expectancy_R']:+.2f}R" if "expectancy_R" in m else "–",
             f"PF {pa.fmt(m.get('profit_factor'), 2)}" if "expectancy_R" in m else "per closed trade"),
    ])
    num = ("entry", "qty", "ltp", "pnl_%", "unreal_R", "stop", "days", "trigger", "entry_price", "avg_exit_price",
           "realized_pnl", "r_multiple", "mfe_pct", "mae_pct", "holding_days", "price")
    shadow_html = "".join(f"<h3>{html.escape(k.replace('_', ' '))}</h3>" + table_html(v.reset_index(), v.columns)
                          for k, v in sb.items()) or '<p class="muted">Fills in after signals are 5–20 days old.</p>'
    feat_html = "".join(f"<h3>{html.escape(k.replace('_', ' '))}</h3>" + table_html(v.reset_index(), v.columns)
                        for k, v in tb.items()) or '<p class="muted">No closed trades yet.</p>'
    small = (f"<p class='warn'>Small sample: {m.get('closed', 0)} closed trades. Judge rules on ≥{pa.MIN_SAMPLE}; "
             "use shadow outcomes for faster feedback.</p>") if m.get("closed", 0) < pa.MIN_SAMPLE else ""
    data = json.dumps(series, default=lambda x: None if x is None or (isinstance(x, float) and np.isnan(x)) else x)
    return TEMPLATE.replace("{{TILES}}", tiles).replace("{{DATA}}", data) \
        .replace("{{POS}}", table_html(pos, num)).replace("{{PEND}}", table_html(pend, num)) \
        .replace("{{LOG}}", table_html(log, num)).replace("{{EVENTS}}", table_html(ev, num)) \
        .replace("{{SHADOW}}", shadow_html).replace("{{FEAT}}", feat_html).replace("{{SMALL}}", small) \
        .replace("{{ASOF}}", str(eq["run_date"].iloc[-1]) if len(eq) else "-")


TEMPLATE = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>VCP Paper Trading</title>
<style>
:root{color-scheme:light;--page:#f9f9f7;--surface:#fcfcfb;--ink:#0b0b0b;--ink2:#52514e;--muted:#898781;
--grid:#e1e0d9;--axis:#c3c2b7;--s1:#2a78d6;--s2:#eb6834;--pos:#2a78d6;--neg:#e34948;--warnbg:#fdf3dc;--line:#e1e0d9}
@media (prefers-color-scheme:dark){:root:not([data-theme="light"]){color-scheme:dark;--page:#0d0d0d;--surface:#1a1a19;
--ink:#f0efec;--ink2:#c3c2b7;--muted:#898781;--grid:#2c2c2a;--axis:#383835;--s1:#3987e5;--s2:#d95926;--pos:#3987e5;
--neg:#e66767;--warnbg:#3a2f14;--line:#2c2c2a}}
:root[data-theme="dark"]{color-scheme:dark;--page:#0d0d0d;--surface:#1a1a19;--ink:#f0efec;--ink2:#c3c2b7;--muted:#898781;
--grid:#2c2c2a;--axis:#383835;--s1:#3987e5;--s2:#d95926;--pos:#3987e5;--neg:#e66767;--warnbg:#3a2f14;--line:#2c2c2a}
*{box-sizing:border-box}body{margin:0;background:var(--page);color:var(--ink);
font:14px/1.45 -apple-system,BlinkMacSystemFont,"Segoe UI",Inter,sans-serif;font-variant-numeric:tabular-nums}
main{max-width:1200px;margin:0 auto;padding:24px 16px 48px}h1{font-size:22px;margin:0 0 4px}
h2{font-size:16px;margin:32px 0 10px}h3{font-size:13px;color:var(--ink2);margin:18px 0 6px;text-transform:capitalize}
.muted,.sub{color:var(--muted)}.tiles{display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:12px;margin-top:16px}
.tile,.card{background:var(--surface);border:1px solid var(--line);border-radius:10px;padding:14px}
.tl{color:var(--ink2);font-size:12px}.tv{font-size:24px;font-weight:600;margin:2px 0}.ts{color:var(--muted);font-size:12px}
.grid2{display:grid;grid-template-columns:2fr 1fr;gap:12px}@media(max-width:800px){.grid2{grid-template-columns:1fr}}
.card h2{margin:0 0 8px;font-size:14px}.chart{position:relative;height:260px}
.legend{display:flex;gap:14px;font-size:12px;color:var(--ink2);margin-bottom:6px}.sw{display:inline-block;width:10px;height:10px;border-radius:2px;margin-right:5px;vertical-align:-1px}
.tw{overflow-x:auto;background:var(--surface);border:1px solid var(--line);border-radius:10px}
table{border-collapse:collapse;width:100%;font-size:12.5px}th,td{padding:7px 10px;text-align:left;white-space:nowrap;border-bottom:1px solid var(--line)}
th{color:var(--ink2);font-weight:600;position:sticky;top:0;background:var(--surface)}td.num,th.num{text-align:right}
tr:last-child td{border-bottom:0}.warn{background:var(--warnbg);padding:10px 12px;border-radius:8px}
details summary{cursor:pointer;font-weight:600;margin:24px 0 6px}a{color:var(--s1)}
.links{margin-top:12px}.lgrid{display:grid;grid-template-columns:repeat(auto-fit,minmax(200px,1fr));gap:4px 16px}
.links h3{margin:6px 0 4px;text-transform:none}.links ul{list-style:none;padding:0;margin:0}.links li{padding:2px 0}
.topnav{position:sticky;top:0;z-index:5;display:flex;flex-wrap:wrap;gap:4px 14px;align-items:center;padding:10px 0;
margin:-24px 0 12px;background:var(--page);border-bottom:1px solid var(--line);font-size:13px}.topnav a{text-decoration:none}
html{scroll-behavior:smooth}[id]{scroll-margin-top:52px}
.howto{margin-top:12px}.howto summary{margin:0}.howto ol{margin:8px 0 0 18px;padding:0}.howto li{margin:5px 0}
.thumb{width:100%;border-radius:6px;border:1px solid var(--line);margin:6px 0 2px;background:#fff;display:block}
.nochart{font-size:12px;margin:6px 0}.btns{display:flex;gap:6px;flex-wrap:wrap;margin:4px 0}
.btn{font:inherit;font-size:12px;padding:3px 9px;border-radius:6px;border:1px solid var(--axis);background:var(--surface);
color:var(--ink);cursor:pointer;text-decoration:none}.btn:hover{border-color:var(--s1)}
.tvbox{height:300px;margin:6px 0;border:1px solid var(--line);border-radius:6px;overflow:hidden}
.actions{margin-top:12px}.btn.primary{background:var(--s1);border-color:var(--s1);color:#fff;font-weight:600;padding:6px 12px}
.btn[disabled]{opacity:.45;cursor:not-allowed}.joblog{font-size:11.5px;background:var(--page);border:1px solid var(--line);
border-radius:6px;padding:8px;margin:8px 0 0;max-height:160px;overflow:auto;white-space:pre-wrap}
.banner{margin-top:12px;padding:12px 14px;border-radius:8px;background:#fab219;color:#0b0b0b;font-weight:600}
.tag{font-size:11px;font-weight:600;margin-left:auto;padding:1px 7px;border-radius:999px;border:1px solid var(--axis);color:var(--ink2);white-space:nowrap}
.tag-new{border-color:#0ca30c;color:var(--ink)}.life{font-size:12px;color:var(--ink2);font-style:italic;margin-top:3px}
.pc.dim{opacity:.78}.sumline{font-weight:600}
.plan{margin-top:12px}.plan p{margin:4px 0 8px}.pgrid{display:grid;grid-template-columns:repeat(auto-fill,minmax(330px,1fr));gap:10px}
.pc{border:1px solid var(--line);border-radius:8px;padding:10px 12px;background:var(--page)}.ph{display:flex;gap:8px;align-items:center}
.po{font-size:12.5px;color:var(--ink2);margin:4px 0}.why{margin:6px 0 0 16px;padding:0;font-size:12.5px}.why li{margin:2px 0}
.pc details summary{margin:6px 0 0;font-size:12px;font-weight:500;color:var(--ink2)}.pc details ul{font-size:12px;margin:4px 0 0 16px;padding:0}
li.cau{color:var(--ink)}li.cau::marker{content:"⚠ "}.ai{font-size:12.5px;margin-top:4px}
.badge{font-size:11px;font-weight:700;padding:2px 7px;border-radius:999px;color:#fff;white-space:nowrap}
.badge.good{background:#0ca30c}.badge.crit{background:#d03b3b}.badge.warn{background:#fab219;color:#0b0b0b}
.badge.info{background:var(--s1)}.badge.neutral{background:#898781}
.links a.raw{font-size:11px;color:var(--muted);margin-left:6px}
</style></head><body><main>
<nav class="topnav"><b>VCP</b><a href="#actions">Actions</a><a href="#howto">How to trade</a><a href="#plan">Trade plan</a><a href="#reports">Reports</a>
<a href="#perf">Performance</a><a href="#positions">Positions</a><a href="#orders">Orders</a><a href="#log">Trade log</a>
<a href="#events">Events</a><a href="#analysis">Analysis</a></nav>
<h1>VCP Paper Trading</h1><div class="sub">As of {{ASOF}} · ₹5L paper account · runs 14:00 IST on trading days</div>
<div class="tiles">{{TILES}}</div>
{{BANNER}}
<div class="card actions" id="actions"><h2>Actions</h2>
<div class="btns"><button class="btn primary" id="btn-run" disabled>Run today's report now</button>
<button class="btn primary" id="btn-review" disabled>AI expert review (Claude)</button>
<a class="btn" href="/preview/dashboard.html" id="lnk-preview" hidden>Open preview</a></div>
<div class="muted" id="act-msg">Buttons need the local server - open <a href="http://127.0.0.1:8765/">http://127.0.0.1:8765</a>
(it starts automatically at login; or run <code>.venv/bin/python scripts/dashboard_server.py</code>).</div>
<pre class="joblog" id="job-log" hidden></pre></div>
{{SMALL}}
<details class="card howto" id="howto"><summary>How to take a trade (read once)</summary><ol>
<li><b>Read the trade plan below.</b> Each card gives the action (BUY / SELL / HOLD / PLACE BUY-STOP / MOVE STOP), the exact order, <b>why</b>, ⚠ cautions and the exit plan.</li>
<li><b>Check the chart:</b> the thumbnail (click to enlarge) shows the base, pivot (green dashed) and stop (red dashed). <b>TradingView &#8599;</b> opens your own layout for the stock; <b>Live chart</b> loads an embedded BSE chart (end-of-day; some stocks don't load there).</li>
<li><b>Get the expert second opinion:</b> ask Claude <i>"review today's shortlist"</i>. AI grades then appear on the cards. Act on <b>A+ / A</b> only.</li>
<li><b>Place the order with your broker:</b> BUY means buy now if price is still below the "max buy price". PLACE BUY-STOP means an <b>SL-M buy at the trigger</b>. Put the stop-loss order in right after the fill.</li>
<li><b>Size:</b> qty = (your capital × 1%) ÷ (entry − stop). Never risk more than 1–1.25% on one trade.</li>
<li><b>Exit plan:</b> stop hit means sell. At +10%, stop to breakeven. At +20%, sell 1/3. Trail the rest on the 21-day EMA. Exit on 2 closes below the 50-day average.</li>
</ol></details>
{{PLAN}}
<div id="reports">{{LINKS}}</div>
<div class="grid2" style="margin-top:16px" id="perf">
 <div class="card"><h2>Equity vs Nifty 500 (indexed to 100)</h2>
  <div class="legend"><span><i class="sw" style="background:var(--s1)"></i>Paper account</span><span><i class="sw" style="background:var(--s2)"></i>Nifty 500</span></div>
  <div class="chart"><canvas id="eq" aria-label="Equity curve versus Nifty 500"></canvas></div></div>
 <div class="card"><h2>Drawdown (%)</h2><div class="chart"><canvas id="dd" aria-label="Drawdown"></canvas></div></div>
</div>
<div class="card" style="margin-top:12px"><h2>R-multiple per closed trade</h2>
 <div class="legend"><span><i class="sw" style="background:var(--pos)"></i>Win</span><span><i class="sw" style="background:var(--neg)"></i>Loss</span></div>
 <div class="chart" style="height:220px"><canvas id="rr" aria-label="R multiple per trade"></canvas></div></div>
<h2 id="positions">Open positions</h2>{{POS}}
<h2 id="orders">Pending buy-stop orders</h2>{{PEND}}
<h2 id="log">Trade log (closed)</h2>{{LOG}}
<h2 id="events">Recent events (trace)</h2>{{EVENTS}}
<details open id="analysis"><summary>Real trades by feature</summary>{{FEAT}}</details>
<details><summary>Shadow outcomes of every signal (filter tuning)</summary>
<p class="muted">Hypothetical trade per signal: enter at close (BUY) or trigger (others), first of stop vs +2R within 20 days.</p>{{SHADOW}}</details>
</main>
<script src="https://cdnjs.cloudflare.com/ajax/libs/Chart.js/4.4.1/chart.umd.min.js"></script>
<script>
const D = {{DATA}};
const css = n => getComputedStyle(document.documentElement).getPropertyValue(n).trim();
function base(yfmt){return {responsive:true,maintainAspectRatio:false,animation:false,
 interaction:{mode:'index',intersect:false},
 plugins:{legend:{display:false},tooltip:{backgroundColor:css('--surface'),titleColor:css('--ink'),bodyColor:css('--ink2'),
  borderColor:css('--axis'),borderWidth:1,padding:10,callbacks:{label:c=>` ${c.dataset.label}: ${yfmt(c.parsed.y)}`}}},
 scales:{x:{grid:{display:false},border:{color:css('--axis')},ticks:{color:css('--muted'),maxTicksLimit:8,maxRotation:0}},
  y:{grid:{color:css('--grid')},border:{display:false},ticks:{color:css('--muted'),callback:yfmt}}}};}
const line=(label,data,color)=>({label,data,borderColor:color,backgroundColor:color,borderWidth:2,pointRadius:0,pointHoverRadius:5,tension:0});
let charts=[];
function draw(){charts.forEach(c=>c.destroy());charts=[];
 if(!window.Chart||!D.dates.length)return;
 charts.push(new Chart(document.getElementById('eq'),{type:'line',data:{labels:D.dates,datasets:[line('Paper account',D.equity,css('--s1')),line('Nifty 500',D.bench,css('--s2'))]},options:base(v=>v.toFixed(1))}));
 const o=base(v=>v.toFixed(1)+'%');o.scales.x.ticks.maxTicksLimit=4;
 charts.push(new Chart(document.getElementById('dd'),{type:'line',data:{labels:D.dates,datasets:[{...line('Drawdown',D.dd,css('--neg')),fill:'origin',backgroundColor:css('--neg')+'33'}]},options:o}));
 const r=base(v=>(v>0?'+':'')+Number(v).toFixed(2)+'R');r.interaction={mode:'nearest',intersect:false,axis:'x'};
 r.plugins.tooltip.callbacks.afterLabel=c=>' exit: '+D.r[c.dataIndex].reason;
 charts.push(new Chart(document.getElementById('rr'),{type:'bar',data:{labels:D.r.map(x=>x.label),datasets:[{label:'R',data:D.r.map(x=>x.r),
  backgroundColor:D.r.map(x=>x.r>=0?css('--pos'):css('--neg')),borderRadius:4,borderSkipped:'start',maxBarThickness:28}]},options:r}));}
draw();matchMedia('(prefers-color-scheme: dark)').addEventListener('change',draw);
// ---- Action buttons (work when served by scripts/dashboard_server.py)
const $=id=>document.getElementById(id);
async function api(path,opts){const r=await fetch(path,opts);return r.json();}
function fmtJob(name,j){if(!j||j.state==='idle')return '';return `${name}: ${j.state}${j.started?' (started '+j.started.slice(11,16)+')':''}\\n`+(j.log||[]).join('\\n');}
let polling=null;
async function refresh(){
 let st;try{st=await api('/api/status');}catch(e){return;}
 const run=st.jobs.run,rev=st.jobs.review;
 const sy=st.jobs.sync||{state:'idle'};
 $('btn-sync').disabled=sy.state==='running';$('btn-sync').textContent=sy.state==='running'?'Syncing…':'Sync my Zerodha portfolio';
 if(sy.state==='done'&&!sessionStorage.getItem('seen-sync-'+sy.ended)){try{sessionStorage.setItem('seen-sync-'+sy.ended,1);}catch(e){}location.reload();}
 if(sy.state==='failed')$('act-msg').innerHTML='Portfolio sync failed - '+((sy.log||[]).slice(-1)[0]||'see logs/web_sync.log');
 $('btn-run').disabled=run.state==='running';$('btn-review').disabled=rev.state==='running'||!st.claude_cli;
 $('btn-run').textContent=run.state==='running'?'Running…':(st.official_ran_today?"Refresh today's report":"Run today's report now (preview)");
 $('btn-review').textContent=rev.state==='running'?'AI review running… (5-15 min)':'AI expert review (Claude)';
 $('act-msg').innerHTML=st.official_ran_today?"Today's official run is done - Refresh redraws charts and reports."
  :"Before 2pm the button builds a <b>preview</b> on a copy of the account - the real paper trades still happen at 14:00."
  +(st.claude_cli?'':' <b>Claude CLI not found</b> - set claude_cli in config/paper.json.');
 $('lnk-preview').hidden=!(run.result||'').startsWith('preview')||run.state!=='done';
 const txt=fmtJob('report',run)+(run.state!=='idle'&&rev.state!=='idle'?'\\n\\n':'')+fmtJob('AI review',rev);
 $('job-log').hidden=!txt;$('job-log').textContent=txt;
 if(run.state==='done'&&run.result&&!sessionStorage.getItem('seen-run-'+run.ended)){try{sessionStorage.setItem('seen-run-'+run.ended,1);}catch(e){}
  if(!run.result.startsWith('preview'))location.reload();}
 if(rev.state==='done'&&!sessionStorage.getItem('seen-rev-'+rev.ended)){try{sessionStorage.setItem('seen-rev-'+rev.ended,1);}catch(e){}
  $('act-msg').innerHTML='AI review finished - <a href="/'+rev.result+'">open the review</a>; grades now show on the plan cards (reload).';}
 const busy=run.state==='running'||rev.state==='running'||sy.state==='running';
 if(busy&&!polling)polling=setInterval(refresh,3000);if(!busy&&polling){clearInterval(polling);polling=null;}
}
async function post(path){const r=await api(path,{method:'POST',headers:{'X-VCP':'1'}});
 if(r.error)alert(r.error);refresh();if(!polling)polling=setInterval(refresh,3000);}
if(window.Android){
 $('btn-run').onclick=()=>window.Android.runToday();
 $('btn-sync').onclick=()=>window.Android.syncBroker();
 $('btn-review').onclick=()=>window.Android.aiReview();
}else if(location.protocol.startsWith('http')){
 $('btn-run').onclick=()=>post('/api/run-today');
 $('btn-sync').onclick=()=>post('/api/sync-broker');
 $('btn-review').onclick=()=>{if(confirm('Start a Claude Code expert review now? It reads every chart, checks news/fundamentals and uses your Claude usage (takes ~5-15 min).'))post('/api/ai-review');};
 refresh();
}
// Embedded TradingView chart, loaded only when asked. NSE symbols aren't allowed in free widgets, so BSE is used.
let tvLoading=null;
function loadTV(){return tvLoading||(tvLoading=new Promise((ok,err)=>{const s=document.createElement('script');
 s.src='https://s3.tradingview.com/tv.js';s.onload=ok;s.onerror=err;document.head.appendChild(s);}));}
document.querySelectorAll('button[data-tv]').forEach((b,i)=>b.addEventListener('click',async()=>{
 const box=b.parentElement.nextElementSibling;
 if(!box.hidden){box.hidden=true;b.textContent='Live chart';return;}
 box.hidden=false;b.textContent='Hide live chart';
 if(box.dataset.done)return;box.dataset.done=1;box.id='tv'+i;box.textContent='Loading…';
 try{await loadTV();box.textContent='';
  new TradingView.widget({container_id:box.id,symbol:b.dataset.tv,interval:'D',autosize:true,
   theme:matchMedia('(prefers-color-scheme: dark)').matches?'dark':'light',hide_side_toolbar:true,allow_symbol_change:true,
   studies:['MASimple@tv-basicstudies']});}
 catch(e){box.textContent='Could not load TradingView - use the TradingView button.';}}));
</script></body></html>
"""


PAGE_CSS = """:root{color-scheme:light;--page:#f9f9f7;--surface:#fcfcfb;--ink:#0b0b0b;--ink2:#52514e;--muted:#898781;
--line:#e1e0d9;--link:#2a78d6}
@media (prefers-color-scheme:dark){:root:not([data-theme="light"]){color-scheme:dark;--page:#0d0d0d;--surface:#1a1a19;
--ink:#f0efec;--ink2:#c3c2b7;--line:#2c2c2a;--link:#6da7ec}}
:root[data-theme="dark"]{color-scheme:dark;--page:#0d0d0d;--surface:#1a1a19;--ink:#f0efec;--ink2:#c3c2b7;--line:#2c2c2a;--link:#6da7ec}
*{box-sizing:border-box}body{margin:0;background:var(--page);color:var(--ink);
font:14px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Inter,sans-serif;font-variant-numeric:tabular-nums}
main{max-width:1200px;margin:0 auto;padding:20px 16px 48px}a{color:var(--link)}
nav{font-size:13px;color:var(--muted);margin-bottom:12px}h1{font-size:22px}h2{font-size:17px;margin-top:28px}
table{border-collapse:collapse;display:block;overflow-x:auto;max-width:100%;font-size:12.5px;background:var(--surface);
border:1px solid var(--line);border-radius:8px}th,td{padding:6px 10px;border-bottom:1px solid var(--line);text-align:left;white-space:nowrap}
th{color:var(--ink2)}img{max-width:100%;border:1px solid var(--line);border-radius:8px;margin:6px 0;background:#fff}
code{background:var(--surface);border:1px solid var(--line);border-radius:4px;padding:1px 4px}
blockquote{margin:0;padding:8px 12px;border-left:3px solid var(--line);color:var(--ink2)}"""

REPORT_GROUPS = [  # (title, glob relative to reports/, newest first)
    ("Daily reports", "[0-9]*.md"),
    ("Optimisation analysis", "analysis_[0-9]*.md"),
    ("AI expert reviews", "ai_review/*.md"),
    ("Stock dossiers (charts)", "dossier/*/dossier.md"),
]


def render_md(md: Path, out: Path) -> Path:
    """Render a report .md to a styled sibling .html (re-rendered only when the .md is newer)."""
    import markdown
    page = md.with_suffix(".html")
    if page.exists() and page.stat().st_mtime >= md.stat().st_mtime:
        return page
    body = markdown.markdown(md.read_text(), extensions=["tables", "fenced_code", "sane_lists"])
    back = os.path.relpath(out / "dashboard.html", md.parent)
    title = md.read_text().splitlines()[0].lstrip("# ").strip() if md.stat().st_size else md.stem
    page.write_text(f'<!doctype html><html lang="en"><head><meta charset="utf-8">'
                    f'<meta name="viewport" content="width=device-width,initial-scale=1"><title>{html.escape(title)}</title>'
                    f'<style>{PAGE_CSS}</style></head><body><main><nav><a href="{back}">&larr; Dashboard</a> &middot; '
                    f'<a href="{md.name}">raw .md</a></nav>{body}</main></body></html>')
    return page


def report_links(out: Path, per_group=8) -> str:
    """Render all report markdown to HTML and return the dashboard's 'Reports' card."""
    cols = []
    for title, pattern in REPORT_GROUPS:
        files = sorted(out.glob(pattern), key=lambda p: str(p), reverse=True)
        items = []
        for md in files[:per_group]:
            pg = render_md(md, out)
            label = md.parent.name if md.name == "dossier.md" else md.stem.replace("analysis_", "")
            items.append(f'<li><a href="{pg.relative_to(out)}">{html.escape(label)}</a> '
                         f'<a class="raw" href="{md.relative_to(out)}">md</a></li>')
        for md in files[per_group:]:  # keep older pages rendered too
            render_md(md, out)
        folder = Path(pattern).parent
        more = (f'<li class="muted"><a href="{folder}/">all {len(files)} &rarr;</a></li>'
                if len(files) > per_group and str(folder) != "." else "")
        cols.append(f'<div><h3>{title}</h3><ul>{"".join(items) or "<li class=muted>none yet</li>"}{more}</ul></div>')
    return f'<div class="card links"><h2>Reports</h2><div class="lgrid">{"".join(cols)}</div></div>'


def generate_reports(db_path: str = None, config_path: str = None, date_str: str = None, out_dir: str = None, banner: str = ""):
    db_file = Path(db_path) if db_path else db.DEFAULT_DB
    cfg_file = Path(config_path) if config_path else (db.ROOT / "config" / "paper.json")
    if not cfg_file.exists():
        fallback_cfg = db_file.parent.parent / "config" / "paper.json"
        if fallback_cfg.exists():
            cfg_file = fallback_cfg
    out = Path(out_dir) if out_dir else (db.ROOT / "reports")
    out.mkdir(parents=True, exist_ok=True)
    cfg = json.loads(cfg_file.read_text()) if cfg_file.exists() else {"capital": 500000}
    cap = cfg["capital"]
    conn = db.connect(db_file)
    row = conn.execute("SELECT MAX(run_date) FROM runs WHERE status='OK'").fetchone()
    d = date_str or (row[0] if row else None)
    if d:
        daily = out / f"{d}.md"
        daily.write_text(daily_markdown(conn, d, cap))
        shutil.copy(daily, out / "latest.md")  # stable link for README
        render_md(out / "latest.md", out)
    links = report_links(out)
    banner_html = (f"<div class='banner'>{html.escape(banner)} <a href='../dashboard.html'>Back to the official "
                   f"dashboard</a></div>") if banner else ""
    (out / "dashboard.html").write_text(dashboard_html(conn, cap).replace("{{LINKS}}", links)
                                        .replace("{{BANNER}}", banner_html)
                                        .replace("{{PLAN}}", plan_html(conn, d, cap, out, cfg.get("tradingview_layout_url"))))
    print(f"report -> {out / (str(d) + '.md')}\ndashboard -> {out / 'dashboard.html'}")


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", default=str(db.DEFAULT_DB))
    ap.add_argument("--config", default=str(db.ROOT / "config" / "paper.json"))
    ap.add_argument("--date")
    ap.add_argument("--out", default=str(db.ROOT / "reports"))
    ap.add_argument("--banner", default="", help="highlighted note at the top (used for preview pages)")
    a = ap.parse_args(argv)
    generate_reports(a.db, a.config, a.date, a.out, a.banner)


if __name__ == "__main__":
    main()
