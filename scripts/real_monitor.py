"""Hourly Real-Holdings Monitor & Today-Only Breaking News Watchdog.

Runs lightweight checks (only on open REAL trades, ~1-3 seconds):
  1. Real Trade Stop-Loss, +10% Breakeven, +20% Trim, and Custom Target % checks.
  2. Whole +/-1% intraday price movement alerts (+1%, +2%, +3%... or -1%, -2%, -3%...)
     with anti-jitter bucket state stored per (run_date, symbol).
  3. Today-only breaking news check via Google News RSS (strict pubDate cutoff +
     SQLite seen_news deduplication so stale/duplicate headlines never notify twice).
"""
from __future__ import annotations

import concurrent.futures
import email.utils
import hashlib
import html as html_lib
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
import prompt_loader  # noqa: E402
import yahoo_fetch  # noqa: E402
from paper_trader import IST  # noqa: E402

HIGH_IMPACT_KEYWORDS = (
    "result", "earnings", "profit", "loss", "revenue", "q1", "q2", "q3", "q4",
    "order", "contract", "win", "sebi", "block deal", "bulk deal", "acquisition",
    "merger", "dividend", "bonus", "split", "pledge", "downgrade", "upgrade",
    "target", "penalty", "notice", "raid", "resign", "fraud", "guidance",
    "board", "approval", "usfda", "stake", "buyback", "ipo", "guidance"
)

CRITICAL_NEWS_PATTERNS = (
    r"\bsebi\s+(?:notice|penalty|fine|raid|ban|order|probe|action)\b",
    r"\bfraud\b",
    r"\bscam\b",
    r"\busfda\s+(?:warning|import\s+alert|form\s+483|approval|clears)\b",
    r"\b(?:debt\s+)?default(?:s|ed)?\b",
    r"\b(?:auditor|ceo|cfo|md)\s+resign(?:s|ed|ation)?\b",
    r"\b(?:rating\s+)?downgrade(?:d|s)?\b",
    r"\b(?:wins|win|won|bags|bagged|awarded)\b.{0,35}\b(?:order|contract|project|deal)\b",
    r"\border\s+(?:cancelled|canceled|terminated)\b",
    r"\b(?:q[1-4]|quarterly)\s+(?:profit|pat|loss|results)\s+(?:jumps|surges|plunges|falls|slumps|beats|misses)\b",
    r"\b(?:acquisition|merger|demerger|delisting|buyback|bonus)\b",
)

POSITIVE_PHRASES = (
    (r"\bnarrows\s+loss\b", 3),
    (r"\bloss\s+narrows\b", 3),
    (r"\bturns\s+profitable\b", 3),
    (r"\bswing\s+to\s+profit\b", 3),
    (r"\bbeats?\s+estimates\b", 3),
    (r"\busfda\s+approval\b", 3),
    (r"\bsebi\s+clears\b", 2),
    (r"\bquashes\s+(?:penalty|fine|order)\b", 2),
    (r"\b(?:wins|win|won|bags|bagged|awarded)\b.{0,25}\b(?:order|contract)\b", 3),
    (r"\border\s+win\b", 3),
    (r"\braises\s+guidance\b", 2),
    (r"\bmargin\s+expansion\b", 2),
    (r"\brecord\s+profit\b", 3),
    (r"\bshare\s+buyback\b", 2),
    (r"\bbonus\s+issue\b", 2),
)

NEGATIVE_PHRASES = (
    (r"\bprofit\s+(?:falls|fell|drops|dropped|plunges|plunged|declines|slumps)\b", -3),
    (r"\bpat\s+(?:falls|fell|drops|dropped|plunges|declines)\b", -3),
    (r"\bnet\s+loss\b", -3),
    (r"\b(?:widens\s+loss|loss\s+widens)\b", -3),
    (r"\bmiss(?:es)?\s+estimates\b", -3),
    (r"\bcuts\s+(?:guidance|target|outlook)\b", -3),
    (r"\bsebi\s+(?:notice|penalty|fine|raid|ban|probe|order)\b", -3),
    (r"\busfda\s+(?:warning|import\s+alert|form\s+483)\b", -3),
    (r"\b(?:auditor|ceo|cfo|md)\s+resign(?:s|ed|ation)?\b", -3),
    (r"\brating\s+downgrade\b", -3),
    (r"\border\s+(?:cancelled|canceled|terminated)\b", -3),
)

CLICKBAIT_PATTERNS = (
    r"\bstocks?\s+to\s+watch\b",
    r"\bshare\s+price\s+today\b",
    r"\bshould\s+you\s+buy\b",
)

NEGATIVE_NEWS_KEYWORDS = (
    "loss", "losses", "fall", "falls", "fell", "drop", "drops", "dropped", "decline",
    "declines", "slump", "slumps", "plunge", "plunges", "crash", "crashes", "tumble",
    "tumbles", "downgrade", "downgrades", "penalty", "fine", "fined", "fraud", "scam",
    "raid", "raids", "notice", "default", "defaults", "resign", "resigns", "resigned",
    "pledge", "miss", "misses", "missed", "weak", "cut", "cuts", "probe", "suspend",
    "suspended", "warning", "lawsuit", "recall", "ban", "banned", "deficit", "crackdown",
)

POSITIVE_NEWS_KEYWORDS = (
    "win", "wins", "won", "order", "orders", "contract", "profit", "profits",
    "surge", "surges", "surged", "jump", "jumps", "jumped", "rally", "rallies",
    "gain", "gains", "upgrade", "upgrades", "approval", "approvals", "dividend",
    "bonus", "buyback", "partnership", "expansion", "boost", "beats", "beat",
    "record", "strong", "growth",
)


MARKET_RSS_FEEDS = (
    ("CNBC-TV18", "https://www.cnbctv18.com/commonfeeds/v1/cne/rss/market.xml"),
    ("BusinessLine", "https://www.thehindubusinessline.com/markets/feeder/default.rss"),
    ("Economic Times", "https://economictimes.indiatimes.com/markets/stocks/rssfeeds/2146842.cms"),
    ("LiveMint", "https://www.livemint.com/rss/markets"),
    ("Moneycontrol", "https://www.moneycontrol.com/rss/MCtopnews.xml"),
    ("Zerodha Pulse", "https://pulse.zerodha.com/feed.php"),
)

