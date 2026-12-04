"""Performance + optimisation analysis of the paper account.

    python scripts/paper_analyze.py                 # print markdown analysis
    python scripts/paper_analyze.py --save          # also write reports/analysis_<date>.md
    python scripts/paper_analyze.py --version v1    # one strategy version only

Two evidence sources:
  * real paper trades (trades table)                 -> few, but exact
  * shadow outcomes of EVERY signal (signals table)  -> ~40/day, fast feedback on filters
"""
from __future__ import annotations

import argparse
import json
import sys
from datetime import date
from pathlib import Path

import numpy as np
import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parent))
import paper_db as db  # noqa: E402

MIN_SAMPLE = 30


def load(conn, version=None):
    q = lambda sql: pd.read_sql_query(sql, conn)  # noqa: E731
    trades, signals, equity, events = (q(f"SELECT * FROM {t}") for t in ("trades", "signals", "equity", "trade_events"))
    orders = q("SELECT * FROM orders")
    if version:
        trades = trades[trades.strategy_version == version]
        signals = signals[signals.strategy_version == version]
    # expand setup snapshot into columns
    if len(trades):
        setup = trades["setup_json"].apply(lambda s: json.loads(s) if s else {})
        for k in ("vcp_score", "rs", "vol_dryup", "tt", "base_days", "stop_%"):
            trades[k] = setup.apply(lambda d: d.get(k))
        trades["n_contractions"] = setup.apply(lambda d: len(d.get("contractions_%") or []))
        trades["last_contraction"] = setup.apply(lambda d: (d.get("contractions_%") or [None])[-1])
        trades["gain_pct"] = (trades["avg_exit_price"] / trades["entry_price"] - 1) * 100
    return trades, signals, equity, events, orders


def core_metrics(trades: pd.DataFrame, equity: pd.DataFrame, capital: float) -> dict:
    closed = trades[trades.status == "CLOSED"]
    m = {"closed": len(closed), "open": int((trades.status == "OPEN").sum())}
    if len(equity):
        eq = equity.sort_values("run_date")
        m["equity"] = float(eq["equity"].iloc[-1])
        m["return_pct"] = (m["equity"] / capital - 1) * 100
        peak = eq["equity"].cummax()
        m["max_dd_pct"] = float(((eq["equity"] / peak - 1) * 100).min())
        b = eq["bench_close"].dropna()
        m["bench_return_pct"] = float((b.iloc[-1] / b.iloc[0] - 1) * 100) if len(b) > 1 else 0.0
        m["exposure_avg_pct"] = float(eq["exposure_pct"].mean())
        m["days"] = len(eq)
    if len(closed):
        r = closed["r_multiple"].astype(float)
        wins, losses = closed[closed.realized_pnl > 0], closed[closed.realized_pnl <= 0]
        m.update(
            win_rate=len(wins) / len(closed) * 100,
            avg_win_R=float(wins["r_multiple"].mean()) if len(wins) else 0.0,
            avg_loss_R=float(losses["r_multiple"].mean()) if len(losses) else 0.0,
            expectancy_R=float(r.mean()),
            profit_factor=float(wins.realized_pnl.sum() / -losses.realized_pnl.sum()) if losses.realized_pnl.sum() < 0 else np.inf,
            net_pnl=float(closed.realized_pnl.sum()),
            avg_hold_days=float(closed.holding_days.mean()),
            avg_win_hold=float(wins.holding_days.mean()) if len(wins) else 0.0,
            avg_loss_hold=float(losses.holding_days.mean()) if len(losses) else 0.0,
        )
    return m


def bucket(s: pd.Series, bins, labels):
    return pd.cut(pd.to_numeric(s, errors="coerce"), bins=bins, labels=labels)


