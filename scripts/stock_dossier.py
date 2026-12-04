"""Build an expert-review dossier for shortlisted stocks: charts (PNG) + fact sheet (md/json).
Input for the `stock-review` skill (Claude reads the charts and facts, then grades each stock).

    python scripts/stock_dossier.py                      # shortlist from latest paper-DB signals + open positions
    python scripts/stock_dossier.py --symbols RAYMOND RADICO
    python scripts/stock_dossier.py --top 8 --no-fundamentals

Output: reports/dossier/<date>/{SYM}_daily.png, {SYM}_weekly.png, dossier.md, dossier.json
"""
from __future__ import annotations

import argparse
import json
import math
import sys
import warnings
from datetime import date
from pathlib import Path

import numpy as np
import pandas as pd

warnings.filterwarnings("ignore")
sys.path.insert(0, str(Path(__file__).resolve().parent))
import paper_db as db  # noqa: E402
import vcp_analyzer as va  # noqa: E402

ROOT = db.ROOT
SETUP_ACTIONS = ("BUY", "BUY (weak vol)", "WAIT-TRIGGER", "HOLD-ONLY", "EXTENDED")


# ------------------------------------------------------------------ shortlist
def shortlist(conn, top: int) -> tuple[list[str], dict, str | None]:
    d = conn.execute("SELECT MAX(run_date) FROM signals").fetchone()[0]
    held = [r[0] for r in conn.execute("SELECT symbol FROM trades WHERE status='OPEN'")]
    held += [r[0] for r in conn.execute("SELECT symbol FROM orders WHERE status='OPEN'") if r[0] not in held]
    if not d:
        rep = sorted((ROOT / "data").glob("vcp_report_*.csv"))
        if not rep:
            return held, {}, None
        df = pd.read_csv(rep[-1])
        df = df[df.action.isin(SETUP_ACTIONS)]
        return list(dict.fromkeys(held + df.symbol.head(top).tolist())), {}, rep[-1].stem[-10:]
    sig = pd.read_sql_query("SELECT * FROM signals WHERE run_date=?", conn, params=(d,))
    order = {a: i for i, a in enumerate(SETUP_ACTIONS)}
    setups = sig[sig.action.isin(SETUP_ACTIONS)].copy()
    setups["_o"] = setups.action.map(order)
    setups = setups.sort_values(["_o", "vcp_score", "rs"], ascending=[True, False, False])
    # near-misses worth a human/AI look: perfect trend, decent base, flagged WATCH
    near = sig[(sig.action == "WATCH") & (sig.tt == "8/8") & (sig.vcp_score >= 3)].sort_values("rs", ascending=False)
    picks = list(dict.fromkeys(held + setups.symbol.tolist() + near.symbol.head(3).tolist()))
    return picks[:max(top, len(held))], {r.symbol: r._asdict() for r in sig.itertuples()}, d


# ------------------------------------------------------------------ metrics
def base_count(df: pd.DataFrame, min_len=25) -> int:
    """Approx. number of bases broken out of since the 200-SMA last turned up (late-stage = riskier)."""
    c = df["Close"]
    s200 = c.rolling(200).mean()
    rising = (s200.diff(20) > 0)
    if not rising.any():
        return 0
    start = rising[~rising].index[-1] if (~rising).any() else rising.index[0]
    seg = df.loc[start:]
    count, hi, since = 0, -np.inf, 0
    for h in seg["High"]:
        if h > hi:
            if since >= min_len and hi > -np.inf:
                count += 1
            hi, since = h, 0
        else:
            since += 1
    return count


