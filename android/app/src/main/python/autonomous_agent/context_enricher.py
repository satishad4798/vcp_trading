"""Read-only News & Earnings context enricher for the Autonomous Agent.

Reads `seen_news`, `deep_ai_reviews`, and `ai_reviews` from the shared SQLite
connection (with graceful fallback if those tables do not exist in minimal
test databases), verifies RSS headline relevance via `_headline_matches_symbol`,
and enforces freshness windows on both news alerts and Deep AI reports.
"""

from __future__ import annotations

import sqlite3
from datetime import datetime, date
from email.utils import parsedate_to_datetime
from pathlib import Path
import sys
from typing import Any

SCRIPTS_DIR = Path(__file__).resolve().parent.parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))


def _clean_symbol(sym: str) -> str:
    return (sym or "").replace(".NS", "").replace(".BO", "").strip().upper()


def _parse_date_only(raw: str | None) -> date | None:
    txt = str(raw or "").strip()
    if not txt:
        return None
    for fmt in ("%Y-%m-%d", "%Y/%m/%d", "%d-%m-%Y"):
        try:
            return datetime.strptime(txt[:10], fmt).date()
        except Exception:
            pass
    try:
        return parsedate_to_datetime(txt).date()
    except Exception:
        return None


def _headline_is_valid(sym: str, title: str, company_name: str = "") -> bool:
    try:
        import real_monitor
        return bool(real_monitor._headline_matches_symbol(sym, title, company_name=company_name))
    except Exception:
        return sym.lower() in (title or "").lower()


def _truncate_sentence(text: str, max_len: int) -> str:
    """Trim text cleanly at a sentence boundary (or word boundary) without mid-word clipping."""
    s = " ".join(str(text or "").split()).strip()
    if len(s) <= max_len:
        return s
    head = s[:max_len]
    for sep in (". ", "; ", "! ", "? "):
        idx = head.rfind(sep)
        if idx >= int(max_len * 0.45):
            return head[: idx + 1].strip()
    ws = head.rfind(" ")
    if ws >= int(max_len * 0.5):
        return head[:ws].rstrip(" ,;:-") + "…"
    return head.rstrip(" ,;:-") + "…"


