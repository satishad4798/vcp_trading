"""Spec tests for Batch 2 decision context: per-holding risk_to_sl and portfolio open_risk_inr / open_risk_pct."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import app_entry  # noqa: E402
import paper_db as db  # noqa: E402
from autonomous_agent import agent_db  # noqa: E402


class TestSpecsDecisionBatch2(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self._tmp.name)
        (self.data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
        (self.data_dir / "config").mkdir(parents=True, exist_ok=True)
        (self.data_dir / "config" / "paper.json").write_text(
            json.dumps({"capital": 500000, "real_capital": 1000000}),
            encoding="utf-8",
        )
        self.conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
        self.conn.execute(
            "INSERT INTO runs(run_date, status, mode, ts) VALUES('2026-12-29', 'OK', 'live', '2026-12-29T11:00:00')"
        )
        # Holding 1: LTP 1000, Stop 950, Qty 10 -> risk_to_sl = 500
        self.conn.execute(
            "INSERT INTO trades(symbol, account, status, entry_date, entry_price, initial_stop, current_stop, qty_initial, qty_open, setup_json) "
            "VALUES('H1', 'REAL', 'OPEN', '2026-12-20', 980.0, 950.0, 950.0, 10, 10, '{\"last_ltp\": 1000.0}')"
        )
        # Holding 2: LTP 200, Stop 190, Qty 20 -> risk_to_sl = 200
        self.conn.execute(
            "INSERT INTO trades(symbol, account, status, entry_date, entry_price, initial_stop, current_stop, qty_initial, qty_open, setup_json) "
            "VALUES('H2', 'REAL', 'OPEN', '2026-12-22', 195.0, 190.0, 190.0, 20, 20, '{\"last_ltp\": 200.0}')"
        )
        self.conn.commit()
        self.conn.close()

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_open_risk_to_sl_computed_for_holdings_and_portfolio(self) -> None:
        status = json.loads(app_entry.get_status(str(self.data_dir)))
        by_sym = {h["symbol"]: h for h in status["real_holdings"]}
        self.assertEqual(by_sym["H1"]["risk_to_sl"], 500.0)
        self.assertEqual(by_sym["H2"]["risk_to_sl"], 200.0)
        self.assertEqual(status["real_portfolio"]["open_risk_inr"], 700.0)
        self.assertEqual(status["real_portfolio"]["open_risk_pct"], 0.07)

    def test_holding_next_milestone_top_sectors_and_signal_overlap_flags(self) -> None:
        conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
        agent_db.ensure_agent_schema(conn)
        # Add symbol_meta sectors and an Agent open trade + signal
        conn.execute("INSERT OR REPLACE INTO symbol_meta(symbol, sector) VALUES('H1', 'IT')")
        conn.execute("INSERT OR REPLACE INTO symbol_meta(symbol, sector) VALUES('H2', 'Pharma')")
        conn.execute(
            "INSERT INTO agent_trades(symbol, status, entry_date, entry_price, initial_stop, current_stop, qty_initial, qty_open) "
            "VALUES('SIG1', 'OPEN', '2026-12-28', 500.0, 470.0, 470.0, 10, 10)"
        )
        conn.execute(
            "INSERT INTO signals(run_date, symbol, close, pivot, stop, vcp_score, rs, action, tt) "
            "VALUES('2026-12-29', 'SIG1', 510.0, 505.0, 475.0, 4, 82.0, 'BUY', '8/8')"
        )
        conn.execute(
            "INSERT INTO signals(run_date, symbol, close, pivot, stop, vcp_score, rs, action, tt) "
            "VALUES('2026-12-29', 'H1', 1000.0, 990.0, 950.0, 4, 79.0, 'BUY', '8/8')"
        )
        conn.commit()
        conn.close()

        status = json.loads(app_entry.get_status(str(self.data_dir)))
        by_sym = {h["symbol"]: h for h in status["real_holdings"]}
        self.assertIn("next_milestone", by_sym["H1"])
        self.assertIn("+10% BE", by_sym["H1"]["next_milestone"])
        self.assertEqual(by_sym["H1"]["sector"], "IT")
        top_sectors = status["real_portfolio"].get("top_sectors") or []
        self.assertGreaterEqual(len(top_sectors), 2)
        self.assertEqual(top_sectors[0]["sector"], "IT")

        sig_by_sym = {s["symbol"]: s for s in status["signals"]}
        self.assertTrue(sig_by_sym["SIG1"]["in_agent"])
        self.assertTrue(sig_by_sym["SIG1"]["in_agent_open"])
        self.assertFalse(sig_by_sym["SIG1"]["in_agent_watch"])
        self.assertFalse(sig_by_sym["SIG1"]["in_real"])
        self.assertTrue(sig_by_sym["H1"]["in_real"])
        self.assertFalse(sig_by_sym["H1"]["in_agent"])
        self.assertFalse(sig_by_sym["H1"]["in_agent_open"])

    def test_signal_waiting_for_and_pivot_gap_pct(self) -> None:
        conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
        conn.execute(
            "INSERT INTO signals(run_date, symbol, close, pivot, stop, vcp_score, rs, vol_ratio, action, tt) "
            "VALUES('2026-12-29', 'WAIT1', 2347.1, 2375.0, 2261.2, 4, 81.0, 0.4, 'WAIT-TRIGGER', '8/8')"
        )
        conn.commit()
        conn.close()

        status = json.loads(app_entry.get_status(str(self.data_dir)))
        sig = next(s for s in status["signals"] if s["symbol"] == "WAIT1")
        self.assertEqual(sig["pivot_gap_pct"], -1.2)
        self.assertIn("Pivot", sig["waiting_for"])
        self.assertIn("Vol", sig["waiting_for"])


if __name__ == "__main__":
    unittest.main()
