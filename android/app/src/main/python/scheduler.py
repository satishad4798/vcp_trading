"""Background catch-up tick for the paper account (launchd: every 30 min, at login/boot, and at 14:00).

Each tick decides what is owed and does it, so a Mac that was asleep or switched off at 2pm self-heals:
  1. missed past trading days  -> replay them on EOD bars with that day's screener snapshot (mode=catchup)
  2. today, if trading day, >= 14:00 and not yet run -> scripts/daily_run.sh (live run)
  3. otherwise -> nothing (one trace line)
Trace: logs/scheduler.log (one line per tick) + data/paper/heartbeat.json. Single-instance via a lock file.

    .venv/bin/python scripts/scheduler.py            # what launchd runs
    .venv/bin/python scripts/scheduler.py --status   # show heartbeat + what is owed, do nothing
"""
from __future__ import annotations

import argparse
import fcntl
import json
import subprocess
import sys
from datetime import datetime, time as dtime, timedelta
from pathlib import Path

import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parent))
import paper_db as db  # noqa: E402
from paper_trader import IST, is_trading_day  # noqa: E402

ROOT = db.ROOT
PY = str(ROOT / ".venv" / "bin" / "python")
RUN_AT = dtime(14, 0)
MAX_CATCHUP_DAYS = 60
LOG = ROOT / "logs" / "scheduler.log"
HEARTBEAT = ROOT / "data" / "paper" / "heartbeat.json"
LOCK = ROOT / "data" / "paper" / ".scheduler.lock"


def trace(msg: str):
    LOG.parent.mkdir(exist_ok=True)
    with LOG.open("a") as f:
        f.write(f"{datetime.now(IST):%Y-%m-%d %H:%M:%S} {msg}\n")


def notify(title: str, msg: str):
    msg = msg.replace('"', "").replace("\\", "")[:230]
    subprocess.run(["/usr/bin/osascript", "-e", f'display notification "{msg}" with title "{title}" sound name "Glass"'],
                   capture_output=True)


def owed(conn, now: datetime) -> tuple[list[str], bool]:
    runs = {r[0] for r in conn.execute("SELECT run_date FROM runs")}
    if not runs:
        return [], False
    today = now.strftime("%Y-%m-%d")
    first = min(runs)
    yesterday = (now - timedelta(days=1)).strftime("%Y-%m-%d")
    missed = [d.strftime("%Y-%m-%d") for d in pd.bdate_range(first, yesterday)
              if is_trading_day(d) and d.strftime("%Y-%m-%d") not in runs][-MAX_CATCHUP_DAYS:]
    today_due = is_trading_day(pd.Timestamp(today)) and now.time() >= RUN_AT and today not in runs
    return missed, today_due


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--status", action="store_true")
    a = ap.parse_args()
    now = datetime.now(IST)
    conn = db.connect()
    missed, today_due = owed(conn, now)
    hb = json.loads(HEARTBEAT.read_text()) if HEARTBEAT.exists() else {}

    if a.status:
        print(json.dumps(hb, indent=2))
        print(f"owed now: missed days {missed or 'none'}; today due: {today_due}")
        return

    LOCK.parent.mkdir(parents=True, exist_ok=True)
    lockf = LOCK.open("w")
    try:
        fcntl.flock(lockf, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        trace("tick: another run in progress - skip")
        return

    did = []
    daylog = ROOT / "logs" / f"{now:%Y-%m-%d}.log"
    if missed:
        trace(f"catch-up: {len(missed)} missed day(s) {missed[0]}..{missed[-1]}")
        with daylog.open("a") as f:
            f.write(f"=== catch-up {now:%F %T}: {missed} ===\n")
            r = subprocess.run([PY, "scripts/paper_trader.py", "--replay-from", missed[0], "--replay-to", missed[-1],
                                "--mode", "catchup"], cwd=ROOT, stdout=f, stderr=subprocess.STDOUT)
            subprocess.run([PY, "scripts/paper_report.py"], cwd=ROOT, stdout=f, stderr=subprocess.STDOUT)
        conn = db.connect()
        still, _ = owed(conn, now)
        n_done = len(missed) - len(still)
        did.append(f"caught up {n_done}/{len(missed)} day(s) rc={r.returncode}")
        if n_done:
            summ = (ROOT / "data" / "paper" / "last_summary.txt").read_text()[:200]
            notify("VCP paper trade: caught up", summ)

    if today_due:
        trace("today: running live daily job")
        r = subprocess.run(["/bin/bash", "scripts/daily_run.sh"], cwd=ROOT)
        ran = conn.execute("SELECT status FROM runs WHERE run_date=?", (now.strftime("%Y-%m-%d"),)).fetchone()
        status_str = ran[0] if ran else ("failed" if r.returncode != 0 else "not run (no data yet - will retry next tick)")
        did.append(f"today rc={r.returncode} status={status_str}")

    msg = "; ".join(did) if did else "nothing due"
    trace(f"tick: {msg}")
    hb.update(last_tick=now.isoformat(timespec="seconds"), last_result=msg)
    if did:
        hb["last_action"] = hb["last_tick"]
    last_ok = conn.execute("SELECT MAX(run_date) FROM runs WHERE status='OK'").fetchone()[0]
    hb["last_successful_run_date"] = last_ok
    HEARTBEAT.write_text(json.dumps(hb, indent=2))


if __name__ == "__main__":
    main()
