# VCP Trading Assistant (Android + Mac Mirror)

An automated NSE (India) swing-trading assistant built around Mark Minervini's **Volatility Contraction Pattern (VCP)** and SEPA momentum rules. Runs natively on **Android** (Kotlin + Jetpack Compose + embedded Python via Chaquopy) as the single source of truth, with automatic **Google Drive sync** to a read-only **Mac Web Dashboard** (`http://127.0.0.1:8765`).

> **Disclaimer:** Educational and decision-support tool only — not SEBI-registered investment advice. Always verify charts, liquidity, and news before placing live broker orders.

---

## Key Features (What It Does)

- **Daily VCP Screener & Top-6 Actionable Plan**
  - Automatically scans NSE stocks every weekday at **12:00 IST** (via Chartink + Yahoo Finance), detects **Market Regime** (`STRONG` / `RECOVERING` / `WEAK` against Nifty 500), and scores VCP bases (Trend Template 8-point check, Relative Strength, contraction tightness, and volume dry-up).
  - Separates setups into **Actionable Plan** (capped to the **Top 6** highest-conviction picks with clear `BUY` / `WAIT-TRIGGER` / `NOISE PULLBACK` tags) and **Watchlist** (extended/earlier setups).
  - Explains every setup in plain English: **Why it qualifies**, **Cautions**, exact **1% risk position sizing** (`qty = (Capital × 1%) / (Entry − Stop)`), and **Yield Since First Trigger**.

- **Real Trades Portfolio (₹10L Capital) & Swap Advisor**
  - Log actual trades directly from Trade Plan cards (`Log Real`), track live P&L, set custom target % or stop-loss, and monitor capital utilization against your configured real capital (`config/paper.json`).
  - **Capital Rotation / Swap Suggestions:** When real capital approaches full deployment and a higher-ranked setup appears, the app compares new picks against your weakest/stalled holdings and suggests actionable swaps.

- **Automated ₹5L Shadow Book & Strategy History**
  - A paper-trading engine (`Standard ₹1L / setup` tracking) automatically simulates every qualified signal — tracking Breakouts, Stop-Loss exits, 50-SMA breaks, Breakeven stop moves (+10%), and Partial Trims (+20%) — so you can audit strategy expectancy, win rate, and R-multiple before risking real capital.

- **Smart Real-Time Notifications (Zero Spam)**
  - **Daily Top Picks (12:00 IST):** Notifies only on weekdays when new actionable setups qualify.
  - **Hourly Real-Holdings Monitor (09:15–15:30 IST):**
    - **Actionable Exit/Risk Alerts:** Stop-loss hit (`SELL NOW`), `+10%` move-stop-to-breakeven (`RAISE STOP`), `+20%` partial trim (`PROFIT +20%`), and custom target % hit.
    - **Intraday `±1%` Move Alerts:** Alerts when a held stock crosses a new whole `+1%`, `+2%`, `-1%`, `-2%`... step vs yesterday's close (with anti-jitter bucket tracking).
    - **Today-Only Breaking News Watchdog:** Polls Google News RSS for your open real holdings with strict `pubDate` filtering + SQLite deduplication (`seen_news`) so stale or duplicate headlines never notify twice.

- **Single-Stock VCP Checker & AI Expert Review**
  - **Check Any NSE Stock:** Run the full VCP + Trend Template + Support/Stop analysis on demand for any symbol (`e.g. TRENT`, `TITAN`).
  - **AI Second Opinion:** Built-in **Gemini API** integration (using your own key configured in Android Settings) or one-tap **Claude** prompt export to grade shortlisted setups (`A+` / `A` / `B` / `C` / `PASS`) and review open holdings.

- **Interactive Charts & Read-Only Mac Web Mirror**
  - View live TradingView charts or generated VCP technical dossiers directly inside both Android and the Mac browser dashboard (`http://127.0.0.1:8765`).

---

## Screenshots

| Trade Plan (Actionable Picks) | Portfolio (Shadow & Real) | Orders & Strategy History |
| :---: | :---: | :---: |
| ![Trade Plan](docs/images/trade-plan.png) | ![Portfolio](docs/images/portfolio.png) | ![Orders & History](docs/images/orders.png) |

