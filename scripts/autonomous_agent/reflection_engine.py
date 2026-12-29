"""Post-Trade Reflection & Continuous Learning Loop for Autonomous Agent."""
from __future__ import annotations

import json
import re
import sqlite3
import time
import urllib.request
from datetime import datetime
from pathlib import Path
import sys

SCRIPTS_DIR = Path(__file__).resolve().parent.parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from prompt_loader import load_prompt  # noqa: E402
from .config_manager import get_active_config, apply_config_update, BASELINE_CONFIG  # noqa: E402
from .forensic_analyzer import analyze_closed_trade  # noqa: E402
from .reward_engine import record_trade_reward, should_run_batch_tune, evaluate_missed_watch_outcomes  # noqa: E402


_LAST_GEMINI_ERROR = ""

HIGH_STAKES_MODELS = (
    "gemini-helium",
    "gemini-3.6-flash",
    "gemini-3.7-flash",
    "gemini-3.8-flash",
    "gemini-3.5-flash",
    "gemini-flash-latest",
    "gemini-3.5-flash-lite",
    "gemini-flash-lite-latest",
)


def get_last_gemini_error() -> str:
    return _LAST_GEMINI_ERROR


def call_gemini_json(
    api_key: str,
    prompt: str,
    model: str = "gemini-helium",
    system_instruction: str | None = None,
    max_output_tokens: int | None = None,
) -> dict | None:
    """Invoke Gemini generateContent and parse JSON object response safely."""
    global _LAST_GEMINI_ERROR
    _LAST_GEMINI_ERROR = ""
    key = (api_key or "").strip()
    if not key:
        _LAST_GEMINI_ERROR = "Empty Gemini API key"
        return None
    models_to_try = []
    for candidate in (model, *HIGH_STAKES_MODELS):
        if candidate and candidate not in models_to_try:
            models_to_try.append(candidate)
    for m_name in models_to_try:
        url = f"https://generativelanguage.googleapis.com/v1beta/models/{m_name}:generateContent?key={key}"
        gen_cfg: dict = {
            "temperature": 0.2,
            "responseMimeType": "application/json",
        }
        if max_output_tokens is not None:
            gen_cfg["maxOutputTokens"] = int(max_output_tokens)
        req_body: dict = {
            "contents": [{"parts": [{"text": prompt}]}],
            "generationConfig": gen_cfg,
        }
        if system_instruction:
            req_body["systemInstruction"] = {"parts": [{"text": system_instruction}]}
        payload = json.dumps(req_body).encode("utf-8")
        timeout_s = 20 if "lite" in m_name else 30
        req = urllib.request.Request(url, data=payload, headers={"Content-Type": "application/json"}, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=timeout_s) as resp:
                body = json.loads(resp.read().decode("utf-8"))
            cand = (body.get("candidates") or [None])[0]
            if not isinstance(cand, dict):
                _LAST_GEMINI_ERROR = f"{m_name}: empty candidates response"
                continue
            finish_reason = str(cand.get("finishReason") or "")
            parts = (cand.get("content") or {}).get("parts") or []
            text_chunks = [
                str(p.get("text") or "")
                for p in parts
                if isinstance(p, dict) and not p.get("thought") and p.get("text")
            ]
            text = "\n".join(text_chunks).strip()
            if finish_reason == "MAX_TOKENS":
                _LAST_GEMINI_ERROR = f"{m_name}: output truncated (MAX_TOKENS)"
                continue
            if not text:
                _LAST_GEMINI_ERROR = f"{m_name}: empty text response ({finish_reason or 'NO_REASON'})"
                continue
            text = re.sub(r"^```(?:json)?\s*|\s*```$", "", text)
            m = re.search(r"\{.*\}", text, re.S)
            return json.loads(m.group(0) if m else text)
        except json.JSONDecodeError as exc:
            _LAST_GEMINI_ERROR = f"{m_name}: invalid JSON ({exc})"
            continue
        except urllib.error.HTTPError as exc:
            err_body = ""
            try:
                err_body = exc.read().decode("utf-8", errors="ignore")[:220]
            except Exception:
                pass
            _LAST_GEMINI_ERROR = f"HTTP {exc.code} ({m_name}): {err_body or exc.reason}"
            if exc.code in (429, 503):
                time.sleep(0.8)
                continue
            if exc.code in (404, 500, 502, 504):
                continue
            return None
        except (TimeoutError, urllib.error.URLError, OSError) as exc:
            _LAST_GEMINI_ERROR = f"{m_name}: {str(exc)[:160]}"
            continue
        except Exception as exc:
            _LAST_GEMINI_ERROR = f"{m_name}: {str(exc)[:180]}"
            continue
    return None


