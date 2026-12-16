# 04 — Notifications, Scheduling & News Watchdog

## 1. Automated Schedules

- **Daily VCP Scan (11:00 IST & 15:05 IST defaults):** Android `AlarmManager` + `TradingService` executes the morning & pre-close scans (`DEFAULT_SCAN_1 = 11:00`), with `CatchupWorker` (WorkManager) recovering missed runs and executing the **Autonomous Agent** daily after `11:00 IST` with Pass (`🤖 Agent Run Passed`), Fail (`❌ Agent Run Failed`), and Missed (`⚠️ Agent Run Missed`) notifications.
- **Hourly Real & Price Alert Monitor (`09:20–15:40 IST`):** Evaluates open `REAL` trades (stop-loss, `+10%` breakeven, `+20%` trim, custom target `%`, intraday moves, breaking news) **and** user-configured Kite-style `price_alerts` (`06-price-alerts.md`) in the same hourly quote batch.

## 2. Configurable Notification Preferences

- Stored in `config/notification_prefs.json` (managed via `app_entry.get_notification_prefs()` / `set_notification_prefs()` and configured in Android Settings):
  - `notify_ai_hold` (bool, default `false`): When `false`, `record_real_ai_review()` saves all reviews (including `HOLD`) to `real_ai_reviews`, but **only** creates/pushes notifications for actionable verdicts (`action != "HOLD"` such as `EXIT`, `SELL`, `TRIM`, `RAISE_STOP`).
  - `intraday_move_step_pct` (int, default `2`; options `0` = Off, `1`, `2`, `3`): Hourly monitor notifies only when a holding crosses a new `±step%` intraday bucket.
  - `include_news` (bool, default `true`): Enables/disables today-only Google News RSS alerts.
- Core action alerts (**Stop Hit**, **Target Hit**, **+20% Trim**, **+10% Raise Stop**, and **12:00 IST Actionable VCP Picks**) are always enabled.
- **Repeat Suppression:** The same stock + action is not re-notified within **3 days** of the last notification or dismissal. `EXIT` is suppressed only for the rest of the day it was dismissed.

## 3. News Watchdog & Deduplication

- Queries today-only Google News RSS for open real holdings, rejecting articles older than `20h` or before the previous `15:30 IST` close.
- Strips publisher suffixes before hashing titles (`seen_news`) so syndicated duplicates across outlets never trigger repeat alerts.
- Classifies high-impact and negative headlines (`is_negative_headline()`), and includes the publisher source and article link in news alerts so users can open the full article directly.

## 4. Notification Read View

- Persists `is_read` state in `paper.db` (`notifications` table) with unread count tracking, single-item mark-read, and mark-all-read operations synced across devices.

### Acceptance Criteria
- **Given** `notify_ai_hold` is `false` and `record_real_ai_review()` receives a `HOLD` review and an `EXIT` review, **When** recorded, **Then** both are saved in `real_ai_reviews`, **only** `EXIT` creates a notification, and `HOLD` emits zero notifications.
- **Given** `intraday_move_step_pct = 2` and a holding moves `+1.5%`, **When** `run_hourly_real_monitor()` runs, **Then** no intraday move alert is emitted; when it moves `+2.3%`, one `+2%` move alert is emitted.
- **Given** `"ABC Corp posts Q3 profit - Mint"` and `"ABC Corp posts Q3 profit - Economic Times"`, **When** deduplicated, **Then** both yield the same title hash and only one alert is stored.
- **Given** unread notifications in `paper.db`, **When** mark-all-read runs, **Then** `unread_count` becomes `0`.
