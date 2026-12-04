# VCP Trading Assistant

A personal swing-trading assistant for Indian (NSE) stocks. Every trading day, it scans the market for clean **VCP (Volatility Contraction Pattern)** setups, shows you the top actionable picks in plain English, tracks your real trades alongside an automatic paper portfolio, and sends timely phone alerts so you never miss an exit or breaking news.

> **Disclaimer:** Educational and decision-support tool only — not SEBI-registered investment advice. Always check charts and risk before placing live orders.

---

## What It Does for You

- **Top-6 Daily Trade Plan (12:00 PM IST)**
  - Scans NSE stocks every weekday and checks overall market health (`STRONG`, `RECOVERING`, or `WEAK`).
  - Shortlists the **Top 6** cleanest setups and explains **why each stock qualifies**, **cautions to watch**, exact **buy price**, **stop-loss**, and **how many shares to buy** for 1% risk.

- **Real Trades Tracker & Swap Suggestions**
  - Log trades you actually buy in one tap (`Log Real`), set your own profit target %, and track live P&L against a ₹10L capital limit.
  - When your capital is full and a stronger setup appears, the app flags stalled holdings and suggests smart swaps.

- **Automatic ₹5L Paper ("Shadow") Portfolio**
  - Automatically simulates every qualified trade on a ₹5L demo account — tracking entries, stop-losses, trailing stops, and win rates — so you can see how the strategy performs before risking real money.

- **Smart Phone Alerts (Zero Spam)**
  - **New Daily Picks:** Weekday summary when high-conviction setups appear.
  - **Exit & Risk Alerts:** Notifies immediately if a held stock hits your **stop-loss**, reaches **+10%** (time to move stop to breakeven), hits **+20%** (partial profit trim), or reaches your custom target %.
  - **Hourly Intraday Moves:** Alerts when any real holding moves by a fresh **±1%, ±2%, ±3%...** during market hours.
  - **Today-Only Breaking News:** Checks Google News for your open holdings and alerts only on fresh news from today (never repeating old headlines).

- **Check Any Stock & AI Second Opinion**
  - Search any NSE stock anytime for an instant VCP health check.
  - Optionally connect your own **Gemini API key** (or copy a ready-made **Claude** prompt) for an AI grade (`A+` to `PASS`) on today's shortlist.

---

## App Preview

| Today's Trade Plan | Portfolio (Shadow & Real) | Orders & Trade History |
| :---: | :---: | :---: |
| ![Trade Plan](docs/images/trade-plan.png) | ![Portfolio](docs/images/portfolio.png) | ![Orders & History](docs/images/orders.png) |

---

## Getting Started (3 Simple Steps)

1. **Install on Android:**
   Download **`vcp-trading-v1.0.0.apk`** from [**GitHub Releases (Latest)**](https://github.com/satishad4798/vcp_trading/releases/latest) and open it on your phone *(allow "Install unknown apps" if asked)*.
2. **Enable Notifications:**
   Allow notifications when prompted so daily scans and real-holding alerts reach you during market hours.
3. **Optional Extras (in App Settings):**
   - Add a free **Gemini API key** if you want AI reviews of your shortlist.
   - Connect **Google Drive Sync** if you also want to view your portfolio on your Mac browser.

---

## Technical Docs (For Developers)

Want to build from source, run the read-only Mac web dashboard (`http://127.0.0.1:8765`), or set up Google Drive Apps Script sync?
See the [**Technical Setup & Architecture Guide**](docs/SETUP_AND_ARCHITECTURE.md).
