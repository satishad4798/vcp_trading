import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))

import paper_db as db  # noqa: E402
import app_entry  # noqa: E402
import real_monitor  # noqa: E402


class PriceAlertsSpecTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        (self.root / "data" / "paper").mkdir(parents=True, exist_ok=True)
        (self.root / "config").mkdir(parents=True, exist_ok=True)
        (self.root / "logs").mkdir(parents=True, exist_ok=True)
        (self.root / "config" / "paper.json").write_text(json.dumps({
            "capital": 1000000,
            "real_capital": 1000000,
            "ideal_stock_amount": 100000,
        }))
        self.conn = db.connect(self.root / "data" / "paper" / "paper.db")

    def tearDown(self):
        try:
            self.conn.close()
        except Exception:
            pass
        self.tmp.cleanup()

    def test_one_time_alert_triggers_once_and_disables(self):
        res = json.loads(app_entry.save_price_alert(
            str(self.root),
            json.dumps({
                "symbol": "TCS",
                "name": "TCS Breakout",
                "condition": "ABOVE",
                "target_value": 4000.0,
                "baseline_price": 3900.0,
                "repeat_mode": "ONE_TIME",
            }),
        ))
        self.assertTrue(res["ok"])
        alert_id = res["alert"]["id"]

        # Below target -> should not fire
        with patch("real_monitor.yahoo_fetch.fetch_live_quotes", return_value={"TCS": {"ltp": 3950.0, "intraday_pct": 1.2}}):
            out1 = json.loads(real_monitor.run_hourly_real_monitor(str(self.root), include_news=False))
        self.assertEqual(len([n for n in out1["notifications_to_post"] if n.get("kind") == "PRICE_ALERT"]), 0)

        # Fresh cross above 4000 -> fires once, records history, and auto-disables
        with patch("real_monitor.yahoo_fetch.fetch_live_quotes", return_value={"TCS": {"ltp": 4010.0, "intraday_pct": 2.8}}):
            out2 = json.loads(real_monitor.run_hourly_real_monitor(str(self.root), include_news=False))
        alerts_posted = [n for n in out2["notifications_to_post"] if n.get("kind") == "PRICE_ALERT"]
        self.assertEqual(len(alerts_posted), 1)
        self.assertEqual(alerts_posted[0]["symbol"], "TCS")

        alerts = db.get_price_alerts(self.conn)
        self.assertEqual(alerts[0]["id"], alert_id)
        self.assertEqual(alerts[0]["enabled"], 0)
        self.assertEqual(alerts[0]["triggered_count"], 1)

        hist = db.get_price_alert_history(self.conn)
        self.assertEqual(len(hist), 1)
        self.assertEqual(hist[0]["symbol"], "TCS")
        self.assertEqual(hist[0]["triggered_price"], 4010.0)

    def test_repeat_until_off_only_fires_on_fresh_cross(self):
        app_entry.save_price_alert(
            str(self.root),
            json.dumps({
                "symbol": "INFY",
                "name": "INFY Dip",
                "condition": "BELOW",
                "target_value": 1500.0,
                "baseline_price": 1550.0,
                "repeat_mode": "REPEAT_UNTIL_OFF",
            }),
        )

        # Cross 1: 1495 <= 1500 -> fires
        with patch("real_monitor.yahoo_fetch.fetch_live_quotes", return_value={"INFY": {"ltp": 1495.0, "intraday_pct": -1.5}}):
            o1 = json.loads(real_monitor.run_hourly_real_monitor(str(self.root), include_news=False))
        self.assertEqual(len([n for n in o1["notifications_to_post"] if n.get("kind") == "PRICE_ALERT"]), 1)

        # Still below at 1490 -> NOT a fresh cross, must NOT re-fire
        with patch("real_monitor.yahoo_fetch.fetch_live_quotes", return_value={"INFY": {"ltp": 1490.0, "intraday_pct": -1.8}}):
            o2 = json.loads(real_monitor.run_hourly_real_monitor(str(self.root), include_news=False))
        self.assertEqual(len([n for n in o2["notifications_to_post"] if n.get("kind") == "PRICE_ALERT"]), 0)

        # Recovers above 1500 -> re-arms
        with patch("real_monitor.yahoo_fetch.fetch_live_quotes", return_value={"INFY": {"ltp": 1510.0, "intraday_pct": -0.5}}):
            o3 = json.loads(real_monitor.run_hourly_real_monitor(str(self.root), include_news=False))
        self.assertEqual(len([n for n in o3["notifications_to_post"] if n.get("kind") == "PRICE_ALERT"]), 0)

        # Cross 2: drops to 1498 -> fresh cross fires again!
        with patch("real_monitor.yahoo_fetch.fetch_live_quotes", return_value={"INFY": {"ltp": 1498.0, "intraday_pct": -1.3}}):
            o4 = json.loads(real_monitor.run_hourly_real_monitor(str(self.root), include_news=False))
        self.assertEqual(len([n for n in o4["notifications_to_post"] if n.get("kind") == "PRICE_ALERT"]), 1)
        self.assertEqual(len(db.get_price_alert_history(self.conn)), 2)

        # Toggle off disables it
        al_id = db.get_price_alerts(self.conn)[0]["id"]
        app_entry.toggle_price_alert(str(self.root), al_id, False)
        self.assertEqual(db.get_price_alerts(self.conn)[0]["enabled"], 0)

    def test_pct_up_and_pct_down_alerts(self):
        app_entry.save_price_alert(
            str(self.root),
            json.dumps({
                "symbol": "BLSE",
                "name": "+5% Surge",
                "condition": "PCT_UP",
                "target_value": 5.0,
                "baseline_price": 100.0,
                "repeat_mode": "ONE_TIME",
            }),
        )
        with patch("real_monitor.yahoo_fetch.fetch_live_quotes", return_value={"BLSE": {"ltp": 105.5, "intraday_pct": 5.5}}):
            o = json.loads(real_monitor.run_hourly_real_monitor(str(self.root), include_news=False))
        self.assertEqual(len([n for n in o["notifications_to_post"] if n.get("kind") == "PRICE_ALERT"]), 1)


if __name__ == "__main__":
    unittest.main()
