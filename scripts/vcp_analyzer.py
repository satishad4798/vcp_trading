"""Minervini VCP analyzer for NSE stocks.

Usage:
  python scripts/vcp_analyzer.py                       # uses data/screener_sam47.csv
  python scripts/vcp_analyzer.py --symbols TCS INFY    # ad-hoc list
  python scripts/vcp_analyzer.py --holdings data/holdings.csv   # HOLD/SELL review
  options: --capital 1000000 --risk-pct 1.0

holdings.csv columns: symbol,entry_price,qty,entry_date[,stop]

Output: console table + data/vcp_report_<date>.csv
See .claude/skills/vcp-trading/SKILL.md for the rules this implements.
"""
from __future__ import annotations

import argparse
import math
import warnings
from datetime import date
from pathlib import Path

import numpy as np
import pandas as pd
try:
    import yfinance as yf
except ImportError:
    yf = None

try:
    from yahoo_fetch import download as yf_download
except ImportError:
    try:
        from scripts.yahoo_fetch import download as yf_download
    except ImportError:
        yf_download = None

warnings.filterwarnings("ignore")
ROOT = Path(__file__).resolve().parent.parent
BENCH = "^CRSLDX"       # Nifty 500
BENCH_FALLBACK = "^NSEI"  # Nifty 50

# ---------------- parameters (see SKILL.md) ----------------
MAX_FIRST_CONTRACTION = 0.35   # first pullback deeper than 35% = not a VCP
MAX_LAST_CONTRACTION = 0.12    # final contraction must be tight
MIN_CONTRACTIONS = 2
BASE_MIN_DAYS = 20             # ~4 weeks
BASE_MAX_DAYS = 260            # ~1 year
ZIGZAG_PCT = 0.04              # swing threshold for contraction detection (raised for volatile names)
MAX_STOP_PCT = 0.08            # Minervini: never risk more than 7-8%
BUY_ZONE_PCT = 0.05            # buyable up to 5% above pivot
BREAKOUT_VOL_MULT = 1.4        # breakout volume vs 50d avg
PARAM_NAMES = ["MAX_FIRST_CONTRACTION", "MAX_LAST_CONTRACTION", "MIN_CONTRACTIONS", "BASE_MIN_DAYS",
               "BASE_MAX_DAYS", "ZIGZAG_PCT", "MAX_STOP_PCT", "BUY_ZONE_PCT", "BREAKOUT_VOL_MULT"]


def get_params() -> dict:
    return {k: globals()[k] for k in PARAM_NAMES}


def apply_params(overrides: dict | None):
    """Override strategy constants (e.g. from config/paper.json)."""
    for k, v in (overrides or {}).items():
        if k not in PARAM_NAMES:
            raise KeyError(f"unknown strategy param {k}")
        globals()[k] = v


def download(symbols: list[str], period="2y") -> dict[str, pd.DataFrame]:
    out: dict[str, pd.DataFrame] = {}
    remaining = list(symbols)

    if yf_download is not None:
        try:
            res = yf_download(remaining, period=period)
            for sym, df in res.items():
                if len(df) > 60:
                    out[sym] = df
            remaining = [s for s in symbols if s not in out]
        except Exception:
            pass

    if remaining and yf is not None:
        tickers = [s if s.startswith("^") else f"{s}.NS" for s in remaining]
        try:
            raw = yf.download(tickers, period=period, interval="1d", auto_adjust=True,
                              group_by="ticker", progress=False, threads=True)
            for sym, t in zip(remaining, tickers):
                try:
                    df = raw[t] if isinstance(raw.columns, pd.MultiIndex) else raw
                    df = df.dropna(subset=["Close"])
                    if len(df) > 60:
                        out[sym] = df
                except KeyError:
                    pass
        except Exception:
            pass

    return out


def zigzag(high: pd.Series, low: pd.Series, pct: float):
    """Return list of (idx, price, 'H'/'L') swing points."""
    pts = []
    trend = None
    ext_i, ext_p = 0, high.iloc[0]
    lo_i, lo_p = 0, low.iloc[0]
    for i in range(1, len(high)):
        h, l = high.iloc[i], low.iloc[i]
        if trend in (None, "up"):
            if h >= ext_p:
                ext_i, ext_p = i, h
            elif l <= ext_p * (1 - pct):
                pts.append((ext_i, ext_p, "H"))
                trend = "down"
                lo_i, lo_p = i, l
                continue
        if trend == "down":
            if l <= lo_p:
                lo_i, lo_p = i, l
            elif h >= lo_p * (1 + pct):
                pts.append((lo_i, lo_p, "L"))
                trend = "up"
                ext_i, ext_p = i, h
    # open leg
    if trend == "down":
        pts.append((lo_i, lo_p, "L"))
    else:
        pts.append((ext_i, ext_p, "H"))
    return pts