def _heuristic_reflection(trade: dict, setup: dict, cfg: dict, forensic: dict) -> dict:
    """Attribution-aware reflection & rule learning when Gemini is unavailable or fails."""
    r_mult = float(trade.get("r_multiple") or 0.0)
    mfe = float(trade.get("mfe_pct") or 0.0)
    mae = float(trade.get("mae_pct") or 0.0)
    days = int(trade.get("holding_days") or 0)
    ext_pct = float(setup.get("ext_pct") or 0.0)
    vcp = int(setup.get("vcp_score") or 0)
    attr = str(forensic.get("attribution_tag") or "NEUTRAL_SCRATCH")
    reward_score = float(forensic.get("reward_score") or 0.0)
    rules = list(cfg.get("learned_rules") or [])
    deltas: dict[str, float | int] = {}

    if attr == "ALPHA_WINNER" or r_mult >= 1.2:
        verdict = "WIN_REWARD"
        lesson = (
            f"{trade.get('symbol')}: {attr} (+{r_mult:.2f}R, Reward {reward_score:+.1f}/10 in {days}d, "
            f"VCP {vcp}/5, Vol {setup.get('vol_ratio', '-')}x); clean trend follow-through."
        )
        rules.insert(0, "Favor Stage-2 breakouts with strong volume (>=1.5x) & scale winners toward 10% cap at +1R.")
    elif attr == "EARLY_EXIT_GIVEBACK":
        verdict = "LOSS_PENALTY"
        deltas["partial_profit_r"] = -0.25
        deltas["scale_in_trigger_r"] = 0.25
        lesson = (
            f"{trade.get('symbol')}: Hit +{mfe:.1f}% MFE before reversing to {r_mult:+.2f}R "
            f"(Reward {reward_score:+.1f}/10); exit trailing was too loose."
        )
        rules.insert(0, "Lock partial gains earlier & trail SL to breakeven once +1.2R MFE is reached (not an entry fault).")
    elif attr == "MARKET_REGIME_DRAG":
        verdict = "LOSS_PENALTY"
        lesson = (
            f"{trade.get('symbol')}: {attr} ({r_mult:+.2f}R, Nifty {forensic.get('nifty_ret_pct') or 0:+.1f}%, "
            f"discounted Reward {reward_score:+.1f}/10); keep stock VCP rules intact."
        )
        rules.insert(0, "Reduce new exposure if market_state weakens mid-hold; avoid blaming tight VCP rules for broad selloffs.")
    elif attr == "SECTOR_POLICY_SHOCK":
        verdict = "LOSS_PENALTY"
        lesson = (
            f"{trade.get('symbol')}: {attr} in {forensic.get('sector')} ({r_mult:+.2f}R, "
            f"Sector {forensic.get('sector_ret_pct') or 0:+.1f}%, discounted Reward {reward_score:+.1f}/10); sector put on 4d cooldown."
        )
        rules.insert(0, f"Throttle/cool down {forensic.get('sector')} breakouts during macro/policy headwinds.")
    elif attr == "EARNINGS_NEWS_SHOCK":
        verdict = "LOSS_PENALTY"
        lesson = (
            f"{trade.get('symbol')}: Post-entry news/earnings shock ({r_mult:+.2f}R, Reward {reward_score:+.1f}/10); "
            "avoid full sizing right ahead of unconfirmed results/events."
        )
        rules.insert(0, "Stay at 5% starter tranche or wait out imminent quarterly results to dodge overnight gap traps.")
    elif attr == "WEAK_SETUP_FAILURE":
        verdict = "LOSS_PENALTY"
        if ext_pct > 3.5:
            deltas["max_extension_pct"] = -0.5
            rule = f"Avoid buying extended pivots > {max(2.5, float(cfg.get('max_extension_pct', 5.0)) - 0.5):.1f}%."
        else:
            deltas["min_vcp"] = 1 if vcp <= 3 else 0
            deltas["min_rs"] = 2.0
            rule = "Require stronger RS & VCP tightness when broad/sector tape is healthy."
        if deltas.get("min_vcp") == 0:
            deltas.pop("min_vcp", None)
        lesson = (
            f"{trade.get('symbol')}: True breakout failure ({r_mult:+.2f}R in {days}d, MAE {mae:.1f}%, "
            f"Reward {reward_score:+.1f}/10) with flat/up Nifty & Sector."
        )
        rules.insert(0, rule)
    else:
        verdict = "NEUTRAL"
        lesson = f"{trade.get('symbol')}: {attr} ({r_mult:+.2f}R, Reward {reward_score:+.1f}/10); baseline thresholds held."

    return {
        "verdict": verdict,
        "lesson": lesson,
        "param_deltas": deltas,
        "updated_learned_rules": rules[:8],
    }


