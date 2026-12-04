"""Fetch stocks from a Chartink screener (default: sam47) and save to data/screener_<slug>.csv.

Usage: python scripts/chartink_fetch.py [slug]
"""
import re
import sys
import html
from pathlib import Path

import pandas as pd
import requests
from bs4 import BeautifulSoup

BASE = "https://chartink.com"
UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"


def extract_scan_clause(page: str) -> str:
    # 2026 Chartink "atlas" UI: query lives in <scanner :scan-json="..."> as atlas_query
    m = re.search(r':scan-json="([^"]*)"', page)
    if m:
        import json
        q = json.loads(html.unescape(m.group(1))).get("atlas_query")
        if q:
            return q
    soup = BeautifulSoup(page, "html.parser")
    # Newer pages embed the clause in a Vue/JSON attribute; older ones in a textarea.
    ta = soup.find("textarea", {"name": "scan_clause"})
    if ta and ta.text.strip():
        return ta.text.strip()
    for pat in [r'"scan_clause"\s*:\s*"((?:[^"\\]|\\.)*)"',
                r"scan_clause&quot;:&quot;(.*?)&quot;",
                r"scan_clause\s*=\s*'([^']*)'"]:
        m = re.search(pat, page)
        if m:
            s = m.group(1)
            s = html.unescape(s)
            try:
                s = s.encode().decode("unicode_escape")
            except Exception:
                pass
            return s.replace("\\/", "/")
    raise RuntimeError("scan_clause not found in screener page")


def fetch(slug: str = "sam47") -> pd.DataFrame:
    s = requests.Session()
    s.headers.update({"User-Agent": UA})
    r = s.get(f"{BASE}/screener/{slug}", timeout=30)
    r.raise_for_status()
    soup = BeautifulSoup(r.text, "html.parser")
    token = soup.find("meta", {"name": "csrf-token"})["content"]
    clause = extract_scan_clause(r.text)
    resp = s.post(f"{BASE}/screener/process",
                  data={"scan_clause": clause},
                  headers={"X-CSRF-TOKEN": token, "X-Requested-With": "XMLHttpRequest",
                           "Referer": f"{BASE}/screener/{slug}"},
                  timeout=30)
    resp.raise_for_status()
    rows = resp.json().get("data", [])
    df = pd.DataFrame(rows)
    df.attrs["scan_clause"] = clause
    return df


if __name__ == "__main__":
    slug = sys.argv[1] if len(sys.argv) > 1 else "sam47"
    df = fetch(slug)
    out = Path(__file__).resolve().parent.parent / "data" / f"screener_{slug}.csv"
    df.to_csv(out, index=False)
    if len(df):
        print(df.to_string(index=False))
    if len(df) == 0:
        sys.exit("screener returned 0 stocks")
    print(f"{len(df)} stocks -> {out}")
