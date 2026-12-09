"""Hourly Real-Holdings Monitor & Today-Only Breaking News Watchdog.

Runs lightweight checks (only on open REAL trades, ~1-3 seconds):
  1. Real Trade Stop-Loss, +10% Breakeven, +20% Trim, and Custom Target % checks.
  2. Whole +/-1% intraday price movement alerts (+1%, +2%, +3%... or -1%, -2%, -3%...)
     with anti-jitter bucket state stored per (run_date, symbol).
  3. Today-only breaking news check via Google News RSS (strict pubDate cutoff +
     SQLite seen_news deduplication so stale/duplicate headlines never notify twice).
"""
from __future__ import annotations

import email.utils
import hashlib
import json
import re
import sys
import xml.etree.ElementTree as ET
from datetime import datetime, timedelta
from pathlib import Path
from urllib.parse import quote_plus

import requests

SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import paper_db as db  # noqa: E402
import yahoo_fetch  # noqa: E402
from paper_trader import IST  # noqa: E402

HIGH_IMPACT_KEYWORDS = (
    "result", "earnings", "profit", "loss", "revenue", "q1", "q2", "q3", "q4",
    "order", "contract", "win", "sebi", "block deal", "bulk deal", "acquisition",
    "merger", "dividend", "bonus", "split", "pledge", "downgrade", "upgrade",
    "target", "penalty", "notice", "raid", "resign", "fraud", "guidance",
    "board", "approval", "usfda", "stake", "buyback", "ipo", "guidance"
)

NEGATIVE_NEWS_KEYWORDS = (
    "loss", "fall", "falls", "fell", "drop", "drops", "dropped", "decline",
    "declines", "slump", "plunge", "crash", "tumble", "downgrade", "penalty",
    "fine", "sebi", "fraud", "raid", "notice", "default", "resign", "resigns",
    "pledge", "miss", "misses", "weak", "cut", "cuts", "probe", "suspend",
    "warning", "lawsuit", "recall", "ban", "debt", "deficit", "crackdown"
)


POSITIVE_NEWS_KEYWORDS = (
    "win", "wins", "won", "order", "orders", "contract", "profit", "profits",
    "surge", "surges", "surged", "jump", "jumps", "jumped", "rally", "rallies",
    "gain", "gains", "upgrade", "upgrades", "approval", "approvals", "dividend",
    "bonus", "buyback", "partnership", "expansion", "boost", "beats", "beat",
    "record", "strong", "growth",
)


def is_negative_headline(title: str) -> bool:
    lower_t = title.lower()
    return any(kw in lower_t for kw in NEGATIVE_NEWS_KEYWORDS)


def classify_news_sentiment(title: str) -> str:
    """Classify a news headline as NEGATIVE, POSITIVE, or NEUTRAL."""
    if is_negative_headline(title):
        return "NEGATIVE"
    lower_t = title.rsplit(" - ", 1)[0].lower()
    if any(re.search(rf"\b{re.escape(kw)}\b", lower_t) for kw in POSITIVE_NEWS_KEYWORDS):
        return "POSITIVE"
    return "NEUTRAL"


def _norm_title_hash(symbol: str, raw_title: str) -> str:
    # Strip trailing " - Publisher" from Google News titles before hashing
    base = raw_title.rsplit(" - ", 1)[0]
    norm = re.sub(r"[^a-z0-9]+", " ", base.lower()).strip()
    return hashlib.sha256(f"{symbol.upper()}:{norm}".encode("utf-8")).hexdigest()[:24]


