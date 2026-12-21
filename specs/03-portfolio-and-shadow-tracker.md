# 03 — Portfolio, Shadow Tracker & Formatting

## 1. Shadow Engine (Backend Analytics) & Removal of Legacy Shadow UI

- Backend analytics (`shadow_tracker`) continues evaluating forward VCP setups on **₹1,00,000** virtual sizing for strategy win-rate/R metrics; the legacy Shadow UI tab in Portfolio & Orders was replaced by the isolated **Autonomous Agent** (`Agent` tab & `Orders -> Agent`).
- **Pre-Trigger & Post-Trigger Yield:** Triggered `BUY` stock cards display `Yield: +X.XX%` (`R`) from `First Trigger`; un-triggered `WAIT-TRIGGER`/`WATCH` cards show `⏱️ Yet to trigger · Since Buy: 0.00%`.

## 2. Real Portfolio & Strategy Analytics

- Aggregates open real positions, invested capital, current value, **Day's P&L** (`day_pnl`, `day_pnl_pct`), **Total P&L**, and closed/partial realized P&L, win rate, and average R-multiple.
- **Privacy Mode:** Persistent toggle in Portfolio (`portfolio_privacy_mode`) masks total portfolio ₹ amounts (`Real Invested`, `Current Value`, `Day's P&L ₹`, `Total P&L ₹`) and per-stock invested / ₹ P&L (`₹•••••`), while keeping all `%` returns (including Day `%` and Total `%`) and `R` multiples visible.
- Active risk/trail alerts on Portfolio require explicit math-confirm dismissal (`✕` -> `dismiss_real_action()`). All Portfolio holding cards display a separate full-width clickable horizontal `📝 Add personal note...` strip (outside the card-open click container) and a `🔔` Price Alert icon.
- **Single-Stock Ad-hoc Check & Search:** `analyze_single_stock(data_dir, symbol)` computes live Minervini/VCP checks for any NSE symbol; top-nav **Stock Search** includes a `★` Favourite toggle and click-to-navigate straight to that stock's tab and card.
- **EOD Reports & Error Logs:** `generate_eod_report` / `get_reports` store and return EOD reports via `db.connect(...)`; runtime failures in Scan / Agent / Gemini are captured in `app_error_logs` (last 50 rows) and viewable/copyable in **Settings → Error Logs**.
- **Sticky Filters:** Filter/sort chips on Plan, Watch, Shadow and Portfolio lists stay pinned while scrolling.
- **Unified Favourites (Wishlist) & Stock Notes:**
  - `favorites(symbol, added_at, source, snapshot_json)` persists user-starred stocks from any tab (`Plan`, `Watch`, `Portfolio`, `Shadow`, or `Stock Search`).
  - **Plan Tab Sub-Tabs:** `Plan` provides two sub-tabs: **`Actionable Plan`** and **`★ Favourites`** (rendering the same `RankedSignalCard` / `renderSignalCard` component; if a favourited stock drops out of today's `signals`, `favorites[]` falls back to `snapshot_json` overlaid with live/latest LTP).
  - `stock_notes(symbol, note, updated_at)` stores per-symbol custom notes; `get_status()` enriches `signals`, `favorites`, `real_holdings`, `shadow_tracker.items`, and `ad_hoc_checks` with `is_favorite` and `user_note` so notes and star state follow the stock across all views (1:1 parity across Android and Mac Webview).
  - **3-Source Collection:** Combines **(1) Official NSE Corporate Announcements**, **(2) 5 Direct Indian Market RSS Feeds** (CNBC-TV18 Market, BusinessLine Markets, ET Stocks, LiveMint Markets, Moneycontrol Top News), and **(3) Google News RSS** queried with both `symbol` and clean company name (auto-extracted from Yahoo `meta.longName` and cached in `symbol_meta`).
  - **Window & Relevance:** Fetches news since the **previous trading day's `15:30 IST` close** (Friday `15:30 IST` on Mondays/weekends) and requires the stock symbol or exact company name phrase to match the **headline itself** (ignoring sidebar links and avoiding cross-company collisions like `MARINE` vs `"Tokio Marine"` or `TATAMOTORS` vs `"Tata Electronics"`).
  - **3-Layer Deduplication:** Applies (1) exact normalized title hashing, (2) cross-outlet event token/numeric similarity (`overlap >= 0.55` or shared numeric anchor + `>= 2` tokens) so reworded syndicated stories notify once, and (3) priority ordering (NSE Official → Direct Market RSS → Google News).
  - **Tier 1 (Offline Rule Engine):** Strips publisher suffix, uses whole-word/multi-word financial phrase & negation scoring (`"profit falls"`, `"loss narrows"`, `"sebi clears"`, clickbait damping), and flags high-severity ±5%+ catalysts (`is_critical = 1`) such as SEBI actions, fraud/scam, USFDA warnings/approvals, defaults, major order wins/cancellations, and earnings surprises.
  - **Tier 2 (Once-Daily 9:00 PM IST Gemini Batch):** At most **1 batched Gemini Flash call per day** (triggered at the `20:45+ IST` night news run when `gemini_api_key` is set and unscored headlines exist), re-scoring today's `seen_news` rows and caching `sentiment`, `is_critical`, and `ai_scored = 1` in SQLite.
  - **Night Digest & Plan/Watchlist Critical Scan:** Runs hourly (`09:20–15:40 IST`) on open Real holdings, plus a once-nightly (`20:45+ IST`) news-only digest covering open holdings **and** critical (`is_critical = 1`) news on Actionable Plan & Watchlist stocks.
  - **Grouped & Expandable News Cards:** Both **Critical News Alerts** (sticky until dismissed, tagged `HOLDING`/`PLAN`/`WATCH`) and **Breaking News on Holdings** are grouped by stock and show **every** item (never collapsed) in a bounded scrollable box (`~240dp`/`240px`), with an expand button opening a large popup view. Items are dismissible (swipe on Android); a dismissed item never reappears anywhere (cards or 7-day feed), nor do near-duplicates of it from other outlets (1:1 parity across Android and Mac Webview).
  - **High-Impact Push Filtering & Portfolio Curation:** Lockscreen push notifications (`notifications_to_post`) and Portfolio's **Breaking News on Holdings** (`real_news`) include **only** `is_critical` or strong `POSITIVE` / `NEGATIVE` items; `NEUTRAL` / routine updates are saved silently into `seen_news` and surfaced in the dedicated **Stock News** feed (`all_news`, accessible via the top-bar `📰` icon on Android and `News` tab on Mac).
  - **Zero-AI Python Summaries & In-App Reader:** Each `seen_news` item captures a clean 2–3 line `summary` in Python (from NSE attachment text, HTML-stripped RSS `<description>`, or page `<meta name="description">`/`og:description` fallback). Tapping to read more opens an **in-app `WebView` reader** without leaving the app.
- **AI Review & Notification Logs:**
  - AI Holdings Advice renders as bullet points (`ai_brief.advice_bullets`), one per action or stock.
  - Holdings AI Review supports 5 distinct actions with unmistakable color-coding (1:1 Android & Mac Webview): **`EXIT`** (Red), **`RAISE_STOP`** (Amber), **`PARTIAL_TRIM` / Book Profit** (Violet), **`ADD_MORE`** (Sky Blue), and **`HOLD`** (Green).
  - Collapsed AI Review previews show an action-driven `action_summary` (for `HOLD`, showing `hold_horizon` / thesis in calm green/muted text—never an amber stop-loss warning); expanded `HOLD` cards place **Hold Till** & **Key Notes** first and tuck **Current SL** at the bottom.
  - Live stop-loss / sell breaches (`advice_type == "EXIT"`) override stale `HOLD`/`ADD_MORE` AI reviews so `effective_action` is always `"EXIT"`.
  - **Portfolio Action Filters & Urgency Sort:** Real holdings provide top filter chips (`All`, `Needs Action`, `Exit`, `Raise Stop`, `Book Profit`, `Add More`, `Hold`) with counts, and `All` sorts actionable positions above `HOLD`s.
  - **Ideal Allocation / Stock & Safe Pyramiding:** Configurable `ideal_stock_amount` (default `₹1,00,000`, persisted in `config/paper.json` and `paper.db` `meta`). Both `export_real_ai_prompt()` and `build_holdings()` only consider `ADD_MORE` when `invested < 85%` of `ideal_stock_amount` AND the position is profitable (`pnl_pct > +2%`, never averaging down).
  - Holdings AI Review notifications use `🤖 AI Review: {SYMBOL} → {ACTION} ({pnl:+.1f}%)` (omitting `"Real"`), put **Stop Plan** & **Hold Till** first, and skip routine/normal filler.
  - Holdings AI Review cards render color-coded action badges, bold section headers, thin section dividers, highlighted **🛡 Stop Plan**, and omit routine `Vol & Price` noise.
  - Notification Logs open as a dedicated **full-screen page** (1:1 Android & Mac Webview), default to the **`Unread`** filter, and pin **`🔴 Unread`** above date-grouped read items.
  - `seen_news` rows and news `notifications` older than **7 days** are automatically pruned during monitor runs.

## 3. Number Formatting

- All currency and quantity displays use **`en-IN`** grouping (e.g., `1,00,000.00`, `12,34,567.50`).
- Non-finite values (`NaN`, `Infinity`) safely format as `0.00`.

### Acceptance Criteria
- **Given** `123456.7` with `2` decimals, **When** formatted in `en-IN`, **Then** it renders as `"1,23,456.70"`.
- **Given** `NaN` or `Infinity`, **When** formatted, **Then** it renders as `"0.00"`.
- **Given** `privacyMode = true`, **When** `fmtCurrencyOrMasked(125000.0, 2, "+", true)` is called, **Then** it returns `"₹•••••"`, while `%` metrics remain unmasked.
- **Given** an open real holding (`qty = 10`, `prev_close = 100.0`, `ltp = 105.0`), **When** `get_status()` runs, **Then** `real_holdings[0]` and `real_portfolio` report `day_pnl = 50.0` and `day_pnl_pct = 5.0`.
- **Given** a non-Nifty-500 Kite holding with `real_monitor_state` from the previous day (`794.50`) or `setup.last_ltp` (`794.50`), **When** `get_status()` runs after midnight, **Then** `ltp` remains `794.50` (not `entry_price`) and does not trigger false stop alerts.
- **Given** a stock starred via `toggle_favorite()` and annotated via `save_stock_note()`, **When** `get_status()` runs (even if the stock is absent from `signals`), **Then** `favorites[]` includes the card with `is_favorite = True`, `user_note`, and overlaid latest price, and `real_holdings` / `signals` reflect `is_favorite` and `user_note`.
- **Given** a closed real trade (`entry = 100`, `initial_stop = 90`, `qty = 10`, `exit = 120`), **When** closed, **Then** `realized_pnl = 200.0` and `r_multiple = 2.0`.
- **Given** a `real_news` item in `get_status()`, **When** classified, **Then** it includes `sentiment` (`"POSITIVE"`, `"NEGATIVE"`, or `"NEUTRAL"`), `is_critical`, `source`, and `link`.
- **Given** headlines `"JSWSTEEL narrows loss by 60% - Mint"` and `"RBLBANK profit falls 20% - ET"`, **When** scored by Tier 1 rules, **Then** the first is not `NEGATIVE` (`POSITIVE`/`NEUTRAL`) and the second is `NEGATIVE`.
- **Given** an un-dismissed critical news item (`is_critical = 1`), **When** `get_status()` runs on a subsequent day, **Then** it remains in `critical_news_alerts` until `dismiss_critical_news` marks it dismissed.
- **Given** `ideal_stock_amount = 100000` and an underweight profitable holding (`₹40,000` invested, `+8%` P&L, `ltp > stop`), **When** `export_real_ai_prompt()` and `record_real_ai_review()` run with `ADD_MORE` and `action_summary`, **Then** the prompt includes `AddHeadroom`, `real_holdings` exposes `effective_action = "ADD_MORE"` and `action_summary`, whereas a live stop breach (`ltp <= stop`) overrides a stale `HOLD` review to `effective_action = "EXIT"`.
- **Given** a `NEUTRAL` headline and a `POSITIVE`/`is_critical` headline with RSS `<description>` HTML on a held stock, **When** `real_monitor` runs and `get_status()` is called, **Then** only the high-impact item triggers a push notification and appears in `real_news` (Portfolio), while both appear in `all_news` with stripped Python `summary` text, and news/notifications older than 7 days are pruned.

## Post-Exit 30-Day Tracker (Real Trades Only)
- **Trigger:** Automatically inserts a row into `post_exit_tracking` whenever a `REAL` trade closes **completely** (via `close_real_trade()` or `sync_kite_holdings()` full exit). Partial sells do not enroll.
- **Updates:** Hourly `real_monitor` silently updates `last_price`, `high_after_exit`, and `low_after_exit` using the existing quote fetch batch (no push notifications). Once `today >= track_until` (`exit_date + 30d`), `status` freezes to `'DONE'` and remains visible until manually deleted via `delete_post_exit_tracking()` (which never removes the closed `trades` row).
- **Verdict & UI Parity:** Exposed in `get_status().post_exit_tracking[]` with `days_elapsed`, `change_pct`, `delta_inr`, `high_pct`, `low_pct`, and `verdict` (`GOOD EXIT` if `<= -3%`, `SOLD EARLY` if `>= +5%`, else `FLAT`). Rendered inside Portfolio → Real Trades on both Android and Mac Webview.