_NEWS_STOPWORDS = frozenset({
    "the", "a", "an", "to", "for", "of", "in", "on", "by", "with", "from", "at", "as",
    "and", "or", "its", "it", "is", "are", "was", "were", "be", "has", "have", "had",
    "will", "may", "after", "amid", "over", "up", "down", "into", "out", "about",
    "ltd", "limited", "pvt", "private", "india", "indian", "company", "corp", "inc",
    "share", "shares", "stock", "stocks", "price", "prices", "today", "market", "markets",
    "rs", "inr", "cr", "crore", "crores", "lakh", "lakhs", "million", "billion", "bn", "mn",
    "pct", "percent", "yoy", "qoq", "target", "ratings", "rating", "buy", "sell", "hold",
    "view", "updates", "update", "news", "report", "reports", "reporting", "informs",
    "informed", "exchange", "press", "release", "regarding", "dated", "four", "clients",
    "crude", "steel", "hospital", "hospitals", "electricals", "motors", "nse", "bse",
})

_VERB_STEMS = {
    "rises": "rise", "rising": "rise", "rose": "rise",
    "wins": "win", "winning": "win", "won": "win",
    "bags": "bag", "bagging": "bag", "bagged": "bag",
    "falls": "fall", "falling": "fall", "fell": "fall",
    "drops": "drop", "dropping": "drop", "dropped": "drop",
    "jumps": "jump", "jumping": "jump", "jumped": "jump",
    "cuts": "cut", "cutting": "cut",
    "approves": "approve", "approved": "approve",
    "expands": "expand", "expanded": "expand",
    "raises": "raise", "raised": "raise",
    "posts": "post", "posted": "post",
}


def _strip_publisher(title: str) -> str:
    return title.rsplit(" - ", 1)[0].strip() if " - " in title else title.strip()


def extract_company_name(raw_name: str) -> str:
    """Turn Yahoo longName like 'Marine Electricals (India) Limited' into 'Marine Electricals'."""
    if not raw_name:
        return ""
    s = re.sub(r"\([^)]*\)", " ", raw_name).strip()
    # Keep text before '&' when at least two words already precede it
    if "&" in s:
        left = s.split("&", 1)[0].strip()
        if len(left.split()) >= 2:
            s = left
    words = s.split()
    legal = {"limited", "ltd", "ltd.", "pvt", "pvt.", "private", "llp", "plc", "inc", "inc.", "corp", "corporation", "india", "co", "co."}
    while len(words) > 1 and words[-1].lower().rstrip(".,") in legal:
        words.pop()
    while len(words) > 2 and words[-1].lower() in {"services", "solutions", "care", "trauma"}:
        words.pop()
    # Trim trailing dangling conjunctions if any
    while len(words) > 1 and words[-1].lower() in {"&", "and", "of"}:
        words.pop()
    return " ".join(words).strip()


def _headline_matches_symbol(symbol: str, title: str, company_name: str = "") -> bool:
    """Verify stock ticker or company name appears in the headline (not webpage sidebar links)."""
    sym_clean = re.sub(r"[^a-z0-9]", "", (symbol or "").lower())
    if not sym_clean:
        return False
    headline = _strip_publisher(title).lower()
    headline_alnum = re.sub(r"[^a-z0-9]", "", headline)

    cn_clean = (company_name or "").strip().lower()
    cn_words = [w for w in re.split(r"[^a-z0-9]+", cn_clean) if w]
    if cn_words:
        cn_alnum = "".join(cn_words)
        if len(cn_alnum) >= 5 and cn_alnum in headline_alnum:
            return True
        if len(cn_words) >= 2 and re.search(rf"\b{re.escape(' '.join(cn_words[:2]))}\b", re.sub(r"[^a-z0-9]+", " ", headline)):
            return True

    # If a 2+ word company starts with the exact short symbol (e.g., MARINE -> "Marine Electricals"),
    # avoid matching unrelated names like "Tokio Marine" or "Knowledge Marine" unless explicit exchange tag exists.
    if len(cn_words) >= 2 and cn_words[0] == sym_clean and len(sym_clean) <= 7:
        return bool(re.search(rf"(?:nse|bse)\s*[:\-]\s*{re.escape(sym_clean)}\b", headline))

    if len(sym_clean) <= 5:
        return bool(re.search(rf"\b{re.escape(sym_clean)}\b", headline))
    if sym_clean in headline_alnum:
        return True
    # Only allow a strict >=8-char prefix fallback when company name is unknown, avoiding
    # false positives like ENGINERSIN[:6]="engine" matching "Ajax Engineering".
    if not cn_words and len(sym_clean) >= 10:
        prefix = sym_clean[:8]
        return bool(re.search(rf"\b{re.escape(prefix)}\b", headline))
    return False


def _event_tokens(symbol: str, title: str, company_name: str = "") -> set[str]:
    clean = _strip_publisher(title).lower().replace("₹", " rs ")
    # Collapse decimals like 393.52 -> 393 so headline variants share numeric anchor
    clean = re.sub(r"(\d+)\.\d+", r"\1", clean)
    raw_toks = re.findall(r"[a-z0-9]+", clean)
    sym_low = (symbol or "").lower()
    cn_words = {w for w in re.findall(r"[a-z0-9]+", (company_name or "").lower()) if len(w) > 1}
    out: set[str] = set()
    for t in raw_toks:
        t = _VERB_STEMS.get(t, t)
        if t == sym_low or t in cn_words or t in _NEWS_STOPWORDS:
            continue
        if len(t) == 1 and not t.isdigit():
            continue
        out.add(t)
    return out


def is_near_duplicate_news(
    symbol: str, title: str, existing_titles: list[str], company_name: str = ""
) -> bool:
    """Detect syndicated/reworded duplicates across NSE filings, direct RSS, and Google News."""
    new_toks = _event_tokens(symbol, title, company_name)
    if not new_toks:
        return False
    for prev_t in existing_titles:
        old_toks = _event_tokens(symbol, prev_t, company_name)
        if not old_toks:
            continue
        common = new_toks & old_toks
        if not common:
            continue
        ratio = len(common) / min(len(new_toks), len(old_toks))
        if ratio >= 0.55 and len(common) >= 2:
            return True
        has_num_anchor = any(t.isdigit() or bool(re.match(r"^q[1-4]$", t)) for t in common)
        if has_num_anchor and len(common) >= 2:
            return True
    return False


def previous_trading_close_cutoff(now_ist: datetime) -> datetime:
    """Return previous trading day's 15:30 IST close (Friday 15:30 on Sat/Sun/Mon)."""
    wd = now_ist.weekday()  # Mon=0 .. Sun=6
    if wd == 0:
        days_back = 3
    elif wd == 6:
        days_back = 2
    else:
        days_back = 1
    return (now_ist - timedelta(days=days_back)).replace(hour=15, minute=30, second=0, microsecond=0)