def fetch_stock_news_today(conn, symbol: str, max_age_hours: int = 20) -> list[dict]:
    """Fetch fresh today/recent news for an NSE stock via Google News RSS, deduplicated via seen_news."""
    now_ist = datetime.now(IST)
    # Reject anything older than max_age_hours OR before yesterday's 15:30 IST close
    prev_close_cutoff = (now_ist - timedelta(days=1)).replace(hour=15, minute=30, second=0, microsecond=0)
    age_cutoff = now_ist - timedelta(hours=max_age_hours)
    cutoff = max(prev_close_cutoff, age_cutoff)

    query = quote_plus(f'"{symbol}" (NSE OR BSE OR stock OR shares OR results) when:1d')
    url = f"https://news.google.com/rss/search?q={query}&hl=en-IN&gl=IN&ceid=IN:en"

    new_items: list[dict] = []
    try:
        resp = requests.get(
            url,
            headers={"User-Agent": "Mozilla/5.0 (compatible; VCPMonitor/1.0)"},
            timeout=10,
        )
        if resp.status_code != 200 or not resp.text:
            return []

        root = ET.fromstring(resp.text)
        channel = root.find("channel")
        if channel is None:
            return []

        now_str = now_ist.strftime("%Y-%m-%d %H:%M:%S")
        for item in channel.findall("item"):
            title = (item.findtext("title") or "").strip()
            link = (item.findtext("link") or "").strip()
            pub_raw = (item.findtext("pubDate") or "").strip()
            if not title or not pub_raw:
                continue

            # Strict date validation: never accept old news
            try:
                dt = email.utils.parsedate_to_datetime(pub_raw)
                if dt.tzinfo is None:
                    dt_ist = dt.replace(tzinfo=IST)
                else:
                    dt_ist = dt.astimezone(IST)
            except Exception:
                continue

            if dt_ist < cutoff:
                continue

            # Make sure the symbol or base name actually relates to the headline
            sym_clean = symbol.upper()
            t_hash = _norm_title_hash(sym_clean, title)
            exists = conn.execute("SELECT 1 FROM seen_news WHERE title_hash=?", (t_hash,)).fetchone()
            if exists:
                continue

            lower_t = title.lower()
            is_high = int(any(kw in lower_t for kw in HIGH_IMPACT_KEYWORDS))
            pub_ist_str = dt_ist.strftime("%Y-%m-%d %H:%M IST")

            conn.execute(
                "INSERT OR IGNORE INTO seen_news(title_hash, symbol, title, link, pub_date, is_high_impact, first_seen) "
                "VALUES(?,?,?,?,?,?,?)",
                (t_hash, sym_clean, title, link, pub_ist_str, is_high, now_str),
            )
            new_items.append({
                "symbol": sym_clean,
                "title": title,
                "link": link,
                "pub_date": pub_ist_str,
                "is_high_impact": bool(is_high),
            })

        # Sort high-impact news first and cap to top 3 per check
        new_items.sort(key=lambda x: (x["is_high_impact"], x["pub_date"]), reverse=True)
        conn.commit()
        return new_items[:3]
    except Exception as e:  # noqa: BLE001
        print(f"[real_monitor] news fetch error for {symbol}: {e}", file=sys.stderr)
        return []


