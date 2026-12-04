"""Paper-trading engine for the VCP strategy (NSE). One run = one trading day.

Live (scheduled 14:00 IST via launchd, see scripts/daily_run.sh):
    python scripts/paper_trader.py
Replay / backfill a missed day or a range (uses EOD bars, no lookahead):
    python scripts/paper_trader.py --asof 2026-11-20
    python scripts/paper_trader.py --replay-from 2026-11-02 --replay-to 2026-11-23 --db /tmp/test.db
Other flags: --force (redo today: restores the pre-run DB backup first), --dry-run (no DB writes)

Order of a run: manage open trades (exits/stop moves) -> pending buy-stop orders -> new entries
-> log every signal -> backfill forward outcomes of old signals -> equity snapshot.
Rules: .claude/skills/vcp-trading/SKILL.md (sections 3-5) + config/paper.json.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import shutil
import sys
from datetime import datetime, time as dtime
from pathlib import Path
from zoneinfo import ZoneInfo

import numpy as np
import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parent))
import paper_db as db  # noqa: E402
import vcp_analyzer as va  # noqa: E402

ROOT = db.ROOT
IST = ZoneInfo("Asia/Kolkata")
BUY_ACTIONS = ("BUY", "BUY (weak vol)")
SESSION_OPEN, SESSION_CLOSE = dtime(9, 15), dtime(15, 30)


# ----------------------------------------------------------------- config / utils
def load_config(path: Path) -> dict:
    cfg = json.loads(Path(path).read_text())
    va.apply_params(cfg.get("strategy_params"))
    return cfg


def params_hash(cfg: dict) -> str:
    keys = ("strategy_params", "exits", "risk_pct", "max_positions", "size_mult", "weak_vol_size_mult",
            "max_position_pct", "order_expiry_days", "reentry_cooldown_days")
    blob = json.dumps({k: cfg.get(k) for k in keys}, sort_keys=True)
    return hashlib.sha1(blob.encode()).hexdigest()[:8]


def holidays() -> set[str]:
    p = ROOT / "config" / "nse_holidays_2026.json"
    return set(json.loads(p.read_text())["holidays"]) if p.exists() else set()


def is_trading_day(d: pd.Timestamp) -> bool:
    return d.weekday() < 5 and d.strftime("%Y-%m-%d") not in holidays()


def add_bdays(d: str, n: int) -> str:
    return str(np.busday_offset(np.datetime64(d), n, roll="forward", holidays=sorted(holidays())))


def vol_fraction(now: datetime, cfg: dict) -> float:
    """Share of a full day's volume traded by `now` (interpolates intraday volume profile)."""
    if now.time() >= SESSION_CLOSE:
        return 1.0
    if now.time() <= SESSION_OPEN:
        return 0.1

    profile = cfg.get("intraday_volume_profile")
    if profile and isinstance(profile, dict):
        # Convert "HH:MM" string keys to minutes since SESSION_OPEN
        pts = []
        base = datetime.combine(now.date(), SESSION_OPEN)
        for t_str, frac in sorted(profile.items()):
            h, m = map(int, t_str.split(":"))
            t_dt = datetime.combine(now.date(), dtime(h, m))
            mins = max(0, (t_dt - base).total_seconds() / 60)
            pts.append((mins, float(frac)))
        pts.sort(key=lambda x: x[0])

        cur_mins = (datetime.combine(now.date(), now.time()) - base).total_seconds() / 60
        # Interpolate
        for i in range(len(pts) - 1):
            (m1, f1), (m2, f2) = pts[i], pts[i + 1]
            if m1 <= cur_mins <= m2:
                if m2 == m1:
                    return f1
                ans = f1 + (f2 - f1) * ((cur_mins - m1) / (m2 - m1))
                return float(min(1.0, max(0.1, ans)))
        return float(min(1.0, max(0.1, pts[-1][1])))

    mins = (datetime.combine(now.date(), now.time()) - datetime.combine(now.date(), SESSION_OPEN)).seconds / 60
    elapsed = min(max(mins / 375, 0.05), 1.0)
    return float(min(1.0, max(0.1, cfg.get("intraday_volume_fraction_at_2pm", 0.65) * elapsed / 0.76)))


