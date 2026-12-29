# VCP Trading (NSE): Agent Instructions

Swing-trading decision support for **Indian stocks**, built on Mark Minervini's **VCP / SEPA** method.
Goal: BUY / WAIT / HOLD / SELL calls with entry, stop, size and exit plan. Also runs a **₹5L paper-trading account**
to measure and tune the setup. Not investment advice. Real money is never traded by this repo.

## Spec-Driven Development (Mandatory)
- **Source of truth:** `specs/` (`specs/01-*.md` to `specs/06-*.md` and `specs/decisions/`).
- **Engineering guardrails:** Always follow `.agents/rules/vcp-engineering-guardrails.md` (`trigger: always_on` — Compose modal scoping, SQL/bridge verification, no blind quick-patches, mandatory parity + live verification).
- **Pre-edit explanation (Plain English):** Before editing any file, when listing the files to touch, always explain what behavior/function is being added or changed in plain English (without relying on raw file/code jargon alone).
- **Workflow for every change:** **Spec first → Failing Test (Red) → Implement (Green) → Verify & Deploy → Update Living Spec**.
- **High-level only:** Capture architecture, domain rules, data/API contracts, and `Given / When / Then` acceptance criteria — never minor UI tweaks or internal variable names.
- **Modify in place:** When a design changes, update the existing `specs/0*.md` directly so it always reads like a clean day-1 specification. Never keep obsolete behavior or append "enhancement/patch" logs (Git tracks history); delete temporary `specs/changes/*` files once merged.
- **Verification gates:**
  - `.venv/bin/python -m unittest discover -s tests -p "test_specs*.py" -v`
  - `.venv/bin/python tests/test_paper_engine.py`
  - `.venv/bin/python scripts/check_sync_parity.py`
  - `cd android && ./gradlew testDebugUnitTest assembleDebug` (or `assembleRelease` when deploying)

