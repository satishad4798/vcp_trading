"""Spec-backed unit tests for real trades, Kite GTT sync, notifications, and news dedup."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))

import app_entry  # noqa: E402
import dashboard_server  # noqa: E402
import paper_db as db  # noqa: E402
import real_monitor  # noqa: E402


class RealTradesAndGttSpecTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self.tmp.name)
        (self.data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
        # Initialize empty DB schema
        conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
        conn.close()

    def tearDown(self):
        self.tmp.cleanup()

    def test_real_trade_lifecycle_pnl_and_r_multiple(self):
        res = json.loads(
            app_entry.add_real_trade(
                str(self.data_dir), "MARINE", "2026-12-08", 100.0, 10, 90.0, target_pct=25.0
            )
        )
        self.assertTrue(res["success"])
        tid = res["trade_id"]

        # Partial sell 4 @ 120 -> +80 realized, 6 open
        p_res = json.loads(
            app_entry.partial_sell_real_trade(str(self.data_dir), tid, 4, 120.0)
        )
        self.assertTrue(p_res["success"])
        self.assertEqual(p_res["qty_remaining"], 6)
        self.assertAlmostEqual(p_res["partial_pnl"], 80.0)

        # Update stop to 105
        u_res = json.loads(app_entry.update_real_trade(str(self.data_dir), tid, 105.0, 30.0))
        self.assertTrue(u_res["success"])

        # Close remaining 6 @ 130 -> +180 + 80 = 260; init_risk = (100 - 90) * 10 = 100 -> 2.6R
        c_res = json.loads(
            app_entry.close_real_trade(str(self.data_dir), tid, "2026-12-09", 130.0, "TARGET")
        )
        self.assertTrue(c_res["success"])

        conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
        row = conn.execute("SELECT * FROM trades WHERE id=?", (tid,)).fetchone()
        self.assertEqual(row["status"], "CLOSED")
        self.assertEqual(row["qty_open"], 0)
        self.assertAlmostEqual(row["realized_pnl"], 260.0)
        self.assertAlmostEqual(row["r_multiple"], 2.6)
        conn.close()

    def test_sync_kite_holdings_uses_gtt_limit_price_as_stop(self):
        holdings = [
            {
                "tradingsymbol": "MARINE",
                "quantity": 10,
                "t1_quantity": 0,
                "average_price": 450.0,
                "last_price": 460.0,
            }
        ]
        gtts = [
            {
                "id": 9901,
                "status": "active",
                "condition": {"tradingsymbol": "MARINE", "trigger_values": [434.10]},
                "orders": [{"transaction_type": "SELL", "price": 431.90}],
            }
        ]
        res = json.loads(
            app_entry.sync_kite_holdings(
                str(self.data_dir), json.dumps(holdings), json.dumps(gtts)
            )
        )
        self.assertTrue(res["success"])

        conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
        row = conn.execute(
            "SELECT current_stop, setup_json FROM trades WHERE symbol='MARINE' AND account='REAL'"
        ).fetchone()
        self.assertIsNotNone(row)
        self.assertAlmostEqual(row["current_stop"], 431.90)
        setup = json.loads(row["setup_json"])
        self.assertEqual(setup["kite_gtt_id"], 9901)
        self.assertAlmostEqual(setup["kite_gtt_stop"], 431.90)
        conn.close()

    def test_notifications_mark_read_and_mark_all_read(self):
        app_entry.add_real_trade(str(self.data_dir), "TCS", "2026-12-08", 4000.0, 2, 3800.0)
        app_entry.add_real_trade(str(self.data_dir), "INFY", "2026-12-08", 1800.0, 5, 1700.0)

        initial = json.loads(app_entry.get_notifications(str(self.data_dir)))
        self.assertEqual(initial["unread_count"], 2)
        first_id = initial["grouped"]["2026-12-08"][0]["id"]

        app_entry.mark_notification_read(str(self.data_dir), first_id)
        after_one = json.loads(app_entry.get_notifications(str(self.data_dir)))
        self.assertEqual(after_one["unread_count"], 1)

        app_entry.mark_all_notifications_read(str(self.data_dir))
        after_all = json.loads(app_entry.get_notifications(str(self.data_dir)))
        self.assertEqual(after_all["unread_count"], 0)

    def test_real_portfolio_and_holdings_compute_day_pnl_and_pct(self):
        app_entry.add_real_trade(str(self.data_dir), "MARINE", "2026-12-01", 95.0, 10, 88.0)
        today = app_entry.datetime.now(app_entry.IST).strftime("%Y-%m-%d")
        conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
        conn.execute(
            "INSERT INTO runs(run_date, ts, mode, strategy_version, market_state, bench_close, universe, status) "
            "VALUES('2026-12-08', '2026-12-08 12:00:00', 'live', 'v2', 'STRONG', 24000, 50, 'OK')"
        )
        conn.execute(
            "INSERT INTO signals(run_date, symbol, action, close, pivot, stop) VALUES('2026-12-08', 'MARINE', 'BUY', 100.0, 95.0, 88.0)"
        )
        conn.execute(
            "INSERT INTO real_monitor_state(run_date, symbol, last_price, updated_at) VALUES(?, 'MARINE', 105.0, '2026-12-09 11:00:00')",
            (today,),
        )
        conn.commit()
        conn.close()

        status = json.loads(app_entry.get_status(str(self.data_dir)))
        rp = status["real_portfolio"]
        rh = status["real_holdings"][0]
        self.assertAlmostEqual(rh["day_pnl"], 50.0)
        self.assertAlmostEqual(rh["day_pnl_pct"], 5.0)
        self.assertAlmostEqual(rp["day_pnl"], 50.0)
        self.assertAlmostEqual(rp["day_pnl_pct"], 5.0)

    def test_non_nifty500_kite_holding_preserves_last_ltp_across_midnight(self):
        holdings = [{
            "tradingsymbol": "MANIPALHOS",
            "quantity": 62,
            "t1_quantity": 0,
            "average_price": 686.0,
            "last_price": 794.50,
        }]
        gtts = [{
            "id": 9902,
            "status": "active",
            "condition": {"tradingsymbol": "MANIPALHOS", "trigger_values": [752.0]},
            "orders": [{"transaction_type": "SELL", "price": 750.0}],
        }]
        app_entry.sync_kite_holdings(str(self.data_dir), json.dumps(holdings), json.dumps(gtts))
        conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
        conn.execute(
            "INSERT INTO real_monitor_state(run_date, symbol, last_move_bucket, last_alert_types, last_price, updated_at) "
            "VALUES('2020-01-01', 'MANIPALHOS', 0, '', 796.0, '2020-01-01 15:30:00')"
        )
        conn.commit()
        conn.close()

        s = json.loads(app_entry.get_status(str(self.data_dir)))
        h = s["real_holdings"][0]
        self.assertAlmostEqual(h["ltp"], 796.0)
        self.assertNotEqual(h["advice_type"], "EXIT")

    def test_favorites_and_stock_notes_sync_across_views_with_snapshot_fallback(self):
        # 1. Favorite a stock that is NOT in signals, with a snapshot
        snap = json.dumps({"symbol": "CUSTOMSTK", "action": "WATCH", "close": 500.0, "pivot": 510.0, "stop": 470.0, "vcp_score": 4, "rs": 84.0})
        fav_res = json.loads(app_entry.toggle_favorite(str(self.data_dir), "CUSTOMSTK", "WATCH", snap))
        self.assertTrue(fav_res["success"])
        self.assertTrue(fav_res["is_favorite"])

        # 2. Save a custom note on the same symbol and also add a Real trade
        note_res = json.loads(app_entry.save_stock_note(str(self.data_dir), "CUSTOMSTK", "Wait for Q3 breakout above 510"))
        self.assertTrue(note_res["success"])
        app_entry.add_real_trade(str(self.data_dir), "CUSTOMSTK", "2026-12-09", 500.0, 10, 470.0)

        s = json.loads(app_entry.get_status(str(self.data_dir)))
        favs = s["favorites"]
        self.assertEqual(len(favs), 1)
        self.assertEqual(favs[0]["symbol"], "CUSTOMSTK")
        self.assertTrue(favs[0]["is_favorite"])
        self.assertEqual(favs[0]["user_note"], "Wait for Q3 breakout above 510")
        # Real holding also carries the same star & note
        rh = s["real_holdings"][0]
        self.assertTrue(rh["is_favorite"])
        self.assertEqual(rh["user_note"], "Wait for Q3 breakout above 510")

        # 3. Unfavorite & clear note
        app_entry.toggle_favorite(str(self.data_dir), "CUSTOMSTK", "WATCH", "")
        app_entry.save_stock_note(str(self.data_dir), "CUSTOMSTK", "")
        s2 = json.loads(app_entry.get_status(str(self.data_dir)))
        self.assertEqual(len(s2["favorites"]), 0)
        self.assertFalse(s2["real_holdings"][0]["is_favorite"])
        self.assertEqual(s2["real_holdings"][0]["user_note"], "")


class NewsMonitorSpecTest(unittest.TestCase):
    def test_norm_title_hash_deduplicates_across_publishers(self):
        h1 = real_monitor._norm_title_hash("MARINE", "Marine Electricals wins ₹50 Cr order - Mint")
        h2 = real_monitor._norm_title_hash("MARINE", "Marine Electricals wins ₹50 Cr order - Economic Times")
        self.assertEqual(h1, h2)

    def test_negative_headline_detection(self):
        self.assertTrue(real_monitor.is_negative_headline("SEBI issues penalty notice to ABC"))
        self.assertFalse(real_monitor.is_negative_headline("ABC wins major defence order"))

    def test_news_alert_includes_source_and_article_link(self):
        with tempfile.TemporaryDirectory() as tmp:
            data_dir = Path(tmp)
            (data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
            conn = db.connect(data_dir / "data" / "paper" / "paper.db")
            conn.close()
            app_entry.add_real_trade(str(data_dir), "MARINE", "2026-12-08", 450.0, 10, 420.0)
            app_entry.set_notification_prefs(str(data_dir), False, 0, True)

            sample_news = [{
                "symbol": "MARINE",
                "title": "Marine Electricals wins ₹50 Cr order - Mint",
                "link": "https://news.google.com/rss/articles/abc123",
                "pub_date": "2026-12-09 10:15 IST",
                "is_high_impact": True,
            }]
            with patch("yahoo_fetch.fetch_live_quotes", return_value={
                "MARINE": {"ltp": 452.0, "intraday_pct": 0.4, "prev_close": 450.0, "long_name": "Marine Electricals (India) Limited"}
            }), patch("real_monitor.fetch_nse_announcements", return_value={}), \
               patch("real_monitor.fetch_market_rss_pool", return_value={}), \
               patch("real_monitor.fetch_stock_news_today", return_value=sample_news):
                res = json.loads(real_monitor.run_hourly_real_monitor(str(data_dir), include_news=True))

            news_alerts = [n for n in res["notifications_to_post"] if n["kind"] == "NEWS_ALERT"]
            self.assertEqual(len(news_alerts), 1)
            body = news_alerts[0]["body"]
            self.assertIn("Source: Mint", body)
            self.assertIn("https://news.google.com/rss/articles/abc123", body)

    def test_news_sentiment_classification_and_real_news_fields(self):
        self.assertEqual(real_monitor.classify_news_sentiment("ABC wins major ₹200 Cr order - Mint"), "POSITIVE")
        self.assertEqual(real_monitor.classify_news_sentiment("SEBI issues penalty notice to ABC - ET"), "NEGATIVE")
        self.assertEqual(real_monitor.classify_news_sentiment("ABC schedules board meeting next week - Mint"), "NEUTRAL")

        with tempfile.TemporaryDirectory() as tmp:
            data_dir = Path(tmp)
            (data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
            conn = db.connect(data_dir / "data" / "paper" / "paper.db")
            conn.execute(
                "INSERT INTO runs(run_date, ts, mode, strategy_version, market_state, bench_close, universe, status) "
                "VALUES('2026-12-09', '2026-12-09 12:00:00', 'live', 'v2', 'STRONG', 24000, 50, 'OK')"
            )
            conn.execute(
                "INSERT INTO seen_news(title_hash, symbol, title, link, pub_date, is_high_impact, first_seen) "
                "VALUES('h1', 'MARINE', 'Marine wins ₹50 Cr defence order - Mint', 'https://news.google.com/rss/articles/1', '2026-12-09 10:00 IST', 1, '2026-12-09 10:05:00')"
            )
            conn.commit()
            conn.close()
            app_entry.add_real_trade(str(data_dir), "MARINE", "2026-12-08", 450.0, 10, 420.0)
            status = json.loads(app_entry.get_status(str(data_dir)))
            rn = status["real_news"]
            self.assertEqual(len(rn), 1)
            self.assertEqual(rn[0]["sentiment"], "POSITIVE")
            self.assertEqual(rn[0]["source"], "Mint")
            self.assertEqual(rn[0]["link"], "https://news.google.com/rss/articles/1")

    def test_tier1_phrase_negation_and_critical_detection(self):
        # Word-boundary + negation + compound phrases
        self.assertNotEqual(
            real_monitor.classify_news_sentiment("JSWSTEEL narrows loss by 60% in Q3 - Mint"),
            "NEGATIVE",
        )
        self.assertNotEqual(
            real_monitor.classify_news_sentiment("SEBI clears JSWSTEEL in probe - ET"),
            "NEGATIVE",
        )
        self.assertEqual(
            real_monitor.classify_news_sentiment("RBLBANK profit falls 20% YoY - ET"),
            "NEGATIVE",
        )
        # Substring 'fine' inside 'refinery' must not trigger NEGATIVE
        self.assertNotEqual(
            real_monitor.classify_news_sentiment("SAKAR refinery capacity expansion approved - LiveMint"),
            "NEGATIVE",
        )
        # Critical ±5%+ catalyst detection
        self.assertTrue(real_monitor.is_critical_headline("JSWSTEEL gets SEBI penalty notice for fraud"))
        self.assertTrue(real_monitor.is_critical_headline("MARINE wins Rs 500 Cr defence order"))
        self.assertFalse(real_monitor.is_critical_headline("MARINE shares trade flat in early deals"))

    def test_headline_matches_symbol_rejects_sidebar_and_sibling_company_noise(self):
        # Sidebar-only Google News match (Odin/Huntsman merger returned for YATHARTH)
        self.assertFalse(
            real_monitor._headline_matches_symbol(
                "YATHARTH",
                "Competition Commission of India approves merger of Odin Corporation, Huntsman Corporation - LiveLawBiz",
            )
        )
        # Sibling Tata company must NOT match TATAMOTORS
        self.assertFalse(
            real_monitor._headline_matches_symbol(
                "TATAMOTORS",
                "Tata Electronics signs semiconductor fab deal - ET",
            )
        )
        # Short ticker must not match substrings
        self.assertFalse(real_monitor._headline_matches_symbol("BEL", "Shares trade below 50 DMA - Mint"))
        # Valid matches (normalized spaces & truncated 9+ char symbols)
        self.assertTrue(real_monitor._headline_matches_symbol("YATHARTH", "Yatharth Hospital opens new wing - Mint"))
        self.assertTrue(real_monitor._headline_matches_symbol("JSWSTEEL", "JSW Steel Q3 profit jumps 25% - ET"))
        self.assertTrue(real_monitor._headline_matches_symbol("MANIPALHOS", "Manipal Hospitals expands bed capacity - BL"))
        self.assertTrue(real_monitor._headline_matches_symbol("TATAMOTORS", "Tata Motors EV sales rise 18% - ET"))
        # Company name prevents sibling false positives like Tokio Marine / Knowledge Marine
        self.assertTrue(
            real_monitor._headline_matches_symbol(
                "MARINE", "Marine Electricals wins Rs 393.52 crore order bundle - scanx.trade", company_name="Marine Electricals"
            )
        )
        self.assertFalse(
            real_monitor._headline_matches_symbol(
                "MARINE", "Tokio Marine Holdings, Inc. (TKOMY) stock price - Yahoo", company_name="Marine Electricals"
            )
        )
        self.assertFalse(
            real_monitor._headline_matches_symbol(
                "MARINE", "Knowledge Marine (NSE:KMEW) Q2 FY27 results - Kalkine", company_name="Marine Electricals"
            )
        )

    def test_extract_company_name_and_cross_outlet_dedup(self):
        self.assertEqual(real_monitor.extract_company_name("Marine Electricals (India) Limited"), "Marine Electricals")
        self.assertEqual(real_monitor.extract_company_name("Yatharth Hospital & Trauma Care Services Limited"), "Yatharth Hospital")
        self.assertEqual(real_monitor.extract_company_name("JSW Steel Limited"), "JSW Steel")
        self.assertEqual(real_monitor.extract_company_name("Tata Motors Limited"), "Tata Motors")

        # Same order event worded differently across outlets -> near duplicate
        self.assertTrue(
            real_monitor.is_near_duplicate_news(
                "MARINE",
                "Marine Electricals bags Rs 393 cr order - Moneycontrol",
                ["Marine Electricals wins ₹393.52 crore order bundle from four clients - scanx.trade"],
                company_name="Marine Electricals",
            )
        )
        # Same production event -> near duplicate
        self.assertTrue(
            real_monitor.is_near_duplicate_news(
                "JSWSTEEL",
                "JSW Steel’s November output rises 16% to 24.40 lakh tonnes - BusinessLine",
                ["JSW Steel Reports 16% Rise in November Crude Steel Production - HDFC Sky"],
                company_name="JSW Steel",
            )
        )
        # Completely different events same stock -> NOT duplicate
        self.assertFalse(
            real_monitor.is_near_duplicate_news(
                "JSWSTEEL",
                "JSW Steel gets SEBI penalty notice of Rs 10 lakh - ET",
                ["JSW Steel Q3 profit jumps 25% YoY - Mint"],
                company_name="JSW Steel",
            )
        )

    def test_cross_source_priority_deduplicates_google_fallback_after_direct_rss(self):
        from datetime import datetime
        pub_now = datetime.now(real_monitor.IST).strftime("%Y-%m-%d %H:%M IST")
        with tempfile.TemporaryDirectory() as tmp:
            data_dir = Path(tmp)
            (data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
            conn = db.connect(data_dir / "data" / "paper" / "paper.db")
            ok1 = real_monitor._insert_news_if_unique(
                conn,
                "MARINE",
                "Marine Electricals wins ₹393.52 crore order bundle from four clients - CNBC-TV18",
                "https://www.cnbctv18.com/market/marine-order.htm",
                pub_now,
                scope="HOLDING",
                company_name="Marine Electricals",
            )
            ok2 = real_monitor._insert_news_if_unique(
                conn,
                "MARINE",
                "Marine Electricals bags Rs 393 cr order - Moneycontrol",
                "https://news.google.com/rss/articles/xyz",
                pub_now,
                scope="HOLDING",
                company_name="Marine Electricals",
            )
            conn.commit()
            rows = conn.execute("SELECT title, link FROM seen_news WHERE symbol='MARINE'").fetchall()
            conn.close()
            self.assertIsNotNone(ok1)
            self.assertIsNone(ok2)
            self.assertEqual(len(rows), 1)
            self.assertEqual(rows[0]["link"], "https://www.cnbctv18.com/market/marine-order.htm")

    def test_previous_trading_close_cutoff_handles_monday_and_weekday(self):
        from datetime import datetime
        # Monday 2026-12-07 09:25 IST -> Friday 2026-12-04 15:30 IST
        mon = datetime(2026, 12, 7, 9, 25, tzinfo=real_monitor.IST)
        self.assertEqual(
            real_monitor.previous_trading_close_cutoff(mon).strftime("%Y-%m-%d %H:%M"),
            "2026-12-04 15:30",
        )
        # Wednesday 2026-12-09 14:30 IST -> Tuesday 2026-12-08 15:30 IST
        wed = datetime(2026, 12, 9, 14, 30, tzinfo=real_monitor.IST)
        self.assertEqual(
            real_monitor.previous_trading_close_cutoff(wed).strftime("%Y-%m-%d %H:%M"),
            "2026-12-08 15:30",
        )

    def test_critical_news_persists_until_dismissed_and_gemini_runs_once_daily(self):
        from datetime import datetime
        pub_now = datetime.now(real_monitor.IST).strftime("%Y-%m-%d %H:%M IST")
        first_seen_now = datetime.now(real_monitor.IST).strftime("%Y-%m-%d %H:%M:%S")
        with tempfile.TemporaryDirectory() as tmp:
            data_dir = Path(tmp)
            (data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
            conn = db.connect(data_dir / "data" / "paper" / "paper.db")
            conn.execute(
                "INSERT INTO seen_news(title_hash, symbol, title, link, pub_date, is_high_impact, first_seen, sentiment, is_critical, ai_scored, dismissed, scope) "
                "VALUES('crit1', 'MARINE', 'Marine gets SEBI notice - ET', 'https://example.com/1', ?, 1, ?, 'NEUTRAL', 1, 0, 0, 'HOLDING')",
                (pub_now, first_seen_now),
            )
            conn.commit()
            conn.close()
            app_entry.add_real_trade(str(data_dir), "MARINE", "2026-12-08", 450.0, 10, 420.0)

            # Sticky critical news appears even from previous day until dismissed
            s1 = json.loads(app_entry.get_status(str(data_dir)))
            self.assertEqual(len(s1["critical_news_alerts"]), 1)
            self.assertEqual(s1["critical_news_alerts"][0]["title_hash"], "crit1")

            # Mock 1x/day Gemini batch call -> updates sentiment & marks ai_scored=1; second call same day is skipped
            fake_resp = json.dumps([
                {"title_hash": "crit1", "sentiment": "NEGATIVE", "is_critical": True}
            ])
            with patch("real_monitor._call_gemini_news_batch", return_value=fake_resp) as m_gem:
                r1 = real_monitor.score_daily_news_with_gemini(str(data_dir), "fake-key")
                r2 = real_monitor.score_daily_news_with_gemini(str(data_dir), "fake-key")
            self.assertTrue(r1["ran"])
            self.assertFalse(r2["ran"])
            self.assertEqual(m_gem.call_count, 1)

            s2 = json.loads(app_entry.get_status(str(data_dir)))
            self.assertEqual(s2["critical_news_alerts"][0]["sentiment"], "NEGATIVE")

            # Dismiss critical news
            d_res = json.loads(app_entry.dismiss_critical_news(str(data_dir), "crit1"))
            self.assertTrue(d_res["success"])
            s3 = json.loads(app_entry.get_status(str(data_dir)))
            self.assertEqual(len(s3["critical_news_alerts"]), 0)

    def test_prunes_seen_news_older_than_7_days(self):
        from datetime import datetime, timedelta
        old_dt = (datetime.now(real_monitor.IST) - timedelta(days=8)).strftime("%Y-%m-%d %H:%M:%S")
        fresh_dt = datetime.now(real_monitor.IST).strftime("%Y-%m-%d %H:%M:%S")
        with tempfile.TemporaryDirectory() as tmp:
            data_dir = Path(tmp)
            (data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
            conn = db.connect(data_dir / "data" / "paper" / "paper.db")
            conn.execute(
                "INSERT INTO seen_news(title_hash, symbol, title, link, pub_date, is_high_impact, first_seen) "
                "VALUES('old1', 'MARINE', 'Old Marine news - ET', 'https://example.com/old', '2026-12-01 10:00 IST', 0, ?)",
                (old_dt,),
            )
            conn.execute(
                "INSERT INTO seen_news(title_hash, symbol, title, link, pub_date, is_high_impact, first_seen) "
                "VALUES('new1', 'MARINE', 'Fresh Marine news - ET', 'https://example.com/new', '2026-12-10 09:00 IST', 0, ?)",
                (fresh_dt,),
            )
            conn.commit()
            deleted = real_monitor.prune_old_news(conn, days=7)
            remaining = [r["title_hash"] for r in conn.execute("SELECT title_hash FROM seen_news").fetchall()]
            conn.close()
            self.assertEqual(deleted, 1)
            self.assertEqual(remaining, ["new1"])


class SecurityHardeningSpecTest(unittest.TestCase):
    def test_dashboard_blocks_sensitive_repo_paths(self):
        self.assertTrue(dashboard_server.is_safe_report_path("/reports/latest.html"))
        self.assertTrue(dashboard_server.is_safe_report_path("/reports/2026-12-09.md"))
        self.assertFalse(dashboard_server.is_safe_report_path("/data/paper/paper.db"))
        self.assertFalse(dashboard_server.is_safe_report_path("/config/paper.json"))
        self.assertFalse(dashboard_server.is_safe_report_path("/.git/config"))
        self.assertFalse(dashboard_server.is_safe_report_path("/reports/../../data/paper/paper.db"))

    def test_markdown_prompts_load_and_render_without_unresolved_placeholders(self):
        import prompt_loader
        import re

        cases = [
            ("plan_review", {
                "today": "2026-12-10", "market_state": "STRONG", "bench_close": 24200,
                "scope_label": "today's shortlist", "stocks_text": "- MARINE", "real_text": "",
            }),
            ("holdings_review", {"today": "2026-12-10", "ideal_stock_amount": "1,00,000", "holdings_text": "- MARINE"}),
            ("deep_stock_report", {
                "sym": "MARINE", "today": "2026-12-10", "market_state": "STRONG",
                "ltp_str": "470.00", "intraday_pct_str": "+1.20%", "pivot_str": "460.00",
                "stop_str": "430.00", "stop_pct": "6.5", "vcp_score": 4, "rs": 82,
                "tt": "8/8", "contractions": [18, 8], "vol_dryup": 0.6,
                "vol_line": "Tight", "agent_portfolio_context": "Not held", "news_str": "Order win",
            }),
            ("news_sentiment", {"headlines_json": '[{"title_hash":"h1","symbol":"MARINE","title":"Order"}]'}),
            ("agent/decide", {
                "cycle_date": "2026-12-10", "starting_equity": "10,00,000", "max_alloc_inr": "1,00,000",
                "market_context": "State: `STRONG`",
                "config_version": 1, "market_state": "STRONG", "equity": "10,00,000", "cash": "9,50,000",
                "open_count": 1, "max_positions": 10, "stop_pct": 5.0, "risk_per_trade_pct": 1.5,
                "max_alloc_pct": 10.0, "max_atr_pct": 4.5, "min_vcp": 3, "min_rs": 70.0,
                "max_extension_pct": 5.0, "min_vol_ratio": 1.2, "target_r": 2.5,
                "scale_in_trigger_r": 1.0, "partial_profit_r": 2.0,
                "learned_rules": "- Firm 5% SL", "edge_scoreboard": "- STRONG|BUY|HIGH_VOL",
                "sector_cooldowns": "- None", "recent_reflections": "- None",
                "open_positions_json": "[]", "candidates_json": "[]",
            }),
            ("agent/reflect", {
                "symbol": "MARINE", "market_state": "STRONG", "entry_date": "2026-12-01", "entry_price": 460.0,
                "initial_stop": 437.0, "stop_pct": 5.0, "exit_date": "2026-12-10", "exit_price": 518.0,
                "exit_reason": "TARGET_HIT", "realized_pnl": 5800.0, "r_multiple": 2.52,
                "mfe_pct": 13.0, "mae_pct": -1.5, "holding_days": 9,
                "attribution_tag": "ALPHA_WINNER", "reward_score": "+8.5",
                "forensic_summary": "Beat Nifty cleanly", "entry_reasoning": "VCP pivot breakout",
                "vcp_score": 4, "rs": 85.0, "contractions": "14 -> 6", "ext_pct": 1.1, "vol_ratio": 1.9,
                "config_version": 1, "max_atr_pct": 4.5, "min_vcp": 3, "min_rs": 70.0,
                "max_extension_pct": 5.0, "min_vol_ratio": 1.2, "target_r": 2.5,
                "scale_in_trigger_r": 1.0, "partial_profit_r": 2.0, "learned_rules": "- Firm 5% SL",
            }),
        ]
        for name, kwargs in cases:
            rendered = prompt_loader.load_prompt(name, **kwargs)
            self.assertEqual(re.findall(r"\{\{[a-zA-Z0-9_]+\}\}", rendered), [], f"Unresolved placeholder in {name}")
            self.assertIn("{", rendered)


class NotificationPrefsSpecTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self.tmp.name)
        (self.data_dir / "data" / "paper").mkdir(parents=True, exist_ok=True)
        conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
        conn.close()

    def tearDown(self):
        self.tmp.cleanup()

    def test_notification_prefs_defaults_and_update(self):
        prefs = json.loads(app_entry.get_notification_prefs(str(self.data_dir)))
        self.assertFalse(prefs["notify_ai_hold"])
        self.assertEqual(prefs["intraday_move_step_pct"], 2)
        self.assertTrue(prefs["include_news"])
        self.assertTrue(prefs["show_news_banners"])

        updated = json.loads(
            app_entry.set_notification_prefs(str(self.data_dir), False, 3, False, False)
        )
        self.assertFalse(updated["notify_ai_hold"])
        self.assertEqual(updated["intraday_move_step_pct"], 3)
        self.assertFalse(updated["include_news"])
        self.assertFalse(updated["show_news_banners"])

        st = json.loads(app_entry.get_status(str(self.data_dir)))
        self.assertFalse(st["notification_prefs"]["show_news_banners"])
        self.assertEqual(updated["intraday_move_step_pct"], 3)
        self.assertFalse(updated["include_news"])

        reloaded = json.loads(app_entry.get_notification_prefs(str(self.data_dir)))
        self.assertEqual(reloaded, updated)

    def test_record_real_ai_review_suppresses_hold_notifications_by_default(self):
        app_entry.add_real_trade(str(self.data_dir), "TCS", "2026-12-08", 4000.0, 2, 3800.0)
        app_entry.add_real_trade(str(self.data_dir), "INFY", "2026-12-08", 1800.0, 5, 1700.0)
        app_entry.mark_all_notifications_read(str(self.data_dir))

        review_payload = json.dumps({
            "portfolio_summary": "Tighten stops on laggards and hold leaders.",
            "holdings": [
                {"symbol": "TCS", "action": "HOLD", "hold_horizon": "2-4 weeks", "stop_plan": "Keep 3800"},
                {"symbol": "INFY", "action": "EXIT", "hold_horizon": "Now", "stop_plan": "Exit immediately"},
            ],
        })
        res = json.loads(app_entry.record_real_ai_review(str(self.data_dir), review_payload))
        self.assertTrue(res["success"])
        self.assertEqual(res["recorded_count"], 2)
        status_after = json.loads(app_entry.get_status(str(self.data_dir)))
        self.assertEqual(
            (status_after.get("ai_brief") or {}).get("portfolio_advice"),
            "Tighten stops on laggards and hold leaders.",
        )

        # Only INFY (EXIT) should emit a notification, not TCS (HOLD)
        posted = res["notifications_to_post"]
        self.assertEqual(len(posted), 1)
        self.assertEqual(posted[0]["symbol"], "INFY")
        self.assertTrue(posted[0]["title"].startswith("🤖 AI Review: INFY"))
        self.assertNotIn("Real AI Review", posted[0]["title"])

        notifs = json.loads(app_entry.get_notifications(str(self.data_dir)))
        self.assertEqual(notifs["unread_count"], 1)

    def test_hourly_monitor_respects_intraday_move_step_pct(self):
        app_entry.add_real_trade(str(self.data_dir), "MARINE", "2026-12-08", 450.0, 10, 420.0)
        app_entry.set_notification_prefs(str(self.data_dir), False, 2, False)

        # +1.5% should NOT alert when step is 2%
        with patch("yahoo_fetch.fetch_live_quotes", return_value={
            "MARINE": {"ltp": 456.75, "intraday_pct": 1.5, "prev_close": 450.0}
        }):
            r1 = json.loads(real_monitor.run_hourly_real_monitor(str(self.data_dir), include_news=False))
        self.assertEqual(len(r1["notifications_to_post"]), 0)

        # +2.3% SHOULD alert once when step is 2%
        with patch("yahoo_fetch.fetch_live_quotes", return_value={
            "MARINE": {"ltp": 460.35, "intraday_pct": 2.3, "prev_close": 450.0}
        }):
            r2 = json.loads(real_monitor.run_hourly_real_monitor(str(self.data_dir), include_news=False))
        self.assertEqual(len(r2["notifications_to_post"]), 1)
        self.assertEqual(r2["notifications_to_post"][0]["kind"], "INTRADAY_MOVE")

        # Turning step to 0 (Off) suppresses intraday alerts even on +3.5%
        app_entry.set_notification_prefs(str(self.data_dir), False, 0, False)
        with patch("yahoo_fetch.fetch_live_quotes", return_value={
            "MARINE": {"ltp": 465.75, "intraday_pct": 3.5, "prev_close": 450.0}
        }):
            r3 = json.loads(real_monitor.run_hourly_real_monitor(str(self.data_dir), include_news=False))
        self.assertEqual(len(r3["notifications_to_post"]), 0)

    def test_ideal_stock_amount_and_effective_action_with_add_more_guardrails(self):
        # Default ideal_stock_amount is 100000, and set_ideal_stock_amount persists to paper.json + meta
        app_entry.add_real_trade(str(self.data_dir), "STARTER", "2026-12-01", 1000.0, 40, 920.0)   # ₹40,000 invested (< 85% of 1L)
        app_entry.add_real_trade(str(self.data_dir), "FULLPOS", "2026-12-01", 1000.0, 110, 920.0)  # ₹1,10,000 invested (> 1L)
        app_entry.add_real_trade(str(self.data_dir), "STOPOUT", "2026-12-01", 500.0, 100, 480.0)   # Will breach stop

        status0 = json.loads(app_entry.get_status(str(self.data_dir)))
        self.assertEqual(status0["real_portfolio"]["ideal_stock_amount"], 100000.0)

        res_set = json.loads(app_entry.set_ideal_stock_amount(str(self.data_dir), 120000.0))
        self.assertTrue(res_set["success"])
        self.assertEqual(res_set["ideal_stock_amount"], 120000.0)

        with patch("yahoo_fetch.fetch_live_quotes", return_value={
            "STARTER": {"ltp": 1080.0, "intraday_pct": 1.2, "prev_close": 1067.0},
            "FULLPOS": {"ltp": 1080.0, "intraday_pct": 0.5, "prev_close": 1074.6},
            "STOPOUT": {"ltp": 470.0, "intraday_pct": -3.0, "prev_close": 484.5},
        }), patch("yahoo_fetch.download", return_value={}):
            prompt = app_entry.export_real_ai_prompt(str(self.data_dir))
        self.assertIn("IdealStockAlloc=₹120,000", prompt)
        self.assertIn("AddHeadroom=₹80,000", prompt)
        self.assertIn("DO NOT suggest ADD_MORE", prompt)

        review_payload = json.dumps({
            "portfolio_summary": "Pyramid STARTER; exit STOPOUT.",
            "holdings": [
                {
                    "symbol": "STARTER",
                    "action": "ADD_MORE",
                    "action_summary": "Add ~₹80k (74 qty) on tight pullback above ₹1,075",
                    "hold_horizon": "Trail 21-EMA ₹1,020",
                    "stop_plan": "Keep SL ₹920",
                    "detailed_review": "• Strong leader with 67% headroom to ideal ₹1.2L.",
                },
                {
                    "symbol": "STOPOUT",
                    "action": "HOLD",
                    "action_summary": "Hold above ₹480",
                    "hold_horizon": "Above ₹480",
                    "stop_plan": "SL ₹480",
                },
            ],
        })
        rec = json.loads(app_entry.record_real_ai_review(str(self.data_dir), review_payload))
        self.assertTrue(rec["success"])

        with patch("yahoo_fetch.fetch_live_quotes", return_value={
            "STARTER": {"ltp": 1080.0, "intraday_pct": 1.2, "prev_close": 1067.0},
            "FULLPOS": {"ltp": 1080.0, "intraday_pct": 0.5, "prev_close": 1074.6},
            "STOPOUT": {"ltp": 470.0, "intraday_pct": -3.0, "prev_close": 484.5},
        }):
            real_monitor.run_hourly_real_monitor(str(self.data_dir), include_news=False)
        st = json.loads(app_entry.get_status(str(self.data_dir)))

        self.assertEqual(st["real_portfolio"]["ideal_stock_amount"], 120000.0)
        by_sym = {h["symbol"]: h for h in st["real_holdings"]}
        self.assertEqual(by_sym["STARTER"]["effective_action"], "ADD_MORE")
        self.assertIn("Add ~₹80k", by_sym["STARTER"]["ai_review"]["action_summary"])
        # Live stop breach (ltp=470 <= stop=480) MUST override stale HOLD AI review
        self.assertEqual(by_sym["STOPOUT"]["effective_action"], "EXIT")

    def test_news_feed_push_filter_python_summary_and_portfolio_curation(self):
        from datetime import datetime, timedelta
        from paper_trader import IST
        app_entry.add_real_trade(str(self.data_dir), "INFY", "2026-12-08", 1800.0, 10, 1700.0)
        conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
        now_ist = datetime.now(IST)
        today_str = now_ist.strftime("%Y-%m-%d %H:%M IST")
        # 1. Insert a NEUTRAL item and a POSITIVE item via _insert_news_if_unique
        neutral_item = real_monitor._insert_news_if_unique(
            conn, "INFY", "INFY AGM scheduled for next month - Mint", "https://example.com/agm",
            today_str, scope="HOLDING",
            summary="<p>Infosys will hold its <b>annual</b> meeting next month in Bengaluru.</p>",
        )
        pos_item = real_monitor._insert_news_if_unique(
            conn, "INFY", "INFY wins Rs 2,500 cr cloud contract - ET", "https://example.com/win",
            today_str, scope="HOLDING",
            summary="Infosys bagged a multi-year digital transformation order worth Rs 2,500 crore.",
        )
        # Seed an 8-day-old news notification & seen_news row to verify 7-day pruning
        old_ts = (now_ist - timedelta(days=9)).strftime("%Y-%m-%d %H:%M:%S")
        conn.execute(
            "INSERT INTO seen_news(title_hash, symbol, title, link, pub_date, first_seen, sentiment) VALUES(?,?,?,?,?,?,?)",
            ("oldhash999", "INFY", "INFY old news - ET", "https://example.com/old", "2026-11-30", old_ts, "NEUTRAL"),
        )
        conn.execute(
            "INSERT INTO notifications(created_at, date_group, title, body, category, symbol, is_read) VALUES(?,?,?,?,?,?,0)",
            (old_ts + " IST", (now_ist - timedelta(days=9)).strftime("%Y-%m-%d"), "📰 News: INFY", "Old", "NEWS", "INFY"),
        )
        conn.commit()

        # Verify _emit_news_alert suppresses push for NEUTRAL-only batch and pushes for POSITIVE/CRITICAL
        notifs_neutral = []
        real_monitor._emit_news_alert(conn, now_ist.strftime("%Y-%m-%d"), "INFY", [neutral_item], notifs_neutral, scope="HOLDING")
        self.assertEqual(len(notifs_neutral), 0)

        notifs_pos = []
        real_monitor._emit_news_alert(conn, now_ist.strftime("%Y-%m-%d"), "INFY", [pos_item], notifs_pos, scope="HOLDING")
        self.assertEqual(len(notifs_pos), 1)
        self.assertIn("contract", notifs_pos[0]["body"])

        # Verify 7-day pruning removes old seen_news and old NEWS notifications
        real_monitor.prune_old_news(conn, days=7)
        conn.commit()
        self.assertIsNone(conn.execute("SELECT 1 FROM seen_news WHERE title_hash='oldhash999'").fetchone())
        self.assertIsNone(conn.execute("SELECT 1 FROM notifications WHERE title='📰 News: INFY'").fetchone())
        conn.close()

        st = json.loads(app_entry.get_status(str(self.data_dir)))
        # Portfolio real_news must ONLY have high-impact/strong sentiment (NOT NEUTRAL)
        real_titles = [n["title"] for n in st["real_news"]]
        self.assertTrue(any("wins Rs 2,500 cr" in t for t in real_titles))
        self.assertFalse(any("AGM scheduled" in t for t in real_titles))

        # Dedicated all_news feed has BOTH items with HTML-stripped Python summaries
        all_by_hash = {n["title_hash"]: n for n in st["all_news"]}
        self.assertIn(neutral_item["title_hash"], all_by_hash)
        self.assertIn(pos_item["title_hash"], all_by_hash)
        self.assertEqual(
            all_by_hash[neutral_item["title_hash"]]["summary"],
            "Infosys will hold its annual meeting next month in Bengaluru.",
        )

    def test_fetch_symbol_key_news_filters_neutral_and_returns_company_name(self):
        with patch("yahoo_fetch.fetch_live_quotes", return_value={
            "TCS": {"long_name": "Tata Consultancy Services Limited"}
        }), patch("real_monitor.fetch_stock_news_today", return_value=[]):
            # Seed 1 POSITIVE and 1 NEUTRAL item directly
            conn = db.connect(self.data_dir / "data" / "paper" / "paper.db")
            from datetime import datetime
            from paper_trader import IST
            now_s = datetime.now(IST).strftime("%Y-%m-%d %H:%M IST")
            real_monitor._insert_news_if_unique(
                conn, "TCS", "TCS wins Rs 3,000 cr UK banking deal - ET", "https://example.com/tcs-win",
                now_s, scope="PLAN", company_name="Tata Consultancy Services",
                summary="TCS won a major UK banking contract.",
            )
            real_monitor._insert_news_if_unique(
                conn, "TCS", "TCS schedules annual board meeting next Friday - Mint", "https://example.com/tcs-norm",
                now_s, scope="PLAN", company_name="Tata Consultancy Services",
                summary="Routine board meeting schedule.",
            )
            conn.commit()
            conn.close()

            res = json.loads(app_entry.fetch_symbol_key_news(str(self.data_dir), "TCS"))
        self.assertTrue(res["success"])
        self.assertEqual(res["company_name"], "Tata Consultancy")
        titles = [n["title"] for n in res["news"]]
        self.assertTrue(any("3,000 cr" in t for t in titles))
        self.assertFalse(any("board meeting" in t for t in titles))


class GttTrailingAndDismissalSpecTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.d = self.tmp.name
        (Path(self.d) / "data" / "paper").mkdir(parents=True)
        self._conn().close()

    def tearDown(self):
        self.tmp.cleanup()

    def _conn(self):
        return db.connect(Path(self.d) / "data" / "paper" / "paper.db")

    def _gtt(self, gid=1, trig=90.0, limit=89.5, **kw):
        return {"id": gid, "status": "active", "type": "single",
                "condition": {"tradingsymbol": "ABC", "trigger_values": [trig]},
                "orders": [{"transaction_type": "SELL", "price": limit, "quantity": 10}], **kw}

    def _sync(self, gtts, ltp=112.0):
        h = [{"tradingsymbol": "ABC", "quantity": 10, "average_price": 100.0, "last_price": ltp}]
        app_entry.sync_kite_holdings(self.d, json.dumps(h), json.dumps(gtts))
        return self._holding()

    def _status(self):
        return json.loads(app_entry.get_status(self.d))

    def _holding(self):
        return self._status()["real_holdings"][0]

    def _plan(self, gtts):
        return json.loads(app_entry.plan_gtt_update(self.d, "ABC", 112.0, json.dumps(gtts)))

    def test_holding_exposes_gtt_and_fetch_failure_keeps_it(self):
        g = self._sync([self._gtt(7)])["gtt"]
        self.assertEqual((g["id"], g["trigger"], g["limit"], g["qty"], g["count"], g["trailing"]),
                         (7, 90.0, 89.5, 10, 1, False))
        self.assertEqual(self._sync(None)["gtt"]["id"], 7)
        self.assertIsNone(self._sync([])["gtt"])

    def test_duplicate_and_target_gtts(self):
        g = self._sync([self._gtt(1, 95.0), self._gtt(2, 90.0), self._gtt(3, 150.0, 149.0)])["gtt"]
        self.assertEqual((g["id"], g["count"]), (1, 2))

    def test_plan_gtt_update(self):
        self._sync([])
        self.assertEqual(self._plan([])["action"], "CREATE")
        p = self._plan([self._gtt(7)])
        self.assertEqual((p["action"], p["gtt_id"]), ("MODIFY", 7))
        for bad in (None, [self._gtt(1), self._gtt(2)], [self._gtt(1, meta={"trailing_points": 5})],
                    [self._gtt(1, type="two-leg")]):
            self.assertEqual(self._plan(bad)["action"], "BLOCK")
        self.assertEqual(self._plan([self._gtt(1, meta={"trailing_points": 0})])["action"], "MODIFY")

    def test_manual_trailing_expires_with_gtt_id(self):
        h = self._sync([self._gtt(7)])
        app_entry.set_gtt_trailing(self.d, h["id"], True)
        self.assertTrue(self._sync([self._gtt(7)])["gtt"]["trailing"])
        self.assertEqual(self._plan([self._gtt(7)])["action"], "BLOCK")
        self.assertFalse(self._sync([self._gtt(8)])["gtt"]["trailing"])

    def test_record_gtt_saves_id(self):
        h = self._sync([])
        app_entry.record_gtt(self.d, h["id"], 55, 95.0, 94.5, 10)
        h = self._holding()
        self.assertEqual((h["gtt"]["id"], h["gtt"]["trigger"], h["stop"]), (55, 95.0, 94.5))

    def test_trailing_suppresses_raise_stop_but_not_exit(self):
        trail = self._gtt(7, meta={"trailing_points": 5})
        self.assertEqual(self._sync([self._gtt(7)])["advice_type"], "STOP_MOVE")
        self.assertEqual(self._sync([trail])["advice_type"], "HOLD")
        review = json.dumps({"holdings": [{"symbol": "ABC", "action": "RAISE_STOP", "action_summary": "Raise SL"}]})
        with patch("app_entry.yahoo_fetch.fetch_live_quotes", return_value={}):
            res = json.loads(app_entry.record_real_ai_review(self.d, review))
        self.assertEqual(res["notifications_to_post"], [])
        self.assertEqual(self._holding()["effective_action"], "HOLD")
        self.assertEqual(self._sync(None, ltp=85.0)["effective_action"], "EXIT")

    def _age(self, days):
        c = self._conn()
        ts = app_entry.datetime.now(app_entry.IST) - app_entry.timedelta(days=days)
        c.execute("UPDATE action_log SET dismissed_at=?, last_pushed_at=NULL", (ts.strftime("%Y-%m-%d %H:%M:%S"),))
        c.commit()
        c.close()

    def test_dismissed_action_hidden_three_days(self):
        self._sync([self._gtt(7)])
        self.assertEqual(len(self._status()["real_alerts"]), 1)
        app_entry.dismiss_real_action(self.d, "ABC", "STOP_MOVE")
        self.assertEqual(self._status()["real_alerts"], [])
        self._age(2)
        self.assertEqual(self._status()["real_alerts"], [])
        self.assertEqual(self._sync([self._gtt(7)], ltp=85.0)["advice_type"], "EXIT")
        self.assertEqual(self._status()["real_alerts"][0]["type"], "EXIT")
        app_entry.dismiss_real_action(self.d, "ABC", "EXIT")
        self.assertEqual(self._status()["real_alerts"], [])
        self._age(1)
        self.assertEqual(len(self._status()["real_alerts"]), 1)
        self._sync([self._gtt(7)], ltp=112.0)
        self._age(4)
        self.assertEqual(self._status()["real_alerts"][0]["type"], "STOP_MOVE")

    def test_repeat_push_skipped_next_day(self):
        self._sync([self._gtt(7)])
        q = {"ABC": {"ltp": 112.0, "intraday_pct": 0.0}}

        def run():
            with patch("real_monitor.yahoo_fetch.fetch_live_quotes", return_value=q):
                out = json.loads(real_monitor.run_hourly_real_monitor(self.d, include_news=False))
            c = self._conn()
            c.execute("DELETE FROM real_monitor_state")  # simulates a new day
            c.commit()
            c.close()
            return [n["title"] for n in out["notifications_to_post"] if "RAISE STOP" in n["title"]]

        self.assertEqual(len(run()), 1)
        self.assertEqual(run(), [])

    def test_ai_holdings_advice_bullets(self):
        self._sync([])
        for advice, want in (
            (["ABC: hold", "• XYZ: trim"], ["ABC: hold", "XYZ: trim"]),
            ("- ABC: hold.\n2. XYZ: trim", ["ABC: hold.", "XYZ: trim"]),
            ("ABC is strong at Rs. 500. Trim XYZ at 1.5x.", ["ABC is strong at Rs. 500.", "Trim XYZ at 1.5x."]),
        ):
            with patch("app_entry.yahoo_fetch.fetch_live_quotes", return_value={}):
                app_entry.record_real_ai_review(self.d, json.dumps({"portfolio_summary": advice, "holdings": []}))
            self.assertEqual(self._status()["ai_brief"]["advice_bullets"], want)

    def test_dismissed_news_never_shown_again(self):
        self._sync([])
        c = self._conn()
        args = (c, "ABC", "ABC wins Rs 2,500 cr order - Mint", "", app_entry.datetime.now(app_entry.IST).strftime("%Y-%m-%d %H:%M"))
        item = real_monitor._insert_news_if_unique(*args)
        c.commit()
        self.assertEqual(len(self._status()["real_news"]), 1)
        app_entry.dismiss_critical_news(self.d, item["title_hash"])
        st = self._status()
        self.assertEqual(st["real_news"], [])
        self.assertEqual(st["all_news"], [])
        # A near-duplicate from another outlet on a later day must not bring it back
        c.execute("UPDATE seen_news SET pub_date='2020-01-01 10:00'")
        self.assertIsNone(real_monitor._insert_news_if_unique(
            c, "ABC", "ABC wins Rs 2,500 cr new order - ET", "", args[4]))
        self.assertIsNone(real_monitor._insert_news_if_unique(*args))
        c.close()

    def test_sync_kite_holdings_closes_sold_trade_with_avg_exit_price_and_pnl(self):
        # Seed a manually logged REAL holding and a live OTHER holding in Kite (sold stock absent)
        app_entry.add_real_trade(self.d, "MANIPALHOS", "2026-12-10", 500.0, 10, 460.0)
        res = json.loads(app_entry.sync_kite_holdings(
            self.d,
            json.dumps([{"tradingsymbol": "BLSE", "quantity": 10, "average_price": 160.0, "last_price": 170.0}]),
            "[]",
        ))
        self.assertTrue(res["success"])
        self.assertIn("MANIPALHOS", res["closed"])
        c = self._conn()
        row = c.execute("SELECT status, exit_reason, avg_exit_price, realized_pnl, qty_open FROM trades WHERE symbol='MANIPALHOS'").fetchone()
        c.close()
        self.assertEqual(row["status"], "CLOSED")
        self.assertEqual(row["exit_reason"], "KITE_SOLD")
        self.assertEqual(row["qty_open"], 0)
        self.assertGreater(row["avg_exit_price"], 0.0)

    def test_eod_report_generation_get_reports_and_analyze_single_stock(self):
        self._sync([{"tradingsymbol": "BLSE", "quantity": 10, "average_price": 160.0, "last_price": 170.0}])
        with patch("app_entry.yahoo_fetch.fetch_live_quotes", return_value={"BLSE": {"ltp": 170.0, "intraday_pct": 1.0}}):
            gen = json.loads(app_entry.generate_eod_report(self.d, send_push=False))
            self.assertTrue(gen["ok"])
            rep = json.loads(app_entry.get_reports(self.d))
            self.assertTrue(rep["ok"])
            self.assertGreaterEqual(len(rep["eod_reports"]), 1)
        # analyze_single_stock must exist and return valid JSON even on blank symbol
        self.assertTrue(hasattr(app_entry, "analyze_single_stock"))
        chk = json.loads(app_entry.analyze_single_stock(self.d, ""))
        self.assertFalse(chk["success"])

    def test_sync_kite_holdings_updates_avg_price_on_chunked_manual_or_kite_buys(self):
        # First chunk logged manually at 163.75 for 10 shares
        app_entry.add_real_trade(self.d, "BLSE", "2026-12-10", 163.75, 10, 150.0)
        # Second chunk bought in Kite -> Kite reports 63 shares @ 166.73 combined avg
        res = json.loads(app_entry.sync_kite_holdings(
            self.d,
            json.dumps([{"tradingsymbol": "BLSE", "quantity": 53, "t1_quantity": 10, "average_price": 166.73, "last_price": 178.35}]),
            "[]",
        ))
        self.assertTrue(res["success"])
        self.assertIn("BLSE", res["updated"])
        c = self._conn()
        row = c.execute("SELECT qty_open, entry_price FROM trades WHERE symbol='BLSE' AND status='OPEN'").fetchone()
        c.close()
        self.assertEqual(row["qty_open"], 63)
        self.assertAlmostEqual(row["entry_price"], 166.73, places=2)

        # Duplicate symbol rows in Kite holdings payload also combine via weighted average
        res2 = json.loads(app_entry.sync_kite_holdings(
            self.d,
            json.dumps([
                {"tradingsymbol": "BLSE", "quantity": 10, "average_price": 160.0, "last_price": 178.35},
                {"tradingsymbol": "BLSE", "quantity": 10, "average_price": 180.0, "last_price": 178.35},
            ]),
            "[]",
        ))
        self.assertTrue(res2["success"])
        c = self._conn()
        row2 = c.execute("SELECT qty_open, entry_price FROM trades WHERE symbol='BLSE' AND status='OPEN'").fetchone()
        c.close()
        self.assertEqual(row2["qty_open"], 20)
        self.assertAlmostEqual(row2["entry_price"], 170.0, places=2)

    def test_kite_sync_trade_plan_and_news_matching_guards(self):
        import trade_plan
        import real_monitor
        from autonomous_agent.context_enricher import enrich_symbols_context, _truncate_sentence
        from autonomous_agent.sector_map import resolve_symbol_sector

        c = self._conn()
        # 1. trade_plan.plan() must not KeyError on KITE_SYNC entries
        c.execute(
            "INSERT OR REPLACE INTO runs (run_date, market_state, status) VALUES ('2026-12-18', 'STRONG', 'OK')"
        )
        tid = c.execute(
            """INSERT INTO trades (symbol, entry_type, entry_date, entry_price, qty_initial, qty_open, initial_stop, current_stop, pivot, status, account)
               VALUES ('BLSE', 'KITE_SYNC', '2026-12-18', 166.73, 10, 10, 155.0, 155.0, 166.73, 'OPEN', 'REAL')"""
        ).lastrowid
        c.execute(
            """INSERT INTO trade_events (run_date, trade_id, symbol, event, price, qty, note)
               VALUES ('2026-12-18', ?, 'BLSE', 'ENTRY', 166.73, 10, 'Synced from Kite')""",
            (tid,),
        )
        # 2. symbol_meta.sector preserved when real_monitor refreshes company_name
        c.execute(
            "INSERT OR REPLACE INTO symbol_meta (symbol, company_name, sector, updated_at) VALUES ('ENGINERSIN', 'Engineers India', 'INFRA', '2026-12-18')"
        )
        c.commit()

        pl = trade_plan.plan(c, "2026-12-18", 1000000.0)
        self.assertTrue(any(it["symbol"] == "BLSE" and "Kite" in it["why"][0] for it in pl["items"]))

        real_monitor._get_or_update_company_names(c, ["ENGINERSIN"], quotes={"ENGINERSIN": {"long_name": "Engineers India Limited"}})
        sec_row = c.execute("SELECT sector FROM symbol_meta WHERE symbol='ENGINERSIN'").fetchone()
        self.assertEqual(sec_row["sector"], "INFRA")

        # 3. ENGINERSIN must NOT match unrelated Ajax Engineering headline
        self.assertFalse(real_monitor._headline_matches_symbol("ENGINERSIN", "Ajax Engineering shares jump 6.5% - CNBC-TV18", "Engineers India"))
        self.assertTrue(real_monitor._headline_matches_symbol("ENGINERSIN", "Engineers India bags Rs 500 Cr order", "Engineers India"))

        # 4. context_enricher reads symbol_meta (not stock_meta) and truncates cleanly at sentence boundary
        c.execute(
            """INSERT INTO seen_news (title_hash, symbol, title, pub_date, first_seen, sentiment, is_critical, is_high_impact, dismissed)
               VALUES ('h_eng_bad', 'ENGINERSIN', 'Ajax Engineering shares jump 6.5%', '2026-12-18', '2026-12-18T10:00:00', 'POSITIVE', 1, 1, 0)"""
        )
        c.commit()
        ctx = enrich_symbols_context(c, ["ENGINERSIN"], reference_date="2026-12-18")
        self.assertEqual(ctx["ENGINERSIN"]["news_alerts"], [])
        trimmed = _truncate_sentence("Strong revenue growth in defense electronics. Order book rose 40% YoY with steady margins and cash conversion.", 50)
        self.assertEqual(trimmed, "Strong revenue growth in defense electronics.")

        # 5. Expanded sector map resolves key NSE leaders instead of BROAD
        for sym, expected in [("AZAD", "DEFENCE"), ("ASTRAMICRO", "DEFENCE"), ("CYIENTDLM", "DEFENCE"), ("AEGISLOG", "ENERGY"), ("WHEELS", "AUTO"), ("MBAPL", "CHEMICALS")]:
            got, _ = resolve_symbol_sector(c, sym)
            self.assertEqual(got, expected, f"{sym} mapped to {got}")
        c.close()

    def test_sync_kite_holdings_uses_exact_sell_trade_fills_for_profit(self):
        c = self._conn()
        c.execute(
            """INSERT INTO trades (symbol, entry_type, entry_date, entry_price, qty_initial, qty_open, initial_stop, current_stop, pivot, setup_json, status, account)
               VALUES ('MANIPALHOS', 'KITE_SYNC', '2026-12-10', 100.0, 10, 10, 90.0, 90.0, 100.0, '{"last_ltp":105.0}', 'OPEN', 'REAL')"""
        )
        c.commit()
        c.close()

        # Sold in 2 CNC chunks (4 @ 110 + 6 @ 120 = weighted avg 116.0); MIS trade must be ignored
        trades_json = json.dumps([
            {"tradingsymbol": "MANIPALHOS", "transaction_type": "SELL", "product": "CNC", "quantity": 4, "average_price": 110.0, "fill_timestamp": "2026-12-22 10:15:00"},
            {"tradingsymbol": "MANIPALHOS", "transaction_type": "SELL", "product": "CNC", "quantity": 6, "average_price": 120.0, "fill_timestamp": "2026-12-22 11:05:00"},
            {"tradingsymbol": "MANIPALHOS", "transaction_type": "SELL", "product": "MIS", "quantity": 50, "average_price": 200.0, "fill_timestamp": "2026-12-22 12:00:00"},
        ])
        # Even with empty holdings (last position sold), exact SELL fill closes it accurately
        res = json.loads(app_entry.sync_kite_holdings(self.d, "[]", "null", trades_json))
        self.assertTrue(res["success"])
        self.assertEqual(res["closed"], ["MANIPALHOS"])

        c = self._conn()
        tr = c.execute("SELECT status, avg_exit_price, realized_pnl, r_multiple, exit_date, setup_json FROM trades WHERE symbol='MANIPALHOS'").fetchone()
        c.close()
        self.assertEqual(tr["status"], "CLOSED")
        self.assertAlmostEqual(tr["avg_exit_price"], 116.0, places=2)
        self.assertAlmostEqual(tr["realized_pnl"], 160.0, places=2)
        self.assertAlmostEqual(tr["r_multiple"], 1.6, places=2)
        self.assertEqual(tr["exit_date"], "2026-12-22")
        self.assertEqual(json.loads(tr["setup_json"])["exit_price_source"], "KITE_TRADE")

    def test_post_exit_tracking_enrolls_updates_freezes_and_deletes(self):
        c = self._conn()
        # Enroll via Kite full close
        c.execute(
            """INSERT INTO trades (symbol, entry_type, entry_date, entry_price, qty_initial, qty_open, initial_stop, current_stop, pivot, setup_json, status, account)
               VALUES ('EXITED', 'KITE_SYNC', '2026-12-01', 100.0, 10, 10, 92.0, 92.0, 100.0, '{"last_ltp":110.0}', 'OPEN', 'REAL')"""
        )
        c.commit()
        c.close()

        trades_json = json.dumps([
            {"tradingsymbol": "EXITED", "transaction_type": "SELL", "product": "CNC", "quantity": 10, "average_price": 110.0, "fill_timestamp": "2026-12-10 10:00:00"}
        ])
        res = json.loads(app_entry.sync_kite_holdings(self.d, "[]", "null", trades_json))
        self.assertTrue(res["success"])

        c = self._conn()
        rows = db.get_post_exit_tracking(c, active_only=True)
        self.assertEqual(len(rows), 1)
        tid = rows[0]["id"]
        self.assertEqual(rows[0]["symbol"], "EXITED")
        self.assertEqual(rows[0]["track_until"], "2027-01-09")

        # Price moves up to 121 (+10% -> SOLD EARLY), then down to 104.5 (-5% -> GOOD EXIT) on Day 30 -> DONE
        db.update_post_exit_price(c, tid, 121.0, "2026-12-15", "2026-12-15T11:00:00")
        db.update_post_exit_price(c, tid, 104.5, "2027-01-09", "2027-01-09T11:00:00")
        c.commit()
        r_done = db.get_post_exit_tracking(c, active_only=False)[0]
        self.assertEqual(r_done["status"], "DONE")
        self.assertAlmostEqual(r_done["high_after_exit"], 121.0, places=2)
        self.assertAlmostEqual(r_done["low_after_exit"], 104.5, places=2)
        c.close()

        st = json.loads(app_entry.get_status(self.d))
        pe = st["post_exit_tracking"][0]
        self.assertEqual(pe["verdict"], "GOOD EXIT")
        self.assertAlmostEqual(pe["change_pct"], -5.0, places=2)
        self.assertAlmostEqual(pe["delta_inr"], -55.0, places=2)

        # Delete removes tracker without removing closed trade history
        del_res = json.loads(app_entry.delete_post_exit_tracking(self.d, tid))
        self.assertTrue(del_res["ok"])
        c = self._conn()
        self.assertEqual(db.get_post_exit_tracking(c, active_only=False), [])
        closed_cnt = c.execute("SELECT COUNT(*) FROM trades WHERE symbol='EXITED' AND status='CLOSED'").fetchone()[0]
        c.close()
        self.assertEqual(closed_cnt, 1)

    def test_export_tradingview_watchlist_grouped_and_deduped(self):
        c = self._conn()
        c.execute("INSERT OR REPLACE INTO runs (run_date, market_state, status) VALUES ('2026-12-23', 'STRONG', 'OK')")
        c.execute(
            """INSERT INTO trades (symbol, entry_type, entry_date, entry_price, qty_initial, qty_open, initial_stop, current_stop, pivot, status, account)
               VALUES ('JSWSTEEL', 'KITE_SYNC', '2026-12-10', 1280.0, 10, 10, 1200.0, 1200.0, 1280.0, 'OPEN', 'REAL')"""
        )
        c.execute(
            """INSERT INTO signals (run_date, symbol, action, close, pivot, stop, vcp_score, rs)
               VALUES ('2026-12-23', 'ENGINERSIN', 'BUY', 329.5, 322.25, 303.14, 4, 74.0),
                      ('2026-12-23', 'JSWSTEEL', 'BUY', 1310.0, 1300.0, 1250.0, 4, 72.0),
                      ('2026-12-23', 'ASTRAMICRO', 'WATCH', 1778.0, 1829.0, 1735.1, 4, 73.0)"""
        )
        c.execute("INSERT OR REPLACE INTO favorites (symbol, added_at, source, snapshot_json) VALUES ('HAL', '2026-12-23', 'MANUAL', '{}')")
        c.commit()
        c.close()

        res = json.loads(app_entry.export_tradingview_watchlist(self.d))
        self.assertTrue(res["ok"])
        self.assertEqual(res["count"], 4)
        txt = res["text"]
        self.assertIn("###PORTFOLIO\nNSE:JSWSTEEL", txt)
        self.assertIn("###ACTIONABLE\nNSE:ENGINERSIN", txt)
        self.assertLess(txt.index("###PORTFOLIO"), txt.index("###ACTIONABLE"))
        self.assertIn("###WATCH\nNSE:ASTRAMICRO", txt)
        self.assertIn("###FAVOURITES\nNSE:HAL", txt)
        self.assertNotIn("###AGENT", txt)
        # JSWSTEEL must appear only once (under PORTFOLIO, not duplicated in ACTIONABLE)
        self.assertEqual(txt.count("NSE:JSWSTEEL"), 1)


if __name__ == "__main__":
    unittest.main()