def score_news_sentiment(title: str) -> int:
    """Tier 1 weighted phrase + whole-word + negation sentiment score."""
    clean = _strip_publisher(title).lower()
    score = 0
    residual = clean
    had_phrase = False

    for pat, weight in POSITIVE_PHRASES:
        if re.search(pat, residual):
            score += weight
            residual = re.sub(pat, " ", residual)
            had_phrase = True

    for pat, weight in NEGATIVE_PHRASES:
        if re.search(pat, residual):
            score += weight
            residual = re.sub(pat, " ", residual)
            had_phrase = True

    for kw in NEGATIVE_NEWS_KEYWORDS:
        for m in re.finditer(rf"\b{re.escape(kw)}\b", residual):
            prefix = residual[max(0, m.start() - 24):m.start()]
            if re.search(r"\b(?:no|not|without|avoids?|dismisses?|clears?|quashes?)\s+(?:\w+\s+)?$", prefix):
                continue
            score -= 1

    for kw in POSITIVE_NEWS_KEYWORDS:
        if re.search(rf"\b{re.escape(kw)}\b", residual):
            score += 1

    if not had_phrase and any(re.search(cp, clean) for cp in CLICKBAIT_PATTERNS):
        if -1 <= score <= 1:
            return 0
    return score


def is_negative_headline(title: str) -> bool:
    return score_news_sentiment(title) <= -1


def classify_news_sentiment(title: str) -> str:
    """Classify a news headline as NEGATIVE, POSITIVE, or NEUTRAL."""
    s = score_news_sentiment(title)
    if s <= -1:
        return "NEGATIVE"
    if s >= 1:
        return "POSITIVE"
    return "NEUTRAL"


def is_critical_headline(title: str) -> bool:
    """Detect high-impact +/-5%+ catalysts (SEBI, fraud, USFDA, major orders, earnings shocks)."""
    clean = _strip_publisher(title).lower()
    return any(re.search(pat, clean) for pat in CRITICAL_NEWS_PATTERNS)


def _norm_title_hash(symbol: str, raw_title: str) -> str:
    # Strip trailing " - Publisher" from titles before hashing
    base = raw_title.rsplit(" - ", 1)[0]
    norm = re.sub(r"[^a-z0-9]+", " ", base.lower()).strip()
    return hashlib.sha256(f"{symbol.upper()}:{norm}".encode("utf-8")).hexdigest()[:24]


def _get_or_update_company_names(conn, symbols: list[str], quotes: dict | None = None) -> dict[str, str]:
    """Resolve clean company names from live quotes / symbol_meta cache, fetching missing lazily."""
    now_str = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S")
    names: dict[str, str] = {}
    if quotes:
        for sym, q in quotes.items():
            raw = (q or {}).get("long_name") or (q or {}).get("short_name") or ""
            cname = extract_company_name(raw)
            if cname:
                names[sym.upper()] = cname
                conn.execute(
                    """INSERT INTO symbol_meta(symbol, company_name, updated_at) VALUES(?,?,?)
                       ON CONFLICT(symbol) DO UPDATE SET
                         company_name=excluded.company_name,
                         updated_at=excluded.updated_at""",
                    (sym.upper(), cname, now_str),
                )
    missing = [s.upper() for s in symbols if s.upper() not in names]
    if missing:
        ph = ",".join("?" for _ in missing)
        for row in conn.execute(f"SELECT symbol, company_name FROM symbol_meta WHERE symbol IN ({ph})", tuple(missing)).fetchall():
            if row["company_name"]:
                names[row["symbol"].upper()] = row["company_name"]
    already_queried = {s.upper() for s in (quotes or {}).keys()}
    still_missing = [s for s in missing if s not in names and s not in already_queried]
    if still_missing:
        try:
            fetched = yahoo_fetch.fetch_live_quotes(still_missing[:8])
            for sym, q in fetched.items():
                raw = (q or {}).get("long_name") or (q or {}).get("short_name") or ""
                cname = extract_company_name(raw)
                if cname:
                    names[sym.upper()] = cname
                    conn.execute(
                        """INSERT INTO symbol_meta(symbol, company_name, updated_at) VALUES(?,?,?)
                           ON CONFLICT(symbol) DO UPDATE SET
                             company_name=excluded.company_name,
                             updated_at=excluded.updated_at""",
                        (sym.upper(), cname, now_str),
                    )
        except Exception:
            pass
    conn.commit()
    return names


def _clean_news_summary(raw_html: str, title: str = "", max_len: int = 280) -> str:
    """Strip HTML tags/entities from RSS description or lead text without AI."""
    if not raw_html:
        return ""
    # Google News RSS <description> wraps an <ol>/<a> list echoing headlines; skip that noise
    if "<ol>" in raw_html.lower() and "news.google.com" in raw_html.lower():
        return ""
    txt = html_lib.unescape(re.sub(r"<[^>]+>", " ", raw_html))
    txt = re.sub(r"\s+", " ", txt).strip()
    if not txt:
        return ""
    base_title = title.rsplit(" - ", 1)[0].strip().lower()
    if base_title and (txt.lower() == base_title or txt.lower().startswith(base_title) and len(txt) <= len(base_title) + 25):
        return ""
    if len(txt) > max_len:
        cut = txt[:max_len].rsplit(" ", 1)[0].strip()
        txt = (cut or txt[:max_len].strip()) + "..."
    return txt


def _fetch_article_summary(url: str, title: str = "") -> str:
    """Lightweight non-AI Python fallback: extract meta description or first lead <p> from direct publisher URL."""
    u = (url or "").strip()
    if not u.startswith("http") or "news.google.com" in u or u.lower().endswith(".pdf"):
        return ""
    try:
        resp = requests.get(
            u,
            headers={"User-Agent": "Mozilla/5.0 (compatible; VCPMonitor/1.0)"},
            timeout=2.5,
            allow_redirects=True,
        )
        if resp.status_code != 200 or not resp.text:
            return ""
        page = resp.text[:40000]
        for pat in (
            r'<meta[^>]+property=["\']og:description["\'][^>]+content=["\']([^"\']+)["\']',
            r'<meta[^>]+content=["\']([^"\']+)["\'][^>]+property=["\']og:description["\']',
            r'<meta[^>]+name=["\']description["\'][^>]+content=["\']([^"\']+)["\']',
            r'<meta[^>]+content=["\']([^"\']+)["\'][^>]+name=["\']description["\']',
        ):
            m = re.search(pat, page, re.IGNORECASE)
            if m:
                cleaned = _clean_news_summary(m.group(1), title=title)
                if cleaned:
                    return cleaned
        for pm in re.finditer(r"<p[^>]*>(.*?)</p>", page, re.IGNORECASE | re.DOTALL):
            cleaned = _clean_news_summary(pm.group(1), title=title)
            if len(cleaned) >= 45:
                return cleaned
    except Exception:
        pass
    return ""


