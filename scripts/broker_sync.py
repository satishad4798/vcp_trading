"""READ-ONLY sync of your real Zerodha portfolio via your own Trading Bridge server.

The trading-bridge app (../trading, deployed behind Caddy) already holds the day's Kite session. We sign in to its
dashboard with DASHBOARD_USERNAME / DASHBOARD_PASSWORD from its .env and call GET /api/portfolio?mode=live, which returns
holdings, positions, GTTs and orders. No second Kite login, so the live bridge's token isn't disturbed.

SAFETY: this client can only call the endpoints in ALLOWED (login + two GETs). It never places, modifies or cancels
orders.

    python scripts/broker_sync.py            # -> data/broker/portfolio_latest.json (+ dated copy)
Config (config/paper.json -> "broker"): env_file (default ../trading/.env), base_url (default: domain in ../trading/Caddyfile)
"""
from __future__ import annotations

import json
import sys
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

import requests

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "data" / "broker"
IST = ZoneInfo("Asia/Kolkata")
ALLOWED = {("POST", "/login"), ("GET", "/api/status"), ("GET", "/api/portfolio")}


def load_env(path: Path) -> dict:
    env = {}
    for line in path.read_text().splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip().strip('"').strip("'")
    return env


def broker_config() -> tuple[str, dict]:
    cfg = json.loads((ROOT / "config" / "paper.json").read_text()).get("broker", {})
    env_file = (ROOT / cfg.get("env_file", "../trading/.env")).resolve()
    if not env_file.exists():
        raise SystemExit(f"broker env file not found: {env_file}")
    env = load_env(env_file)
    base = cfg.get("base_url")
    if not base:
        caddy = env_file.parent / "Caddyfile"
        host = caddy.read_text().split("{", 1)[0].strip() if caddy.exists() else ""
        if not host:
            raise SystemExit("set broker.base_url in config/paper.json")
        base = host if host.startswith("http") else f"https://{host}"
    return base.rstrip("/"), env


class Bridge:
    def __init__(self, base: str, env: dict):
        self.base, self.env = base, env
        self.s = requests.Session()
        self.s.headers["User-Agent"] = "vcp-trading-readonly/1.0"

    def _call(self, method: str, path: str, **kw):
        if (method, path) not in ALLOWED:  # hard guard: read-only client
            raise PermissionError(f"{method} {path} is not allowed by the read-only broker client")
        try:
            return self.s.request(method, self.base + path, timeout=(10, 30), **kw)
        except requests.RequestException as e:
            raise SystemExit(f"trading-bridge server not reachable ({type(e).__name__}) - is the VM / docker stack up? "
                             "Using the last saved portfolio or data/holdings.csv instead.")

    def login(self):
        r = self._call("POST", "/login", data={"username": self.env.get("DASHBOARD_USERNAME", ""),
                                               "password": self.env.get("DASHBOARD_PASSWORD", "")},
                       allow_redirects=False)
        if r.status_code not in (302, 303) or "session" not in self.s.cookies:
            raise SystemExit(f"bridge dashboard login failed (HTTP {r.status_code}) - check DASHBOARD_USERNAME/PASSWORD")

    def get(self, path: str, **params):
        r = self._call("GET", path, params=params, allow_redirects=False)
        if r.status_code != 200:
            raise SystemExit(f"GET {path} -> HTTP {r.status_code}")
        return r.json()


def sync() -> dict:
    base, env = broker_config()
    b = Bridge(base, env)
    b.login()
    status = b.get("/api/status")
    snap = {"fetched_at": datetime.now(IST).isoformat(timespec="seconds"),
            "kite_authenticated": bool(status.get("kite_authenticated")),
            "trading_mode": status.get("trading_mode")}
    if snap["kite_authenticated"]:
        p = b.get("/api/portfolio", mode="live", fetch_balance="true", fetch_holdings="true", fetch_orders="true")
        snap.update({k: p.get(k) for k in ("balance", "positions", "holdings", "gtts", "orders")})
    else:
        snap["error"] = ("Kite is not logged in on the trading bridge today - open the bridge dashboard and do the "
                         "Kite login, then sync again.")
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "portfolio_latest.json").write_text(json.dumps(snap, indent=1))
    (OUT / f"portfolio_{datetime.now(IST):%Y-%m-%d}.json").write_text(json.dumps(snap, indent=1))
    return snap


def main():
    s = sync()
    if s.get("error"):
        print("WARN:", s["error"])
        sys.exit(2)
    print(f"synced {s['fetched_at']}: {len(s.get('holdings') or [])} holdings, {len(s.get('positions') or [])} "
          f"positions, {len(s.get('gtts') or [])} GTTs -> {OUT / 'portfolio_latest.json'}")


if __name__ == "__main__":
    main()
