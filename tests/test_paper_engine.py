"""Synthetic-bar checks for the paper engine's fill/exit rules.  Run: .venv/bin/python tests/test_paper_engine.py"""
import sys
from pathlib import Path

import numpy as np
import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "scripts"))
import paper_db as db  # noqa: E402
import paper_trader as pt  # noqa: E402

CFG = pt.load_config(pt.ROOT / "config" / "paper.json")
DAYS = pd.bdate_range("2025-11-03", periods=300)


def series(last_bars: list[tuple], base=100.0):
    """Gentle uptrend (keeps price above 50 SMA) ending at `base`, then the given (O,H,L,C,V) bars."""
    n = len(DAYS) - len(last_bars)
    c = np.linspace(base * 0.7, base, n)
    rows = [(x, x * 1.01, x * 0.99, x, 1000.0) for x in c] + list(last_bars)
    return pd.DataFrame(rows, columns=["Open", "High", "Low", "Close", "Volume"], index=DAYS)


def engine(conn, df, day_idx=-1, frac=1.0):
    day = df.index[day_idx]
    view = {"TEST": df.loc[:day]}
    return pt.Engine(conn, CFG, day.strftime("%Y-%m-%d"), view, None, frac, "test", True)


def fresh():
    return db.connect(":memory:")


def open_trade(conn, df, entry_idx, price=100.0, stop=94.0):
    e = engine(conn, df, entry_idx)
    return e.buy("TEST", price, stop, 99.0, 100, "BUY", {})


def trade(conn):
    return conn.execute("SELECT * FROM trades").fetchone()


def check(name, cond):
    print(("PASS " if cond else "FAIL ") + name)
    if not cond:
        check.failed += 1


check.failed = 0

# 1. stop hit intraday -> exit at stop (minus slippage)
c = fresh()
df = series([(100, 101, 99, 100, 1000), (99, 99.5, 93, 95, 1000)])
open_trade(c, df, -2)
engine(c, df).manage_trades()
t = trade(c)
check("stop hit closes trade", t["status"] == "CLOSED" and t["exit_reason"] == "INITIAL_STOP")
check("stop fill = stop - slippage", abs(t["avg_exit_price"] - round(t["initial_stop"] * 0.999, 2)) < 0.02)
check("loss about -1R incl. costs", -1.15 < t["r_multiple"] < -0.95)

# 2. gap below stop -> exit at open
c = fresh()
df = series([(100, 101, 99, 100, 1000), (90, 91, 89, 90, 1000)])
open_trade(c, df, -2)
engine(c, df).manage_trades()
t = trade(c)
check("gap-down exits at open", t["exit_reason"].endswith("(gap)") and abs(t["avg_exit_price"] - 90 * 0.999) < 0.02)

# 3. +10% -> stop to breakeven
c = fresh()
df = series([(100, 101, 99, 100, 1000), (108, 111.5, 107, 110, 1000)])
open_trade(c, df, -2)
engine(c, df).manage_trades()
t = trade(c)
check("breakeven stop move", t["status"] == "OPEN" and t["current_stop"] == t["entry_price"]
      and t["stop_reason"] == "BREAKEVEN_STOP")

# 4a. +20% within 15 days -> 8-week hold, no sale
c = fresh()
bars = [(100, 101, 99, 100, 1000)] + [(100 + i, 102 + i, 99.5 + i, 101 + i, 1000) for i in range(1, 6)] \
    + [(118, 123, 117, 122, 1000)]
df = series(bars)
open_trade(c, df, -7)
for k in range(-6, 0):
    engine(c, df, k).manage_trades() if k < -1 else None
engine(c, df).manage_trades()
t = trade(c)
check("8-week hold set instead of partial", t["hold_until"] is not None and t["partials"] == 0 and t["qty_open"] == t["qty_initial"])

# 4b. +20% after 15+ days -> sell 1/3
c = fresh()
bars = [(100, 101, 99, 100, 1000)] + [(100 + i * 0.5, 101 + i * 0.5, 99.5 + i * 0.5, 100.5 + i * 0.5, 1000)
                                      for i in range(1, 25)] + [(119, 122, 118.5, 121, 1000)]