---

## Architecture

```text
┌──────────────────────────────────────────────────────────┐
│ Android App (Single Source of Truth)                     │
│  • 12:00 IST Daily VCP Scan + Hourly Real Monitor        │
│  • Local SQLite (paper.db) + Push Notifications          │
│  • Pushes consistent DB backup via Google Apps Script    │
└───────────────────────────┬──────────────────────────────┘
                            │ HTTPS POST (SYNC_SECRET)
                            ▼
┌──────────────────────────────────────────────────────────┐
│ Google Drive (My Drive/VCP_Sync/paper.db + sync_meta)    │
└───────────────────────────┬──────────────────────────────┘
                            │ Google Drive for Desktop
                            ▼
┌──────────────────────────────────────────────────────────┐
│ Mac Local Dashboard (http://127.0.0.1:8765, Read-Only)   │
│  • Auto-pulls newer snapshots every 60s                  │
│  • Renders 1:1 mirror over shared Python engine          │
└──────────────────────────────────────────────────────────┘
```

---

## How to Use & Setup

### 1. Android App (Primary Device)

**Option A — Download Pre-Built APK (Recommended, No Build Needed):**
1. Download **`vcp-trading-v1.0.0.apk`** from [**GitHub Releases (Latest)**](https://github.com/satishad4798/vcp_trading/releases/latest).
2. On your Android phone, open the downloaded `.apk` (enable *"Install unknown apps"* if prompted) and tap **Install**.

**Option B — Build from Source:**
1. Open `android/` in Android Studio (or build from CLI with JDK 17):
   ```bash
   cd android
   ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```
2. Open **Settings** inside the app:
   - *(Optional)* Add your **Gemini API Key** for in-app AI Trade Plan reviews.
   - *(Optional)* Configure **Google Drive Sync** (Web App URL + `SYNC_SECRET`) to mirror `paper.db` to your Mac.

### 2. Google Drive Sync Setup (Optional, for Mac Mirror)
1. Go to [Google Apps Script](https://script.google.com/) under your Google account and create a new project.
2. Paste [scripts/drive_sync_apps_script.gs](scripts/drive_sync_apps_script.gs) and replace `SYNC_SECRET = "CHANGE_ME_TO_YOUR_SECRET"` with your own secret.
3. Deploy as **Web app** (`Execute as: Me`, `Who has access: Anyone`) and paste the `/exec` URL + secret into the Android app's **Settings**.
4. *(macOS Tip)* In Finder → **Google Drive → My Drive**, right-click **`VCP_Sync`** → **Offline access → Available offline** so new snapshots are always downloaded locally immediately.

### 3. Mac Read-Only Web Dashboard
1. Create a Python 3.11+ virtual environment and install dependencies:
   ```bash
   python3 -m venv .venv
   .venv/bin/pip install -r requirements.txt
   ```
2. Start the read-only local dashboard server:
   ```bash
   .venv/bin/python scripts/dashboard_server.py
   ```
3. Open **http://127.0.0.1:8765/** in your browser. Use **↻ Sync Drive** anytime to pull the latest snapshot from Google Drive.

### 4. Parity Check (For Contributors)
Both Android and Mac share the exact same Python analytics engine (`scripts/*.py` ↔ `android/app/src/main/python/*.py`). Whenever modifying shared Python files, run:
```bash
.venv/bin/python scripts/check_sync_parity.py --fix
.venv/bin/python scripts/check_sync_parity.py
```

---

## Project Structure

- `scripts/` — Core VCP scanner, paper/real portfolio engine (`app_entry.py`), live quote fetcher (`yahoo_fetch.py`), hourly monitor (`real_monitor.py`), Mac dashboard (`dashboard_server.py`, `web_dashboard.html`), and parity checker (`check_sync_parity.py`).
- `android/` — Jetpack Compose Android app + Chaquopy Python bridge + WorkManager schedulers (`DailyScanWorker`, `HourlyMonitorWorker`).
- `config/` — Strategy parameters (`paper.json`) and NSE holiday calendar (`nse_holidays_2026.json`).
- `docs/images/` — Reference UI screenshots.