def load_notification_prefs(root: Path) -> dict:
    """Load configurable notification preferences with safe defaults."""
    defaults = {
        "notify_ai_hold": False,
        "intraday_move_step_pct": 2,
        "include_news": True,
    }
    cfg = root / "config" / "notification_prefs.json"
    if cfg.exists():
        try:
            raw = json.loads(cfg.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                defaults["notify_ai_hold"] = bool(raw.get("notify_ai_hold", False))
                step = int(raw.get("intraday_move_step_pct", 2))
                defaults["intraday_move_step_pct"] = max(0, min(10, step))
                defaults["include_news"] = bool(raw.get("include_news", True))
        except Exception:
            pass
    return defaults


def save_notification_prefs(
    root: Path, notify_ai_hold: bool, intraday_move_step_pct: int, include_news: bool
) -> dict:
    """Persist notification preferences to config/notification_prefs.json."""
    prefs = {
        "notify_ai_hold": bool(notify_ai_hold),
        "intraday_move_step_pct": max(0, min(10, int(intraday_move_step_pct))),
        "include_news": bool(include_news),
    }
    cfg = root / "config" / "notification_prefs.json"
    cfg.parent.mkdir(parents=True, exist_ok=True)
    cfg.write_text(json.dumps(prefs, indent=2), encoding="utf-8")
    return prefs


def _record_notif_db(conn, today: str, title: str, body: str, category: str, symbol: str):
    now_ts = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S")
    exists = conn.execute(
        "SELECT 1 FROM notifications WHERE date_group=? AND title=? AND category=?",
        (today, title, category),
    ).fetchone()
    if not exists:
        conn.execute(
            "INSERT INTO notifications(created_at, date_group, title, body, category, symbol, is_read) "
            "VALUES(?,?,?,?,?,?,0)",
            (now_ts, today, title, body, category, symbol),
        )


def run_hourly_real_monitor(data_dir: str, include_news: bool = True) -> str:
    """Inspect open REAL trades for stops, profit/custom targets, +/-1% moves, and fresh news."""
    root = Path(data_dir).resolve()
    db_file = root / "data" / "paper" / "paper.db"
    if not db_file.exists():
        return json.dumps({"ok": True, "checked": 0, "notifications_to_post": []})

    conn = db.connect(db_file)
    real_rows = conn.execute(
        "SELECT * FROM trades WHERE status='OPEN' AND COALESCE(account,'MOCK')='REAL'"
    ).fetchall()
    if not real_rows:
        conn.close()
        return json.dumps({"ok": True, "checked": 0, "notifications_to_post": []})

    today = datetime.now(IST).strftime("%Y-%m-%d")
    now_ts = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S")
    prefs = load_notification_prefs(root)
    move_step = int(prefs.get("intraday_move_step_pct", 2))
    effective_news = bool(include_news) and bool(prefs.get("include_news", True))
    syms = sorted({r["symbol"] for r in real_rows})
    quotes = yahoo_fetch.fetch_live_quotes(syms)

    notifications_to_post: list[dict] = []

    for r in real_rows:
        sym = r["symbol"]
        q = quotes.get(sym)
        if not q:
            continue

        ltp = q["ltp"]
        intraday_pct = q["intraday_pct"]
        entry = float(r["entry_price"] or 0.0)
        stop = float(r["current_stop"] or 0.0)
        target_pct = r["target_pct"] if "target_pct" in r.keys() else None
        partials = r["partials"] or 0
        pnl_pct = round(((ltp / entry) - 1.0) * 100.0, 2) if entry else 0.0

        state_row = conn.execute(
            "SELECT * FROM real_monitor_state WHERE run_date=? AND symbol=?",
            (today, sym),
        ).fetchone()
        last_bucket = int(state_row["last_move_bucket"]) if state_row else 0
        sent_types = set((state_row["last_alert_types"] or "").split(",")) if state_row else set()
        sent_types.discard("")

        def _emit(kind: str, title: str, body: str, category: str, group: str = "positive"):
            _record_notif_db(conn, today, title, body, category, sym)
            notifications_to_post.append({
                "kind": kind,
                "title": title,
                "body": body,
                "symbol": sym,
                "category": category,
                "group": group,
                "tab": 1,  # Real Trades
            })

        # 1. Stop Loss & Profit / Custom Target % Milestones (based on Real Trade entry & stop)
        if stop > 0 and ltp <= stop and "EXIT_STOP" not in sent_types:
            _emit(
                "HOLDING_ALERT",
                f"SELL NOW: {sym} Stop Hit",
                f"LTP ₹{ltp:,.2f} breached your stop ₹{stop:,.2f} ({pnl_pct:+.1f}% from entry ₹{entry:,.2f}).",
                "SELL",
                group="negative",
            )
            sent_types.add("EXIT_STOP")

        if target_pct is not None and float(target_pct) > 0 and pnl_pct >= float(target_pct) and "CUSTOM_TARGET" not in sent_types:
            _emit(
                "HOLDING_ALERT",
                f"TARGET HIT: {sym} ({pnl_pct:+.1f}%)",
                f"Reached your +{float(target_pct):.1f}% target @ ₹{ltp:,.2f} (entry ₹{entry:,.2f}). Book profit or trail stop.",
                "SELL",
                group="positive",
            )
            sent_types.add("CUSTOM_TARGET")
        if pnl_pct >= 20.0 and partials == 0 and "TRIM_20" not in sent_types:
            _emit(
                "HOLDING_ALERT",
                f"PROFIT +20%: Trim {sym}",
                f"Up {pnl_pct:+.1f}% @ ₹{ltp:,.2f} (+2R hit). Consider selling 50% and raising stop to breakeven ₹{entry:,.2f}.",
                "PARTIAL_SELL",
                group="positive",
            )
            sent_types.add("TRIM_20")
        if pnl_pct >= 10.0 and stop > 0 and stop < entry and "STOP_BE_10" not in sent_types:
            _emit(
                "HOLDING_ALERT",
                f"RAISE STOP: {sym} (+{pnl_pct:.1f}%)",
                f"Now @ ₹{ltp:,.2f}. Move your stop-loss up from ₹{stop:,.2f} to breakeven ₹{entry:,.2f}.",
                "STOP_MOVE",
                group="positive",
            )
            sent_types.add("STOP_BE_10")

        # 2. Configurable +/-step% Intraday Move Alerts (0 = Off)
        # Only alert when Yahoo's quote timestamp is from today (prevents re-alerting on holidays)
        is_today_quote = (not q.get("market_date")) or (q.get("market_date") == today)
        bucket = (int(intraday_pct / move_step) * move_step) if (is_today_quote and move_step > 0) else 0
        crossed_new_step = (
            move_step > 0
            and is_today_quote
            and bucket != 0
            and bucket != last_bucket
            and (
                last_bucket == 0
                or (bucket > 0 and bucket > last_bucket)
                or (bucket < 0 and bucket < last_bucket)
                or (bucket * last_bucket < 0)
            )
        )
        new_bucket = last_bucket
        if crossed_new_step:
            prev_close = float(q.get("prev_close") or ltp)
            arrow = "📈" if bucket > 0 else "📉"
            verb = "up" if bucket > 0 else "down"
            move_cat = "GAIN_MOVE" if bucket > 0 else "LOSS_MOVE"
            move_grp = "positive" if bucket > 0 else "negative"
            _emit(
                "INTRADAY_MOVE",
                f"{arrow} {sym} {verb} {intraday_pct:+.2f}% today",
                f"Trading @ ₹{ltp:,.2f} vs prev close ₹{prev_close:,.2f} (overall {pnl_pct:+.2f}% vs entry ₹{entry:,.2f}, stop ₹{stop:,.2f}).",
                move_cat,
                group=move_grp,
            )
            new_bucket = bucket

        conn.execute(
            "INSERT INTO real_monitor_state(run_date, symbol, last_move_bucket, last_alert_types, last_price, updated_at) "
            "VALUES(?,?,?,?,?,?) "
            "ON CONFLICT(run_date, symbol) DO UPDATE SET "
            "last_move_bucket=excluded.last_move_bucket, last_alert_types=excluded.last_alert_types, "
            "last_price=excluded.last_price, updated_at=excluded.updated_at",
            (today, sym, new_bucket, ",".join(sorted(sent_types)), ltp, now_ts),
        )

        # 3. Fresh Today-Only Breaking News Watchdog (deduplicated permanently in seen_news)
        if effective_news:
            fresh_news = fetch_stock_news_today(conn, sym)
            if fresh_news:
                neg_item = next((n for n in fresh_news if is_negative_headline(n["title"])), None)
                top_item = neg_item or fresh_news[0]
                is_neg = neg_item is not None
                raw_title = top_item["title"]
                if " - " in raw_title:
                    headline, publisher = raw_title.rsplit(" - ", 1)
                else:
                    headline, publisher = raw_title, ""
                prefix = "🚨 NEGATIVE NEWS" if is_neg else ("🔥 BIG NEWS" if top_item["is_high_impact"] else "📰 News")
                body = f"{headline.strip()} ({top_item['pub_date']})"
                if publisher.strip():
                    body += f"\nSource: {publisher.strip()}"
                if len(fresh_news) > 1:
                    body += f" (+{len(fresh_news) - 1} more today)"
                link = (top_item.get("link") or "").strip()
                if link:
                    body += f"\n{link}"
                _emit(
                    "NEWS_ALERT",
                    f"{prefix}: {sym}",
                    body,
                    "NEG_NEWS" if is_neg else "NEWS",
                    group="negative" if is_neg else "positive",
                )

    conn.commit()
    conn.close()
    return json.dumps({
        "ok": True,
        "checked": len(syms),
        "quotes": quotes,
        "notifications_to_post": notifications_to_post,
    })