def tech_facts(sym: str, df: pd.DataFrame, bench: pd.DataFrame) -> dict:
    c, v = df["Close"], df["Volume"]
    px = float(c.iloc[-1])
    sma = {n: float(c.rolling(n).mean().iloc[-1]) for n in (50, 150, 200)}
    ema = {n: float(c.ewm(span=n).mean().iloc[-1]) for n in (10, 21)}
    hi52, lo52 = float(df["High"].iloc[-252:].max()), float(df["Low"].iloc[-252:].min())
    v50 = v.rolling(50).mean()
    chg = c.pct_change()
    last50 = df.iloc[-50:]
    up = last50[chg.iloc[-50:] > 0]
    dn = last50[chg.iloc[-50:] < 0]
    acc = int(((chg.iloc[-50:] >= 0.01) & (v.iloc[-50:] > 1.25 * v50.iloc[-50:])).sum())
    dist = int(((chg.iloc[-50:] <= -0.01) & (v.iloc[-50:] > 1.25 * v50.iloc[-50:])).sum())
    wk = df.resample("W-FRI").agg({"Close": "last"}).dropna()
    last3 = wk["Close"].iloc[-3:]
    b = bench["Close"].reindex(c.index).ffill()
    rsl = c / b
    rsl_hi = float(rsl.iloc[-252:].max())
    vcp = va.find_vcp(df)
    base_hi = vcp.get("pivot")
    atr = float(((df["High"] - df["Low"]).rolling(20).mean() / c).iloc[-1] * 100)
    return {
        "close": round(px, 2),
        "pct_vs_sma50": round((px / sma[50] - 1) * 100, 1), "pct_vs_sma150": round((px / sma[150] - 1) * 100, 1),
        "pct_vs_sma200": round((px / sma[200] - 1) * 100, 1),
        "sma200_rising_days": int((c.rolling(200).mean().diff() > 0).iloc[-60:].sum()),
        "pct_vs_ema21": round((px / ema[21] - 1) * 100, 1), "pct_vs_ema10": round((px / ema[10] - 1) * 100, 1),
        "pct_from_52w_high": round((px / hi52 - 1) * 100, 1), "pct_above_52w_low": round((px / lo52 - 1) * 100, 1),
        "prior_advance_pct": round((base_hi / lo52 - 1) * 100, 1) if base_hi else None,
        "base_days": vcp.get("base_days"), "contractions_pct": vcp.get("contractions"),
        "pivot": round(base_hi, 2) if base_hi else None,
        "last_contraction_low": round(vcp["last_low"], 2) if vcp.get("last_low") else None,
        "vcp_detector": vcp.get("reason"), "approx_base_count": base_count(df),
        "updown_vol_ratio_50d": round(float(up["Volume"].sum() / max(dn["Volume"].sum(), 1)), 2),
        "accumulation_days_50d": acc, "distribution_days_50d": dist,
        "vol_last10_vs_50d": round(float(v.iloc[-10:].mean() / v50.iloc[-1]), 2),
        "vol_today_vs_50d": round(float(v.iloc[-1] / v50.iloc[-1]), 2),
        "close_range_10d_pct": round(float((c.iloc[-10:].max() / c.iloc[-10:].min() - 1) * 100), 1),
        "weekly_tight_3wk_pct": round(float((last3.max() / last3.min() - 1) * 100), 1),
        "atr20_pct": round(atr, 2),
        "rs_line_at_52w_high": bool(rsl.iloc[-1] >= 0.98 * rsl_hi),
        "rs_line_leads_price": bool(rsl.iloc[-1] >= 0.98 * rsl_hi and px < 0.97 * hi52),
        "outperf_vs_nifty500_3m_pct": round(float((c.iloc[-1] / c.iloc[-63] - b.iloc[-1] / b.iloc[-63]) * 100), 1),
        "outperf_vs_nifty500_6m_pct": round(float((c.iloc[-1] / c.iloc[-126] - b.iloc[-1] / b.iloc[-126]) * 100), 1),
        "avg_turnover_50d_cr": round(float((c * v).iloc[-50:].mean() / 1e7), 1),
    }