def bar_today(d: pd.DataFrame | None, day: pd.Timestamp):
    if d is None or len(d) == 0 or d.index[-1].normalize() != day:
        return None
    return d.iloc[-1]


def projected_vol_ratio(d: pd.DataFrame, frac: float) -> float:
    v50 = d["Volume"].iloc[-51:-1].mean()
    return float(d["Volume"].iloc[-1] / frac / v50) if v50 else 0.0


# ----------------------------------------------------------------- engine
class Engine:
    def __init__(self, conn, cfg, run_date: str, view: dict, bench: pd.DataFrame | None,
                 frac: float, mode: str, late: bool):
        self.c, self.cfg, self.date, self.view, self.bench = conn, cfg, run_date, view, bench
        self.day = pd.Timestamp(run_date)
        self.frac, self.mode, self.late = frac, mode, late
        self.slip = cfg["slippage_pct"] / 100
        self.costs = cfg["costs"]
        self.ver, self.phash = cfg["strategy_version"], params_hash(cfg)
        self.log: list[str] = []          # human summary lines
        self.taken: set[str] = set()
        self.state = va.market_state_from(bench)

    # ---- money helpers
    def px(self, sym) -> float | None:
        d = self.view.get(sym)
        return float(d["Close"].iloc[-1]) if d is not None and len(d) else None

    def equity(self) -> tuple[float, float, float]:
        cash = db.cash(self.c, self.cfg["capital"])
        pos = unreal = 0.0
        for t in db.open_trades(self.c):
            p = self.px(t["symbol"]) or t["entry_price"]
            pos += p * t["qty_open"]
            unreal += (p - t["entry_price"]) * t["qty_open"]
        return cash, pos, unreal

    def size(self, entry: float, stop: float, mult: float) -> int:
        cash, pos, _ = self.equity()
        eq = cash + pos
        risk = entry - stop
        if risk <= 0:
            return 0
        q = math.floor(eq * self.cfg["risk_pct"] / 100 * mult / risk)
        q = min(q, math.floor(eq * self.cfg["max_position_pct"] / 100 / entry))
        q = min(q, math.floor(cash / (entry * (1 + self.costs["buy_pct"] / 100))))
        return max(q, 0)

    def slots_free(self) -> int:
        maxp = self.cfg["max_positions"].get(self.state, 4)
        return maxp - len(db.open_trades(self.c))

    def buy(self, sym, raw_price, stop, pivot, qty, entry_type, setup: dict, order_id=None) -> int:
        fill = round(raw_price * (1 + self.slip), 2)
        stop = round(max(stop, fill * (1 - va.MAX_STOP_PCT)), 2)
        value = fill * qty
        fees = round(value * self.costs["buy_pct"] / 100, 2)
        cur = self.c.execute(
            "INSERT INTO trades(symbol,strategy_version,params_hash,entry_type,entry_date,entry_price,qty_initial,"
            "qty_open,initial_stop,current_stop,stop_reason,pivot,market_state,setup_json,status,realized_pnl,fees,"
            "max_price,min_price,mfe_pct,mae_pct,holding_days,last_update) VALUES"
            "(?,?,?,?,?,?,?,?,?,?,?,?,?,?,'OPEN',?,?,?,?,0,0,0,?)",
            (sym, self.ver, self.phash, entry_type, self.date, fill, qty, qty, stop, stop, "INITIAL_STOP", pivot,
             self.state, db.dumps(setup), -fees, fees, fill, fill, self.date))
        tid = cur.lastrowid
        db.log_event(self.c, self.date, sym, "ENTRY", fill, qty, -(value + fees), fees,
                     f"{entry_type} stop {stop} ({(1-stop/fill)*100:.1f}%) risk Rs{(fill-stop)*qty:,.0f}",
                     trade_id=tid, order_id=order_id)
        self.log.append(f"BUY {sym} {qty}@{fill} stop {stop} [{entry_type}]")
        self.taken.add(sym)
        return tid

    def sell(self, t, qty, raw_price, event, reason):
        fill = round(raw_price * (1 - self.slip), 2)
        value = fill * qty
        fees = round(value * self.costs["sell_pct"] / 100 + self.costs["sell_flat"], 2)
        pnl = (fill - t["entry_price"]) * qty - fees
        qty_open = t["qty_open"] - qty
        db.log_event(self.c, self.date, t["symbol"], event, fill, qty, value - fees, fees,
                     f"{reason}; pnl Rs{pnl:,.0f}", trade_id=t["id"])
        self.c.execute("UPDATE trades SET qty_open=?, realized_pnl=realized_pnl+?, fees=fees+?, last_update=? WHERE id=?",
                       (qty_open, pnl, fees, self.date, t["id"]))
        if qty_open == 0:
            self.close_trade(t["id"], reason)
        self.log.append(f"{event} {t['symbol']} {qty}@{fill} ({reason}) pnl Rs{pnl:,.0f}")

    def close_trade(self, tid, reason):
        t = self.c.execute("SELECT * FROM trades WHERE id=?", (tid,)).fetchone()
        sells = self.c.execute("SELECT SUM(price*qty)/SUM(qty) FROM trade_events WHERE trade_id=? AND event IN "
                               "('EXIT','PARTIAL_SELL','CLIMAX_SELL')", (tid,)).fetchone()[0]
        init_risk = (t["entry_price"] - t["initial_stop"]) * t["qty_initial"]
        held = self._held(t)
        self.c.execute("UPDATE trades SET status='CLOSED', exit_date=?, avg_exit_price=?, exit_reason=?, "
                       "r_multiple=?, holding_days=? WHERE id=?",
                       (self.date, round(sells, 2), reason, round(t["realized_pnl"] / init_risk, 2) if init_risk else None,
                        held, tid))

    def _held(self, t) -> int:
        d = self.view.get(t["symbol"])
        return int((d.index > pd.Timestamp(t["entry_date"])).sum()) if d is not None else 0

    # ---- step 1: open trades
    def manage_trades(self):
        ex = self.cfg["exits"]
        for t in db.open_trades(self.c):
            sym = t["symbol"]
            d = self.view.get(sym)
            bar = bar_today(d, self.day)
            if bar is None or t["entry_date"] == self.date:
                continue
            o, h, l, px = (float(bar[k]) for k in ("Open", "High", "Low", "Close"))
            entry, stop = t["entry_price"], t["current_stop"]
            held = self._held(t)
            maxp, minp = max(t["max_price"], h), min(t["min_price"], l)
            self.c.execute("UPDATE trades SET max_price=?, min_price=?, mfe_pct=?, mae_pct=?, holding_days=?, "
                           "last_update=? WHERE id=?",
                           (maxp, minp, round((maxp / entry - 1) * 100, 2), round((minp / entry - 1) * 100, 2),
                            held, self.date, t["id"]))
            t = self.c.execute("SELECT * FROM trades WHERE id=?", (t["id"],)).fetchone()
            c = d["Close"]
            sma50 = c.rolling(50).mean()
            ema = c.ewm(span=ex["trail_ema"]).mean()
            peak_gain, gain = maxp / entry - 1, px / entry - 1
            in_hold = bool(t["hold_until"]) and self.date <= t["hold_until"]

            # --- full exits
            if l <= stop:
                fill = o if o < stop else stop
                self.sell(t, t["qty_open"], fill, "EXIT", t["stop_reason"] + (" (gap)" if o < stop else ""))
                continue
            if held <= ex["failed_breakout_days"] and t["pivot"] and px < t["pivot"] * (1 - ex["failed_breakout_below_pivot"]):
                self.sell(t, t["qty_open"], px, "EXIT", "FAILED_BREAKOUT")
                continue
            if px < sma50.iloc[-1] and c.iloc[-2] < sma50.iloc[-2]:
                self.sell(t, t["qty_open"], px, "EXIT", "SMA50_BREAK")
                continue
            if peak_gain >= ex["partial_at"] and not in_hold and px < ema.iloc[-1]:
                self.sell(t, t["qty_open"], px, "EXIT", f"TRAIL_EMA{ex['trail_ema']}")
                continue

            # --- partial profits
            if peak_gain >= ex["partial_at"] and t["partials"] == 0 and not t["hold_until"] \
                    and held <= ex["eight_week_rule_days"]:
                until = add_bdays(t["entry_date"], ex["eight_week_hold_days"])
                self.c.execute("UPDATE trades SET hold_until=? WHERE id=?", (until, t["id"]))
                db.log_event(self.c, self.date, sym, "EIGHT_WEEK_HOLD", px, None,
                             note=f"+{peak_gain*100:.0f}% within {held}d of entry: hold till {until}", trade_id=t["id"])
                self.log.append(f"8-WEEK HOLD {sym} till {until}")
            elif gain >= ex["partial_at"] and t["partials"] == 0 and not in_hold and t["qty_open"] > 1:
                q = max(1, int(t["qty_initial"] * ex["partial_frac"]))
                self.c.execute("UPDATE trades SET partials=1 WHERE id=?", (t["id"],))
                self.sell(t, q, px, "PARTIAL_SELL", f"+{gain*100:.0f}% book 1/3")
                t = self.c.execute("SELECT * FROM trades WHERE id=?", (t["id"],)).fetchone()
            if len(c) > 15 and px / c.iloc[-16] - 1 >= ex["climax_gain_15d"] and gain >= ex["climax_gain_15d"] \
                    and t["partials"] < 2 and t["qty_open"] > 1:
                q = min(t["qty_open"] - 1, max(1, int(t["qty_initial"] * ex["partial_frac"])))
                self.c.execute("UPDATE trades SET partials=partials+1 WHERE id=?", (t["id"],))
                self.sell(t, q, px, "CLIMAX_SELL", f"+{(px / c.iloc[-16] - 1)*100:.0f}% in 3 wks")
                t = self.c.execute("SELECT * FROM trades WHERE id=?", (t["id"],)).fetchone()

            # --- stop moves (never down)
            if peak_gain >= ex["breakeven_at"] and stop < entry:
                self.c.execute("UPDATE trades SET current_stop=?, stop_reason='BREAKEVEN_STOP' WHERE id=?", (entry, t["id"]))
                db.log_event(self.c, self.date, sym, "STOP_MOVE", entry, None,
                             note=f"+{peak_gain*100:.0f}% peak: stop {stop} -> breakeven {entry}", trade_id=t["id"])
                self.log.append(f"STOP->BE {sym} {entry}")

    # ---- step 2: pending buy-stop orders
    def process_orders(self, sig: pd.DataFrame):
        for o in db.open_orders(self.c):
            if o["created"] >= self.date:
                continue
            sym = o["symbol"]
            d = self.view.get(sym)
            bar = bar_today(d, self.day)
            if self.date > o["expires"]:
                self._order_status(o, "EXPIRED", "not triggered within expiry")
                continue
            if bar is None:
                continue
            op, h, px = (round(float(bar[k]), 2) for k in ("Open", "High", "Close"))
            if px > o["trigger"] * (1 + va.BUY_ZONE_PCT):
                self._order_status(o, "CANCELLED", f"price {px} ran >{va.BUY_ZONE_PCT*100:.0f}% past trigger without a valid fill")
                continue
            if px < o["stop"]:
                self._order_status(o, "CANCELLED", f"price {px} below planned stop {o['stop']}")
                continue
            if h >= o["trigger"]:
                vr = projected_vol_ratio(d, self.frac)
                if px >= o["trigger"] and vr >= va.BREAKOUT_VOL_MULT:
                    fill_raw = max(o["trigger"], op)
                    if self.slots_free() <= 0:
                        self._order_status(o, "CANCELLED", "triggered but no free slot")
                        continue
                    stop = o["stop"]
                    mult = self.cfg["size_mult"].get(self.state, 1.0)
                    qty = self.size(fill_raw * (1 + self.slip), stop, mult)
                    if qty < 1:
                        self._order_status(o, "CANCELLED", "triggered but no cash")
                        continue
                    setup = json.loads(o["setup_json"] or "{}")
                    setup["fill_vol_ratio"] = round(vr, 2)
                    tid = self.buy(sym, fill_raw, stop, o["pivot"], qty, "BUY_STOP", setup, order_id=o["id"])
                    self._order_status(o, "FILLED", f"vol {vr:.1f}x", trade_id=tid)
                    continue
                db.log_event(self.c, self.date, sym, "ORDER_TRIGGER_WEAK", px, None,
                             note=f"high {h} >= trigger {o['trigger']} but close {px} / proj vol {vr:.1f}x - not filled",
                             order_id=o["id"])
                if o["reason"] != "weak_trigger":   # announce once, keep tracing daily in trade_events
                    self.c.execute("UPDATE orders SET reason='weak_trigger' WHERE id=?", (o["id"],))
                    self.log.append(f"WEAK TRIGGER {sym} (vol {vr:.1f}x) - order kept")
                continue
            act = sig.loc[sym, "action"] if sym in sig.index else "NO_SIGNAL"
            if act not in ("WAIT-TRIGGER",) + BUY_ACTIONS:
                self._order_status(o, "CANCELLED", f"setup invalidated: {act}")
            elif act == "WAIT-TRIGGER":
                s = sig.loc[sym]
                if abs(s["entry"] - o["trigger"]) > 0.005 * o["trigger"] or abs(s["stop"] - o["stop"]) > 0.005 * o["stop"]:
                    self.c.execute("UPDATE orders SET trigger=?, stop=?, pivot=? WHERE id=?",
                                   (float(s["entry"]), float(s["stop"]), float(s["pivot"]), o["id"]))
                    db.log_event(self.c, self.date, sym, "ORDER_UPDATED", float(s["entry"]), None,
                                 note=f"trigger {o['trigger']}->{s['entry']} stop {o['stop']}->{s['stop']}",
                                 order_id=o["id"])

    def _order_status(self, o, status, reason, trade_id=None):
        self.c.execute("UPDATE orders SET status=?, status_date=?, reason=?, trade_id=? WHERE id=?",
                       (status, self.date, reason, trade_id, o["id"]))
        if status != "FILLED":
            db.log_event(self.c, self.date, o["symbol"], f"ORDER_{status}", o["trigger"], None, note=reason,
                         order_id=o["id"])
            self.log.append(f"ORDER {status} {o['symbol']} ({reason})")

    # ---- step 3: new signals
    def new_entries(self, rep: pd.DataFrame):
        held = {t["symbol"] for t in db.open_trades(self.c)}
        ordered = {o["symbol"] for o in db.open_orders(self.c)}
        cutoff = add_bdays(self.date, -self.cfg["reentry_cooldown_days"])
        cooldown = {r[0] for r in self.c.execute(
            "SELECT symbol FROM trades WHERE status='CLOSED' AND exit_date>=? AND realized_pnl<0", (cutoff,))}
        for _, r in rep.iterrows():
            sym, act = r["symbol"], r["action"]
            if act not in ("WAIT-TRIGGER",) + BUY_ACTIONS or sym in held or sym in ordered:
                continue
            if sym in cooldown:
                self.log.append(f"skip {sym}: cooldown after recent loss")
                continue
            if db.symbol_status(self.c, sym, self.date, float(r["pivot"]))["status"] == "ALREADY TRADED":
                self.log.append(f"skip {sym}: this setup (pivot {r['pivot']}) was already traded - needs a new base")
                continue
            setup = {k: (v if not isinstance(v, float) or not math.isnan(v) else None) for k, v in r.items()}
            setup["market_state"] = self.state
            if act in BUY_ACTIONS:
                if self.slots_free() <= 0:
                    continue
                mult = self.cfg["size_mult"].get(self.state, 1.0) * \
                    (self.cfg["weak_vol_size_mult"] if act != "BUY" else 1.0)
                stop = float(r["stop"])
                qty = self.size(float(r["close"]) * (1 + self.slip), stop, mult)
                if qty >= 1:
                    self.buy(sym, float(r["close"]), stop, float(r["pivot"]), qty,
                             "BUY" if act == "BUY" else "BUY_WEAKVOL", setup)
                    held.add(sym)
            else:
                if float(r["close"]) <= float(r["stop"]):
                    continue
                expires = add_bdays(self.date, self.cfg["order_expiry_days"])
                cur = self.c.execute(
                    "INSERT INTO orders(symbol,kind,trigger,stop,pivot,created,expires,status,setup_json,strategy_version)"
                    " VALUES(?,?,?,?,?,?,?,'OPEN',?,?)",
                    (sym, "BUY_STOP", float(r["entry"]), float(r["stop"]), float(r["pivot"]), self.date, expires,
                     db.dumps(setup), self.ver))
                db.log_event(self.c, self.date, sym, "ORDER_PLACED", float(r["entry"]), None,
                             note=f"buy-stop {r['entry']} stop {r['stop']} exp {expires}", order_id=cur.lastrowid)
                self.taken.add(sym)
                self.log.append(f"ORDER {sym} buy-stop {r['entry']}")

    # ---- step 4: signal log
    def log_signals(self, rep: pd.DataFrame):
        for _, r in rep.iterrows():
            cons = r.get("contractions_%") if isinstance(r.get("contractions_%"), list) else []
            vals = (self.date, r["symbol"], self.ver, self.phash, r["action"], r.get("close"), r.get("pivot"),
                    r.get("entry"), r.get("stop"), r.get("stop_%"), r.get("tt"), r.get("rs"), json.dumps(cons),
                    len(cons), cons[-1] if cons else None, r.get("vol_dryup"), r.get("vol_today"),
                    r.get("base_days"), r.get("bo_days"), r.get("vcp_score"), self.state, r.get("note"),
                    int(r["symbol"] in self.taken))
            vals = tuple(None if isinstance(v, float) and math.isnan(v) else
                         (v.item() if hasattr(v, "item") else v) for v in vals)
            self.c.execute(
                "INSERT OR REPLACE INTO signals(run_date,symbol,strategy_version,params_hash,action,close,pivot,entry,"
                "stop,stop_pct,tt,rs,contractions,n_contractions,last_contraction,vol_dryup,vol_ratio,base_days,"
                "bo_days,vcp_score,market_state,note,taken) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", vals)

    # ---- step 5: shadow outcomes
    def backfill_outcomes(self):
        rows = self.c.execute("SELECT * FROM signals WHERE outcome_done=0 AND run_date<? AND action!='ERROR' "
                              "AND close IS NOT NULL", (self.date,)).fetchall()
        for r in rows:
            d = self.view.get(r["symbol"])
            if d is None:
                continue
            fut = d[d.index > pd.Timestamp(r["run_date"])]
            n = len(fut)
            if n == 0:
                continue
            c0 = r["close"]
            ret = {k: (float(fut["Close"].iloc[k - 1] / c0 - 1) if n >= k else None) for k in (5, 10, 20)}
            w = fut.iloc[:20]
            mfe, mae = float(w["High"].max() / c0 - 1), float(w["Low"].min() / c0 - 1)
            pivot_hit = int((w["High"] >= r["pivot"]).any()) if r["pivot"] else None
            outcome = self._simulate(r, w, n)
            self.c.execute("UPDATE signals SET ret_5d=?, ret_10d=?, ret_20d=?, mfe_20=?, mae_20=?, pivot_hit=?, "
                           "sim_outcome=?, outcome_done=? WHERE id=?",
                           (ret[5], ret[10], ret[20], mfe, mae, pivot_hit, outcome, int(n >= 20), r["id"]))

    @staticmethod
    def _simulate(r, w: pd.DataFrame, n: int) -> str | None:
        """Hypothetical trade per signal: enter at close (BUY*) or at trigger (others, if hit);
        first of stop vs +2R target within 20 bars."""
        entry = r["close"] if r["action"] in BUY_ACTIONS else r["entry"]
        stop = r["stop"]
        if not entry or not stop or entry <= stop:
            return "NA"
        tgt = entry + 2 * (entry - stop)
        started = r["action"] in BUY_ACTIONS
        for _, b in w.iterrows():
            if not started:
                if b["High"] >= entry:
                    started = True
                else:
                    continue
            if b["Low"] <= stop:
                return "STOP"
            if b["High"] >= tgt:
                return "TARGET_2R"
        if not started:
            return "NO_TRIGGER" if n >= 20 else None
        return "OPEN_20D" if n >= 20 else None

    # ---- step 6: equity + run row
    def snapshot(self, universe_n: int, status="OK", error=None):
        cash, pos, unreal = self.equity()
        eq = cash + pos
        realized = self.c.execute("SELECT COALESCE(SUM(realized_pnl),0) FROM trades").fetchone()[0]
        bclose = float(self.bench["Close"].iloc[-1]) if self.bench is not None else None
        n_open = len(db.open_trades(self.c))
        self.c.execute("INSERT OR REPLACE INTO equity VALUES(?,?,?,?,?,?,?,?,?)",
                       (self.date, round(cash, 2), round(pos, 2), round(eq, 2), round(pos / eq * 100, 1) if eq else 0,
                        n_open, round(realized, 2), round(unreal, 2), bclose))
        ret = (eq / self.cfg["capital"] - 1) * 100
        head = f"{self.date} {self.state}: equity Rs{eq:,.0f} ({ret:+.1f}%), {n_open} open"
        acts = [x for x in self.log if not x.startswith("skip")]
        summary = head + (" | " + "; ".join(acts) if acts else " | no trades")
        self.c.execute("INSERT OR REPLACE INTO runs VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                       (self.date, datetime.now(IST).isoformat(timespec="seconds"), self.mode, self.ver, self.phash,
                        json.dumps(self.cfg), self.state, bclose, universe_n, int(self.late), self.frac, status, error,
                        summary))
        return summary