def trend_template(df: pd.DataFrame, rs_pct: float) -> tuple[int, list[str]]:
    c = df["Close"]
    sma50, sma150, sma200 = (c.rolling(n).mean() for n in (50, 150, 200))
    px = c.iloc[-1]
    hi52, lo52 = df["High"].iloc[-252:].max(), df["Low"].iloc[-252:].min()
    s200_prev = sma200.iloc[-22] if len(sma200.dropna()) > 22 else np.nan
    checks = {
        "px>150&200": px > sma150.iloc[-1] and px > sma200.iloc[-1],
        "150>200": sma150.iloc[-1] > sma200.iloc[-1],
        "200 rising 1m": sma200.iloc[-1] > s200_prev,
        "50>150&200": sma50.iloc[-1] > sma150.iloc[-1] and sma50.iloc[-1] > sma200.iloc[-1],
        "px>50": px > sma50.iloc[-1],
        ">=30% above 52wL": px >= lo52 * 1.30,
        "within 25% of 52wH": px >= hi52 * 0.75,
        "RS>=70": rs_pct >= 70,
    }
    failed = [k for k, v in checks.items() if not v]
    return 8 - len(failed), failed


def rs_score(c: pd.Series) -> float:
    """IBD-style weighted 12m performance (40% last quarter)."""
    def roc(n):
        return c.iloc[-1] / c.iloc[-n] - 1 if len(c) > n else np.nan
    return 0.4 * roc(63) + 0.2 * roc(126) + 0.2 * roc(189) + 0.2 * roc(252)


def merge_contractions(cons: list[dict]) -> list[dict]:
    """Merge noise: if a later pullback is deeper (relative to the earlier high) than an
    earlier one, the earlier wiggle was part of a bigger contraction. Repeat until depths
    are non-increasing -> the classic VCP 'T' sequence (e.g. 25% -> 12% -> 6%)."""
    cons = [dict(c) for c in cons]
    changed = True
    while changed and len(cons) > 1:
        changed = False
        for k in range(1, len(cons)):
            a, b = cons[k - 1], cons[k]
            if b["depth"] > a["depth"] * 1.1 or b["lo"] < a["lo"]:
                hi_i, hi = (a["hi_i"], a["hi"]) if a["hi"] >= b["hi"] else (b["hi_i"], b["hi"])
                lo_i, lo = (a["lo_i"], a["lo"]) if a["lo"] <= b["lo"] else (b["lo_i"], b["lo"])
                cons[k - 1:k + 1] = [{"hi_i": hi_i, "hi": hi, "lo_i": lo_i, "lo": lo, "depth": 1 - lo / hi}]
                changed = True
                break
    return cons


def _breakout_index(df: pd.DataFrame, lookback=25) -> int | None:
    """Index of first close above the prior 1-year high within the last `lookback` days."""
    if len(df) < 300:
        return None
    prior_hi = df["High"].iloc[-(BASE_MAX_DAYS + lookback):-lookback].max()
    recent = df["Close"].iloc[-lookback:]
    above = np.where(recent.values > prior_hi)[0]
    return len(df) - lookback + int(above[0]) if len(above) else None