df = series(bars)
open_trade(c, df, -26)
engine(c, df).manage_trades()
t = trade(c)
check("partial sell 1/3 at +20%", t["partials"] == 1 and t["qty_open"] == t["qty_initial"] - 33)

# 5. buy-stop order: fill with volume, keep without
for vol, want in ((2500, "FILLED"), (500, "OPEN")):
    c = fresh()
    df = series([(98, 99, 97, 98, 1000), (100, 103, 99.5, 102.5, vol)])
    c.execute("INSERT INTO orders(symbol,kind,trigger,stop,pivot,created,expires,status,setup_json) "
              "VALUES('TEST','BUY_STOP',100.1,95,100,?,?, 'OPEN','{}')",
              (df.index[-2].strftime("%Y-%m-%d"), "2099-01-01"))
    e = engine(c, df)
    e.state = "STRONG"
    e.process_orders(pd.DataFrame({"action": ["WAIT-TRIGGER"], "entry": [100.1], "stop": [95.0], "pivot": [100.0]},
                                  index=["TEST"]))
    o = c.execute("SELECT * FROM orders").fetchone()
    check(f"buy-stop with vol {vol / 1000:.1f}x -> {want}", o["status"] == want)
    if want == "FILLED":
        t = trade(c)
        check("buy-stop fills at trigger + slippage", abs(t["entry_price"] - round(100.1 * 1.001, 2)) < 0.01)
        eng = engine(c, df)
        cash, pos, _ = eng.equity()
        spent = t["entry_price"] * t["qty_initial"] + t["fees"]
        check("cash reconciles", abs(cash - (CFG["capital"] - spent)) < 0.01)

# 6. order expiry
c = fresh()
df = series([(98, 99, 97, 98, 1000), (98, 99, 97, 98, 1000)])
c.execute("INSERT INTO orders(symbol,kind,trigger,stop,pivot,created,expires,status,setup_json) "
          "VALUES('TEST','BUY_STOP',100.1,95,100,'2025-01-01','2025-01-15','OPEN','{}')")
engine(c, df).process_orders(pd.DataFrame())
check("expired order", c.execute("SELECT status FROM orders").fetchone()[0] == "EXPIRED")

# 7. same setup (pivot) already traded -> no re-buy; a new base (higher pivot) is allowed
for piv, want in ((100.5, 0), (112.0, 1)):
    c = fresh()
    df = series([(100, 101, 99, 100, 1000), (112, 114, 111, 113, 3000)], base=100)
    c.execute("INSERT INTO trades(symbol,entry_date,entry_price,qty_initial,qty_open,initial_stop,current_stop,pivot,"
              "status,exit_date,realized_pnl,r_multiple) VALUES('TEST','2025-06-02',100,10,0,94,100,100,'CLOSED',"
              "'2025-07-01',50,0.8)")
    e = engine(c, df)
    e.state = "STRONG"
    rep = pd.DataFrame([{"symbol": "TEST", "action": "BUY", "close": 113.0, "pivot": piv, "entry": 113.0,
                         "stop": 106.0, "vcp_score": 4, "rs": 80}])
    e.new_entries(rep)
    n = c.execute("SELECT COUNT(*) FROM trades WHERE status='OPEN'").fetchone()[0]
    check(f"re-entry with pivot {piv} vs traded 100 -> {'allowed' if want else 'blocked'}", n == want)
    if not want:
        check("lifecycle says ALREADY TRADED", db.symbol_status(c, "TEST", e.date, piv)["status"] == "ALREADY TRADED")

# 8. intraday run (frac < 1) with int64 volume, as Yahoo returns it -> must not crash on the projection
c = fresh()
df = series([(100, 101, 99, 100, 1001)])
df["Volume"] = df["Volume"].astype("int64")
try:
    pt.run_day(c, CFG, df.index[-1].strftime("%Y-%m-%d"), {"TEST": df}, df, ["TEST"], "test", 0.65, False)
    got = c.execute("SELECT COUNT(*) FROM signals WHERE action!='ERROR'").fetchone()[0]
    check("intraday volume projection with int volume", got == 1 and df["Volume"].iloc[-1] == 1001)
except TypeError as e:
    check(f"intraday volume projection with int volume ({e})", False)

print("\nALL PASS" if not check.failed else f"\n{check.failed} FAILED")
sys.exit(1 if check.failed else 0)