def run_day(conn, cfg, run_date: str, full: dict, bench_full, universe: list[str], mode: str,
            frac: float, late: bool) -> str:
    day = pd.Timestamp(run_date)
    view = {s: d.loc[:day] for s, d in full.items()}
    bview = bench_full.loc[:day] if bench_full is not None else None
    eng = Engine(conn, cfg, run_date, view, bview, frac, mode, late)
    # analysis universe: screener + anything we hold (MOCK or REAL) or have orders on (so orders aren't
    # cancelled and real holdings always get fresh daily prices/MAs even after leaving screener)
    names = (set(universe)
             | {t["symbol"] for t in db.open_trades(conn, "MOCK")}
             | {t["symbol"] for t in db.open_trades(conn, "REAL")}
             | {o["symbol"] for o in db.open_orders(conn)})
    ana = {}
    for s in names:
        d = view.get(s)
        if d is None or bar_today(d, day) is None:
            continue
        if frac < 1.0:
            d = d.copy()
            d["Volume"] = d["Volume"].astype(float)  # Yahoo volume is int64; the projection is fractional
            d.iloc[-1, d.columns.get_loc("Volume")] = d["Volume"].iloc[-1] / frac
        ana[s] = d
    cash, pos, _ = eng.equity()
    rep = va.analyze_universe(ana, bview, eng.state, cash + pos, cfg["risk_pct"])
    sig = rep.set_index("symbol") if len(rep) else pd.DataFrame()
    eng.manage_trades()
    eng.process_orders(sig)
    eng.new_entries(rep)
    if len(rep):
        eng.log_signals(rep)
    eng.backfill_outcomes()
    return eng.snapshot(len(ana))


