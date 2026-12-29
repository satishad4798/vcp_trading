"""Spec tests for GTT missing badge, stop-loss % diff from LTP, and orphan/over-qty/duplicate SELL GTT audit."""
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


class TestSpecsGttProtection(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self._tmp.name)
        (self.data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
        self.db_path = self.data_dir / "data" / "paper" / "paper.db"
        conn = db.connect(self.db_path)
        conn.execute(
            "INSERT INTO runs(run_date, status, mode, ts) VALUES('2026-12-28', 'OK', 'live', '2026-12-28T11:00:00')"
        )
        conn.commit()
        conn.close()

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _sell_gtt(self, gid: int, sym: str, qty: int, trigger: float, limit_px: float, status: str = "active") -> dict:
        return {
            "id": gid,
            "status": status,
            "type": "single",
            "condition": {"tradingsymbol": sym, "exchange": "NSE", "trigger_values": [trigger]},
            "orders": [
                {
                    "tradingsymbol": sym,
                    "exchange": "NSE",
                    "transaction_type": "SELL",
                    "quantity": qty,
                    "price": limit_px,
                    "order_type": "LIMIT",
                    "product": "CNC",
                }
            ],
        }

    def test_sell_gtt_audit_flags_orphan_overqty_and_duplicate_and_preserves_on_failed_fetch(self) -> None:
        holdings = [
            {"tradingsymbol": "JSWSTEEL", "exchange": "NSE", "quantity": 40, "average_price": 1280.0, "last_price": 1310.0},
            {"tradingsymbol": "LTF", "exchange": "NSE", "quantity": 55, "average_price": 270.0, "last_price": 268.0},
            {"tradingsymbol": "UNPROT", "exchange": "NSE", "quantity": 10, "average_price": 100.0, "last_price": 102.0},
        ]
        gtts = [
            # Orphan SELL GTT (0 held)
            self._sell_gtt(101, "BLSE", 25, 180.0, 179.0),
            # Over-qty SELL GTT (60 > 40 held)
            self._sell_gtt(102, "JSWSTEEL", 60, 1265.0, 1260.0),
            # Duplicate SELL GTTs on same stock (stop + target = 2 active)
            self._sell_gtt(103, "LTF", 30, 250.0, 249.0),
            self._sell_gtt(104, "LTF", 25, 310.0, 309.0),
            # Inactive/triggered GTT must be ignored
            self._sell_gtt(105, "DEAD", 10, 50.0, 49.0, status="triggered"),
        ]
        res = json.loads(
            app_entry.sync_kite_holdings(
                str(self.data_dir), json.dumps(holdings), json.dumps(gtts), "[]"
            )
        )
        self.assertTrue(res.get("success", res.get("ok", False)))

        status = json.loads(app_entry.get_status(str(self.data_dir)))
        alert_types = {(a["symbol"], a["type"]) for a in status["real_alerts"]}
        self.assertIn(("BLSE", "ORPHAN_GTT"), alert_types)
        self.assertIn(("JSWSTEEL", "OVER_QTY_GTT"), alert_types)
        self.assertIn(("LTF", "DUPLICATE_GTT"), alert_types)
        self.assertNotIn(("DEAD", "ORPHAN_GTT"), alert_types)

        by_sym = {h["symbol"]: h for h in status["real_holdings"]}
        self.assertIsNone(by_sym["UNPROT"]["gtt"])
        self.assertIsNotNone(by_sym["JSWSTEEL"]["gtt"])
        self.assertEqual(by_sym["JSWSTEEL"]["stop_diff_pct"], round(((1260.0 - 1310.0) / 1310.0) * 100, 1))

        # Failed GTT fetch ("null") must preserve prior anomalies instead of clearing them
        app_entry.sync_kite_holdings(str(self.data_dir), json.dumps(holdings), "null", "[]")
        status2 = json.loads(app_entry.get_status(str(self.data_dir)))
        alert_types2 = {(a["symbol"], a["type"]) for a in status2["real_alerts"]}
        self.assertIn(("BLSE", "ORPHAN_GTT"), alert_types2)
        self.assertIn(("JSWSTEEL", "OVER_QTY_GTT"), alert_types2)
        self.assertIn(("LTF", "DUPLICATE_GTT"), alert_types2)


if __name__ == "__main__":
    unittest.main()
