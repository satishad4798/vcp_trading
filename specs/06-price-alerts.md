# 06 — Kite-Style Price Alerts & Trigger Tracking

## 1. Data Model (`scripts/paper_db.py`)
- **`price_alerts` table**:
  - `id INTEGER PRIMARY KEY AUTOINCREMENT`
  - `symbol TEXT NOT NULL`
  - `name TEXT DEFAULT ''` (optional custom alert label, e.g. `"Breakout above 500"`)
  - `condition TEXT NOT NULL` (`ABOVE`, `BELOW`, `PCT_UP`, `PCT_DOWN`)
  - `target_value REAL NOT NULL` (price in ₹ for `ABOVE`/`BELOW`, positive % for `PCT_UP`/`PCT_DOWN`)
  - `baseline_price REAL DEFAULT 0` (reference LTP at creation/update for `%` alerts)
  - `repeat_mode TEXT DEFAULT 'ONE_TIME'` (`ONE_TIME` or `REPEAT_UNTIL_OFF`)
  - `enabled INTEGER DEFAULT 1`
  - `is_triggered_state INTEGER DEFAULT 0` (tracks crossing edge for fresh-cross repeatability)
  - `triggered_count INTEGER DEFAULT 0`
  - `last_triggered_at TEXT DEFAULT ''`
  - `created_at TEXT NOT NULL`
  - `updated_at TEXT NOT NULL`
- **`price_alert_history` table**:
  - `id INTEGER PRIMARY KEY AUTOINCREMENT`
  - `alert_id INTEGER`
  - `symbol TEXT NOT NULL`
  - `alert_name TEXT DEFAULT ''`
  - `condition TEXT NOT NULL`
  - `target_value REAL NOT NULL`
  - `triggered_price REAL NOT NULL`
  - `triggered_at TEXT NOT NULL`
  - `message TEXT DEFAULT ''`

## 2. Hourly Evaluation & Fresh-Cross Semantics (`scripts/real_monitor.py`)
- During `run_hourly_real_monitor` (`09:20–15:40 IST`), all enabled `price_alerts` symbols are merged into `yahoo_fetch.fetch_live_quotes(syms)` alongside open `REAL` holdings so live LTP is fetched once per hour.
- Condition match:
  - `ABOVE`: `ltp >= target_value`
  - `BELOW`: `ltp <= target_value`
  - `PCT_UP`: `baseline_price > 0 and ((ltp / baseline_price) - 1.0) * 100.0 >= target_value`
  - `PCT_DOWN`: `baseline_price > 0 and ((ltp / baseline_price) - 1.0) * 100.0 <= -abs(target_value)`
- **Fresh-Cross Rule**:
  - When `condition_met` is `True` and `is_triggered_state == 0`:
    - Record a row in `price_alert_history` and `notifications` (`category='PRICE_ALERT'`, `symbol=sym`).
    - Emit push notification payload in `notifications_to_post` (`kind='PRICE_ALERT'`, `symbol=sym`).
    - Increment `triggered_count`, set `last_triggered_at`, set `is_triggered_state = 1`.
    - If `repeat_mode == 'ONE_TIME'`, set `enabled = 0`.
  - When `condition_met` is `True` and `is_triggered_state == 1`: do **not** re-trigger (avoids hourly spam while price remains beyond threshold).
  - When `condition_met` becomes `False`: reset `is_triggered_state = 0` automatically so a `REPEAT_UNTIL_OFF` alert fires again on the next fresh cross.

## 3. UI & Navigation (1:1 Android & Mac Webview)
- **Create Alert from Any Stock Card**: Every stock card in `Actionable Plan`, `Watchlist`, `Portfolio`, and `Agent Portfolio` exposes a compact `🔔 Alert` action opening a Kite-style **Create Price Alert** dialog (`Name`, `Condition`, `Target Price / %`, `One-time` vs `Repeat until off (fresh cross)`).
- **Orders → Alerts Tab**: Manage all configured alerts (`enabled` switch, edit, delete, `+ New Alert`, plus **`TV`** and conditional **`📈 Kite`** quick-launch chips), just like Kite's Orders → Alerts section.
- **Notifications History & Navigation**: Triggered alerts appear in the top-bar **Notifications** drawer (`Notification History` + `Price Alert History`) with **`TV Chart`** and conditional **`📈 Kite`** chips. Push notifications for stock alerts include matching **`TV Chart`** and conditional **`Kite`** action buttons. Clicking an alert or notification symbol navigates to that stock's tab (`Portfolio` / `Agent` / `Plan` / `Watch`) and scrolls directly to its card.