def find_vcp(df: pd.DataFrame, _depth=0) -> dict:
    """Locate the base (from highest high of the last year) and measure contractions."""
    win = df.iloc[-BASE_MAX_DAYS:]
    hi_pos = int(np.argmax(win["High"].values))
    base = win.iloc[hi_pos:]
    res = {"valid": False, "base_days": len(base), "contractions": [], "reason": ""}
    atr_pct = ((df["High"] - df["Low"]).rolling(20).mean() / df["Close"]).iloc[-1]
    zz_pct = max(ZIGZAG_PCT, 1.2 * atr_pct)
    if len(base) < BASE_MIN_DAYS:
        # At/near new highs: evaluate the base the stock just broke out of.
        bi = _breakout_index(df)
        if bi is not None and _depth == 0:
            prior = find_vcp(df.iloc[:bi], _depth=1)
            prior["breakout_days_ago"] = len(df) - bi
            prior["reason"] = f"broke out {len(df)-bi}d ago from: " + prior["reason"]
            prior["vol_dryup"] = prior.get("vol_dryup")
            return prior
        res["reason"] = (f"at new highs ({len(base)}d) without a clean prior base - "
                         "wait for a new 3-6 wk base or a low-volume pullback to 10/21 EMA")
        res["pivot"] = win["High"].iloc[hi_pos]
        return res
    pts = zigzag(base["High"], base["Low"], zz_pct)
    raw = []
    for i, (bi, bp, bt) in enumerate(pts):
        if bt == "H":
            nxt = [p for p in pts[i + 1:] if p[2] == "L"]
            if nxt:
                li, lp, _ = nxt[0]
                raw.append({"hi_i": bi, "hi": bp, "lo_i": li, "lo": lp, "depth": 1 - lp / bp})
    cons = merge_contractions(raw)
    if not cons:
        res["reason"] = "no contractions found"
        res["pivot"] = base["High"].max()
        return res
    depths = [x["depth"] for x in cons]
    res["contractions"] = [round(float(d) * 100, 1) for d in depths]
    res["contraction_windows"] = [
        {
            "label": f"C{idx + 1}",
            "start_date": base.index[x["hi_i"]].strftime("%Y-%m-%d"),
            "end_date": base.index[x["lo_i"]].strftime("%Y-%m-%d"),
            "hi": round(float(x["hi"]), 2),
            "lo": round(float(x["lo"]), 2),
            "depth_pct": round(float(x["depth"]) * 100, 1),
        }
        for idx, x in enumerate(cons)
    ]
    last = cons[-1]
    pivot = last["hi"]          # high of the last completed contraction
    last_low = last["lo"]       # its low = structural stop
    res.update(pivot=float(pivot), last_low=float(last_low), depths=depths)

    vol = df["Volume"]
    v50 = vol.rolling(50).mean().iloc[-1]
    # dry-up measured over the final contraction (min 5 days, max 10)
    n = int(min(10, max(5, len(base) - last["hi_i"])))
    res["vol_dryup"] = round(float(vol.iloc[-n:].mean() / v50), 2) if v50 else np.nan

    problems = []
    if len(cons) < MIN_CONTRACTIONS:
        problems.append(f"only {len(cons)} contraction")
    if depths[0] > MAX_FIRST_CONTRACTION:
        problems.append(f"first pullback {depths[0]*100:.0f}% too deep")
    if depths[-1] > MAX_LAST_CONTRACTION:
        problems.append(f"last contraction {depths[-1]*100:.0f}% not tight")
    if res["vol_dryup"] > 1.0:
        problems.append("no volume dry-up")
    res["valid"] = not problems
    res["reason"] = "; ".join(problems) if problems else f"VCP {len(cons)}T ok"
    res["score"] = int(min(len(cons), 4) >= 2) + (depths[-1] <= 0.10) + (depths[-1] <= 0.06) \
        + (res["vol_dryup"] < 0.8) + (depths[0] <= 0.25)
    res["score"] = int(res["score"])
    return res