# ----------------------------------------------------------------- data
def symbols_needed(conn, screener: list[str]) -> list[str]:
    s = set(screener)
    s |= {r[0] for r in conn.execute("SELECT symbol FROM trades WHERE status='OPEN'")}
    s |= {r[0] for r in conn.execute("SELECT symbol FROM orders WHERE status='OPEN'")}
    s |= {r[0] for r in conn.execute("SELECT DISTINCT symbol FROM signals WHERE outcome_done=0")}
    return sorted(s)


def read_screener(path: Path) -> list[str]:
    return pd.read_csv(path)["nsecode"].dropna().astype(str).tolist() if path.exists() else []


SNAP_DIR = ROOT / "data" / "screener"


def mark_no_market(conn, d: str, mode: str, why: str):
    """Remember a day with no NSE bar (unlisted holiday) so the scheduler doesn't retry it forever."""
    conn.execute("INSERT OR IGNORE INTO runs(run_date, ts, mode, status, summary) VALUES(?,?,?,?,?)",
                 (d, datetime.now(IST).isoformat(timespec="seconds"), mode, "NO_MARKET", why))
    conn.commit()


def screener_for(day: str, fallback: list[str]) -> tuple[list[str], str]:
    """Screener list as it was on `day`: that day's snapshot, else the latest earlier one, else fallback.
    Avoids look-ahead when catching up missed days."""
    snaps = sorted(SNAP_DIR.glob("sam47_*.csv"))
    best = [p for p in snaps if p.stem.split("_", 1)[1] <= day]
    if best:
        return read_screener(best[-1]), best[-1].name
    return fallback, "current list (no snapshot)"


