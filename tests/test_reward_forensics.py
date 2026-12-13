import json
import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import sys

import pandas as pd

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import paper_db  # noqa: E402
from autonomous_agent import run_agent_cycle, get_agent_book_status  # noqa: E402
from autonomous_agent.sector_map import resolve_symbol_sector  # noqa: E402
from autonomous_agent.forensic_analyzer import analyze_closed_trade  # noqa: E402
from autonomous_agent.reward_engine import record_trade_reward, evaluate_missed_watch_outcomes  # noqa: E402


def _make_ohlcv(start_close: float, end_close: float, days: int = 5, start_date: str = "2026-12-08") -> pd.DataFrame:
    dates = pd.date_range(start_date, periods=days, freq="B")
    vals = [start_close + (end_close - start_close) * (i / max(1, days - 1)) for i in range(days)]
    return pd.DataFrame(
        {
            "Open": vals,
            "High": [v * 1.01 for v in vals],
            "Low": [v * 0.99 for v in vals],
            "Close": vals,
            "Volume": [1000000.0] * days,
        },
        index=dates,
    )


class ForensicRewardSystemTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self.tmp.name)
        db_dir = self.data_dir / "data" / "paper"
        db_dir.mkdir(parents=True, exist_ok=True)
        self.db_path = db_dir / "paper.db"
        conn = paper_db.connect(str(self.db_path))
        conn.close()

    def tearDown(self):
        self.tmp.cleanup()

    def test_sector_policy_shock_vs_weak_setup_failure_attribution(self):
        conn = paper_db.connect(str(self.db_path))
        from autonomous_agent.agent_db import ensure_agent_schema
        ensure_agent_schema(conn)
        conn.execute(
            "INSERT OR REPLACE INTO symbol_meta (symbol, company_name, sector, updated_at) VALUES ('TCS', 'Tata Consultancy', 'IT', '2026-12-10')"
        )
        # Seed MACRO headline matching IT/AI bubble inside [entry -> exit] window
        conn.execute(
            """INSERT INTO seen_news (title_hash, symbol, title, pub_date, first_seen, sentiment, is_critical, is_high_impact, dismissed)
               VALUES ('m1', 'MACRO', 'AI bubble fears trigger global IT selloff', '2026-12-10', '2026-12-10T11:00:00', 'NEGATIVE', 1, 1, 0)"""
        )
        conn.commit()

        sector, idx = resolve_symbol_sector(conn, "TCS")
        self.assertEqual(sector, "IT")
        self.assertEqual(idx, "^CNXIT")

        trade = {
            "id": 1,
            "symbol": "TCS",
            "entry_date": "2026-12-08",
            "exit_date": "2026-12-11",
            "entry_price": 4000.0,
            "avg_exit_price": 3800.0,
            "initial_stop": 3800.0,
            "realized_pnl": -2500.0,
            "r_multiple": -1.0,
            "mfe_pct": 0.4,
            "mae_pct": -5.0,
            "holding_days": 3,
            "exit_reason": "STOP_HIT",
            "market_state": "STRONG",
        }
        setup = {"vcp_score": 4, "rs": 84.0, "ext_pct": 1.2, "vol_ratio": 1.8}

        # Case 1: Nifty flat (+0.3%), ^CNXIT crashed (-4.5%) + MACRO IT shock -> SECTOR_POLICY_SHOCK (discounted penalty!)
        mock_charts = {
            "TCS": ("TCS", _make_ohlcv(4000.0, 3800.0, days=4, start_date="2026-12-08")),
            "^CNXIT": ("^CNXIT", _make_ohlcv(42000.0, 40100.0, days=4, start_date="2026-12-08")),
            "^NSEI": ("^NSEI", _make_ohlcv(25000.0, 25075.0, days=4, start_date="2026-12-08")),
        }
        with patch("yahoo_fetch.fetch_symbol_chart", side_effect=lambda sym, period="3mo": mock_charts.get(sym, (sym, None))):
            f_sector = analyze_closed_trade(conn, trade, setup)

        self.assertEqual(f_sector["attribution_tag"], "SECTOR_POLICY_SHOCK")
        self.assertGreater(f_sector["reward_score"], -6.0)  # Discounted vs pure setup failure

        # Case 2: Both Nifty (+0.5%) and Sector (+0.8%) green, no macro/stock news -> WEAK_SETUP_FAILURE (full penalty!)
        conn.execute("DELETE FROM seen_news")
        conn.commit()
        mock_charts_clean = {
            "TCS": ("TCS", _make_ohlcv(4000.0, 3800.0, days=4, start_date="2026-12-08")),
            "^CNXIT": ("^CNXIT", _make_ohlcv(42000.0, 42350.0, days=4, start_date="2026-12-08")),
            "^NSEI": ("^NSEI", _make_ohlcv(25000.0, 25125.0, days=4, start_date="2026-12-08")),
        }
        with patch("yahoo_fetch.fetch_symbol_chart", side_effect=lambda sym, period="3mo": mock_charts_clean.get(sym, (sym, None))):
            f_weak = analyze_closed_trade(conn, trade, setup)

        self.assertEqual(f_weak["attribution_tag"], "WEAK_SETUP_FAILURE")
        self.assertLess(f_weak["reward_score"], f_sector["reward_score"])
        conn.close()

    def test_early_exit_giveback_and_staged_5pct_to_10pct_and_batch_tuning(self):
        conn = paper_db.connect(str(self.db_path))
        from autonomous_agent.agent_db import ensure_agent_schema
        ensure_agent_schema(conn)
        # Seed a trade that reached +2.2R (MFE +11% on 5% stop) then reversed to -0.5R without bad market/news
        t_gb = {
            "id": 9,
            "symbol": "GIVEBACK",
            "entry_date": "2026-12-01",
            "exit_date": "2026-12-10",
            "entry_price": 1000.0,
            "avg_exit_price": 975.0,
            "initial_stop": 950.0,
            "realized_pnl": -1250.0,
            "r_multiple": -0.5,
            "mfe_pct": 11.0,
            "mae_pct": -2.5,
            "holding_days": 9,
            "exit_reason": "STOP_HIT",
            "market_state": "STRONG",
        }
        with patch("yahoo_fetch.fetch_symbol_chart", side_effect=lambda s, period="3mo": (s, None)):
            f_gb = analyze_closed_trade(conn, t_gb, {"vcp_score": 4, "rs": 85.0, "ext_pct": 1.0, "vol_ratio": 1.6})
        self.assertEqual(f_gb["attribution_tag"], "EARLY_EXIT_GIVEBACK")

        # 3-trade batch: edge bucket updated per trade, config version only bumps on 3rd close
        from autonomous_agent.reflection_engine import reflect_on_closed_trade
        base_t = dict(t_gb, id=10, symbol="WIN1", avg_exit_price=1125.0, realized_pnl=6250.0, r_multiple=2.5, mfe_pct=13.0, exit_reason="TARGET_HIT",
                      setup_json=json.dumps({"vcp_score": 4, "rs": 85.0, "ext_pct": 1.0, "vol_ratio": 1.8, "action": "BUY"}))
        with patch("yahoo_fetch.fetch_symbol_chart", side_effect=lambda s, period="3mo": (s, None)):
            r1 = reflect_on_closed_trade(conn, dict(base_t, id=10))
            r2 = reflect_on_closed_trade(conn, dict(base_t, id=11, symbol="WIN2"))
            r3 = reflect_on_closed_trade(conn, dict(base_t, id=12, symbol="WIN3"))
        self.assertEqual(r1["config_version_after"], r1["config_version_before"])
        self.assertEqual(r2["config_version_after"], r2["config_version_before"])
        self.assertGreater(r3["config_version_after"], r1["config_version_before"])
        buckets = conn.execute("SELECT * FROM agent_edge_buckets").fetchall()
        self.assertGreaterEqual(len(buckets), 1)
        conn.close()


if __name__ == "__main__":
    unittest.main()
