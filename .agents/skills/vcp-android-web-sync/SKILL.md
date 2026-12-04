---
name: vcp-android-web-sync
description: >-
  Enforces 1:1 data, business-logic, and UI parity between the Android app and the Mac webview
  (http://127.0.0.1:8765). Activate whenever modifying trading rules, database schema,
  scripts/app_entry.py, Android Compose screens, Mac dashboard_server.py / web_dashboard.html,
  or Google Drive sync.
---

# VCP Android <-> Mac Webview Sync & Parity Skill

Mobile (Android) is the **single source of truth** for data; `scripts/app_entry.py` is the **single source of truth** for analytics and UI state. Mac webview (`http://127.0.0.1:8765`) runs strictly as a read-only mirror of Mobile.

---

## Architecture Rules (Must Always Hold)

### 1. Data Source of Truth (Mobile -> Google Drive -> Mac)
- **Android** owns all writes to `paper.db` (12:00 IST scans, AI reviews, `Real Trades` logs).
- `DriveSyncManager.kt` pushes a consistent SQLite backup (`app_entry.export_db_snapshot()`) to Google Drive `VCP_Sync/paper.db` via `scripts/drive_sync_apps_script.gs`.
- **Mac** (`scripts/dashboard_server.py`) automatically pulls newer snapshots from `~/Library/CloudStorage/GoogleDrive-*/My Drive/VCP_Sync/paper.db` into `data/paper/paper.db`.
- **Never** re-enable `com.vcp.papertrade` launchd scanning or `/api/run-today` / `/api/ai-review` writes on Mac while Mobile is the source of truth.

### 2. Business Logic Source of Truth (`scripts/app_entry.py`)
- Put ALL calculations (ranking, `compute_shadow_tracker`, ₹1,00,000 standard sizing, `is_noise_pullback`, `lifecycle_events`, `real_portfolio`, `yield_since_trigger`) inside `scripts/app_entry.py` -> `get_status()`.
- **Never** duplicate calculation formulas in Kotlin (`*.kt`) or browser JS (`scripts/web_dashboard.html`). Both Android and Web must be thin renderers over the exact same `get_status()` JSON contract.

### 3. UI & Feature Parity Map
Whenever you add, rename, or change a field/tab/filter in one client, update the counterpart in the same task:

| Feature / Screen | Shared JSON Keys (`app_entry.get_status`) | Android File | Mac Webview (`scripts/web_dashboard.html`) |
| :--- | :--- | :--- | :--- |
| **Trade Plan** (`Actionable Plan`, `Watchlist`, Rank, Noise Pullback, Yield Since Trigger, Why/Cautions, 1% Risk) | `signals[]`, `rank`, `is_top_pick`, `first_trigger_date`, `first_trigger_price`, `yield_since_trigger`, `yield_r`, `is_noise_pullback`, `why_bullets`, `cautions`, `suggested_qty`, `suggested_alloc` | `TradePlanScreen.kt` | `renderTradePlan()` |
| **Portfolio -> Shadow Book** (`Open`, `In Buy Zone`, `Winning`, `Closed`, `All`, ₹1L sizing, Lifecycle modal) | `shadow_tracker.items[]`, `qty`, `invested`, `current_val`, `pnl_amount`, `current_pnl_pct`, `current_r`, `lifecycle_events`, `is_noise_pullback` | `PortfolioScreen.kt` | `renderPortfolio()` (`shadow`) & `openShadowDetailModal()` |
| **Portfolio -> Real Trades** & **Capital & Stats** | `real_portfolio`, `real_holdings[]`, `portfolio`, `shadow_tracker.summary` | `PortfolioScreen.kt` | `renderPortfolio()` (`real`, `stats`) |
| **Orders & Strategy History** (`Open Orders`, `Strategy History`, numbered lifecycle events) | `open_orders[]`, `shadow_tracker.items[].lifecycle_events` | `OrdersScreen.kt` | `renderOrders()` |
| **Interactive Live Chart & Dossier** | `symbol`, `chart_path`, `pivot`, `stop`, `current_price`/`close` | `InteractiveChartDialog.kt` | `openChartModal()` & `openTvExternal()` |

---

## Mandatory Sync Workflow (Run on Every Change)

1. **Sync Python scripts into Chaquopy bundle** whenever any `scripts/*.py` changes:
   ```bash
   .venv/bin/python scripts/check_sync_parity.py --fix
   ```
2. **Verify parity & contract** before building or concluding:
   ```bash
   .venv/bin/python scripts/check_sync_parity.py
   ```
   Must print `ALL SYNC PARITY CHECKS PASSED` and exit `0`.
3. **Rebuild & install Android APK** whenever Kotlin OR `android/app/src/main/python/` changed:
   ```bash
   cd android && export JAVA_HOME=/opt/homebrew/opt/openjdk@17 && export PATH=$JAVA_HOME/bin:$PATH && ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```
4. **Restart Mac dashboard daemon** whenever `scripts/dashboard_server.py` or `scripts/app_entry.py` changed (since `dashboard_server.py` imports `app_entry` in memory):
   ```bash
   launchctl kickstart -k gui/$(id -u)/com.vcp.dashboard
   ```
   Then verify `curl -s http://127.0.0.1:8765/api/status`.
