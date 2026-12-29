import json
import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import sys

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import app_entry  # noqa: E402
import paper_db  # noqa: E402
from autonomous_agent import (  # noqa: E402
    run_agent_cycle,
    get_agent_book_status,
    reset_agent_book,
    export_agent_prompt,
    apply_agent_response,
)
from autonomous_agent.agent_engine import _filter_and_rank_candidates  # noqa: E402
from autonomous_agent.config_manager import BASELINE_CONFIG  # noqa: E402


def _seed_signals(db_path: Path, run_date: str, market_state: str, rows: list[dict]) -> sqlite3.Connection:
    conn = paper_db.connect(str(db_path))
    conn.execute(
        "INSERT OR REPLACE INTO runs (run_date, ts, mode, market_state, bench_close, universe, status) VALUES (?, ?, 'live', ?, 25000.0, 500, 'OK')",
        (run_date, f"{run_date}T15:45:00", market_state),
    )
    for r in rows:
        conn.execute(
            """INSERT OR REPLACE INTO signals
               (run_date, symbol, action, close, pivot, entry, stop, stop_pct, rs, contractions,
                n_contractions, vol_dryup, vol_ratio, base_days, bo_days, vcp_score, market_state, note)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 3, 0.7, ?, 40, 2, ?, ?, 'seed')""",
            (
                run_date,
                r["symbol"],
                r.get("action", "BUY"),
                r["close"],
                r.get("pivot", r["close"]),
                r["close"],
                r.get("stop", round(r["close"] * 0.92, 2)),
                r.get("stop_pct", 5.0),
                r.get("rs", 82.0),
                r.get("contractions", "15 -> 8 -> 4"),
                r.get("vol_ratio", 1.8),
                r.get("vcp_score", 4),
                market_state,
            ),
        )
    conn.commit()
    return conn


def _mock_gemini_from_db(data_dir):
    from autonomous_agent.agent_engine import _get_conn, _latest_market_context, _compute_equity, _heuristic_decide, _filter_and_rank_candidates
    from autonomous_agent.config_manager import get_active_config
    c = _get_conn(str(data_dir))
    rd, ms, smap, pr = _latest_market_context(c)
    cfg = get_active_config(c)
    st, eq, _ = _compute_equity(c, pr)
    op = [dict(r) for r in c.execute("SELECT * FROM agent_trades WHERE status='OPEN'").fetchall()]
    from autonomous_agent.context_enricher import enrich_symbols_context
    octx = enrich_symbols_context(c, [str(x["symbol"]).upper() for x in op], reference_date=rd)
    for x in op:
        su = str(x["symbol"]).upper()
        x["ltp"] = float(pr.get(su) or x["entry_price"])
        if su in octx:
            x.update(octx[su])
    cands = _filter_and_rank_candidates(smap, cfg, max_candidates=12, conn=c, market_state=ms, cycle_date=rd)
    c.close()
    return _heuristic_decide(ms, float(st["cash"]), eq, cfg, op, cands)

class AutonomousAgentTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self.tmp.name)
        db_dir = self.data_dir / "data" / "paper"
        db_dir.mkdir(parents=True, exist_ok=True)
        self.db_path = db_dir / "paper.db"
        c = paper_db.connect(str(self.db_path))
        c.close()
        self._gemini_patcher = patch(
            "autonomous_agent.agent_engine.call_gemini_json",
            side_effect=lambda *a, **kw: _mock_gemini_from_db(self.data_dir),
        )
        self._gemini_patcher.start()
        self.addCleanup(self._gemini_patcher.stop)

    def tearDown(self):
        self.tmp.cleanup()

    def test_isolation_from_manual_trades_and_weak_market_stays_in_cash(self):
        conn = _seed_signals(
            self.db_path,
            "2026-12-10",
            "WEAK",
            [{"symbol": "SYRMA", "close": 1000.0, "stop": 900.0, "vcp_score": 4, "rs": 85.0}],
        )
        # Seed a REAL manual trade to ensure complete isolation
        conn.execute(
            "INSERT INTO trades (symbol, entry_date, entry_price, qty_initial, qty_open, initial_stop, current_stop, status, account) VALUES ('SAKAR', '2026-12-01', 1000.0, 10, 10, 950.0, 950.0, 'OPEN', 'REAL')"
        )
        conn.commit()
        conn.close()

        res = json.loads(run_agent_cycle(str(self.data_dir), run_date="2026-12-10", gemini_api_key=""))
        self.assertFalse(res["ok"])
        self.assertIn("Gemini API key", res["error"])

        # With valid Gemini response on WEAK market -> stays 100% cash
        with patch("autonomous_agent.agent_engine.call_gemini_json", return_value={"cycle_summary": "Weak market", "manage_open": [], "buy_orders": [], "watchlist_updates": []}):
            res_ok = json.loads(run_agent_cycle(str(self.data_dir), run_date="2026-12-10", gemini_api_key="test-key"))
        self.assertTrue(res_ok["ok"])
        self.assertEqual(len(res_ok["buys"]), 0)

        conn = paper_db.connect(str(self.db_path))
        status = get_agent_book_status(conn, {"SYRMA": 1000.0})
        self.assertEqual(status["summary"]["cash"], 1000000.0)
        self.assertEqual(status["summary"]["open_count"], 0)
        real_cnt = conn.execute("SELECT COUNT(*) FROM trades WHERE account='REAL'").fetchone()[0]
        self.assertEqual(real_cnt, 1)
        conn.close()

    def test_firm_5pct_sl_atr_filter_sizing_and_feedback_loop(self):
        # 1. Strong market: HIGHATR rejected (stop_pct=15 -> atr_pct=7.5 > 4.5), GOODSYM bought with firm 5% SL cap & 1.5% risk
        conn = _seed_signals(
            self.db_path,
            "2026-12-10",
            "STRONG",
            [
                {"symbol": "HIGHATR", "close": 500.0, "stop": 425.0, "stop_pct": 15.0, "vcp_score": 5, "rs": 90.0},
                {"symbol": "GOODSYM", "close": 1000.0, "stop": 900.0, "stop_pct": 5.0, "vcp_score": 4, "rs": 82.0, "vol_ratio": 1.8},
            ],
        )
        conn.close()

        res1 = json.loads(run_agent_cycle(str(self.data_dir), gemini_api_key="test-key", run_date="2026-12-10"))
        self.assertTrue(res1["ok"])
        syms_bought = [b["symbol"] for b in res1["buys"]]
        self.assertIn("GOODSYM", syms_bought)
        self.assertNotIn("HIGHATR", syms_bought)
        notifs1 = res1.get("notifications_to_post") or []
        self.assertTrue(any(n["symbol"] == "GOODSYM" and n["kind"] == "AGENT_TRADE" and n["tab"] == 2 for n in notifs1))

        buy = next(b for b in res1["buys"] if b["symbol"] == "GOODSYM")
        # Firm 8% SL floor: 1000 * 0.92 = 920; unproven bucket enters staged 5% starter tranche (₹50,000 = 50 shares)
        self.assertEqual(buy["stop"], 920.0)
        self.assertEqual(buy["qty"], 50)

        # 2. Next day price hits stop (910 <= 920) -> closes trade, logs forensic reflection & reward score
        _seed_signals(
            self.db_path,
            "2026-12-11",
            "STRONG",
            [{"symbol": "GOODSYM", "action": "WAIT", "close": 910.0, "stop": 900.0, "vcp_score": 3, "rs": 75.0}],
        ).close()
        res2 = json.loads(run_agent_cycle(str(self.data_dir), gemini_api_key="test-key", run_date="2026-12-11"))
        self.assertEqual(res2["closed"], 1)
        self.assertEqual(len(res2["reflections"]), 1)
        self.assertIn("reward_score", res2["reflections"][0])
        notifs2 = res2.get("notifications_to_post") or []
        self.assertTrue(any(n["symbol"] == "GOODSYM" and n["group"] == "negative" for n in notifs2))

        # Prompt injection contains reflection lesson & reward attribution
        prompt = export_agent_prompt(str(self.data_dir))
        self.assertIn("GOODSYM", prompt)

        # Manual Claude Code JSON apply executes cleanly
        manual_json = json.dumps({
            "cycle_summary": "Manual Claude Code check",
            "manage_open": [],
            "buy_orders": [],
            "watchlist_updates": [{"symbol": "MANIPALHOS", "action": "READY", "trigger_price": 800, "planned_stop": 760, "planned_target": 900, "next_step": "Buy above 800", "reasoning": "Tight VCP"}],
        })
        res3 = json.loads(apply_agent_response(str(self.data_dir), manual_json, run_date="2026-12-11"))
        self.assertTrue(res3["ok"])
        conn = paper_db.connect(str(self.db_path))
        st = get_agent_book_status(conn, {})
        self.assertIn("MANIPALHOS", [w["symbol"] for w in st["watchlist"]])
        conn.close()

        # Reset restores baseline
        rst = json.loads(reset_agent_book(str(self.data_dir)))
        self.assertTrue(rst["ok"])

    def test_critical_negative_news_blocks_buy_and_earnings_catalyst_enriched(self):
        conn = _seed_signals(
            self.db_path,
            "2026-12-10",
            "STRONG",
            [
                {"symbol": "BADNEWS", "close": 500.0, "stop": 475.0, "stop_pct": 5.0, "vcp_score": 5, "rs": 92.0, "vol_ratio": 2.0},
                {"symbol": "GOODCAT", "close": 500.0, "stop": 475.0, "stop_pct": 5.0, "vcp_score": 4, "rs": 85.0, "vol_ratio": 1.8},
            ],
        )
        conn.execute(
            """INSERT INTO seen_news (title_hash, symbol, title, link, pub_date, is_high_impact, first_seen, sentiment, is_critical, dismissed, summary)
               VALUES ('h_bad_1', 'BADNEWS', 'BADNEWS faces SEBI penalty & CFO exit', 'https://x', '2026-12-10T10:00:00', 1, '2026-12-10T10:00:00', 'NEGATIVE', 1, 0, 'Regulatory action.')"""
        )
        conn.execute(
            """INSERT INTO deep_ai_reviews (review_date, symbol, grade, verdict, earnings_financials, news_catalysts, created_at)
               VALUES ('2026-12-10', 'GOODCAT', 'A+', 'BUY_NOW', 'Q3 PAT +48% YoY', 'New defense order win', '2026-12-10T10:00:00')"""
        )
        conn.commit()
        conn.close()

        res = json.loads(run_agent_cycle(str(self.data_dir), gemini_api_key="test-key", run_date="2026-12-10"))
        self.assertTrue(res["ok"])
        bought_syms = [b["symbol"] for b in res["buys"]]
        self.assertNotIn("BADNEWS", bought_syms)
        self.assertIn("GOODCAT", bought_syms)

        prompt = export_agent_prompt(str(self.data_dir))
        self.assertIn("Q3 PAT +48% YoY", prompt)

    def test_watchlist_pivot_breakout_enters_without_buy_tag_and_noise_capped_at_12(self):
        rows = [
            # Watchlist setup at/above pivot (not tagged BUY yet) -> should enter capped at 10% (₹1L)
            {"symbol": "TRIGWATCH", "action": "WAIT-TRIGGER", "close": 502.0, "pivot": 500.0, "stop": 475.0, "stop_pct": 5.0, "vcp_score": 5, "rs": 94.0, "vol_ratio": 2.1},
            # Slightly below pivot (-3%) -> filtered into Watchlist stalking, NOT bought
            {"symbol": "STALKWAIT", "action": "WATCH", "close": 485.0, "pivot": 500.0, "stop": 465.0, "stop_pct": 4.2, "vcp_score": 4, "rs": 88.0, "vol_ratio": 1.6},
            # Deep inside base (-12%) -> rejected as noise by math pre-filter
            {"symbol": "DEEPNOISE", "action": "WATCH", "close": 440.0, "pivot": 500.0, "stop": 420.0, "stop_pct": 4.5, "vcp_score": 4, "rs": 88.0, "vol_ratio": 1.6},
        ]
        # Seed 16 more strong setups to verify math filter trims noisy 60-70 list down to top 12
        for i in range(16):
            rows.append(
                {"symbol": f"CAND{i:02d}", "action": "WATCH", "close": 490.0, "pivot": 500.0, "stop": 470.0, "stop_pct": 4.0, "vcp_score": 3, "rs": 75.0 + i * 0.4, "vol_ratio": 1.4}
            )
        conn = _seed_signals(self.db_path, "2026-12-10", "STRONG", rows)
        conn.close()

        signals = {r["symbol"]: dict(r, ext_pct=round((r["close"] - r["pivot"]) / r["pivot"] * 100, 2), atr_pct=2.0) for r in rows}
        ranked = _filter_and_rank_candidates(signals, dict(BASELINE_CONFIG), max_candidates=12)
        ranked_syms = [r["symbol"] for r in ranked]
        self.assertLessEqual(len(ranked), 12)
        self.assertNotIn("DEEPNOISE", ranked_syms)
        self.assertIn("TRIGWATCH", ranked_syms)

        res = json.loads(run_agent_cycle(str(self.data_dir), gemini_api_key="test-key", run_date="2026-12-10"))
        bought = {b["symbol"]: b for b in res["buys"]}
        self.assertIn("TRIGWATCH", bought)
        self.assertNotIn("STALKWAIT", bought)
        self.assertNotIn("DEEPNOISE", bought)
        self.assertLessEqual(bought["TRIGWATCH"]["qty"] * bought["TRIGWATCH"]["entry"], 100000.0)

    def test_same_day_rerun_does_not_pile_more_buys_and_reconsiders_open_trades(self):
        rows = [
            {"symbol": f"LEAD{i}", "action": "BUY", "close": 500.0, "pivot": 495.0, "stop": 475.0, "stop_pct": 4.0, "vcp_score": 5, "rs": 92.0 - i, "vol_ratio": 1.9}
            for i in range(4)
        ]
        conn = _seed_signals(self.db_path, "2026-12-10", "STRONG", rows)
        conn.close()

        # First run opens 2 positions (slots_left=2)
        res1 = json.loads(run_agent_cycle(str(self.data_dir), gemini_api_key="test-key", run_date="2026-12-10"))
        self.assertEqual(len(res1["buys"]), 2)

        # Second click on same cycle_date must NOT open 2 more positions, yet must re-evaluate open positions (e.g. exit on new critical negative news)
        conn = paper_db.connect(str(self.db_path))
        lead0 = res1["buys"][0]["symbol"]
        conn.execute(
            """INSERT INTO seen_news (title_hash, symbol, title, pub_date, first_seen, sentiment, is_critical, is_high_impact, dismissed)
               VALUES ('h_rerun', ?, ?, '2026-12-10', '2026-12-10T16:00:00', 'NEGATIVE', 1, 1, 0)""",
            (lead0, f"{lead0} faces critical regulatory penalty"),
        )
        conn.commit()
        conn.close()

        res2 = json.loads(run_agent_cycle(str(self.data_dir), gemini_api_key="test-key", run_date="2026-12-10"))
        self.assertEqual(len(res2["buys"]), 0)
        # Original Run #1 summary must be preserved with a compact re-check suffix (not wiped!)
        self.assertIn(res1["summary"].split(" • Re-checked ")[0], res2["summary"])
        self.assertIn("Re-checked", res2["summary"])

        # Manual pasted JSON (override_plan) on the same day IS still allowed
        manual_res = json.loads(apply_agent_response(str(self.data_dir), json.dumps({
            "cycle_summary": "Manual paste override applied.",
            "manage_open": [],
            "buy_orders": [],
            "watchlist_updates": [],
        }), run_date="2026-12-10"))
        self.assertTrue(manual_res["ok"])
        self.assertIn("Manual paste override applied.", manual_res["summary"])
        # Previous summary on the same day must also be preserved when manually pasting
        self.assertIn(res1["summary"].split(" • Re-checked ")[0], manual_res["summary"])

        conn = paper_db.connect(str(self.db_path))
        st = get_agent_book_status(conn, {})
        open_syms = [p["symbol"] for p in st["open_positions"]]
        closed_syms = [p["symbol"] for p in st["closed_trades"]]
        self.assertEqual(len(open_syms) + len(closed_syms), 2)
        self.assertIn(lead0, closed_syms)
        conn.close()

    def test_stale_deep_report_and_unmatched_rss_news_filtered(self):
        rows = [
            {"symbol": "STALEREP", "action": "BUY", "close": 500.0, "pivot": 495.0, "stop": 475.0, "stop_pct": 4.0, "vcp_score": 4, "rs": 85.0, "vol_ratio": 1.6},
            {"symbol": "TATAMOTORS", "action": "BUY", "close": 800.0, "pivot": 795.0, "stop": 765.0, "stop_pct": 4.0, "vcp_score": 4, "rs": 86.0, "vol_ratio": 1.7},
        ]
        conn = _seed_signals(self.db_path, "2026-12-10", "STRONG", rows)
        # False-positive RSS headline matching another company under TATAMOTORS -> should be ignored
        conn.execute(
            """INSERT INTO seen_news (title_hash, symbol, title, pub_date, first_seen, sentiment, is_critical, is_high_impact, dismissed)
               VALUES ('h_fp', 'TATAMOTORS', 'Marine Electricals plant shutdown sparks loss', '2026-12-10', '2026-12-10T10:00:00', 'NEGATIVE', 1, 1, 0)"""
        )
        # Week-old (9d) Deep AI review on STALEREP -> marked stale & excluded from prompt catalyst
        conn.execute(
            """INSERT INTO deep_ai_reviews (review_date, symbol, grade, verdict, earnings_financials, news_catalysts, created_at)
               VALUES ('2026-12-01', 'STALEREP', 'A+', 'BUY_NOW', 'OLD_EARNINGS_DATA_9D_AGO', 'Old catalyst', '2026-12-01T10:00:00')"""
        )
        conn.commit()
        conn.close()

        res = json.loads(run_agent_cycle(str(self.data_dir), gemini_api_key="test-key", run_date="2026-12-10"))
        bought = [b["symbol"] for b in res["buys"]]
        self.assertIn("TATAMOTORS", bought)

        prompt = export_agent_prompt(str(self.data_dir))
        self.assertNotIn("OLD_EARNINGS_DATA_9D_AGO", prompt)

    def test_unified_sparse_prompt_guards_and_no_offline_pre_enrich(self):
        rows = [
            {"symbol": "ACTBUY", "action": "BUY", "close": 505.0, "pivot": 500.0, "stop": 480.0, "stop_pct": 4.0, "vcp_score": 4, "rs": 84.0, "vol_ratio": 1.6},
            {"symbol": "WATCH5", "action": "WATCH", "close": 495.0, "pivot": 500.0, "stop": 475.0, "stop_pct": 4.0, "vcp_score": 5, "rs": 84.0, "vol_ratio": 1.6},
            {"symbol": "OPENPOS", "action": "BUY", "close": 210.0, "pivot": 200.0, "stop": 190.0, "stop_pct": 5.0, "vcp_score": 5, "rs": 88.0, "vol_ratio": 2.0},
            {"symbol": "AVOIDME", "action": "AVOID", "close": 300.0, "pivot": 300.0, "stop": 285.0, "stop_pct": 5.0, "vcp_score": 5, "rs": 88.0, "vol_ratio": 2.0},
        ]
        conn = _seed_signals(self.db_path, "2026-12-10", "STRONG", rows)
        from autonomous_agent.agent_db import ensure_agent_schema
        ensure_agent_schema(conn)
        conn.execute(
            """INSERT INTO agent_trades
               (symbol, status, entry_date, entry_price, qty_initial, qty_open, initial_stop, current_stop, target_price, market_state, holding_days)
               VALUES ('OPENPOS', 'OPEN', '2026-12-08', 200.0, 100, 100, 190.0, 192.0, 225.0, 'STRONG', 2)"""
        )
        conn.execute(
            """INSERT INTO agent_watchlist
               (symbol, status, trigger_price, planned_stop, planned_target, confidence, next_step, reasoning, setup_json, added_date, updated_at)
               VALUES ('WATCH5', 'READY', 500.0, 475.0, 562.5, 70, 'Watch', 'Tight base', '{"stale":1}', '2026-12-08', '2026-12-09'),
                      ('BROKENWL', 'WATCHING', 400.0, 380.0, 450.0, 62, 'Watch', 'Fell out', '{"stale":1}', '2026-12-05', '2026-12-09')"""
        )
        conn.commit()
        conn.close()

        prompt = export_agent_prompt(str(self.data_dir))
        # No double-escaped setup_json duplication or broken truncation
        self.assertNotIn("setup_json", prompt)
        self.assertNotIn('{"stale":1}', prompt)
        # cycle_summary appears AFTER watchlist_updates in output schema
        self.assertGreater(prompt.index('"cycle_summary"'), prompt.index('"watchlist_updates"'))
        self.assertIn('"outside_top12":true', prompt)
        self.assertIn('"BROKENWL"', prompt)
        self.assertIn('"on_watchlist":true', prompt)
        self.assertIn('"days_on_watchlist":2', prompt)
        self.assertIn('"target_price":225.0', prompt)
        self.assertIn('"pnl_pct":5.0', prompt)
        # Open position & AVOID name excluded from candidates array
        cand_line = next(line for line in prompt.splitlines() if "Unified Candidates" in line)
        self.assertNotIn('"symbol":"OPENPOS"', cand_line)
        self.assertNotIn('"symbol":"AVOIDME"', cand_line)
        self.assertLess(cand_line.index('"ACTBUY"'), cand_line.index('"WATCH5"'))
        self.assertIn('"buy_eligible":true', cand_line)
        self.assertIn('"buy_eligible":false', cand_line)
        self.assertIn('"blocked_reason":"ext -1.00% < 0%"', cand_line)

        # Verify API split keeps rules in system_instruction & telemetry in user payload
        from autonomous_agent.agent_engine import _split_prompt_for_api
        sys_txt, usr_txt = _split_prompt_for_api(prompt)
        self.assertIsNotNone(sys_txt)
        self.assertIn("## Decision Rules", sys_txt)
        self.assertIn("## Live Portfolio State", usr_txt)

        # Verify hard Python buy gates reject ext < 0 and confidence < 75 even if LLM proposes them
        bad_plan = {
            "manage_open": [],
            "buy_orders": [
                {"symbol": "WATCH5", "entry_price": 495.0, "stop_price": 475.0, "confidence": 85},
                {"symbol": "ACTBUY", "entry_price": 505.0, "stop_price": 480.0, "confidence": 65},
            ],
            "watchlist_updates": [],
            "cycle_summary": "Bad buys must be blocked.",
        }
        res_bad = json.loads(run_agent_cycle(str(self.data_dir), run_date="2026-12-10", override_plan=bad_plan))
        self.assertEqual(res_bad["buys"], [])

        # Confirm run_agent_cycle makes exactly 1 Gemini call (no hidden pre-enrichment call)
        with patch("autonomous_agent.agent_engine.call_gemini_json", return_value={"manage_open": [], "buy_orders": [], "watchlist_updates": [], "cycle_summary": "ok"}) as mock_gem:
            run_agent_cycle(str(self.data_dir), run_date="2026-12-10", gemini_api_key="test-key")
        self.assertEqual(mock_gem.call_count, 1)
        self.assertIn("system_instruction", mock_gem.call_args.kwargs)

    def test_configurable_capital_and_per_stock_limit_for_new_trades(self):
        rows = [
            {"symbol": "CAPTEST", "action": "BUY", "close": 100.0, "pivot": 100.0, "stop": 95.0, "stop_pct": 5.0, "vcp_score": 5, "rs": 88.0, "vol_ratio": 2.0},
        ]
        conn = _seed_signals(self.db_path, "2026-12-10", "STRONG", rows)
        conn.close()

        from autonomous_agent.agent_engine import run_agent_cycle

        plan = {
            "market_assessment": "STRONG",
            "watchlist_add": [],
            "watchlist_remove": [],
            "manage_open": [],
            "buy_orders": [{"symbol": "CAPTEST", "reasoning": "Clean breakout", "next_step": "Hold"}],
        }
        # Configure ₹20,00,000 capital and ₹1,50,000 per-stock limit (7.5% of ₹20L)
        res = json.loads(run_agent_cycle(
            str(self.db_path.parent.parent.parent),
            override_plan=plan,
            starting_capital=2000000.0,
            max_stock_amount=150000.0,
        ))
        self.assertTrue(res["ok"])
        c2 = paper_db.connect(str(self.db_path))
        st = c2.execute("SELECT starting_capital FROM agent_account_state WHERE id=1").fetchone()
        tr = c2.execute("SELECT qty_open, entry_price FROM agent_trades WHERE status='OPEN'").fetchall()
        c2.close()
        self.assertEqual(st["starting_capital"], 2000000.0)
        self.assertEqual(len(tr), 1)
        # Starter tranche is half of max_alloc_pct (3.75% of 20L = 75,000) -> 750 shares @ 100
        invested = tr[0]["qty_open"] * tr[0]["entry_price"]
        self.assertLessEqual(invested, 150000.0)
        self.assertGreater(invested, 50000.0)

    def test_pending_lessons_approval_queue_and_8_rule_cap(self):
        root = str(self.db_path.parent.parent.parent)
        conn = _seed_signals(self.db_path, "2026-12-10", "STRONG", [])
        from autonomous_agent.agent_db import ensure_agent_schema
        from autonomous_agent.agent_engine import get_agent_book_status, review_pending_lesson
        from autonomous_agent.config_manager import get_active_config
        from autonomous_agent.reflection_engine import reflect_on_closed_trade
        ensure_agent_schema(conn)

        trade = {
            "id": 99, "symbol": "TCS", "entry_date": "2026-12-01", "entry_price": 100.0,
            "initial_stop": 95.0, "exit_date": "2026-12-05", "avg_exit_price": 112.0,
            "realized_pnl": 1200.0, "r_multiple": 2.4, "mfe_pct": 13.0, "mae_pct": -1.0,
            "holding_days": 4, "exit_reason": "TARGET_HIT",
        }
        ai_ref = {
            "verdict": "WIN_REWARD",
            "lesson": "Scale leaders above 1.5x breakout volume.",
            "updated_learned_rules": ["Scale leaders above 1.5x breakout volume.", "Reject extended entries."],
            "recommended_deltas": {},
        }
        with patch("autonomous_agent.reflection_engine.call_gemini_json", return_value=ai_ref), \
             patch("autonomous_agent.reflection_engine.analyze_closed_trade", return_value={
                 "attribution_tag": "ALPHA_WINNER", "reward_score": 8.0, "stock_ret_pct": 12.0,
                 "index_ret_pct": 1.0, "sector_ret_pct": 2.0, "relative_alpha_pct": 10.0,
                 "sector": "IT", "sector_index": "^CNXIT", "severity": 0.0,
                 "post_news_negative_count": 0, "macro_shock_count": 0, "forensic_summary": "Alpha",
             }):
            reflect_on_closed_trade(conn, trade, gemini_api_key="test-key")
        conn.commit()
        status = get_agent_book_status(conn, {})
        pending = status["pending_lessons"]
        self.assertEqual(len(pending), 2)
        # Rules must NOT auto-merge before approval
        cfg_before = get_active_config(conn)
        self.assertNotIn("Scale leaders above 1.5x breakout volume.", cfg_before.get("learned_rules") or [])
        conn.close()

        # Approve first, reject second
        review_pending_lesson(root, pending[0]["id"], approve=True)
        review_pending_lesson(root, pending[1]["id"], approve=False)
        c2 = paper_db.connect(str(self.db_path))
        cfg_after = get_active_config(c2)
        status2 = get_agent_book_status(c2, {})
        c2.close()
        self.assertEqual(len(status2["pending_lessons"]), 0)
        self.assertLessEqual(len(cfg_after["learned_rules"]), 8)
        self.assertTrue(any(r in cfg_after["learned_rules"] for r in ("Scale leaders above 1.5x breakout volume.", "Reject extended entries.")))

    def test_apply_agent_response_with_watchlist_populates_agent_book(self):
        import app_entry
        conn = _seed_signals(
            self.db_path,
            "2026-12-17",
            "STRONG",
            [
                {"symbol": "MARINE", "action": "WATCH", "close": 470.5, "pivot": 477.25, "stop": 454.0, "stop_pct": 4.87, "vcp_score": 5, "rs": 85.0, "vol_ratio": 0.54, "contractions": "[15, 8, 4]"},
                {"symbol": "AEGISLOG", "action": "WATCH", "close": 1393.0, "pivot": 1409.9, "stop": 1340.6, "stop_pct": 4.92, "vcp_score": 4, "rs": 80.0, "vol_ratio": 0.52, "contractions": "[15, 8, 4]"},
            ],
        )
        conn.close()

        payload = {
            "cycle_summary": "Stalking 2 READY setups.",
            "manage_open": [],
            "buy_orders": [],
            "watchlist_updates": [
                {"symbol": "MARINE", "action": "READY", "trigger_price": 477.25, "planned_stop": 454.0, "planned_target": 535.4, "next_step": "Buy 5%", "reasoning": "Grade-A"},
                {"symbol": "AEGISLOG", "action": "READY", "trigger_price": 1409.9, "planned_stop": 1340.6, "planned_target": 1583.15, "next_step": "Buy 5%", "reasoning": "Grade-A"},
            ],
        }
        res = json.loads(app_entry.apply_agent_prompt_response(str(self.data_dir), json.dumps(payload)))
        self.assertTrue(res.get("ok"))

        st = json.loads(app_entry.get_status(str(self.data_dir)))
        ab = st.get("agent_book")
        self.assertIsNotNone(ab)
        watch_syms = {w["symbol"] for w in ab["watchlist"]}
        self.assertEqual(watch_syms, {"MARINE", "AEGISLOG"})

    def test_call_gemini_json_failover_on_timeout_and_503(self):
        import io
        import urllib.error
        from autonomous_agent.reflection_engine import call_gemini_json

        calls = []

        class _FakeResp:
            def __init__(self, txt: str):
                self._txt = txt
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False
            def read(self):
                return json.dumps({"candidates": [{"content": {"parts": [{"text": self._txt}]}}]}).encode("utf-8")

        def _fake_urlopen(req, timeout=45):
            calls.append(req.full_url)
            if len(calls) == 1:
                raise TimeoutError("The read operation timed out")
            if len(calls) == 2:
                raise urllib.error.HTTPError(req.full_url, 503, "Unavailable", {}, io.BytesIO(b'{"error":{"code":503}}'))
            return _FakeResp('{"ok": true, "buy_orders": []}')

        with patch("autonomous_agent.reflection_engine.urllib.request.urlopen", side_effect=_fake_urlopen), \
             patch("autonomous_agent.reflection_engine.time.sleep"):
            out = call_gemini_json("test-key", "decide prompt", system_instruction="rules")
        self.assertEqual(out, {"ok": True, "buy_orders": []})
        self.assertEqual(len(calls), 3)
        self.assertFalse(any("gemini-2.5-flash" in u for u in calls))

    def test_call_gemini_json_omits_max_tokens_skips_thoughts_and_failovers_on_bad_json(self):
        from autonomous_agent.reflection_engine import call_gemini_json

        seen_payloads = []

        class _FakeResp:
            def __init__(self, payload_obj: dict):
                self._payload = payload_obj
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False
            def read(self):
                return json.dumps(self._payload).encode("utf-8")

        def _fake_urlopen(req, timeout=30):
            seen_payloads.append(json.loads(req.data.decode("utf-8")))
            if len(seen_payloads) == 1:
                # Truncated JSON -> should fail over to next model
                return _FakeResp({
                    "candidates": [{"finishReason": "STOP", "content": {"parts": [{"text": '{"buy_orders": [{"sym'}]}}],
                })
            # Valid JSON preceded by a thought block -> should skip thought & parse JSON
            return _FakeResp({
                "candidates": [{
                    "finishReason": "STOP",
                    "content": {
                        "parts": [
                            {"thought": True, "text": "Let me analyze the setups..."},
                            {"text": '{"manage_open": [], "buy_orders": [], "watchlist_updates": [], "cycle_summary": "ok"}'},
                        ]
                    },
                }]
            })

        with patch("autonomous_agent.reflection_engine.urllib.request.urlopen", side_effect=_fake_urlopen):
            out = call_gemini_json("test-key", "decide prompt", system_instruction="rules")
        self.assertEqual(len(seen_payloads), 2)
        self.assertNotIn("maxOutputTokens", seen_payloads[0]["generationConfig"])
        self.assertNotIn("maxOutputTokens", seen_payloads[1]["generationConfig"])
        self.assertEqual(out["cycle_summary"], "ok")

    def test_carryover_never_resurrects_stale_buy_and_uses_live_price(self):
        _seed_signals(
            self.db_path, "2026-12-22", "STRONG",
            [{"symbol": "AZAD", "action": "BUY", "close": 2865.1, "pivot": 2792.0, "stop": 2645.0, "stop_pct": 5.27, "vcp_score": 3, "rs": 77.0, "vol_ratio": 3.76}],
        ).close()
        _seed_signals(
            self.db_path, "2026-12-28", "STRONG",
            [{"symbol": "AZAD", "action": "WATCH", "close": 2704.7, "pivot": 2948.9, "stop": 2715.7, "stop_pct": 7.9, "vcp_score": 1, "rs": 66.0, "vol_ratio": 0.69}],
        ).close()
        _seed_signals(
            self.db_path, "2026-12-29", "STRONG",
            [
                {"symbol": "LIVEBUY", "action": "BUY", "close": 100.0, "pivot": 99.0, "stop": 94.0, "stop_pct": 5.05, "vcp_score": 4, "rs": 82.0, "vol_ratio": 2.0},
                {"symbol": "DROPBUY", "action": "BUY", "close": 100.0, "pivot": 99.0, "stop": 94.0, "stop_pct": 5.05, "vcp_score": 4, "rs": 82.0, "vol_ratio": 2.0},
            ],
        ).close()

        from autonomous_agent.agent_engine import _latest_market_context
        conn = paper_db.connect(str(self.db_path))
        _, _, smap, pr = _latest_market_context(conn)
        conn.close()
        self.assertNotIn("AZAD", smap)
        self.assertAlmostEqual(pr["AZAD"], 2704.7, places=1)

        override = {
            "manage_open": [],
            "buy_orders": [
                {"symbol": "LIVEBUY", "entry_price": 100.0, "stop_price": 94.0, "confidence": 85},
                {"symbol": "DROPBUY", "entry_price": 100.0, "stop_price": 94.0, "confidence": 85},
            ],
            "watchlist_updates": [],
            "cycle_summary": "Live quote check",
        }
        fake_quotes = {"LIVEBUY": {"ltp": 101.5}, "DROPBUY": {"ltp": 98.0}}
        with patch("yahoo_fetch.fetch_live_quotes", return_value=fake_quotes):
            res = json.loads(run_agent_cycle(str(self.data_dir), run_date="2026-12-29", override_plan=override))
        self.assertTrue(res["ok"])
        bought = {b["symbol"]: b for b in res["buys"]}
        self.assertIn("LIVEBUY", bought)
        self.assertNotIn("DROPBUY", bought)
        self.assertAlmostEqual(bought["LIVEBUY"]["entry"], 101.5, places=2)

    def test_one_time_stale_azad_cleanup_refunds_cash_and_preserves_others(self):
        from autonomous_agent.agent_db import ensure_agent_schema
        conn = paper_db.connect(str(self.db_path))
        ensure_agent_schema(conn)
        conn.execute("UPDATE agent_account_state SET cash=860690.83 WHERE id=1")
        conn.execute(
            """INSERT INTO agent_trades
               (symbol, status, entry_date, entry_price, qty_initial, qty_open, initial_stop, current_stop, target_price, pivot)
               VALUES ('AZAD', 'OPEN', '2026-12-29', 2865.1, 17, 17, 2645.0, 2645.0, 3159.5, 2792.0)"""
        )
        conn.execute(
            """INSERT INTO agent_trades
               (symbol, status, entry_date, entry_price, qty_initial, qty_open, initial_stop, current_stop, target_price, pivot)
               VALUES ('SAKAR', 'OPEN', '2026-12-29', 1026.0, 49, 49, 955.05, 955.05, 1178.88, 1019.0)"""
        )
        conn.execute(
            """INSERT INTO agent_decisions (cycle_date, symbol, action, price, qty)
               VALUES ('2026-12-29', 'AZAD', 'BUY', 2865.1, 17)"""
        )
        conn.commit()

        # Run twice to confirm idempotency
        ensure_agent_schema(conn)
        ensure_agent_schema(conn)

        syms = [r["symbol"] for r in conn.execute("SELECT symbol FROM agent_trades WHERE status='OPEN'").fetchall()]
        decs = conn.execute("SELECT COUNT(*) FROM agent_decisions WHERE symbol='AZAD' AND cycle_date='2026-12-29' AND action='BUY'").fetchone()[0]
        cash = conn.execute("SELECT cash FROM agent_account_state WHERE id=1").fetchone()["cash"]
        conn.close()

        self.assertEqual(syms, ["SAKAR"])
        self.assertEqual(decs, 0)
        self.assertAlmostEqual(cash, 909397.53, places=2)


if __name__ == "__main__":
    unittest.main()