def _insert_news_if_unique(
    conn,
    symbol: str,
    title: str,
    link: str,
    pub_ist_str: str,
    scope: str = "HOLDING",
    critical_only: bool = False,
    company_name: str = "",
    summary: str = "",
) -> dict | None:
    """Apply 3-layer deduplication (exact hash + cross-outlet token similarity) before saving."""
    sym_clean = symbol.upper()
    now_str = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S")
    # Track unique news source and enforce configurable blocklist (scanx.trade, univest, 매일경제, chosunbiz, etc.)
    src_name = ""
    if " - " in title:
        src_name = title.rsplit(" - ", 1)[-1].strip()
    if not src_name and link:
        src_name = db.normalize_news_source(link)
    if src_name:
        if db.record_news_source(conn, src_name, now_str):
            return None
    if link and "news.google.com" not in link.lower():
        link_dom = db.normalize_news_source(link)
        if link_dom and link_dom != db.normalize_news_source(src_name) and db.record_news_source(conn, link_dom, now_str):
            return None
    if db.is_news_source_blocked(conn, title.lower()):
        return None
    t_hash = _norm_title_hash(sym_clean, title)
    if conn.execute("SELECT 1 FROM seen_news WHERE title_hash=?", (t_hash,)).fetchone():
        return None

    cutoff_str = previous_trading_close_cutoff(datetime.now(IST)).strftime("%Y-%m-%d %H:%M")
    recent_rows = conn.execute(
        "SELECT title FROM seen_news WHERE symbol=? AND (pub_date >= ? OR dismissed=1) ORDER BY first_seen DESC LIMIT 60",
        (sym_clean, cutoff_str),
    ).fetchall()
    if is_near_duplicate_news(sym_clean, title, [r["title"] for r in recent_rows], company_name=company_name):
        return None

    lower_t = title.lower()
    is_high = int(any(kw in lower_t for kw in HIGH_IMPACT_KEYWORDS))
    sentiment = classify_news_sentiment(title)
    is_crit = int(is_critical_headline(title))
    if critical_only and not is_crit:
        return None

    clean_sum = _clean_news_summary(summary, title=title)
    if not clean_sum and link:
        clean_sum = _fetch_article_summary(link, title=title)

    conn.execute(
        "INSERT OR IGNORE INTO seen_news"
        "(title_hash, symbol, title, link, pub_date, is_high_impact, first_seen, sentiment, is_critical, ai_scored, dismissed, scope, summary) "
        "VALUES(?,?,?,?,?,?,?,?,?,0,0,?,?)",
        (t_hash, sym_clean, title, link, pub_ist_str, is_high, now_str, sentiment, is_crit, scope, clean_sum),
    )
    return {
        "title_hash": t_hash,
        "symbol": sym_clean,
        "title": title,
        "link": link,
        "pub_date": pub_ist_str,
        "is_high_impact": bool(is_high),
        "is_critical": bool(is_crit),
        "sentiment": sentiment,
        "scope": scope,
        "summary": clean_sum,
    }


def fetch_nse_announcements(
    conn,
    symbols: list[str],
    scope_map: dict[str, str],
    critical_only_syms: set[str],
    company_names: dict[str, str],
) -> dict[str, list[dict]]:
    """Source 1: Official NSE Corporate Announcements JSON feed (returns empty safely if throttled)."""
    out: dict[str, list[dict]] = {}
    if not symbols:
        return out
    now_ist = datetime.now(IST)
    cutoff = previous_trading_close_cutoff(now_ist)
    from_d = cutoff.strftime("%d-%m-%Y")
    to_d = now_ist.strftime("%d-%m-%Y")
    hdrs = {
        "User-Agent": "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36",
        "Accept": "application/json, text/plain, */*",
        "Referer": "https://www.nseindia.com/companies-listing/corporate-filings-announcements",
    }
    try:
        sess = requests.Session()
        sess.get("https://www.nseindia.com", headers=hdrs, timeout=6)
        for sym in symbols:
            sym_u = sym.upper()
            r = sess.get(
                "https://www.nseindia.com/api/corporate-announcements",
                params={"index": "equities", "symbol": sym_u, "from_date": from_d, "to_date": to_d},
                headers=hdrs,
                timeout=6,
            )
            if r.status_code != 200 or not r.text.strip().startswith("["):
                continue
            for row in r.json()[:5]:
                dt_raw = (row.get("an_dt") or "").strip()
                try:
                    dt_ist = datetime.strptime(dt_raw, "%d-%b-%Y %H:%M:%S").replace(tzinfo=IST)
                except Exception:
                    continue
                if dt_ist < cutoff:
                    continue
                desc = (row.get("desc") or "").strip()
                txt = (row.get("attchmntText") or "").strip()
                if not (desc or txt):
                    continue
                headline = f"{desc}: {txt}" if (desc and txt and desc.lower() not in txt.lower()) else (txt or desc)
                title = f"{sym_u} {headline[:180]} - NSE Filing"
                link = (row.get("attchmntFile") or "").strip()
                saved = _insert_news_if_unique(
                    conn,
                    sym_u,
                    title,
                    link,
                    dt_ist.strftime("%Y-%m-%d %H:%M IST"),
                    scope=scope_map.get(sym_u, "HOLDING"),
                    critical_only=(sym_u in critical_only_syms),
                    company_name=company_names.get(sym_u, ""),
                    summary=txt or desc,
                )
                if saved:
                    out.setdefault(sym_u, []).append(saved)
    except Exception as e:  # noqa: BLE001
        print(f"[real_monitor] NSE announcements skipped: {e}", file=sys.stderr)
    return out


def _fetch_one_rss_feed(pub_name: str, feed_url: str, cutoff: datetime) -> list[tuple[str, str, str, str]]:
    items_out: list[tuple[str, str, str, str]] = []
    try:
        resp = requests.get(feed_url, headers={"User-Agent": "Mozilla/5.0 (compatible; VCPMonitor/1.0)"}, timeout=8)
        if resp.status_code != 200 or "<item" not in resp.text:
            return items_out
        root = ET.fromstring(resp.text)
        for item in root.findall(".//item"):
            raw_title = (item.findtext("title") or "").strip()
            link = (item.findtext("link") or "").strip()
            pub_raw = (item.findtext("pubDate") or "").strip()
            desc_raw = (item.findtext("description") or "").strip()
            if not raw_title or not pub_raw:
                continue
            try:
                dt = email.utils.parsedate_to_datetime(pub_raw)
                dt_ist = dt.replace(tzinfo=IST) if dt.tzinfo is None else dt.astimezone(IST)
            except Exception:
                continue
            if dt_ist < cutoff:
                continue
            full_title = raw_title if " - " in raw_title else f"{raw_title} - {pub_name}"
            items_out.append((full_title, link, dt_ist.strftime("%Y-%m-%d %H:%M IST"), desc_raw))
    except Exception as e:  # noqa: BLE001
        print(f"[real_monitor] RSS {pub_name} error: {e}", file=sys.stderr)
    return items_out