## Pipeline
1. **Universe**: Chartink screener **sam47** (https://chartink.com/screener/sam47). `scripts/chartink_fetch.py` reads
   `atlas_query` from the page's `:scan-json` and POSTs it to `/screener/process` with the CSRF token. Output: `data/screener_sam47.csv`.
   Daily snapshots go in `data/screener/sam47_<date>.csv`.
2. **Mechanical analysis**: `scripts/vcp_analyzer.py` (yfinance `SYM.NS`) applies the trend template, VCP detection,
   pivot, stop and sizing. `analyze_universe()` is the reusable entry point and `PARAMS` are overridable.
3. **Paper account**: `scripts/paper_trader.py` (engine) with state in `data/paper/paper.db` (SQLite). Settings live in `config/paper.json`.
4. **Scheduling**: launchd `com.vcp.papertrade` runs `scripts/scheduler.py` at login, every 30 min and at 14:00.
   It catches up missed days, then runs today after 14:00 IST via `scripts/daily_run.sh`.
5. **Reporting**:
   - `scripts/paper_report.py` writes `reports/<date>.md` (copied to `latest.md`, rendered to `.html`) and
     `reports/dashboard.html` (trade-plan card and links to every report)
   - `scripts/trade_plan.py` produces "Today's trade plan": per-stock action, order, plain-English why, cautions, exit
     plan, and the AI grade if reviewed. This is the page the user acts on.
   - `scripts/paper_analyze.py` covers optimisation and shadow outcomes
6. **Dashboard server**: `scripts/dashboard_server.py` (launchd `com.vcp.dashboard`, http://127.0.0.1:8765).
   - It serves `reports/`.
   - `POST /api/run-today` runs a preview on a copy of the DB before 14:00 (output in `reports/preview/`), or a refresh afterwards.
   - `POST /api/ai-review` runs the Claude CLI headless with the stock-review skill.
   - POSTs need the header `X-VCP: 1`.
7. **Real portfolio (read-only)**:
   - `scripts/broker_sync.py` signs in to the user's trading-bridge server (`../trading`, Zerodha Kite, deployed behind
     Caddy) using `../trading/.env`, then calls `GET /api/portfolio?mode=live`. Output: `data/broker/portfolio_latest.json`.
   - `scripts/holding_advisor.py` gives SELL / TRIM / HOLD with reasons. The dashboard shows it in the "My Zerodha portfolio"
     section, with the `/api/sync-broker` button.
   - **Never add order placement.** The bridge runs `TRADING_MODE=live`. Never print `.env` values.
8. **AI expert layer**: the `stock-review` skill. `scripts/stock_dossier.py` builds charts and facts, Claude grades
   the stocks, and `scripts/record_review.py` stores the grades.

## Skills (load the one that matches the task)
- `.claude/skills/vcp-trading/`: strategy rules, script usage, paper-account mechanics, how to optimise.
- `.claude/skills/stock-review/`: expert review of the shortlist and holdings (reads charts, book rules, grades, top picks).

## Android App (Standalone, 11:00 IST)
- Folder `android/`: Standalone Kotlin app running the Python engine on-device via **Chaquopy 17**.
- `scripts/app_entry.py`: The unified programmatic Python bridge (`run_daily`, `get_status`, `export_ai_prompt`, `record_ai_review`).
- `scripts/yahoo_fetch.py`: Direct parallel Yahoo chart fetcher using mobile app headers; avoids `curl_cffi` / crumb timeouts.
- Background execution: `AlarmManager.setAlarmClock()` triggers `TradingService` (ForegroundService type `dataSync`) at 11:00 IST (default first VCP scan + Agent run); `CatchupWorker` (WorkManager) provides a network/Doze safety net and sends failure notifications if missed/failed.
- AI Review: Integrates free Google AI Studio Gemini API (`GeminiReviewService`) and clipboard/share sheet intent fallback for Claude app.
- Sideload APK: `android/app/build/outputs/apk/debug/app-debug.apk`.

## DB tables (`data/paper/paper.db`)
- `runs`: one row per day; status OK or NO_MARKET; mode live / catchup / replay.
- `signals`: every analysed stock every day, plus forward "shadow" outcomes.
- `orders`: buy-stops.
- `trades`: positions, with a setup snapshot.
- `trade_events`: the full buy/sell trace.
- `equity`: daily snapshot.
- `ai_reviews`: AI grades.

## Conventions and gotchas
- **A setup is symbol + pivot.** The screener repeats names daily. `paper_db.symbol_status()` gives
  NEW / REPEAT / PENDING ORDER / ACTIVE TRADE / ALREADY TRADED. Never present a held or already-traded setup as a new buy.
- Python lives in `.venv` (`.venv/bin/python`). Run scripts from the repo root.
- The Mac timezone is IST. `paper_trader` uses `Asia/Kolkata` explicitly.
- `config/nse_holidays_2026.json` was written from memory and needs checking against NSE. A day with no Yahoo bar is
  recorded as NO_MARKET anyway.
- **Never edit `data/paper/paper.db` by hand** to "fix" trades. Use `paper_trader.py --force` (restores the pre-run
  backup) or `--asof` for missed days.
- Strategy changes: change one parameter in `config/paper.json` and bump `strategy_version`. Judge it after 30 or more closed trades.
- `--replay-from` without screener snapshots uses today's list, which gives look-ahead bias. Use it to test mechanics only.
- Tests: `.venv/bin/python tests/test_paper_engine.py`.

## Token hygiene
- Don't read `data/*.csv`, `reports/dossier/*/dossier.json`, `reports/dashboard.html` or logs whole. Query with `sqlite3`,
  `head` or `grep`, or read only the section you need.
- `scripts/paper_trader.py` is about 600 lines. Grep for the function before reading.

## 1:1 Android & Mac Webview Parity (Mandatory)
- Every UI feature, button, tab, modal, or data field added or changed in **Android** (`android/app/src/main/kotlin/com/vcp/trading/`) MUST also be implemented in **Mac Webview** (`scripts/web_dashboard.html` + `scripts/dashboard_server.py`), and vice versa, in the same task.
- Always run `.venv/bin/python scripts/check_sync_parity.py --fix && .venv/bin/python scripts/check_sync_parity.py` after any Python/Webview change.

## AI Prompts & Decision Contracts (Heart of the App — Mandatory)
- Templates in `prompts/` (`agent/decide.md`, `agent/reflect.md`, `plan_review.md`, `holdings_review.md`, `deep_stock_report.md`, `news_sentiment.md`) are the **heart of this application's trading intelligence**. Treat prompt quality, accuracy, and schema alignment as critical first-class code during every feature change or bugfix.
- Whenever thresholds, sizing rules, attribution tags, risk gates, news filters, or JSON response fields change in Python/Kotlin, update all affected `prompts/*.md` files in the same task—never leave stale rules, contradictory numeric thresholds, or broken JSON field types in prompts.
- Every prompt MUST enforce anti-hallucination grounding (never invent unverified EPS/sales/news dates), strict JSON output types matching `app_entry.py` / `autonomous_agent/` parsers, and pass `test_markdown_prompts_load_and_render_without_unresolved_placeholders` + `check_sync_parity.py`.

## Dry-Run Against Live Google Drive DB
- Whenever referencing the **Drive DB** (`/Users/satish.dappure/Library/CloudStorage/GoogleDrive-adsatish47@gmail.com/My Drive/VCP_Sync/paper.db`), **always refresh/hydrate that file first** to pull the latest cloud data before inspecting, debugging, or dry-running trading rules/filters.
- Check `sync_meta.json`/timestamp and copy bytes via Python (`Path(src).read_bytes()` -> `/tmp/vcp_dryrun_paper.db`) to force macOS Google Drive hydration and avoid locking/modifying the synced file. (`brctl download` returns `BRCloudDocsErrorDomain Code=6` on Google Drive paths.)