def _compute_batch_deltas(
    cfg_before: dict,
    current_reward: float,
    current_deltas: dict,
    prior_refs: list[dict],
    missed_regret: float,
) -> tuple[dict, str]:
    """Combine rolling 3-trade reward mean + counterfactual regret for bidirectional tuning."""
    rewards = [float(r.get("reward_score") or 0.0) for r in prior_refs] + [current_reward]
    mean_rew = sum(rewards) / max(1, len(rewards))
    batch_deltas: dict[str, float | int] = {}

    if missed_regret >= 8.0 and mean_rew >= -1.0:
        # Counterfactual relaxation: rejected Watchlist setups are flying -> loosen overly strict filters toward baseline
        if float(cfg_before.get("min_rs", 70.0)) > float(BASELINE_CONFIG["min_rs"]):
            batch_deltas["min_rs"] = -2.0
        if float(cfg_before.get("max_extension_pct", 5.0)) < float(BASELINE_CONFIG["max_extension_pct"]):
            batch_deltas["max_extension_pct"] = 0.5
        if float(cfg_before.get("min_vol_ratio", 1.2)) > float(BASELINE_CONFIG["min_vol_ratio"]):
            batch_deltas["min_vol_ratio"] = -0.1
        return batch_deltas, f"Batch(3) avg reward {mean_rew:+.1f}, missed-watch +{missed_regret:.1f}% -> relaxed toward baseline"

    if mean_rew >= 2.0:
        # Strong positive batch -> gently relax tight entry caps & extend profit target toward baseline/higher R
        if float(cfg_before.get("min_rs", 70.0)) > float(BASELINE_CONFIG["min_rs"]):
            batch_deltas["min_rs"] = -1.5
        if float(cfg_before.get("target_r", 2.5)) < 3.2:
            batch_deltas["target_r"] = 0.25
        return batch_deltas, f"Batch(3) strong reward {mean_rew:+.1f}/10 -> rewarded selectivity"

    if mean_rew <= -2.0:
        # Persistent negative reward across the 3-trade batch -> apply bounded defensive deltas
        for k, v in (current_deltas or {}).items():
            batch_deltas[k] = v
        if not batch_deltas:
            batch_deltas["min_vol_ratio"] = 0.1
        return batch_deltas, f"Batch(3) weak reward {mean_rew:+.1f}/10 -> tightened weak parameters"

    return {}, f"Batch(3) balanced reward {mean_rew:+.1f}/10 -> parameters steady"


