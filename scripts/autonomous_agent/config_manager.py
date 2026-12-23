"""Bounded Configuration Manager for the Autonomous Trading Agent.

Enforces firm risk limits (5% stop-loss ceiling, 1.5% capital risk, 10% / ₹1L max allocation),
ATR volatility cap, target R-multiple, and scale-in / partial profit thresholds.
"""
from __future__ import annotations

import json
import sqlite3
from datetime import datetime

BASELINE_CONFIG = {
    "stop_pct": 8.0,            # Firm 8% structural stop-loss ceiling (1.5% equity risk sizes position)
    "max_atr_pct": 4.5,         # Max daily ATR% volatility threshold
    "min_vcp": 3,
    "min_rs": 70.0,
    "max_extension_pct": 5.0,
    "min_vol_ratio": 1.2,
    "target_r": 2.5,            # Target profit ratio (2.5R)
    "scale_in_trigger_r": 1.0,  # Scale into winners at +1.0R
    "partial_profit_r": 2.0,    # Book 1/3-1/2 partial profit at +2.0R
    "risk_per_trade_pct": 1.5,  # Hard locked: max 1.5% capital risk
    "max_alloc_pct": 10.0,      # Hard locked: max 10% equity (₹1,00,000 on ₹10L) in one stock
    "max_positions": 10,        # Soft ceiling; agent can hold 0-10
}

BASELINE_RULES = [
    "Firm 8% stop-loss ceiling & max 1.5% capital risk per trade (sizing scales down on wider stops).",
    "Reject erratic stocks above ATR% volatility cap; scale in at +1.0R and take partials at +2.0R.",
]

# Min/max safety clamp bounds & max per-reflection step size
PARAM_BOUNDS = {
    "stop_pct": (4.0, 8.0, 0.5),
    "max_atr_pct": (2.5, 6.5, 0.4),
    "min_vcp": (3, 5, 1),
    "min_rs": (65.0, 85.0, 3.0),
    "max_extension_pct": (2.5, 7.0, 1.0),
    "min_vol_ratio": (0.8, 2.0, 0.15),
    "target_r": (2.0, 4.0, 0.25),
    "scale_in_trigger_r": (0.75, 1.75, 0.25),
    "partial_profit_r": (1.5, 3.0, 0.25),
}


def get_active_config(conn: sqlite3.Connection) -> dict:
    """Return latest versioned agent config with parsed learned_rules."""
    row = conn.execute("SELECT * FROM agent_config ORDER BY version DESC LIMIT 1").fetchone()
    if not row:
        return dict(BASELINE_CONFIG, version=1, learned_rules=list(BASELINE_RULES), update_reason="Baseline")
    d = dict(row)
    for k, v in BASELINE_CONFIG.items():
        if d.get(k) is None:
            d[k] = v
    d["max_alloc_pct"] = min(10.0, float(d.get("max_alloc_pct") or 10.0))
    try:
        rules = json.loads(d.get("learned_rules_json") or "[]")
        if not isinstance(rules, list):
            rules = []
    except Exception:
        rules = []
    d["learned_rules"] = [str(r).strip() for r in rules if str(r).strip()]
    return d


def apply_config_update(
    conn: sqlite3.Connection,
    deltas: dict | None,
    new_rules: list[str] | None,
    reason: str,
    trade_id: int | None = None,
) -> tuple[dict, dict]:
    """Clamp deltas against firm risk bounds and insert a new versioned config row."""
    curr = get_active_config(conn)
    applied_deltas: dict[str, float | int] = {}
    next_vals = {k: (int(curr.get(k, BASELINE_CONFIG[k])) if k == "min_vcp" else float(curr.get(k, BASELINE_CONFIG[k])))
                 for k in PARAM_BOUNDS}

    for k, raw_delta in (deltas or {}).items():
        if k not in PARAM_BOUNDS:
            continue
        try:
            dval = float(raw_delta)
        except Exception:
            continue
        if abs(dval) < 1e-6:
            continue
        lo, hi, max_step = PARAM_BOUNDS[k]
        clamped_step = max(-max_step, min(max_step, dval))
        old_val = next_vals[k]
        if k == "min_vcp":
            new_val = int(max(lo, min(hi, round(old_val + clamped_step))))
        else:
            new_val = round(float(max(lo, min(hi, old_val + clamped_step))), 2)
        if new_val != old_val:
            next_vals[k] = new_val
            applied_deltas[k] = round(new_val - old_val, 2) if k != "min_vcp" else int(new_val - old_val)

    cleaned_rules = [str(r).strip() for r in (new_rules or curr.get("learned_rules") or []) if str(r).strip()]
    seen = set()
    final_rules = []
    for r in cleaned_rules:
        key = r.lower()
        if key not in seen:
            seen.add(key)
            final_rules.append(r)
        if len(final_rules) >= 8:
            break

    rules_changed = final_rules != curr.get("learned_rules")
    if not applied_deltas and not rules_changed:
        return curr, {}

    now_iso = datetime.now().isoformat(timespec="seconds")
    cur = conn.execute(
        """INSERT INTO agent_config
           (stop_pct, max_atr_pct, min_vcp, min_rs, max_extension_pct, min_vol_ratio, target_r,
            scale_in_trigger_r, partial_profit_r, risk_per_trade_pct, max_alloc_pct, max_positions,
            learned_rules_json, update_reason, triggered_by_trade_id, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        (
            next_vals["stop_pct"],
            next_vals["max_atr_pct"],
            next_vals["min_vcp"],
            next_vals["min_rs"],
            next_vals["max_extension_pct"],
            next_vals["min_vol_ratio"],
            next_vals["target_r"],
            next_vals["scale_in_trigger_r"],
            next_vals["partial_profit_r"],
            BASELINE_CONFIG["risk_per_trade_pct"],
            BASELINE_CONFIG["max_alloc_pct"],
            BASELINE_CONFIG["max_positions"],
            json.dumps(final_rules),
            reason[:300],
            trade_id,
            now_iso,
        ),
    )
    conn.commit()
    updated = dict(curr)
    updated.update(next_vals)
    updated["version"] = cur.lastrowid
    updated["learned_rules"] = final_rules
    updated["update_reason"] = reason[:300]
    updated["created_at"] = now_iso
    return updated, applied_deltas


def reset_to_baseline(conn: sqlite3.Connection, reason: str = "Manual reset to baseline") -> dict:
    """Create a fresh version reset to firm baseline constraints."""
    now_iso = datetime.now().isoformat(timespec="seconds")
    conn.execute(
        """INSERT INTO agent_config
           (stop_pct, max_atr_pct, min_vcp, min_rs, max_extension_pct, min_vol_ratio, target_r,
            scale_in_trigger_r, partial_profit_r, risk_per_trade_pct, max_alloc_pct, max_positions,
            learned_rules_json, update_reason, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        (
            BASELINE_CONFIG["stop_pct"],
            BASELINE_CONFIG["max_atr_pct"],
            BASELINE_CONFIG["min_vcp"],
            BASELINE_CONFIG["min_rs"],
            BASELINE_CONFIG["max_extension_pct"],
            BASELINE_CONFIG["min_vol_ratio"],
            BASELINE_CONFIG["target_r"],
            BASELINE_CONFIG["scale_in_trigger_r"],
            BASELINE_CONFIG["partial_profit_r"],
            BASELINE_CONFIG["risk_per_trade_pct"],
            BASELINE_CONFIG["max_alloc_pct"],
            BASELINE_CONFIG["max_positions"],
            json.dumps(BASELINE_RULES),
            reason,
            now_iso,
        ),
    )
    conn.commit()
    return get_active_config(conn)