def trade_breakdowns(trades: pd.DataFrame) -> dict[str, pd.DataFrame]:
    closed = trades[trades.status == "CLOSED"].copy()
    if not len(closed):
        return {}
    closed["last_contraction_b"] = bucket(closed["last_contraction"], [0, 6, 10, 100], ["<=6%", "6-10%", ">10%"])
    closed["vol_dryup_b"] = bucket(closed["vol_dryup"], [0, 0.6, 0.8, 10], ["<0.6", "0.6-0.8", ">0.8"])
    closed["rs_b"] = bucket(closed["rs"], [0, 70, 80, 101], ["<70", "70-80", "80+"])
    closed["stop_b"] = bucket(closed["stop_%"], [0, 5, 7, 100], ["<5%", "5-7%", "7-8%"])
    out = {}
    for col in ("entry_type", "exit_reason", "market_state", "vcp_score", "n_contractions", "last_contraction_b",
                "vol_dryup_b", "rs_b", "tt", "stop_b"):
        g = closed.groupby(col, observed=True)
        out[col] = pd.DataFrame({
            "n": g.size(), "win%": g.apply(lambda x: (x.realized_pnl > 0).mean() * 100),
            "avg_R": g["r_multiple"].mean(), "net_pnl": g["realized_pnl"].sum(),
            "avg_mfe%": g["mfe_pct"].mean(), "avg_mae%": g["mae_pct"].mean()}).round(2)
    # exit efficiency: how much of the best move did we keep
    closed["kept_of_mfe"] = closed["gain_pct"] / closed["mfe_pct"].replace(0, np.nan)
    out["exit_efficiency"] = closed.groupby("exit_reason").agg(
        n=("id", "size"), avg_gain_pct=("gain_pct", "mean"), avg_mfe_pct=("mfe_pct", "mean"),
        kept_of_mfe=("kept_of_mfe", "mean")).round(2)
    return out


def shadow_breakdowns(signals: pd.DataFrame) -> dict[str, pd.DataFrame]:
    s = signals[signals.sim_outcome.notna() & (signals.sim_outcome != "NA")].copy()
    if not len(s):
        return {}
    s["resolved"] = s.sim_outcome.isin(["STOP", "TARGET_2R"])
    s["sim_R"] = s.sim_outcome.map({"TARGET_2R": 2.0, "STOP": -1.0})
    s["last_contraction_b"] = bucket(s["last_contraction"], [0, 6, 10, 100], ["<=6%", "6-10%", ">10%"])
    s["vol_dryup_b"] = bucket(s["vol_dryup"], [0, 0.6, 0.8, 10], ["<0.6", "0.6-0.8", ">0.8"])
    s["rs_b"] = bucket(s["rs"], [0, 70, 80, 101], ["<70", "70-80", "80+"])

    def agg(df, col):
        g = df.groupby(col, observed=True)
        return pd.DataFrame({
            "signals": g.size(),
            "triggered%": g.apply(lambda x: (x.sim_outcome != "NO_TRIGGER").mean() * 100),
            "target%": g.apply(lambda x: (x.sim_outcome == "TARGET_2R").mean() * 100),
            "stop%": g.apply(lambda x: (x.sim_outcome == "STOP").mean() * 100),
            "sim_R/trade": g.apply(lambda x: x.sim_R.dropna().mean() if x.resolved.any() else np.nan),
            "ret_10d%": g["ret_10d"].mean() * 100, "ret_20d%": g["ret_20d"].mean() * 100,
        }).round(2)

    out = {"by_action": agg(s, "action")}
    setups = s[s.action.isin(["BUY", "BUY (weak vol)", "WAIT-TRIGGER"])]
    if len(setups):
        for col in ("vcp_score", "n_contractions", "last_contraction_b", "vol_dryup_b", "rs_b", "market_state", "tt"):
            out[f"setups_by_{col}"] = agg(setups, col)
    return out


def ai_grade_outcomes(conn, signals: pd.DataFrame) -> pd.DataFrame:
    """Does the AI review add edge? Shadow outcome of each reviewed stock's signal, grouped by AI grade."""
    rv = pd.read_sql_query("SELECT review_date, symbol, grade, verdict FROM ai_reviews", conn)
    s = signals[signals.sim_outcome.notna() & (signals.sim_outcome != "NA")]
    if not len(rv) or not len(s):
        return pd.DataFrame()
    rows = []
    for r in rv.itertuples():
        cand = s[(s.symbol == r.symbol) & (s.run_date <= r.review_date)].sort_values("run_date")
        if len(cand):
            x = cand.iloc[-1]
            rows.append({"grade": r.grade, "verdict": r.verdict, "sim_outcome": x.sim_outcome, "ret_20d": x.ret_20d})
    if not rows:
        return pd.DataFrame()
    df = pd.DataFrame(rows)
    df["sim_R"] = df.sim_outcome.map({"TARGET_2R": 2.0, "STOP": -1.0})
    g = df.groupby("grade")
    return pd.DataFrame({"reviews": g.size(), "target%": g.apply(lambda x: (x.sim_outcome == "TARGET_2R").mean() * 100),
                         "stop%": g.apply(lambda x: (x.sim_outcome == "STOP").mean() * 100),
                         "sim_R/trade": g["sim_R"].mean(), "ret_20d%": g["ret_20d"].mean() * 100}).round(2)


