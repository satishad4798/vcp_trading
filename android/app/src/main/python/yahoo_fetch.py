"""Fast, parallel Yahoo Finance chart data fetcher.
Uses Yahoo's mobile app user-agent to fetch v8 chart API directly.
Does not require curl_cffi or yfinance, making it lightweight and 100% Android/Chaquopy compatible.

Usage:
    python scripts/yahoo_fetch.py TRENT TITAN ^CRSLDX
"""
from __future__ import annotations

import concurrent.futures
import sys
from pathlib import Path
import pandas as pd
import requests

USER_AGENT = "YahooMobile/1.0 (com.yahoo.finance; 10.15.0; iOS 17.4)"
BASE_URL = "https://query1.finance.yahoo.com/v8/finance/chart"


def fetch_symbol_chart(symbol: str, period: str = "2y", session: requests.Session | None = None) -> tuple[str, pd.DataFrame | None]:
    ticker = symbol if symbol.startswith("^") else f"{symbol}.NS"
    url = f"{BASE_URL}/{ticker}?range={period}&interval=1d"
    headers = {
        "User-Agent": USER_AGENT,
        "Accept": "application/json",
    }
    s = session or requests
    try:
        resp = s.get(url, headers=headers, timeout=12)
        if resp.status_code != 200:
            return symbol, None
        data = resp.json()
        result = data.get("chart", {}).get("result")
        if not result:
            return symbol, None
        chart_data = result[0]
        timestamps = chart_data.get("timestamp")
        if not timestamps:
            return symbol, None

        quote = chart_data.get("indicators", {}).get("quote", [{}])[0]
        opens = quote.get("open", [])
        highs = quote.get("high", [])
        lows = quote.get("low", [])
        closes = quote.get("close", [])
        volumes = quote.get("volume", [])

        # Parse timestamps into IST normalized dates (midnight) to match expected format
        idx = pd.to_datetime(timestamps, unit="s", utc=True).tz_convert("Asia/Kolkata").tz_localize(None).normalize()
        df = pd.DataFrame({
            "Open": opens,
            "High": highs,
            "Low": lows,
            "Close": closes,
            "Volume": volumes,
        }, index=idx).dropna(subset=["Close"])

        if len(df) < 20:
            return symbol, None
        return symbol, df
    except Exception:
        return symbol, None


def download(symbols: list[str], period: str = "2y", max_workers: int = 8) -> dict[str, pd.DataFrame]:
    """Download daily OHLCV data for multiple symbols in parallel.
    Returns a dict mapping symbol name to its DataFrame.
    """
    if not symbols:
        return {}
    session = requests.Session()
    session.headers.update({"User-Agent": USER_AGENT})

    results: dict[str, pd.DataFrame] = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=max_workers) as executor:
        futures = {executor.submit(fetch_symbol_chart, sym, period, session): sym for sym in symbols}
        for future in concurrent.futures.as_completed(futures):
            sym, df = future.result()
            if df is not None and len(df) > 0:
                results[sym] = df

    return results


def fetch_live_quote(symbol: str, session: requests.Session | None = None) -> tuple[str, dict | None]:
    """Fetch fast intraday quote (regularMarketPrice & true previousClose) for a single NSE symbol."""
    ticker = symbol if symbol.startswith("^") else f"{symbol}.NS"
    # NOTE: range=1d MUST be used here; range=5d sets chartPreviousClose to 5 trading days ago
    # and omits previousClose (causing multi-day gain to be misreported as today's move).
    url = f"{BASE_URL}/{ticker}?range=1d&interval=5m"
    headers = {
        "User-Agent": USER_AGENT,
        "Accept": "application/json",
    }
    s = session or requests
    try:
        resp = s.get(url, headers=headers, timeout=10)
        if resp.status_code != 200:
            return symbol, None
        data = resp.json()
        result = data.get("chart", {}).get("result")
        if not result:
            return symbol, None
        meta = result[0].get("meta") or {}
        quote = (result[0].get("indicators", {}).get("quote") or [{}])[0]
        closes = [c for c in (quote.get("close") or []) if c is not None]
        ltp = meta.get("regularMarketPrice") or (closes[-1] if closes else None)
        prev_close = meta.get("previousClose") or meta.get("chartPreviousClose")
        if not ltp:
            return symbol, None
        pct = ((ltp - prev_close) / prev_close * 100.0) if prev_close else 0.0
        reg_ts = meta.get("regularMarketTime")
        market_date = ""
        if reg_ts:
            market_date = pd.Timestamp(reg_ts, unit="s", tz="UTC").tz_convert("Asia/Kolkata").strftime("%Y-%m-%d")
        return symbol, {
            "ltp": round(float(ltp), 2),
            "prev_close": round(float(prev_close), 2) if prev_close else round(float(ltp), 2),
            "intraday_pct": round(float(pct), 2),
            "market_date": market_date,
            "long_name": str(meta.get("longName") or "").strip(),
            "short_name": str(meta.get("shortName") or "").strip(),
        }
    except Exception as e:  # noqa: BLE001
        print(f"[yahoo_fetch] {symbol} live quote error: {e}", file=sys.stderr)
        return symbol, None


def fetch_live_quotes(symbols: list[str], max_workers: int = 6) -> dict[str, dict]:
    """Fetch live intraday quotes in parallel for a small list of held symbols."""
    if not symbols:
        return {}
    session = requests.Session()
    session.headers.update({"User-Agent": USER_AGENT})
    out: dict[str, dict] = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=max_workers) as executor:
        futures = {executor.submit(fetch_live_quote, sym, session): sym for sym in symbols}
        for future in concurrent.futures.as_completed(futures):
            sym, q = future.result()
            if q is not None:
                out[sym] = q
    return out


if __name__ == "__main__":
    symbols = sys.argv[1:] if len(sys.argv) > 1 else ["TRENT", "TITAN", "^CRSLDX"]
    print(f"Downloading {len(symbols)} symbols: {symbols}...")
    res = download(symbols, period="1y")
    for s, df in res.items():
        print(f"  {s}: {len(df)} bars, latest close={df['Close'].iloc[-1]:.2f} on {df.index[-1].strftime('%Y-%m-%d')}")