def decide(sym, df, rs_pct, capital, risk_pct, market_ok):
    c = df["Close"]
    px = float(c.iloc[-1])
    tt_score, tt_failed = trend_template(df, rs_pct)
    vcp = find_vcp(df)
    vol = df["Volume"]
    vol_ratio = float(vol.iloc[-1] / vol.rolling(50).mean().iloc[-1])
    pivot = float(vcp.get("pivot", np.nan))
    entry = round(pivot * 1.001, 2)  # buy-stop just above pivot
    struct_stop = vcp.get("last_low", np.nan)
    cap_stop = entry * (1 - MAX_STOP_PCT)
    stop = round(max(struct_stop, cap_stop) if not math.isnan(struct_stop) else cap_stop, 2)
    risk = entry - stop
    dist = px / pivot - 1
    above = (c.iloc[-15:] > pivot).values[::-1]
    bo_days = int(np.argmin(above)) if not above.all() else 15  # consecutive closes above pivot
    if dist > 0 and bo_days > 0:
        vol_ratio = float((vol.iloc[-bo_days:] / vol.rolling(50).mean().iloc[-bo_days:]).max())  # best breakout-day volume

    if vcp.get("breakout_days_ago") is not None and vcp["valid"]:
        vcp_note = f" (broke out {vcp['breakout_days_ago']}d ago)"
    else:
        vcp_note = ""
    if tt_score < 7:
        action = "AVOID"
        note = "fails trend template: " + ", ".join(tt_failed)
    elif not vcp["valid"]:
        action = "WATCH"
        note = vcp["reason"]
    elif dist > BUY_ZONE_PCT:
        action = "EXTENDED"
        note = f"{dist*100:.1f}% above pivot{vcp_note} - don't chase, wait for next base/pullback to 10/21 EMA"
    elif dist >= 0 and bo_days > 5:
        action = "HOLD-ONLY"
        note = f"broke out {bo_days}d ago - only add on pullback to 10/21 EMA holding above pivot {pivot:.2f}"
    elif dist >= 0:
        if vol_ratio >= BREAKOUT_VOL_MULT:
            action = "BUY"
            note = f"in buy zone, broke out {bo_days}d ago on {vol_ratio:.1f}x vol"
        else:
            action = "BUY (weak vol)"
            note = f"in buy zone (bo {bo_days}d ago) but breakout vol only {vol_ratio:.1f}x - starter/half size"
    elif dist >= -0.06:
        action = "WAIT-TRIGGER"
        note = f"set buy-stop at {entry} ({-dist*100:.1f}% away); needs >= {BREAKOUT_VOL_MULT}x volume"
    else:
        action = "WATCH"
        note = f"{-dist*100:.1f}% below pivot - setup still forming"
    if not market_ok and action.startswith(("BUY", "WAIT")):
        note += " | MARKET WEAK: halve size"

    if action.startswith("BUY"):
        entry = round(px, 2)
        stop = round(max(stop, entry * (1 - MAX_STOP_PCT)), 2)
        risk = entry - stop
    risk_amt = capital * risk_pct / 100
    qty = int(risk_amt // risk) if risk > 0 else 0
    qty = min(qty, int(capital * 0.25 // entry))  # max 25% of capital in one name
    return {
        "symbol": sym, "action": action, "close": round(px, 2), "pivot": round(pivot, 2),
        "entry": entry, "stop": stop, "stop_%": round(risk / entry * 100, 1),
        "t1_2R": round(entry + 2 * risk, 2), "t2_3R": round(entry + 3 * risk, 2),
        "qty": qty, "tt": f"{tt_score}/8", "rs": round(rs_pct), "contractions_%": vcp["contractions"],
        "vol_dryup": vcp.get("vol_dryup"), "vol_today": round(vol_ratio, 2),
        "base_days": vcp["base_days"], "bo_days": bo_days if dist > 0 else 0, "vcp_score": vcp.get("score", 0), "note": note,
    }


def review_holding(sym, df, entry_price, entry_date, stop=None):
    c = df["Close"]
    px = float(c.iloc[-1])
    ema10, ema21 = c.ewm(span=10).mean(), c.ewm(span=21).mean()
    sma50 = c.rolling(50).mean()
    gain = px / entry_price - 1
    init_stop = stop or entry_price * (1 - MAX_STOP_PCT)
    # trailing stop logic
    if gain >= 0.20:
        trail = float(ema21.iloc[-1])  # 21 EMA trail once +20%
    elif gain >= 0.10:
        trail = max(entry_price, init_stop)  # move to breakeven at +10%
    else:
        trail = init_stop
    reasons = []
    action = "HOLD"
    if px <= trail:
        action, reasons = "SELL", [f"close {px:.2f} <= trailing stop {trail:.2f}"]
    elif px < sma50.iloc[-1] and c.iloc[-2] < sma50.iloc[-2]:
        action, reasons = "SELL", ["2 closes below 50 SMA"]
    elif gain >= 0.20 and (px / c.iloc[-15] - 1) > 0.25:
        action, reasons = "SELL PART", ["climax run (+25% in 3 wks) - book 1/3 to 1/2"]
    elif gain >= 0.20:
        action, reasons = "HOLD / BOOK PART", ["+20%: book 1/3, trail rest on 21 EMA"]
    elif px < ema21.iloc[-1]:
        reasons = ["below 21 EMA - tighten, watch closely"]
    return {"symbol": sym, "action": action, "close": round(px, 2), "entry": entry_price,
            "gain_%": round(gain * 100, 1), "trail_stop": round(trail, 2), "note": "; ".join(reasons)}


def market_state_from(bdf: pd.DataFrame | None) -> str:
    if bdf is None or len(bdf) < 200:
        return "UNKNOWN"
    c = bdf["Close"]
    px, s50, s200 = c.iloc[-1], c.rolling(50).mean().iloc[-1], c.rolling(200).mean().iloc[-1]
    if px > s50 > s200:
        return "STRONG"
    if px > s50 and px > s200:
        return "RECOVERING"
    return "WEAK"


def market_health(period="2y"):
    """Returns (name, df, state) where state in STRONG / RECOVERING / WEAK."""
    for b in (BENCH, BENCH_FALLBACK):
        d = download([b], period=period).get(b)
        if d is not None:
            return b, d, market_state_from(d)
    return None, None, "UNKNOWN"


ACTION_ORDER = {"BUY": 0, "BUY (weak vol)": 1, "WAIT-TRIGGER": 2, "HOLD-ONLY": 3, "EXTENDED": 3, "WATCH": 4, "AVOID": 5}


def analyze_universe(data: dict[str, pd.DataFrame], bdf: pd.DataFrame | None, state: str,
                     capital: float, risk_pct: float) -> pd.DataFrame:
    """Run trend template + VCP + decision on pre-downloaded data. Returns ranked report."""
    market_ok = state in ("STRONG", "RECOVERING", "UNKNOWN")
    data = {s: d for s, d in data.items() if len(d) > 200}
    if not data:
        return pd.DataFrame()
    vals = pd.Series({s: rs_score(d["Close"]) for s, d in data.items()})
    bench_rs = rs_score(bdf["Close"]) if bdf is not None else 0
    # RS proxy: percentile within universe blended with outperformance vs index
    pct = vals.rank(pct=True) * 100
    rs_pct = {s: (pct[s] * 0.5 + (75 if vals[s] > bench_rs else 25) * 0.5) if not np.isnan(vals[s]) else 0
              for s in vals.index}
    rows = []
    for s, d in data.items():
        try:
            rows.append(decide(s, d, rs_pct[s], capital, risk_pct, market_ok))
        except Exception as e:  # one bad series shouldn't kill the run
            rows.append({"symbol": s, "action": "ERROR", "note": str(e)[:120]})
    rep = pd.DataFrame(rows)
    rep["_o"] = rep["action"].map(ACTION_ORDER).fillna(9)
    return rep.sort_values(["_o", "vcp_score", "rs"], ascending=[True, False, False]).drop(columns="_o")


def add_paper_status(rep: pd.DataFrame) -> pd.DataFrame:
    """Tag each stock with its lifecycle in the paper account (NEW / REPEAT / ACTIVE TRADE / PENDING ORDER /
    ALREADY TRADED) so a stock that keeps showing up on the screener isn't mistaken for a new trade."""
    dbp = ROOT / "data" / "paper" / "paper.db"
    if not dbp.exists() or not len(rep):
        return rep
    import paper_db as pdb  # local import: analyzer works without the paper account
    conn = pdb.connect(dbp)
    d = str(date.today())
    rep = rep.copy()
    rep.insert(2, "status", [pdb.symbol_status(conn, r.symbol, d, r.pivot)["status"]
                             if r.action in pdb.ACTIONABLE + ("HOLD-ONLY", "EXTENDED") else ""
                             for r in rep.itertuples()])
    return rep


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--symbols", nargs="*")
    ap.add_argument("--screener", default=str(ROOT / "data" / "screener_sam47.csv"))
    ap.add_argument("--holdings")
    ap.add_argument("--capital", type=float, default=1_000_000)
    ap.add_argument("--risk-pct", type=float, default=1.0)
    a = ap.parse_args()

    bname, bdf, state = market_health()
    advice = {"STRONG": "full size", "RECOVERING": "px above 50 & 200 SMA but 50<200 - normal size, fewer positions",
              "WEAK": "px below 50 SMA - halve size / mostly cash", "UNKNOWN": "?"}[state]
    if bdf is not None:
        print(f"Market {bname}: {state} ({advice})  last={bdf['Close'].iloc[-1]:.0f} on {bdf.index[-1].date()}")

    pd.set_option("display.width", 250, "display.max_columns", 30, "display.max_colwidth", 90)
    if a.holdings:
        h = pd.read_csv(a.holdings)
        data = download(h["symbol"].tolist())
        rows = []
        for _, r in h.iterrows():
            if r["symbol"] in data:
                rows.append(review_holding(r["symbol"], data[r["symbol"]], float(r["entry_price"]),
                                           r.get("entry_date"), r.get("stop") if not pd.isna(r.get("stop", np.nan)) else None))
        print(pd.DataFrame(rows).to_string(index=False))
        return

    syms = a.symbols or pd.read_csv(a.screener)["nsecode"].tolist()
    data = download(syms)
    missing = set(syms) - set(data)
    if missing:
        print("no data:", ", ".join(sorted(missing)))
    rep = analyze_universe(data, bdf, state, a.capital, a.risk_pct)
    rep = add_paper_status(rep)
    out = ROOT / "data" / f"vcp_report_{date.today()}.csv"
    rep.to_csv(out, index=False)
    print(rep.to_string(index=False))
    print(f"\nsaved -> {out}")


if __name__ == "__main__":
    main()