def fmt(x, nd=1):
    if x is None or (isinstance(x, float) and (np.isnan(x) or np.isinf(x))):
        return "-"
    return f"{x:,.{nd}f}"


def analysis_markdown(conn, capital: float, version=None) -> str:
    trades, signals, equity, *_ = load(conn, version)
    m = core_metrics(trades, equity, capital)
    L = [f"# Paper-trading analysis ({date.today()}){' - ' + version if version else ''}", ""]
    L += ["## Core metrics", "| metric | value |", "|---|---|"]
    for k, lab in [("days", "trading days"), ("equity", "equity Rs"), ("return_pct", "return %"),
                   ("bench_return_pct", "Nifty 500 same period %"), ("max_dd_pct", "max drawdown %"),
                   ("exposure_avg_pct", "avg exposure %"), ("closed", "closed trades"), ("open", "open trades"),
                   ("win_rate", "win rate %"), ("avg_win_R", "avg win (R)"), ("avg_loss_R", "avg loss (R)"),
                   ("expectancy_R", "**expectancy (R/trade)**"), ("profit_factor", "profit factor"),
                   ("net_pnl", "net realised P&L Rs"), ("avg_win_hold", "avg days held - winners"),
                   ("avg_loss_hold", "avg days held - losers")]:
        if k in m:
            L.append(f"| {lab} | {fmt(m[k], 0 if k in ('equity', 'net_pnl', 'days', 'closed', 'open') else 2)} |")
    if m.get("closed", 0) < MIN_SAMPLE:
        L += ["", f"> Small sample: {m.get('closed', 0)} closed trades (< {MIN_SAMPLE}). Treat trade-level "
                  "breakdowns as anecdotes; lean on the shadow-signal tables below, and change only one parameter "
                  "at a time."]
    tb = trade_breakdowns(trades)
    if tb:
        L += ["", "## Real trades by feature"]
        for k, df in tb.items():
            L += ["", f"### {k}", df.to_markdown()]
    sb = shadow_breakdowns(signals)
    if sb:
        L += ["", "## Shadow outcomes of all signals (hypothetical: entry at close/trigger, stop vs +2R within 20 days)",
              "sim_R/trade > 0.3 is good; compare rows to decide which filters add edge."]
        for k, df in sb.items():
            L += ["", f"### {k}", df.to_markdown()]
    ag = ai_grade_outcomes(conn, signals)
    if len(ag):
        L += ["", "## AI review grades vs shadow outcomes", "If A+/A don't beat B/C/PASS here, the AI layer isn't "
              "adding edge yet.", "", ag.to_markdown()]
    L += ["", "## How to use this", "- Stop too tight? Winners' avg MAE close to the stop %, or many STOP rows whose "
          "ret_20d is positive.", "- Exiting too early? Low `kept_of_mfe` on TRAIL/SMA50 exits.",
          "- A filter is worth keeping if its rejected rows (WATCH/AVOID) have clearly worse sim_R than the setups.",
          "- Change one parameter in config/paper.json, bump `strategy_version`, and compare versions after "
          f">= {MIN_SAMPLE} trades."]
    return "\n".join(L)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", default=str(db.DEFAULT_DB))
    ap.add_argument("--config", default=str(db.ROOT / "config" / "paper.json"))
    ap.add_argument("--version")
    ap.add_argument("--save", action="store_true")
    a = ap.parse_args()
    cap = json.loads(Path(a.config).read_text())["capital"]
    md = analysis_markdown(db.connect(a.db), cap, a.version)
    print(md)
    if a.save:
        p = db.ROOT / "reports" / f"analysis_{date.today()}.md"
        p.parent.mkdir(exist_ok=True)
        p.write_text(md)
        (p.parent / "analysis_latest.md").write_text(md)  # stable link for README
        print(f"\nsaved -> {p}")


if __name__ == "__main__":
    main()