def fetch(symbols, period):
    full = va.download(symbols, period=period)
    for s, d in full.items():
        d.index = pd.to_datetime(d.index).tz_localize(None).normalize()
    _, bench, _ = va.market_health(period=period)
    if bench is not None:
        bench.index = pd.to_datetime(bench.index).tz_localize(None).normalize()
    return full, bench


# ----------------------------------------------------------------- main
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--config", default=str(ROOT / "config" / "paper.json"))
    ap.add_argument("--db", default=str(db.DEFAULT_DB))
    ap.add_argument("--screener", default=str(ROOT / "data" / "screener_sam47.csv"))
    ap.add_argument("--asof")
    ap.add_argument("--replay-from")
    ap.add_argument("--replay-to")
    ap.add_argument("--force", action="store_true")
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--mode", default="replay", help="label stored in runs.mode for --asof/--replay (e.g. catchup)")
    a = ap.parse_args()

    cfg = load_config(Path(a.config))
    conn = db.connect(a.db)
    screener = read_screener(Path(a.screener))
    summary_file = Path(a.db).parent / "last_summary.txt"

    if a.asof or a.replay_from:
        start = a.replay_from or a.asof
        end = a.replay_to or a.asof
        days = [d.strftime("%Y-%m-%d") for d in pd.bdate_range(start, end) if is_trading_day(d)]
        universes = {d: screener_for(d, screener) for d in days}
        allsyms = set(symbols_needed(conn, screener)).union(*[set(u[0]) for u in universes.values()])
        full, bench = fetch(sorted(allsyms), "3y")
        if bench is None:
            sys.exit("benchmark download failed - not replaying (will retry later)")
        done = []
        for d in days:
            if conn.execute("SELECT 1 FROM runs WHERE run_date=?", (d,)).fetchone() and not a.force:
                print(f"{d}: already run, skip")
                continue
            if pd.Timestamp(d) not in bench.index:
                print(f"{d}: no market data (holiday?), skip")
                if not a.dry_run and pd.Timestamp(d) < bench.index[-1]:
                    mark_no_market(conn, d, a.mode, "no NSE bar - market holiday")
                continue
            uni, src = universes[d]
            s = run_day(conn, cfg, d, full, bench, uni, a.mode, 1.0, True)
            (conn.rollback if a.dry_run else conn.commit)()
            print(f"{s}  [screener: {src}]")
            done.append(s)
        if done and not a.dry_run and a.mode == "catchup":
            summary_file.write_text(f"caught up {len(done)} missed day(s) | " + done[-1])
        return

    now = datetime.now(IST)
    today = now.strftime("%Y-%m-%d")
    if not is_trading_day(pd.Timestamp(today)):
        print(f"{today}: weekend/NSE holiday - nothing to do")
        return
    if now.time() < SESSION_OPEN:
        print("market not open yet")
        return
    if conn.execute("SELECT 1 FROM runs WHERE run_date=?", (today,)).fetchone():
        if not a.force:
            print(f"{today}: already ran (use --force to redo)")
            return
        bak = Path(a.db).parent / "backups" / f"paper_{today}_pre.db"
        if not bak.exists():
            sys.exit("no pre-run backup for today; cannot --force safely")
        conn.close()
        shutil.copy(bak, a.db)
        conn = db.connect(a.db)
    else:
        bak = Path(a.db).parent / "backups" / f"paper_{today}_pre.db"
        bak.parent.mkdir(exist_ok=True)
        conn.commit()
        shutil.copy(a.db, bak)

    full, bench = fetch(symbols_needed(conn, screener), "2y")
    if bench is None or bench.index[-1].strftime("%Y-%m-%d") != today:
        msg = f"{today}: no bar for today from Yahoo (market closed or data delayed) - skipped"
        if bench is not None and now.time() >= dtime(18, 0):
            mark_no_market(conn, today, "live", "no NSE bar by 18:00 - treated as holiday")
            msg += " (marked as holiday)"
        print(msg)
        summary_file.write_text(msg)
        return
    late = now.time() >= SESSION_CLOSE
    frac = vol_fraction(now, cfg)
    try:
        s = run_day(conn, cfg, today, full, bench, screener, "live", frac, late)
        (conn.rollback if a.dry_run else conn.commit)()
    except Exception as e:
        conn.rollback()
        summary_file.write_text(f"{today}: PAPER RUN FAILED - {e}")
        raise
    print(s)
    if not a.dry_run:
        summary_file.write_text(s)


if __name__ == "__main__":
    main()