def fetch_market_rss_pool(
    conn,
    symbols: list[str],
    scope_map: dict[str, str],
    critical_only_syms: set[str],
    company_names: dict[str, str],
) -> dict[str, list[dict]]:
    """Source 2: Fetch 5 curated Indian market RSS feeds in parallel once and match against all symbols."""
    out: dict[str, list[dict]] = {}
    if not symbols:
        return out
    cutoff = previous_trading_close_cutoff(datetime.now(IST))
    collected: list[tuple[str, str, str, str]] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(MARKET_RSS_FEEDS)) as pool:
        futs = [pool.submit(_fetch_one_rss_feed, name, url, cutoff) for name, url in MARKET_RSS_FEEDS]
        for f in concurrent.futures.as_completed(futs):
            collected.extend(f.result())

    macro_keywords = (
        "war ", "conflict", "missile", "sanction", "tariff", "crude oil", "opec",
        "rbi ", "repo rate", "sebi ", "gst ", "excise duty", "export ban",
        "windfall tax", "ai bubble", "fed rate", "union budget", "regulatory curb",
    )
    macro_saved = 0
    for full_title, link, pub_str, desc_raw in collected:
        lower_t = full_title.lower()
        if macro_saved < 5 and any(mk in lower_t for mk in macro_keywords):
            if _insert_news_if_unique(
                conn,
                "MACRO",
                full_title,
                link,
                pub_str,
                scope="MACRO",
                critical_only=False,
                summary=desc_raw,
            ):
                macro_saved += 1
        for sym in symbols:
            sym_u = sym.upper()
            cname = company_names.get(sym_u, "")
            if _headline_matches_symbol(sym_u, full_title, company_name=cname):
                saved = _insert_news_if_unique(
                    conn,
                    sym_u,
                    full_title,
                    link,
                    pub_str,
                    scope=scope_map.get(sym_u, "HOLDING"),
                    critical_only=(sym_u in critical_only_syms),
                    company_name=cname,
                    summary=desc_raw,
                )
                if saved:
                    out.setdefault(sym_u, []).append(saved)
    return out


def fetch_stock_news_today(
    conn, symbol: str, scope: str = "HOLDING", critical_only: bool = False, company_name: str = ""
) -> list[dict]:
    """Source 3: Google News RSS using symbol + clean company name, gated by relevance & dedup."""
    now_ist = datetime.now(IST)
    cutoff = previous_trading_close_cutoff(now_ist)
    sym_u = symbol.upper()
    cname = (company_name or "").strip()
    if cname and cname.lower() != sym_u.lower():
        if cname.lower().split()[0] == sym_u.lower():
            subj = f'("{cname}" OR "NSE:{sym_u}" OR "BSE:{sym_u}")'
        else:
            subj = f'("{sym_u}" OR "{cname}")'
    else:
        subj = f'"{sym_u}"'
    query = quote_plus(
        f'{subj} (NSE OR BSE OR stock OR shares OR results OR profit OR earnings OR SEBI OR USFDA OR dividend OR ltd OR "order win" OR "block deal") when:3d'
    )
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

        for item in channel.findall("item"):
            title = (item.findtext("title") or "").strip()
            link = (item.findtext("link") or "").strip()
            pub_raw = (item.findtext("pubDate") or "").strip()
            desc_raw = (item.findtext("description") or "").strip()
            if not title or not pub_raw:
                continue

            try:
                dt = email.utils.parsedate_to_datetime(pub_raw)
                dt_ist = dt.replace(tzinfo=IST) if dt.tzinfo is None else dt.astimezone(IST)
            except Exception:
                continue
            if dt_ist < cutoff:
                continue

            if not _headline_matches_symbol(sym_u, title, company_name=cname):
                continue

            saved = _insert_news_if_unique(
                conn,
                sym_u,
                title,
                link,
                dt_ist.strftime("%Y-%m-%d %H:%M IST"),
                scope=scope,
                critical_only=critical_only,
                company_name=cname,
                summary=desc_raw,
            )
            if saved:
                new_items.append(saved)

        new_items.sort(key=lambda x: (x["is_critical"], x["is_high_impact"], x["pub_date"]), reverse=True)
        conn.commit()
        return new_items[:3]
    except Exception as e:  # noqa: BLE001
        print(f"[real_monitor] news fetch error for {symbol}: {e}", file=sys.stderr)
        return []


NEWS_BATCH_MODELS = (
    "gemini-3.5-flash-lite",
    "gemini-flash-lite-latest",
    "gemini-3.6-flash",
    "gemini-3.5-flash",
    "gemini-flash-latest",
)


def _call_gemini_news_batch(api_key: str, items: list[dict]) -> str:
    """Call Gemini (Flash-Lite first, Flash fallback) once for a batch of today's headlines."""
    prompt_items = [{"title_hash": x["title_hash"], "symbol": x["symbol"], "title": x["title"]} for x in items]
    prompt = prompt_loader.load_prompt(
        "news_sentiment",
        headlines_json=json.dumps(prompt_items, ensure_ascii=False),
    )
    last_err = "No model attempted"
    for m_name in NEWS_BATCH_MODELS:
        url = f"https://generativelanguage.googleapis.com/v1beta/models/{m_name}:generateContent?key={api_key}"
        try:
            resp = requests.post(
                url,
                json={
                    "contents": [{"parts": [{"text": prompt}]}],
                    "generationConfig": {"responseMimeType": "application/json", "temperature": 0.1},
                },
                timeout=25,
            )
            if resp.status_code == 200:
                data = resp.json()
                txt = data["candidates"][0]["content"]["parts"][0]["text"]
                if txt and str(txt).strip():
                    return txt
                last_err = f"{m_name}: empty response"
            else:
                last_err = f"{m_name}: HTTP {resp.status_code}"
        except Exception as exc:
            last_err = f"{m_name}: {exc}"
    raise RuntimeError(f"Gemini news batch failed ({last_err})")


