# 01 — Architecture, Data Ownership & Parity

## 1. System Topology

```text
Android App (Single Source of Truth)
  ├── 12:00 IST Daily VCP Scan (AlarmManager + TradingService + CatchupWorker)
  ├── Hourly Real Monitor (real_monitor.py)
  ├── Local SQLite (data/paper/paper.db)
  └── Pushes DB snapshot via Google Apps Script (SYNC_SECRET)
        │
        ▼
Google Drive: My Drive/VCP_Sync/paper.db + sync_meta
        │  (Google Drive for Desktop)
        ▼
Mac Local Dashboard (http://127.0.0.1:8765, Read-Only Mirror)
  ├── Auto-pulls newer snapshots every 60s (scripts/dashboard_server.py)
  └── Renders 1:1 mirror via shared Python engine (scripts/web_dashboard.html)
```

### Invariants
- **Single Source of Truth (Data):** Android owns all writes to `paper.db`. Mac `com.vcp.papertrade` scanner and write endpoints remain disabled while Mobile is active.
- **Credential Security:** API keys, Kite login/TOTP secrets, and Drive sync secrets are stored in Android Keystore-backed `EncryptedSharedPreferences` (never in `paper.db` or Drive), with `android:allowBackup="false"` and `android:usesCleartextTraffic="false"`.
- **Attack Surface Hardening:**
  - `dashboard_server.py` binds to `127.0.0.1` and serves only `/`, `/api/*`, and `/reports/*` (never `/data/`, `/config/`, `/scripts/`, or `/.git/`), returning structured JSON errors on exceptions.
  - Android alarm execution receivers (`DailyAlarmReceiver`) are `exported="false"`; Kite OAuth runs inside the in-app WebView without unvalidated external deep links.
  - Google Drive Apps Script accepts `POST` only (no URL-query secrets), restricts uploads to `paper.db`, and validates the SQLite file header.
- **Single Source of Truth (Logic):** All analytics, ranking, sizing, P&L, and lifecycle state live in `scripts/app_entry.py` (`get_status()`). Kotlin and browser JS are thin renderers over that JSON contract.
- **Chaquopy Bundle Parity:** Every `.py` file in `android/app/src/main/python/` must be byte-for-byte identical to `scripts/`, and every Markdown prompt template in `prompts/*.md` must be mirrored to `android/app/src/main/python/prompts/*.md`, enforced by `scripts/check_sync_parity.py`.

---

## 2. Shared JSON Contract (`app_entry.get_status(data_dir)`)

Top-level required keys (verified by `scripts/check_sync_parity.py`):
- `initialized` (bool)
- `portfolio`, `real_portfolio`
- `real_alerts`, `real_news`, `swap_suggestions`
- `holdings`, `real_holdings`
- `open_orders`, `executed_trades`
- `signals` (list of analyzed setups with `symbol`, `action`, `close`, `pivot`, `stop`, `stop_pct`, `rank`, `rank_score`, `is_actionable`, `freshness_label`, `why_bullets`, `cautions`, `suggested_qty`, `suggested_alloc`)
- `ad_hoc_checks`, `shadow_tracker` (`items[]` + `summary`)
- `agent_book` (`summary`, `config`, `open_positions`, `watchlist`, `closed_trades`, `reflections`, `pending_lessons`, `critical_news_alerts`, `action_items`)
- `price_alerts`, `price_alert_history`

---

## 3. UI & Navigation Parity

Android top bar displays the benchmark index + market state badge (`STRONG`/`WEAK`/`RECOVERING`) on the left, and Search (across Plan, Watchlist, Agent, and Real holdings — with `★` Favourite toggle and click-to-scroll navigation), News (`📰`), Notifications (`🔔` + Alert History), and Settings (`⚙️` + Error Logs) on the right.

Android bottom navigation has 6 tabs (`MainActivity.kt`), defaulting to **Portfolio** (`tab 1`) on launch (switching to **Plan** `tab 0` during first-time onboarding), mirrored 1:1 in `scripts/web_dashboard.html`:
1. **Plan** (`TradePlanScreen.kt`) ↔ `renderPlan('actionable')` (`Actionable Plan` + `★ Favourites`)
2. **Portfolio** (`PortfolioScreen.kt`) ↔ `renderPortfolio('real')` (Real Holdings, AI Advice, Error-free `✕` Dismissals, Notes)
3. **Agent** (`AgentScreen.kt`) ↔ `renderAgentBook()` (Autonomous Agent equity, Pending Lessons approval, News Alerts, Action Items)
4. **Watch** (`TradePlanScreen.kt`) ↔ `renderPlan('watchlist')` (Full scanned universe + Watchlist critical alerts)
5. **Charts** (`ChartsHubDialog.kt`) ↔ `renderCharts()` (Unified interactive & TradingView Focus charts)
6. **Orders** (`OrdersScreen.kt`) ↔ `renderOrders()` (`Real` | `Agent` | `🔔 Alerts`)

### Acceptance Criteria
- **Given** a Python change in `scripts/*.py`, **When** `check_sync_parity.py` runs, **Then** it exits `0` only if `android/app/src/main/python/` matches `scripts/` and `get_status()` includes all required keys.
- **Given** a UI or metric change on Android or Mac Webview, **When** the task completes, **Then** the counterpart renders the same underlying `get_status()` fields.

---

## 4. First-Time User Walkthrough (Android)

- **Spotlight Coachmark Tour:** An interactive hover overlay highlights live UI controls with a darkened scrim + glowing cutout and floating tooltip:
  1. **Plan & AI Actions:** `Scan` (Step 1, `Run Scan Now`), `Gemini AI`, `Claude`.
  2. **Card Tools:** `AI Report`, `Chart`, and `Live` (TradingView).
  3. **Top Bar:** `NIFTY 500 + Market State` badge, `Search`, `Notifications`, and `Settings`.
  4. **Inside Settings:** `Daily Schedule & Action Alerts`, `Gemini API Key`, `Google Drive Sync`, and `Zerodha Kite Connect` (auto-opens and scrolls Settings on those steps).
  5. **Bottom Tabs:** `Portfolio`, `Shadow`, `Watch`, `Orders`.
- **Auto First Scan:** When a fresh user opens the app (`initialized == false`) and no first auto-scan has run yet, the app automatically triggers `runToday()` once so tabs populate immediately (daily 12:00/15:05 IST `AlarmScheduler` schedules continue normally from the next trading day).
- **Auto-Show Rule:** Auto-opens on the `Plan` tab only for fresh users (`initialized == false` and not yet dismissed).
- **Replay Anytime:** Reopens from **Settings → View App Demo / Walkthrough Guide** (switching to `Plan` tab first).
- **Zero DB Pollution:** Purely instructional; never inserts sample trades or signals into `paper.db`.

### Acceptance Criteria
- **Given** a fresh user (`initialized = false`, `dismissed = false`), **When** status finishes loading, **Then** `shouldShowOnboarding` returns `true` and Step 1 targets `"scan"`.
- **Given** a fresh user (`initialized = false`, `autoScanDone = false`), **When** status finishes loading, **Then** `shouldAutoRunFirstScan` returns `true` (and `false` once `autoScanDone = true` or `initialized = true`).
- **Given** an existing user (`initialized = true`) or a user who dismissed the guide (`dismissed = true`), **When** status finishes loading, **Then** `shouldShowOnboarding` returns `false`.