def fundamentals(sym: str) -> dict:
    import yfinance as yf
    out: dict = {}
    try:
        t = yf.Ticker(f"{sym}.NS")
        info = t.info or {}
        out.update({
            "name": info.get("longName"), "sector": info.get("sector"), "industry": info.get("industry"),
            "mcap_cr": round(info["marketCap"] / 1e7) if info.get("marketCap") else None,
            "pe_ttm": round(info["trailingPE"], 1) if info.get("trailingPE") else None,
            "roe_pct": round(info["returnOnEquity"] * 100, 1) if info.get("returnOnEquity") else None,
            "debt_to_equity": round(info["debtToEquity"] / 100, 2) if info.get("debtToEquity") else None,
            "promoter_pct_approx": round(info["heldPercentInsiders"] * 100, 1) if info.get("heldPercentInsiders") else None,
            "institutions_pct": round(info["heldPercentInstitutions"] * 100, 1) if info.get("heldPercentInstitutions") else None,
        })
        q = t.quarterly_income_stmt
        if q is not None and not q.empty:
            q = q[sorted(q.columns)]  # oldest -> newest
            rows = {}
            for lab, key in (("revenue_cr", "Total Revenue"), ("net_income_cr", "Net Income"), ("eps", "Diluted EPS")):
                if key in q.index:
                    s = q.loc[key].astype(float)
                    rows[lab] = [None if math.isnan(x) else round(x / 1e7, 1) if lab != "eps" else round(x, 2) for x in s]
            out["quarters"] = [c.strftime("%Y-%m") for c in q.columns]
            out.update(rows)

            cols = list(q.columns)

            def yoy(lst, k):  # quarter k from the end vs the SAME calendar quarter a year earlier (matched by date)
                if not lst or len(cols) < k:
                    return None
                cur = cols[-k]
                prev = [i for i, c in enumerate(cols) if c.year == cur.year - 1 and c.month == cur.month]
                if not prev or lst[-k] is None or not lst[prev[0]] or lst[prev[0]] <= 0:
                    return None
                return round((lst[-k] / lst[prev[0]] - 1) * 100, 1)
            for lab in ("revenue_cr", "net_income_cr", "eps"):
                if lab in rows:
                    out[f"{lab.split('_')[0]}_yoy_latest_pct"] = yoy(rows[lab], 1)
                    out[f"{lab.split('_')[0]}_yoy_prev_pct"] = yoy(rows[lab], 2)
            if "revenue_cr" in rows and "net_income_cr" in rows:
                out["net_margin_pct"] = [round(n / r * 100, 1) if r and n is not None else None
                                         for n, r in zip(rows["net_income_cr"], rows["revenue_cr"])]
        cal = t.calendar or {}
        ed = cal.get("Earnings Date") if isinstance(cal, dict) else None
        out["next_earnings_date"] = str(ed[0]) if ed else None
    except Exception as e:  # yfinance fundamentals are best-effort
        out["error"] = str(e)[:150]
    return out


# ------------------------------------------------------------------ charts
def charts(sym: str, df: pd.DataFrame, bench: pd.DataFrame, facts: dict, outdir: Path):
    import matplotlib
    matplotlib.use("Agg")
    import mplfinance as mpf
    style = mpf.make_mpf_style(base_mpf_style="yahoo", gridstyle=":", facecolor="white",
                               rc={"font.size": 9})
    d = df.iloc[-190:]
    c = df["Close"]
    adds = [mpf.make_addplot(c.rolling(n).mean().iloc[-190:], color=col, width=1.1)
            for n, col in ((50, "#2a78d6"), (150, "#eb6834"), (200, "#e34948"))]
    adds.append(mpf.make_addplot(c.ewm(span=21).mean().iloc[-190:], color="#1baf7a", width=0.9, linestyle="--"))
    rsl = (c / bench["Close"].reindex(c.index).ffill()).iloc[-190:]
    adds.append(mpf.make_addplot(rsl, panel=2, color="#6250d6", width=1.1, ylabel="RS line"))
    adds.append(mpf.make_addplot(df["Volume"].rolling(50).mean().iloc[-190:], panel=1, color="#898781", width=0.9))
    hl = [x for x in (facts.get("pivot"), facts.get("last_contraction_low")) if x]
    kw = dict(hlines=dict(hlines=hl, colors=["#008300", "#d03b3b"][:len(hl)], linestyle="--", linewidths=0.9)) if hl else {}
    mpf.plot(d, type="candle", style=style, volume=True, addplot=adds, panel_ratios=(5, 1.5, 1.2),
             title=f"\n{sym} daily  (SMA50 blue / 150 orange / 200 red, EMA21 green dashed; pivot & stop dashed)",
             figsize=(13, 8), tight_layout=True, savefig=dict(fname=outdir / f"{sym}_daily.png", dpi=90), **kw)
    w = df.resample("W-FRI").agg({"Open": "first", "High": "max", "Low": "min", "Close": "last",
                                  "Volume": "sum"}).dropna()
    wadds = [mpf.make_addplot(w["Close"].rolling(n).mean().iloc[-104:], color=col, width=1.1)
             for n, col in ((10, "#2a78d6"), (30, "#eb6834"), (40, "#e34948"))]
    mpf.plot(w.iloc[-104:], type="candle", style=style, volume=True, addplot=wadds,
             title=f"\n{sym} weekly 2y  (10w blue / 30w orange / 40w red)", figsize=(13, 6.5), tight_layout=True,
             savefig=dict(fname=outdir / f"{sym}_weekly.png", dpi=80))


