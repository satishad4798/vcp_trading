"""Spec tests for importance-based Gemini model routing, Background Deep AI priority queue, and Deep AI Agent context."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from datetime import datetime, timedelta
from pathlib import Path
from unittest.mock import patch

import pandas as pd

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import app_entry  # noqa: E402
import paper_db as db  # noqa: E402
import real_monitor  # noqa: E402
from autonomous_agent import agent_db, reflection_engine  # noqa: E402


class TestSpecsAiRoutingAndSync(unittest.TestCase):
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
        agent_db.ensure_agent_schema(self.conn)
        today = datetime.now().strftime("%Y-%m-%d")
        d3 = (datetime.now() - timedelta(days=3)).strftime("%Y-%m-%d")
        d6 = (datetime.now() - timedelta(days=6)).strftime("%Y-%m-%d")

        self.conn.execute("INSERT INTO runs(run_date, status, mode, ts) VALUES(?, 'OK', 'live', ?)", (today, today))
        # 1. Real holding (3d old Deep AI -> stale at 2d)
        self.conn.execute(
            "INSERT INTO trades(symbol, account, status, entry_date, entry_price, initial_stop, current_stop, qty_initial, qty_open, setup_json) "
            "VALUES('REALH', 'REAL', 'OPEN', ?, 100.0, 92.0, 92.0, 10, 10, '{\"last_ltp\": 105.0}')",
            (today,),
        )
        self.conn.execute(
            "INSERT INTO deep_ai_reviews(symbol, review_date, grade, verdict, detailed_report) VALUES('REALH', ?, 'A', 'BUY_NOW', 'ok')",
            (d3,),
        )
        # 2. Agent holding (fresh 0d -> should NOT refresh)
        self.conn.execute(
            "INSERT INTO agent_trades(symbol, status, entry_date, entry_price, initial_stop, current_stop, qty_initial, qty_open) "
            "VALUES('AGFRESH', 'OPEN', ?, 200.0, 185.0, 185.0, 10, 10)",
            (today,),
        )
        self.conn.execute(
            "INSERT INTO deep_ai_reviews(symbol, review_date, grade, verdict, detailed_report) VALUES('AGFRESH', ?, 'A', 'BUY_NOW', 'fresh')",
            (today,),
        )
        # 3. Agent watch (missing -> stale)
        self.conn.execute(
            "INSERT INTO agent_watchlist(symbol, status, added_date) VALUES('AGMISS', 'WATCHING', ?)",
            (today,),
        )
        # 4. Favourite (3d old -> NOT stale at 5d; FAVOLD 6d old -> stale at 5d)
        self.conn.execute("INSERT INTO favorites(symbol, added_at, source) VALUES('FAV3D', ?, 'PLAN')", (today,))
        self.conn.execute(
            "INSERT INTO deep_ai_reviews(symbol, review_date, grade, verdict, detailed_report) VALUES('FAV3D', ?, 'B', 'WAIT', 'ok')",
            (d3,),
        )
        self.conn.execute("INSERT INTO favorites(symbol, added_at, source) VALUES('FAV6D', ?, 'PLAN')", (today,))
        self.conn.execute(
            "INSERT INTO deep_ai_reviews(symbol, review_date, grade, verdict, detailed_report) VALUES('FAV6D', ?, 'B', 'WAIT', 'old')",
            (d6,),
        )
        # 5. Plain Watchlist stock (WATCH -> on-demand only, never queued)
        self.conn.execute(
            "INSERT INTO signals(run_date, symbol, close, pivot, stop, vcp_score, rs, action, tt) "
            "VALUES(?, 'WATCHONLY', 500.0, 520.0, 480.0, 3, 75.0, 'WATCH', '8/8')",
            (today,),
        )
        # 6. Sector cooldown + symbol_meta for REALH
        self.conn.execute("INSERT OR REPLACE INTO symbol_meta(symbol, sector, next_earnings_date) VALUES('REALH', 'IT', ?)", (d6,))
        self.conn.execute(
            "INSERT INTO agent_sector_cooldowns(sector, reason, cooldown_until, severity, updated_at) "
            "VALUES('IT', 'Policy shock', '2099-01-01', 1.0, ?)",
            (today,),
        )
        self.conn.commit()
        self.conn.close()

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_importance_based_model_lists(self) -> None:
        self.assertEqual(reflection_engine.HIGH_STAKES_MODELS[0], "gemini-helium")
        self.assertEqual(reflection_engine.HIGH_STAKES_MODELS[-1], "gemini-flash-lite-latest")
        self.assertEqual(real_monitor.NEWS_BATCH_MODELS[0], "gemini-3.5-flash-lite")

    def test_stale_deep_ai_targets_priority_and_watchlist_excluded(self) -> None:
        res = json.loads(app_entry.get_stale_deep_ai_targets(str(self.data_dir), 10))
        syms = [t["symbol"] for t in res["targets"]]
        self.assertIn("REALH", syms)
        self.assertIn("AGMISS", syms)
        self.assertIn("FAV6D", syms)
        self.assertNotIn("AGFRESH", syms)
        self.assertNotIn("FAV3D", syms)
        self.assertNotIn("WATCHONLY", syms)

    def test_export_deep_ai_prompt_includes_portfolio_and_agent_context(self) -> None:
        df = pd.DataFrame(
            {
                "Open": [100.0] * 35,
                "High": [106.0] * 35,
                "Low": [98.0] * 35,
                "Close": [105.0] * 35,
                "Volume": [100000] * 35,
            },
            index=pd.date_range("2026-11-01", periods=35, freq="B"),
        )
        with (
            patch.object(app_entry.yahoo_fetch, "fetch_symbol_chart", return_value=("REALH", df)),
            patch.object(app_entry.yahoo_fetch, "fetch_live_quotes", return_value={"REALH": {"ltp": 105.0, "intraday_pct": 1.2}}),
        ):
            prompt = app_entry.export_deep_ai_prompt(str(self.data_dir), "REALH")
        self.assertIn("Held in Real Portfolio", prompt)
        self.assertIn("Sector Cooldown", prompt)
        self.assertIn("IT", prompt)


if __name__ == "__main__":
    unittest.main()