def score_daily_news_with_gemini(data_dir: str, api_key: str) -> dict:
    """Run at most 1 batched Gemini news-scoring call per day on unscored today/recent seen_news."""
    key = (api_key or "").strip()
    if not key:
        return {"ran": False, "reason": "no_api_key"}
    root = Path(data_dir).resolve()
    db_file = root / "data" / "paper" / "paper.db"
    if not db_file.exists():
        return {"ran": False, "reason": "no_db"}

    today = datetime.now(IST).strftime("%Y-%m-%d")
    cutoff_str = previous_trading_close_cutoff(datetime.now(IST)).strftime("%Y-%m-%d %H:%M")
    conn = db.connect(db_file)
    try:
        meta_row = conn.execute("SELECT value FROM meta WHERE key='last_gemini_news_date'").fetchone()
        if meta_row and meta_row["value"] == today:
            return {"ran": False, "reason": "already_ran_today"}

        rows = conn.execute(
            "SELECT title_hash, symbol, title FROM seen_news "
            "WHERE COALESCE(ai_scored, 0)=0 AND pub_date >= ? "
            "ORDER BY is_critical DESC, is_high_impact DESC, pub_date DESC LIMIT 25",
            (cutoff_str,),
        ).fetchall()
        if not rows:
            return {"ran": False, "reason": "no_unscored_news"}

        items = [{"title_hash": r["title_hash"], "symbol": r["symbol"], "title": r["title"]} for r in rows]
        raw_text = _call_gemini_news_batch(key, items)
        parsed = json.loads(raw_text)
        if not isinstance(parsed, list):
            return {"ran": False, "reason": "invalid_json"}

        updated = 0
        for entry in parsed:
            if not isinstance(entry, dict):
                continue
            th = str(entry.get("title_hash") or "").strip()
            sent = str(entry.get("sentiment") or "").upper()
            if th and sent in ("POSITIVE", "NEGATIVE", "NEUTRAL"):
                crit = int(bool(entry.get("is_critical", False)))
                conn.execute(
                    "UPDATE seen_news SET sentiment=?, is_critical=CASE WHEN ?=1 THEN 1 ELSE COALESCE(is_critical,0) END, ai_scored=1 WHERE title_hash=?",
                    (sent, crit, th),
                )
                updated += 1
        conn.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('last_gemini_news_date', ?)", (today,))
        conn.commit()
        return {"ran": True, "updated": updated}
    except Exception as e:  # noqa: BLE001
        print(f"[real_monitor] Gemini news batch error: {e}", file=sys.stderr)
        return {"ran": False, "reason": str(e)}
    finally:
        conn.close()