def enrich_symbols_context(
    conn: sqlite3.Connection,
    symbols: list[str],
    news_limit_per_symbol: int = 5,
    reference_date: str | None = None,
    news_max_age_days: int = 3,
    report_stale_days: int = 5,
) -> dict[str, dict[str, Any]]:
    """Return symbol-verified & freshness-checked news/earnings context keyed by symbol."""
    ref_dt = _parse_date_only(reference_date) or datetime.now().date()
    clean_syms = sorted({_clean_symbol(s) for s in symbols if _clean_symbol(s)})
    result: dict[str, dict[str, Any]] = {
        sym: {
            "news_alerts": [],
            "critical_negative_news": False,
            "positive_news": False,
            "earnings_catalyst": "",
            "news_catalysts": "",
            "ai_grade": "",
            "ai_verdict": "",
            "report_date": "",
            "report_age_days": None,
            "report_is_stale": False,
        }
        for sym in clean_syms
    }
    if not clean_syms:
        return result

    query_syms = []
    for sym in clean_syms:
        query_syms.extend([sym, f"{sym}.NS", f"{sym}.BO"])
    placeholders = ",".join("?" for _ in query_syms)

    # Best-effort company name lookup so `_headline_matches_symbol` avoids false-positive RSS spillover
    company_names: dict[str, str] = {}
    try:
        for r in conn.execute(f"SELECT symbol, company_name FROM symbol_meta WHERE UPPER(symbol) IN ({placeholders})", query_syms).fetchall():
            sym = _clean_symbol(r["symbol"] if hasattr(r, "keys") else r[0])
            cn = (r["company_name"] if hasattr(r, "keys") else r[1]) or ""
            if sym and cn and sym not in company_names:
                company_names[sym] = cn
    except sqlite3.OperationalError:
        pass

    # 1. Read seen_news (non-dismissed, symbol-verified, within freshness window)
    try:
        rows = conn.execute(
            f"""
            SELECT symbol, title, pub_date, first_seen, sentiment,
                   is_critical, is_high_impact, summary
            FROM seen_news
            WHERE UPPER(symbol) IN ({placeholders})
              AND COALESCE(dismissed, 0) = 0
            ORDER BY COALESCE(first_seen, pub_date, '') DESC
            """,
            query_syms,
        ).fetchall()
        for row in rows:
            raw_sym = row["symbol"] if hasattr(row, "keys") else row[0]
            sym = _clean_symbol(raw_sym)
            if sym not in result:
                continue
            title = (row["title"] if hasattr(row, "keys") else row[1]) or ""
            pub_date = (row["pub_date"] if hasattr(row, "keys") else row[2]) or ""
            first_seen = (row["first_seen"] if hasattr(row, "keys") else row[3]) or ""
            sentiment = ((row["sentiment"] if hasattr(row, "keys") else row[4]) or "").strip().upper()
            is_critical = bool(row["is_critical"] if hasattr(row, "keys") else row[5])
            is_high_impact = bool(row["is_high_impact"] if hasattr(row, "keys") else row[6])
            summary = (row["summary"] if hasattr(row, "keys") else row[7]) or ""

            if not _headline_is_valid(sym, title, company_names.get(sym, "")):
                continue

            item_dt = _parse_date_only(first_seen) or _parse_date_only(pub_date)
            age_days = max(0, (ref_dt - item_dt).days) if item_dt else 0
            if age_days > 7:
                continue

            entry = result[sym]
            if is_critical and sentiment == "NEGATIVE" and age_days <= news_max_age_days:
                entry["critical_negative_news"] = True
            if sentiment == "POSITIVE" and age_days <= news_max_age_days:
                entry["positive_news"] = True

            if len(entry["news_alerts"]) < news_limit_per_symbol:
                entry["news_alerts"].append(
                    {
                        "title": title,
                        "sentiment": sentiment or "NEUTRAL",
                        "is_critical": is_critical,
                        "is_high_impact": is_high_impact,
                        "summary": _truncate_sentence(summary, 200),
                        "pub_date": pub_date,
                        "age_days": age_days,
                    }
                )
    except sqlite3.OperationalError:
        pass

    # 2. Read deep_ai_reviews (latest review per symbol, checking age vs report_stale_days)
    try:
        rows = conn.execute(
            f"""
            SELECT symbol, review_date, grade, verdict, earnings_financials, news_catalysts
            FROM deep_ai_reviews
            WHERE UPPER(symbol) IN ({placeholders})
            ORDER BY review_date DESC, created_at DESC
            """,
            query_syms,
        ).fetchall()
        seen_deep: set[str] = set()
        for row in rows:
            raw_sym = row["symbol"] if hasattr(row, "keys") else row[0]
            sym = _clean_symbol(raw_sym)
            if sym not in result or sym in seen_deep:
                continue
            seen_deep.add(sym)
            rev_date = (row["review_date"] if hasattr(row, "keys") else row[1]) or ""
            rev_dt = _parse_date_only(rev_date)
            age_days = max(0, (ref_dt - rev_dt).days) if rev_dt else None
            stale = bool(age_days is not None and age_days >= report_stale_days)

            entry = result[sym]
            entry["report_date"] = rev_date
            entry["report_age_days"] = age_days
            entry["report_is_stale"] = stale
            if not stale:
                entry["ai_grade"] = (row["grade"] if hasattr(row, "keys") else row[2]) or ""
                entry["ai_verdict"] = (row["verdict"] if hasattr(row, "keys") else row[3]) or ""
                entry["earnings_catalyst"] = _truncate_sentence(row["earnings_financials"] if hasattr(row, "keys") else row[4], 260)
                entry["news_catalysts"] = _truncate_sentence(row["news_catalysts"] if hasattr(row, "keys") else row[5], 200)
    except sqlite3.OperationalError:
        pass

    # 3. Fallback to ai_reviews only if no deep review exists and within freshness window
    try:
        rows = conn.execute(
            f"""
            SELECT symbol, review_date, grade, verdict, catalyst
            FROM ai_reviews
            WHERE UPPER(symbol) IN ({placeholders})
            ORDER BY review_date DESC
            """,
            query_syms,
        ).fetchall()
        seen_basic: set[str] = set()
        for row in rows:
            raw_sym = row["symbol"] if hasattr(row, "keys") else row[0]
            sym = _clean_symbol(raw_sym)
            if sym not in result or sym in seen_basic:
                continue
            seen_basic.add(sym)
            rev_date = (row["review_date"] if hasattr(row, "keys") else row[1]) or ""
            rev_dt = _parse_date_only(rev_date)
            age_days = max(0, (ref_dt - rev_dt).days) if rev_dt else None
            if age_days is not None and age_days >= report_stale_days:
                continue
            entry = result[sym]
            if not entry["report_date"]:
                entry["report_date"] = rev_date
                entry["report_age_days"] = age_days
                entry["report_is_stale"] = False
            if not entry["ai_grade"] and not entry["report_is_stale"]:
                entry["ai_grade"] = (row["grade"] if hasattr(row, "keys") else row[2]) or ""
            if not entry["ai_verdict"] and not entry["report_is_stale"]:
                entry["ai_verdict"] = (row["verdict"] if hasattr(row, "keys") else row[3]) or ""
            if not entry["earnings_catalyst"] and not entry["report_is_stale"]:
                entry["earnings_catalyst"] = _truncate_sentence(row["catalyst"] if hasattr(row, "keys") else row[4], 260)
    except sqlite3.OperationalError:
        pass

    return result
