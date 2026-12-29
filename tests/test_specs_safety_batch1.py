"""Spec tests for Batch 1 safety & correctness fixes:
1. Carryover Plan setups invalidated when live price crashes below stop / >3% below pivot.
2. Pre-existing seen_news rows from blocked sources filtered on read in get_status().
3. Closed Real trade R-multiple sanity when initial_stop >= entry_price or avg_exit_price is NULL/0.
4. Plan suggested_alloc capped by ideal_stock_amount.
"""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import app_entry  # noqa: E402
import paper_db as db  # noqa: E402


class TestSpecsSafetyBatch1(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self._tmp.name)
        (self.data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
        (self.data_dir / "config").mkdir(parents=True, exist_ok=True)
        (self.data_dir / "config" / "paper.json").write_text(
            json.dumps({
                "capital": 500000,
                "real_capital": 1000000,
                "risk_pct": 1.0,
                "max_position_pct": 25,
                "ideal_stock_amount": 100000.0,
            }),
            encoding="utf-8",
        )
        self.db_path = self.data_dir / "data" / "paper" / "paper.db"
        self.conn = db.connect(self.db_path)
        self.conn.execute(
            "INSERT INTO runs(run_date, status, mode, ts) VALUES('2026-12-23', 'OK', 'live', '2026-12-23T15:05:00')"
        )
        self.conn.execute(
            "INSERT INTO runs(run_date, status, mode, ts) VALUES('2026-12-29', 'OK', 'live', '2026-12-29T11:00:00')"
        )
        # Carryover setup from 2026-12-23 absent on 2026-12-29
        self.conn.execute(
            "INSERT INTO signals(run_date, symbol, action, close, pivot, stop, vcp_score, rs, vol_ratio) "
            "VALUES('2026-12-23', 'CYIENTDLM', 'BUY', 955.15, 910.8, 878.74, 4, 88.0, 2.0)"
        )
        # Active healthy setup on 2026-12-29 whose 1% risk sizing would exceed 1L ideal_stock_amount
        self.conn.execute(
            "INSERT INTO signals(run_date, symbol, action, close, pivot, stop, vcp_score, rs, vol_ratio) "
            "VALUES('2026-12-29', 'CEIGALL', 'BUY', 381.2, 386.4, 365.8, 5, 80.0, 1.5)"
        )
        # Pre-existing scanx.trade critical news row in seen_news
        self.conn.execute(
            "INSERT INTO seen_news(title_hash, symbol, title, link, pub_date, is_high_impact, first_seen, sentiment, is_critical, dismissed, scope) "
            "VALUES('h_scanx', 'DIACABS', 'Diamond Power wins order - scanx.trade', 'https://scanx.trade/x', '2026-12-29 09:00 IST', 1, '2026-12-29 09:01:00', 'POSITIVE', 1, 0, 'WATCH')"
        )
        # Closed Real trade with corrupted initial_stop >= entry_price, plus null-exit trade
        self.conn.execute(
            "INSERT INTO trades(symbol, account, status, entry_date, exit_date, entry_price, avg_exit_price, initial_stop, qty_initial, qty_open, realized_pnl, r_multiple, exit_reason) "
            "VALUES('JSWSTEEL', 'REAL', 'CLOSED', '2026-12-10', '2026-12-10', 1280.95, 1317.2, 1283.5, 40, 0, 1450.0, -14.22, 'MANUAL_EXIT')"
        )
        self.conn.execute(
            "INSERT INTO trades(symbol, account, status, entry_date, exit_date, entry_price, avg_exit_price, initial_stop, qty_initial, qty_open, realized_pnl, r_multiple, exit_reason) "
            "VALUES('MANIPALHOS', 'REAL', 'CLOSED', '2026-12-08', '2026-12-15', 686.0, NULL, 631.12, 10, 0, 0.0, NULL, 'KITE_SOLD')"
        )
        self.conn.commit()
        self.conn.close()

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_carryover_invalidated_on_live_crash_blocked_news_filtered_sizing_capped_and_r_sane(self) -> None:
        live_mock = {
            "CYIENTDLM": {"ltp": 615.0, "prev_close": 745.0, "intraday_pct": -17.45, "market_date": "2026-12-29"},
            "CEIGALL": {"ltp": 381.2, "prev_close": 380.0, "intraday_pct": 0.3, "market_date": "2026-12-29"},
        }
        with patch("yahoo_fetch.fetch_live_quotes", return_value=live_mock):
            status = json.loads(app_entry.get_status(str(self.data_dir)))

        by_sym = {s["symbol"]: s for s in status["signals"]}
        self.assertFalse(by_sym["CYIENTDLM"]["is_actionable"])
        self.assertEqual(by_sym["CYIENTDLM"]["close"], 615.0)
        self.assertLessEqual(by_sym["CEIGALL"]["suggested_alloc"], 100000.0 + 400.0)

        crit_titles = [n["title"] for n in status.get("critical_news_alerts", [])]
        all_titles = [n["title"] for n in status.get("all_news", [])]
        self.assertFalse(any("scanx.trade" in t for t in crit_titles))
        self.assertFalse(any("scanx.trade" in t for t in all_titles))

        self.assertGreater(status["strategy_analytics"]["real"]["avg_r"], 0.0)


if __name__ == "__main__":
    unittest.main()