def load_notification_prefs(root: Path) -> dict:
    """Load configurable notification preferences with safe defaults."""
    defaults = {
        "notify_ai_hold": False,
        "intraday_move_step_pct": 2,
        "include_news": True,
        "show_news_banners": True,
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
                defaults["show_news_banners"] = bool(raw.get("show_news_banners", True))
        except Exception:
            pass
    return defaults


def save_notification_prefs(
    root: Path,
    notify_ai_hold: bool = False,
    intraday_move_step_pct: int = 2,
    include_news: bool = True,
    show_news_banners: bool = True,
) -> dict:
    """Persist notification preferences to config/notification_prefs.json."""
    prefs = {
        "notify_ai_hold": bool(notify_ai_hold),
        "intraday_move_step_pct": max(0, min(10, int(intraday_move_step_pct))),
        "include_news": bool(include_news),
        "show_news_banners": bool(show_news_banners),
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


def _emit_news_alert(
    conn,
    today: str,
    sym: str,
    fresh_news: list[dict],
    notifications_to_post: list[dict],
    scope: str = "HOLDING",
):
    if not fresh_news:
        return
    # Push-notify ONLY for high-impact / strong positive or negative news; normal NEUTRAL news stays silent in-app
    high_items = []
    for n in fresh_news:
        sent = n.get("sentiment") or classify_news_sentiment(n["title"])
        crit = bool(n.get("is_critical")) or is_critical_headline(n["title"])
        if crit or sent in ("POSITIVE", "NEGATIVE") or is_negative_headline(n["title"]):
            n_copy = dict(n)
            n_copy["sentiment"] = sent
            n_copy["is_critical"] = crit
            high_items.append(n_copy)
    if not high_items:
        return
    neg_item = next((n for n in high_items if n.get("sentiment") == "NEGATIVE" or is_negative_headline(n["title"])), None)
    crit_item = next((n for n in high_items if n.get("is_critical")), None)
    top_item = crit_item or neg_item or high_items[0]
    is_neg = (top_item.get("sentiment") == "NEGATIVE") or (neg_item is not None)
    is_crit = bool(top_item.get("is_critical"))
    raw_title = top_item["title"]
    if " - " in raw_title:
        headline, publisher = raw_title.rsplit(" - ", 1)
    else:
        headline, publisher = raw_title, ""
    scope_tag = f" [{scope}]" if scope != "HOLDING" else ""
    if is_crit:
        prefix = f"🚨 CRITICAL{' NEGATIVE' if is_neg else ''} NEWS{scope_tag}"
    elif is_neg:
        prefix = f"🚨 NEGATIVE NEWS{scope_tag}"
    else:
        prefix = f"🔥 STRONG NEWS{scope_tag}"
    body = f"{headline.strip()} ({top_item['pub_date']})"
    if top_item.get("summary"):
        body += f"\n{top_item['summary']}"
    if publisher.strip():
        body += f"\nSource: {publisher.strip()}"
    if len(high_items) > 1:
        body += f" (+{len(high_items) - 1} more)"
    link = (top_item.get("link") or "").strip()
    if link:
        body += f"\n{link}"
    cat = "NEG_NEWS" if is_neg else "NEWS"
    grp = "negative" if is_neg else "positive"
    title = f"{prefix}: {sym}"
    _record_notif_db(conn, today, title, body, cat, sym)
    notifications_to_post.append({
        "kind": "NEWS_ALERT",
        "title": title,
        "body": body,
        "symbol": sym,
        "category": cat,
        "group": grp,
        "tab": 1 if scope == "HOLDING" else 0,
    })


def _get_plan_watch_symbols(conn, exclude_syms: set[str], limit: int = 15) -> list[tuple[str, str]]:
    """Return (symbol, scope) for latest Plan (BUY/NEAR_PIVOT/WAIT) + Watchlist stocks not already held."""
    row = conn.execute("SELECT MAX(run_date) AS d FROM signals").fetchone()
    if not row or not row["d"]:
        return []
    sig_rows = conn.execute(
        "SELECT symbol, action FROM signals WHERE run_date=? AND action IN ('BUY','NEAR_PIVOT','WAIT','WATCH') "
        "ORDER BY CASE action WHEN 'BUY' THEN 1 WHEN 'NEAR_PIVOT' THEN 2 WHEN 'WAIT' THEN 3 ELSE 4 END, "
        "COALESCE(vcp_score, 0) DESC, COALESCE(rs, 0) DESC",
        (row["d"],),
    ).fetchall()
    out: list[tuple[str, str]] = []
    seen = set(exclude_syms)
    for sr in sig_rows:
        sym = (sr["symbol"] or "").upper()
        if not sym or sym in seen:
            continue
        seen.add(sym)
        scope = "PLAN" if sr["action"] in ("BUY", "NEAR_PIVOT", "WAIT") else "WATCH"
        out.append((sym, scope))
        if len(out) >= limit:
            break
    return out


def prune_old_news(conn, days: int = 7) -> int:
    """Delete seen_news and news notifications older than `days` days to keep paper.db lean."""
    cutoff_7d = (datetime.now(IST) - timedelta(days=days)).strftime("%Y-%m-%d %H:%M:%S")
    cutoff_date = (datetime.now(IST) - timedelta(days=days)).strftime("%Y-%m-%d")
    cur = conn.execute("DELETE FROM seen_news WHERE first_seen IS NOT NULL AND first_seen < ?", (cutoff_7d,))
    conn.execute(
        "DELETE FROM notifications WHERE category IN ('NEWS','NEG_NEWS') AND date_group IS NOT NULL AND date_group < ?",
        (cutoff_date,),
    )
    conn.commit()
    return cur.rowcount or 0


def refresh_earnings_dates(conn, symbols: list[str], ttl_days: int = 7, max_symbols: int = 20) -> int:
    """Best-effort yfinance next earnings date cache with TTL (default 7 days)."""
    if not symbols:
        return 0
    now_ist = datetime.now(IST)
    today_d = now_ist.date()
    now_ts = now_ist.strftime("%Y-%m-%d %H:%M:%S")
    earn_map = db.get_symbol_earnings_map(conn)
    to_fetch: list[str] = []
    seen: set[str] = set()
    for raw in symbols:
        sym = str(raw or "").strip().upper()
        if not sym or sym in seen:
            continue
        seen.add(sym)
        meta = earn_map.get(sym) or {}
        upd = str(meta.get("earnings_updated_at") or "")[:10]
        if upd:
            try:
                upd_d = datetime.strptime(upd, "%Y-%m-%d").date()
                if (today_d - upd_d).days < ttl_days:
                    continue
            except Exception:
                pass
        to_fetch.append(sym)
        if len(to_fetch) >= max_symbols:
            break
    if not to_fetch:
        return 0
    try:
        import yfinance as yf
    except Exception:
        return 0
    updated = 0
    for sym in to_fetch:
        try:
            cal = yf.Ticker(f"{sym}.NS").calendar or {}
            ed_val = cal.get("Earnings Date") if isinstance(cal, dict) else None
            ed_str = ""
            if isinstance(ed_val, (list, tuple)) and ed_val:
                ed_str = str(ed_val[0])[:10]
            elif ed_val:
                ed_str = str(ed_val)[:10]
            db.save_symbol_earnings(conn, sym, ed_str, now_ts)
            updated += 1
        except Exception:
            # Stamp updated_at with empty date so we don't retry failing ticker every hour
            db.save_symbol_earnings(conn, sym, "", now_ts)
    if updated:
        conn.commit()
    return updated


def run_hourly_real_monitor(
    data_dir: str,
    include_news: bool = True,
    night_mode: bool = False,
    gemini_api_key: str = "",
) -> str:
    """Inspect open REAL trades for stops, targets, +/- moves, and news (or news-only night digest)."""
    root = Path(data_dir).resolve()
    db_file = root / "data" / "paper" / "paper.db"
    if not db_file.exists():
        return json.dumps({"ok": True, "checked": 0, "notifications_to_post": []})

    conn = db.connect(db_file)
    prune_old_news(conn, days=7)
    real_rows = conn.execute(
        "SELECT * FROM trades WHERE status='OPEN' AND COALESCE(account,'MOCK')='REAL'"
    ).fetchall()

    today = datetime.now(IST).strftime("%Y-%m-%d")
    now_dt = datetime.now(IST)
    now_ts = datetime.now(IST).strftime("%Y-%m-%d %H:%M:%S")
    prefs = load_notification_prefs(root)
    move_step = int(prefs.get("intraday_move_step_pct", 2))
    effective_news = bool(include_news) and bool(prefs.get("include_news", True))
    active_alerts = db.get_price_alerts(conn, enabled_only=True) if not night_mode else []
    active_post_exits = db.get_post_exit_tracking(conn, active_only=True) if not night_mode else []
    real_syms = sorted({r["symbol"] for r in real_rows})
    syms = sorted(
        set(real_syms)
        | {str(a["symbol"]).upper() for a in active_alerts}
        | {str(pe["symbol"]).upper() for pe in active_post_exits}
    )
    quotes = {} if (night_mode or not syms) else yahoo_fetch.fetch_live_quotes(syms)

    notifications_to_post: list[dict] = []

    if not night_mode:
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
            trailing = bool((db.trade_gtt(r) or {}).get("trailing"))
            pnl_pct = round(((ltp / entry) - 1.0) * 100.0, 2) if entry else 0.0

            state_row = conn.execute(
                "SELECT * FROM real_monitor_state WHERE run_date=? AND symbol=?",
                (today, sym),
            ).fetchone()
            last_bucket = int(state_row["last_move_bucket"]) if state_row else 0
            sent_types = set((state_row["last_alert_types"] or "").split(",")) if state_row else set()
            sent_types.discard("")

            def _emit(kind: str, title: str, body: str, category: str, group: str = "positive"):
                action = db.normalize_action(category)
                if action != "HOLD":
                    if db.is_suppressed(conn, sym, action, now_dt, for_push=True):
                        return
                    db.mark_action(conn, sym, action, now_dt, "last_pushed_at")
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
                    f"Reached your +{float(target_pct):.1f}% target @ ₹{ltp:,.2f} (entry ₹{entry:,.2f}). Book profit" + ("." if trailing else " or trail stop."),
                    "PARTIAL_SELL",
                    group="positive",
                )
                sent_types.add("CUSTOM_TARGET")
            if pnl_pct >= 20.0 and partials == 0 and "TRIM_20" not in sent_types:
                _emit(
                    "HOLDING_ALERT",
                    f"PROFIT +20%: Trim {sym}",
                    f"Up {pnl_pct:+.1f}% @ ₹{ltp:,.2f} (+2R hit). Consider selling 50%" + ("." if trailing else f" and raising stop to breakeven ₹{entry:,.2f}."),
                    "PARTIAL_SELL",
                    group="positive",
                )
                sent_types.add("TRIM_20")
            if not trailing and pnl_pct >= 10.0 and stop > 0 and stop < entry and "STOP_BE_10" not in sent_types:
                _emit(
                    "HOLDING_ALERT",
                    f"RAISE STOP: {sym} (+{pnl_pct:.1f}%)",
                    f"Now @ ₹{ltp:,.2f}. Move your stop-loss up from ₹{stop:,.2f} to breakeven ₹{entry:,.2f}.",
                    "STOP_MOVE",
                    group="positive",
                )
                sent_types.add("STOP_BE_10")

            # 2. Configurable +/-step% Intraday Move Alerts (0 = Off)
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

        # 2. User-configured Kite-style Price Alerts (fresh-cross detection)
        for al in active_alerts:
            sym = str(al["symbol"]).upper()
            q = quotes.get(sym)
            if not q:
                continue
            ltp = float(q.get("ltp") or 0.0)
            if ltp <= 0:
                continue
            cond = str(al.get("condition") or "ABOVE").upper()
            target = float(al.get("target_value") or 0.0)
            base_p = float(al.get("baseline_price") or 0.0)
            matched = False
            if cond == "ABOVE":
                matched = ltp >= target
            elif cond == "BELOW":
                matched = ltp <= target
            elif cond == "PCT_UP":
                pct_chg = ((ltp / base_p) - 1.0) * 100.0 if base_p > 0 else float(q.get("intraday_pct") or 0.0)
                matched = pct_chg >= target
            elif cond == "PCT_DOWN":
                pct_chg = ((ltp / base_p) - 1.0) * 100.0 if base_p > 0 else float(q.get("intraday_pct") or 0.0)
                matched = pct_chg <= -abs(target)

            was_triggered = int(al.get("is_triggered_state") or 0) == 1
            repeat_mode = str(al.get("repeat_mode") or "ONE_TIME").upper()
            if matched and not was_triggered:
                al_name = str(al.get("name") or f"{sym} {cond} {target}")
                unit_lbl = f"{target:.1f}%" if "PCT_" in cond else f"₹{target:,.2f}"
                msg = f"{al_name}: LTP ₹{ltp:,.2f} crossed {cond} {unit_lbl}"
                title = f"🔔 Price Alert: {sym}"
                conn.execute(
                    """INSERT INTO price_alert_history
                       (alert_id, symbol, alert_name, condition, target_value, triggered_price, triggered_at, message)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                    (al["id"], sym, al_name, cond, target, ltp, now_ts, msg),
                )
                new_enabled = 0 if repeat_mode == "ONE_TIME" else 1
                conn.execute(
                    """UPDATE price_alerts
                       SET is_triggered_state=1, enabled=?, triggered_count=COALESCE(triggered_count,0)+1,
                           last_triggered_at=?, updated_at=?
                       WHERE id=?""",
                    (new_enabled, now_ts, now_ts, al["id"]),
                )
                _record_notif_db(conn, today, title, msg, "PRICE_ALERT", sym)
                notifications_to_post.append({
                    "kind": "PRICE_ALERT",
                    "title": title,
                    "body": msg,
                    "symbol": sym,
                    "category": "PRICE_ALERT",
                    "group": "negative" if cond in ("BELOW", "PCT_DOWN") else "positive",
                    "tab": 4,
                })
            elif not matched and was_triggered:
                # Re-arm once price crosses back across threshold (fresh cross)
                conn.execute(
                    "UPDATE price_alerts SET is_triggered_state=0, updated_at=? WHERE id=?",
                    (now_ts, al["id"]),
                )

    # 2c. Silent Post-Exit 30-day Tracking updates (no push notifications)
    if not night_mode and active_post_exits:
        for pe in active_post_exits:
            sym = str(pe["symbol"]).upper()
            q = quotes.get(sym)
            if not q:
                continue
            ltp = float(q.get("ltp") or 0.0)
            if ltp > 0:
                db.update_post_exit_price(conn, int(pe["id"]), ltp, today, now_ts)

    # 2d. Earnings-date TTL refresh (7 days) & 3-trading-day warning for Real Holdings
    if real_syms and not night_mode:
        try:
            refresh_earnings_dates(conn, real_syms, ttl_days=7)
            earn_map = db.get_symbol_earnings_map(conn)
            for sym in real_syms:
                ed = (earn_map.get(sym) or {}).get("next_earnings_date", "")
                td = db.trading_days_until_inclusive(today, ed)
                if td is not None and 1 <= td <= 3:
                    already = conn.execute(
                        "SELECT 1 FROM notifications WHERE run_date=? AND category='EARNINGS_WARN' AND symbol=?",
                        (today, sym),
                    ).fetchone()
                    if not already:
                        day_word = "today" if td == 1 else f"in {td} trading days ({ed})"
                        title = f"⚠️ Earnings Soon: {sym}"
                        body = f"{sym} earnings expected {day_word}. Review or close holding to avoid earnings gap risk."
                        _record_notif_db(conn, today, title, body, "EARNINGS_WARN", sym)
                        notifications_to_post.append({
                            "kind": "HOLDING_ALERT",
                            "title": title,
                            "body": body,
                            "symbol": sym,
                            "category": "EARNINGS_WARN",
                            "group": "negative",
                            "tab": 1,
                        })
        except Exception as _earn_exc:  # noqa: BLE001
            print(f"[real_monitor] earnings check skipped: {_earn_exc}", file=sys.stderr)

    # 3. 3-Source News Watchdog (Priority: NSE Official Filings -> Direct Stock RSS -> Google News)
    if effective_news:
        plan_watch = _get_plan_watch_symbols(conn, set(real_syms), limit=15) if night_mode else []
        all_news_syms = list(real_syms) + [pw_sym for pw_sym, _ in plan_watch]
        if all_news_syms:
            scope_map = {s: "HOLDING" for s in real_syms}
            scope_map.update({pw_sym: pw_scope for pw_sym, pw_scope in plan_watch})
            crit_only_syms = {pw_sym for pw_sym, _ in plan_watch}
            company_names = _get_or_update_company_names(conn, all_news_syms, quotes=quotes)

            nse_by_sym = fetch_nse_announcements(conn, all_news_syms, scope_map, crit_only_syms, company_names)
            rss_by_sym = fetch_market_rss_pool(conn, all_news_syms, scope_map, crit_only_syms, company_names)

            for news_sym in all_news_syms:
                sc = scope_map[news_sym]
                g_items = fetch_stock_news_today(
                    conn,
                    news_sym,
                    scope=sc,
                    critical_only=(news_sym in crit_only_syms),
                    company_name=company_names.get(news_sym, ""),
                )
                merged = nse_by_sym.get(news_sym, []) + rss_by_sym.get(news_sym, []) + g_items
                if merged:
                    merged.sort(
                        key=lambda x: (bool(x.get("is_critical")), bool(x.get("is_high_impact")), x.get("pub_date", "")),
                        reverse=True,
                    )
                    _emit_news_alert(conn, today, news_sym, merged[:3], notifications_to_post, scope=sc)

    conn.commit()
    conn.close()

    # 5. Once-daily 9 PM Gemini batch re-scoring on unscored today's headlines
    gemini_res = None
    if night_mode and effective_news and (gemini_api_key or "").strip():
        gemini_res = score_daily_news_with_gemini(data_dir, gemini_api_key)

    return json.dumps({
        "ok": True,
        "checked": len(syms),
        "quotes": quotes,
        "gemini_news": gemini_res,
        "notifications_to_post": notifications_to_post,
    })
