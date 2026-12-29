"""Spec acceptance tests for news source blocklist, 3-trading-day earnings guard, and TV watchlist export."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from datetime import date
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import paper_db as db  # noqa: E402
import real_monitor as rm  # noqa: E402
import app_entry  # noqa: E402
from autonomous_agent.agent_engine import _filter_and_rank_candidates  # noqa: E402
from autonomous_agent.config_manager import BASELINE_CONFIG  # noqa: E402


class TestSpecsNewsAndEarnings(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self._tmp.name)
        (self.data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
        self.db_path = self.data_dir / "data" / "paper" / "paper.db"
        self.conn = db.connect(self.db_path)

    def tearDown(self) -> None:
        self.conn.close()
        self._tmp.cleanup()

    def test_default_news_source_blocklist_and_tracking(self) -> None:
        for blocked in ("scanx.trade", "univest", "매일경제", "Chosunbiz"):
            self.assertTrue(db.is_news_source_blocked(self.conn, blocked), f"Expected blocked: {blocked}")
        self.assertFalse(db.is_news_source_blocked(self.conn, "Economic Times"))

        self.assertIsNone(
            rm._insert_news_if_unique(
                self.conn, "MARINE", "Marine order win - scanx.trade", "https://scanx.trade/a", "2026-12-29 10:00 IST"
            )
        )
        self.assertIsNone(
            rm._insert_news_if_unique(
                self.conn, "MARINE", "Marine Q3 results - Chosunbiz", "https://biz.chosun.com/a", "2026-12-29 10:00 IST"
            )
        )
        self.assertIsNone(
            rm._insert_news_if_unique(
                self.conn, "MARINE", "Marine Electricals 매일경제 update", "https://mk.co.kr/a", "2026-12-29 10:00 IST"
            )
        )
        saved = rm._insert_news_if_unique(
            self.conn,
            "MARINE",
            "Marine Electricals appoints new independent director - Economic Times",
            "https://economictimes.indiatimes.com/a",
            "2026-12-29 10:00 IST",
        )
        self.assertIsNotNone(saved)

        sources = {s["source_name"]: s for s in db.get_news_sources(self.conn)}
        self.assertIn("economic times", sources)
        self.assertEqual(sources["economic times"]["seen_count"], 1)
        self.assertEqual(sources["scanx.trade"]["is_blocked"], 1)

        db.set_news_source_blocked(self.conn, "economic times", True)
        self.assertTrue(db.is_news_source_blocked(self.conn, "Economic Times"))

    def test_trading_days_until_inclusive_skips_weekends(self) -> None:
        self.assertEqual(db.trading_days_until_inclusive(date(2026, 12, 28), "2026-12-28"), 1)  # Mon -> Mon
        self.assertEqual(db.trading_days_until_inclusive(date(2026, 12, 28), "2026-12-29"), 2)  # Mon -> Tue
        self.assertEqual(db.trading_days_until_inclusive(date(2026, 12, 28), "2026-12-30"), 3)  # Mon -> Wed
        self.assertEqual(db.trading_days_until_inclusive(date(2026, 12, 25), "2026-12-28"), 2)  # Fri -> Mon
        self.assertEqual(db.trading_days_until_inclusive(date(2026, 12, 25), "2026-12-29"), 3)  # Fri -> Tue
        self.assertIsNone(db.trading_days_until_inclusive(date(2026, 12, 28), "2026-12-27"))

    def test_agent_blocks_buy_eligible_when_earnings_within_3_trading_days(self) -> None:
        db.save_symbol_earnings(self.conn, "EARNSOON", "2026-12-30", "2026-12-28 10:00:00")
        db.save_symbol_earnings(self.conn, "EARNLATER", "2027-01-15", "2026-12-28 10:00:00")
        self.conn.commit()
        signals = {
            "EARNSOON": {
                "symbol": "EARNSOON",
                "action": "BUY",
                "close": 101.0,
                "pivot": 100.0,
                "stop": 95.0,
                "vcp_score": 4,
                "rs": 85.0,
                "atr_pct": 2.5,
                "vol_ratio": 2.0,
            },
            "EARNLATER": {
                "symbol": "EARNLATER",
                "action": "BUY",
                "close": 101.0,
                "pivot": 100.0,
                "stop": 95.0,
                "vcp_score": 4,
                "rs": 85.0,
                "atr_pct": 2.5,
                "vol_ratio": 2.0,
            },
        }
        ranked = _filter_and_rank_candidates(
            signals,
            dict(BASELINE_CONFIG),
            max_candidates=10,
            conn=self.conn,
            market_state="STRONG",
            cycle_date="2026-12-28",
        )
        by_sym = {r["symbol"]: r for r in ranked}
        self.assertFalse(by_sym["EARNSOON"]["buy_eligible"])
        self.assertIn("earnings in 3d", by_sym["EARNSOON"]["blocked_reason"].lower())
        self.assertTrue(by_sym["EARNLATER"]["buy_eligible"])

    def test_export_tradingview_watchlist_groups_and_dedupes(self) -> None:
        self.conn.execute(
            "INSERT INTO runs(run_date, status, mode, ts) VALUES('2026-12-28', 'OK', 'live', '2026-12-28T11:00:00')"
        )
        self.conn.execute(
            "INSERT INTO trades(symbol, account, status, entry_date, entry_price, initial_stop, qty_initial, qty_open) "
            "VALUES('HELD1', 'REAL', 'OPEN', '2026-12-20', 100.0, 95.0, 10, 10)"
        )
        self.conn.execute(
            "INSERT INTO signals(run_date, symbol, action, close, pivot, stop, vcp_score, rs) "
            "VALUES('2026-12-28', 'HELD1', 'BUY', 105.0, 100.0, 95.0, 4, 80.0)"
        )
        self.conn.execute(
            "INSERT INTO signals(run_date, symbol, action, close, pivot, stop, vcp_score, rs) "
            "VALUES('2026-12-28', 'PLAN1', 'BUY', 202.0, 200.0, 190.0, 4, 82.0)"
        )
        self.conn.execute(
            "INSERT INTO favorites(symbol, added_at, source, snapshot_json) "
            "VALUES('FAV1', '2026-12-28', 'MANUAL', '{}')"
        )
        self.conn.commit()

        res = json.loads(app_entry.export_tradingview_watchlist(str(self.data_dir)))
        self.assertTrue(res["ok"])
        self.assertEqual(res["count"], 3)
        self.assertIn("###PORTFOLIO\nNSE:HELD1", res["text"])
        self.assertIn("###ACTIONABLE\nNSE:PLAN1", res["text"])
        self.assertIn("###FAVOURITES\nNSE:FAV1", res["text"])


if __name__ == "__main__":
    unittest.main()