# ------------------------------------------------------------------ main
def md_block(sym, f, sig) -> str:
    t, fu = f["tech"], f.get("fund", {})
    L = [f"## {sym} - {fu.get('name') or ''}", ""]
    if sig:
        L.append(f"**Script signal:** {sig.get('action')} · pivot {sig.get('pivot')} · entry {sig.get('entry')} · stop "
                 f"{sig.get('stop')} ({sig.get('stop_pct')}%) · TT {sig.get('tt')} · RS {sig.get('rs')} · "
                 f"vcp_score {sig.get('vcp_score')} · {sig.get('note')}")
    if f.get("held"):
        h = f["held"]
        L += ["", f"**HELD in paper account:** {h['qty_open']} @ {h['entry_price']} since {h['entry_date']} · stop "
                  f"{h['current_stop']} ({h['stop_reason']}) · pivot {h['pivot']}"
                  + (f" · 8-week hold till {h['hold_until']}" if h.get("hold_until") else "")]
    L += ["", f"![{sym} daily]({sym}_daily.png)", "", f"![{sym} weekly]({sym}_weekly.png)", "",
          "| technical | value |", "|---|---|"]
    L += [f"| {k} | {v} |" for k, v in t.items()]
    if fu:
        L += ["", "| fundamental | value |", "|---|---|"]
        L += [f"| {k} | {v} |" for k, v in fu.items() if k != "name"]
    return "\n".join(L)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--symbols", nargs="*")
    ap.add_argument("--top", type=int, default=10)
    ap.add_argument("--db", default=str(db.DEFAULT_DB))
    ap.add_argument("--no-fundamentals", action="store_true")
    ap.add_argument("--no-charts", action="store_true")
    ap.add_argument("--charts-only", action="store_true",
                    help="only (re)draw PNGs, keep dossier.md/json (used by the daily job for the trade-plan cards)")
    a = ap.parse_args()
    conn = db.connect(a.db)
    if a.symbols:
        syms, sigs, sig_date = a.symbols, {}, None
        d = conn.execute("SELECT MAX(run_date) FROM signals").fetchone()[0]
        if d:
            sigs = {r["symbol"]: dict(r) for r in conn.execute("SELECT * FROM signals WHERE run_date=?", (d,))}
    else:
        syms, sigs, sig_date = shortlist(conn, a.top)
    if not syms:
        sys.exit("nothing to review: no signals/report yet - run ./run.sh or the paper job first")
    held = {r["symbol"]: dict(r) for r in conn.execute("SELECT * FROM trades WHERE status='OPEN'")}
    data = va.download(syms)
    _, bench, state = va.market_health()
    outdir = ROOT / "reports" / "dossier" / str(date.today())
    outdir.mkdir(parents=True, exist_ok=True)
    result = {"date": str(date.today()), "signals_date": sig_date, "market_state": state,
              "nifty500_close": round(float(bench["Close"].iloc[-1]), 1), "stocks": {}}
    blocks = []
    for s in syms:
        if s not in data or len(data[s]) < 260:
            print(f"skip {s}: not enough data")
            continue
        df = data[s]
        f = {"tech": tech_facts(s, df, bench)}
        if not a.no_fundamentals and not a.charts_only:
            f["fund"] = fundamentals(s)
        if s in held:
            h = held[s]
            f["held"] = {k: h[k] for k in ("entry_date", "entry_price", "qty_open", "current_stop", "stop_reason",
                                            "pivot", "hold_until")}
        if not a.no_charts:
            charts(s, df, bench, f["tech"], outdir)
        result["stocks"][s] = {**f, "signal": sigs.get(s)}
        blocks.append(md_block(s, f, sigs.get(s)))
        print(f"ok {s}")
    if a.charts_only:
        print(f"charts -> {outdir}")
        return
    head = (f"# Dossier {date.today()} (signals of {sig_date})\n\nMarket (Nifty 500): **{state}** · close "
            f"{result['nifty500_close']}\n\n")
    (outdir / "dossier.md").write_text(head + "\n\n".join(blocks) + "\n")
    (outdir / "dossier.json").write_text(json.dumps(result, indent=1, default=str))
    print(f"\ndossier -> {outdir}/dossier.md ({len(blocks)} stocks; charts in same folder)")


if __name__ == "__main__":
    main()