def reflect_on_closed_trade(
    conn: sqlite3.Connection,
    trade: dict,
    gemini_api_key: str = "",
) -> dict:
    """Run [Buy -> Close] forensic attribution, record Reward Score & Edge Bucket, and batch-tune every 3 closes."""
    cfg_before = get_active_config(conn)
    cfg_ver_before = int(cfg_before.get("version") or 1)
    try:
        setup = json.loads(trade.get("setup_json") or "{}")
    except Exception:
        setup = {}

    entry_p = float(trade.get("entry_price") or 0.0)
    init_s = float(trade.get("initial_stop") or 0.0)
    stop_pct = round(((entry_p - init_s) / entry_p * 100.0), 2) if entry_p > 0 and init_s > 0 else float(cfg_before.get("stop_pct", 5.0))
    rules_md = "\n".join(f"- {r}" for r in (cfg_before.get("learned_rules") or [])) or "- None"

    forensic = analyze_closed_trade(conn, trade, setup)
    record_trade_reward(conn, trade, setup, forensic)
    reward_score = float(forensic.get("reward_score") or 0.0)
    attribution_tag = str(forensic.get("attribution_tag") or "")
    forensic_summary = str(forensic.get("forensic_summary") or "")

    ai_resp = None
    if (gemini_api_key or "").strip():
        prompt = load_prompt(
            "agent/reflect",
            symbol=trade.get("symbol", ""),
            entry_date=trade.get("entry_date", ""),
            entry_price=round(entry_p, 2),
            initial_stop=round(init_s, 2),
            stop_pct=stop_pct,
            exit_date=trade.get("exit_date", ""),
            exit_price=round(float(trade.get("avg_exit_price") or 0.0), 2),
            exit_reason=trade.get("exit_reason", ""),
            realized_pnl=round(float(trade.get("realized_pnl") or 0.0), 2),
            r_multiple=round(float(trade.get("r_multiple") or 0.0), 2),
            mfe_pct=round(float(trade.get("mfe_pct") or 0.0), 2),
            mae_pct=round(float(trade.get("mae_pct") or 0.0), 2),
            holding_days=int(trade.get("holding_days") or 0),
            entry_reasoning=trade.get("entry_reasoning") or "VCP breakout",
            vcp_score=setup.get("vcp_score", 0),
            rs=round(float(setup.get("rs") or 0.0), 1),
            contractions=setup.get("contractions", ""),
            ext_pct=round(float(setup.get("ext_pct") or 0.0), 2),
            vol_ratio=round(float(setup.get("vol_ratio") or 0.0), 2),
            market_state=trade.get("market_state", "UNKNOWN"),
            attribution_tag=attribution_tag,
            reward_score=f"{reward_score:+.2f}",
            forensic_summary=forensic_summary,
            config_version=cfg_ver_before,
            max_atr_pct=cfg_before.get("max_atr_pct", 4.5),
            min_vcp=cfg_before.get("min_vcp", 3),
            min_rs=cfg_before.get("min_rs", 70.0),
            max_extension_pct=cfg_before.get("max_extension_pct", 5.0),
            min_vol_ratio=cfg_before.get("min_vol_ratio", 1.2),
            target_r=cfg_before.get("target_r", 2.5),
            scale_in_trigger_r=cfg_before.get("scale_in_trigger_r", 1.0),
            partial_profit_r=cfg_before.get("partial_profit_r", 2.0),
            learned_rules=rules_md,
        )
        ai_resp = call_gemini_json(gemini_api_key, prompt)

    parsed = ai_resp if isinstance(ai_resp, dict) and ai_resp.get("lesson") else _heuristic_reflection(
        dict(trade, initial_stop_pct=stop_pct), setup, cfg_before, forensic
    )

    verdict = str(parsed.get("verdict") or "NEUTRAL")
    lesson = str(parsed.get("lesson") or "").strip()
    raw_deltas = parsed.get("param_deltas") if isinstance(parsed.get("param_deltas"), dict) else {}
    new_rules = parsed.get("updated_learned_rules") if isinstance(parsed.get("updated_learned_rules"), list) else None

    batch_ready, prior_refs = should_run_batch_tune(conn, batch_size=3)
    applied_deltas: dict = {}
    cfg_ver_after = cfg_ver_before
    if batch_ready:
        missed_regret = evaluate_missed_watch_outcomes(conn, {}, str(trade.get("exit_date") or ""))
        batch_deltas, batch_reason = _compute_batch_deltas(cfg_before, reward_score, raw_deltas, prior_refs, missed_regret)
        updated_cfg, applied_deltas = apply_config_update(
            conn,
            deltas=batch_deltas,
            new_rules=new_rules,
            reason=f"{batch_reason} | {trade.get('symbol')}",
            trade_id=trade.get("id"),
        )
        cfg_ver_after = int(updated_cfg.get("version") or cfg_ver_before)
    elif new_rules:
        # Queue newly proposed rules into agent_pending_lessons for user review before merging into active memory
        existing_set = {str(x).strip() for x in (cfg_before.get("learned_rules") or [])}
        now_q = datetime.now().isoformat(timespec="seconds")
        for r in new_rules:
            sr = str(r).strip()
            if sr and sr not in existing_set:
                try:
                    conn.execute(
                        "INSERT INTO agent_pending_lessons (created_at, symbol, attribution_tag, lesson, status) VALUES (?, ?, ?, ?, 'PENDING')",
                        (now_q, str(trade.get("symbol") or ""), str(forensic.get("attribution_tag") or ""), sr),
                    )
                except sqlite3.OperationalError:
                    pass

    now_iso = datetime.now().isoformat(timespec="seconds")

    conn.execute(
        """INSERT INTO agent_reflections
           (trade_id, symbol, verdict, realized_pnl, r_multiple, mae_pct, mfe_pct,
            lesson, param_deltas_json, config_version_before, config_version_after,
            reward_score, attribution_tag, forensic_summary, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        (
            trade.get("id"),
            trade.get("symbol"),
            verdict,
            round(float(trade.get("realized_pnl") or 0.0), 2),
            round(float(trade.get("r_multiple") or 0.0), 2),
            round(float(trade.get("mae_pct") or 0.0), 2),
            round(float(trade.get("mfe_pct") or 0.0), 2),
            lesson,
            json.dumps(applied_deltas),
            cfg_ver_before,
            cfg_ver_after,
            reward_score,
            attribution_tag,
            forensic_summary,
            now_iso,
        ),
    )
    conn.commit()
    return {
        "symbol": trade.get("symbol"),
        "verdict": verdict,
        "attribution_tag": attribution_tag,
        "reward_score": reward_score,
        "forensic_summary": forensic_summary,
        "lesson": lesson,
        "applied_deltas": applied_deltas,
        "config_version_before": cfg_ver_before,
        "config_version_after": cfg_ver_after,
    }
