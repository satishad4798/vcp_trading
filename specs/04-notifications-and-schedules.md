# 04 — Notifications, Scheduling & News Watchdog

## 1. Automated Schedules

- **Daily VCP Scan (11:00 IST & 15:05 IST defaults):** Android `AlarmManager` + `TradingService` executes the morning & pre-close scans (`DEFAULT_SCAN_1 = 11:00`), with `CatchupWorker` (WorkManager) recovering missed runs and executing the **Autonomous Agent** daily after `11:00 IST` with Pass (`🤖 Agent Run Passed`), Fail (`❌ Agent Run Failed`), and Missed (`⚠️ Agent Run Missed`) notifications.
- **Hourly Real & Price Alert Monitor (`09:20–15:40 IST`):** Evaluates open `REAL` trades (stop-loss, `+10%` breakeven, `+20%` trim, custom target `%`, intraday moves, breaking news) **and** user-configured Kite-style `price_alerts` (`06-price-alerts.md`) in the same hourly quote batch.

## 2. Configurable Notification Preferences

- Stored in `config/notification_prefs.json` (managed via `app_entry.get_notification_prefs()` / `set_notification_prefs()` and configured in Android Settings):
  - `intraday_move_step_pct` (int, default `2`; options `0` = Off, `1`, `2`, `3`): Hourly monitor notifies only when a holding crosses a new `±step%` intraday bucket.
  - `include_news` (bool, default `true`): Enables/disables today-only Google News RSS alerts.
  - `show_news_banners` (bool, default `true`): Shows or hides news banners on Portfolio, Plan, and Watch screens.
- Core action alerts (**Stop Hit**, **Target Hit**, **+20% Trim**, **+10% Raise Stop**, and **12:00 IST Actionable VCP Picks**) are always enabled.
- **Repeat Suppression:** The same stock + action is not re-notified within **3 days** of the last notification or dismissal. `EXIT` is suppressed only for the rest of the day it was dismissed.

## 3. News Watchdog, Source Blocklist & Deduplication

- Queries today-only Google News RSS for open real holdings, rejecting articles older than `20h` or before the previous `15:30 IST` close.
- **Unique Source Tracking & Blocklist (`news_sources` table):** Records every seen publisher/domain (`source_name`, `is_blocked`, `seen_count`, `last_seen`). Default-blocked noisy/repost sources: `scanx.trade`, `univest`, `매일경제`, `chosunbiz`. New sources default to Allowed and can be toggled Allowed/Blocked anytime via **Advanced Settings → News Sources** (`get_news_sources()` / `set_news_source_blocked()`). Blocked sources are skipped before storage/notification **and** filtered out on read in `get_status()`.
- Strips publisher suffixes before hashing titles (`seen_news`) so syndicated duplicates across outlets never trigger repeat alerts.
- Classifies high-impact and negative headlines (`is_negative_headline()`), includes the publisher source and article link, and renders each individual news item inside its own bordered box in `GroupedNewsCard`.
- **Earnings Warning Push (`EARNINGS_WARN`):** During `run_hourly_real_monitor()`, open `REAL` holdings with `1 <= trading_days_until_inclusive(today, next_earnings_date) <= 3` emit a deduped (once per day per symbol) `HOLDING_ALERT` notification warning of upcoming earnings.
- **Push Notification Quick Actions:** Notifications carrying a single stock ticker (excluding multi-stock sync/system events) attach direct **`TV Chart`** (and conditional **`Kite`**, when enabled in Advanced Settings) action buttons.

## 4. Notification Read View

- Persists `is_read` state in `paper.db` (`notifications` table) with unread count tracking, single-item mark-read, and mark-all-read operations synced across devices.

### Acceptance Criteria
- **Given** `intraday_move_step_pct = 2` and a holding moves `+1.5%`, **When** `run_hourly_real_monitor()` runs, **Then** no intraday move alert is emitted; when it moves `+2.3%`, one `+2%` move alert is emitted.
- **Given** `"ABC Corp posts Q3 profit - Mint"` and `"ABC Corp posts Q3 profit - Economic Times"`, **When** deduplicated, **Then** both yield the same title hash and only one alert is stored.
- **Given** a headline from a blocked source (e.g. `scanx.trade`, `univest`, `매일경제`, `Chosunbiz`), **When** processed by `real_monitor`, **Then** the source is tracked in `news_sources` and the headline is skipped without inserting into `seen_news` or notifying.
- **Given** a real holding with `next_earnings_date` 3 trading days away (Mon → Wed, or Fri → Tue skipping Sat/Sun), **When** `run_hourly_real_monitor()` runs, **Then** one `EARNINGS_WARN` notification is emitted for that symbol that day.
- **Given** unread notifications in `paper.db`, **When** mark-all-read runs, **Then** `unread_count` becomes `0`.
