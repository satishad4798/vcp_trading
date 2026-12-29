---
trigger: always_on
---

# VCP Trading — Engineering & Anti-Regression Guardrails

These rules apply to **every** feature, bugfix, and refactor in this repository. They exist to prevent iterative "quick fixes" from silently breaking UI modals, Kotlin↔Python bridges, SQLite schemas, or Android↔Mac parity.

## 0. Spec-Driven Development (Mandatory)
- **Source of truth**: `specs/` (`specs/01-*.md` to `specs/06-*.md`, `specs/decisions/`) and `AGENTS.md`.
- **Mandatory workflow before editing code**: **Spec first (`specs/0*.md`) → Failing Test (`Red`, `tests/test_specs_*.py` / JUnit) → Implement (`Green`, with Android↔Mac parity) → Verify & Deploy Gate → Keep Living Spec clean**.
- **High-level in-place specs**: Document domain rules, data/API contracts, and `Given / When / Then` criteria in the affected `specs/0*.md` directly (never patch logs or minor UI tweaks).
- **AI prompts contract**: Whenever thresholds, rules, risk gates, news filters, or JSON schemas change, update affected `prompts/*.md` in the same task.

## 1. No Blind Quick-Patches (Read Scope Before Editing)
- **Explain changes in plain English first**: Before editing any file, when listing the files to touch, always describe **what** behavior/function is being added or changed in plain English (without relying on raw internal file/code jargon alone).
- **Always read the enclosing block**: Before editing any function, SQL query, or Compose `@Composable`, read its full enclosing scope (`StartLine..EndLine`) and verify brace/indentation balance.
- **Never mask a missing brace at EOF**: If a brace mismatch appears after an edit, locate the exact unclosed block—never add a compensatory `}` at the bottom of a file.
- **Never delete or rename a Python entrypoint blindly**: Before changing any function signature in `scripts/app_entry.py`, `scripts/paper_db.py`, or `scripts/autonomous_agent/`, grep all Kotlin `callAttr(...)` callers, `scripts/dashboard_server.py`, and `tests/`.

## 2. Compose Modal & UI Scoping
- **Top-level modals stay at depth 1**: All screen-level dialogs/sheets (`confirmingDismissAlert?.let`, `editingNoteFor?.let`, `alertingStock?.let`, `viewingChartFor?.let`, `showReportsDialog`, `showAddRealDialog`, `editingRealTrade?.let`, `partialSellingTrade?.let`, `closingTrade?.let`, `selectedHolding?.let`, `selectedShadowItem?.let`, `showCreateAlert`, `editingAlert?.let`, `showSingleStockDialog`, `viewingDeepAiFor?.let`) MUST sit at top-level composable scope (`depth = 1`), **never** nested inside a `Column`, `LazyColumn`, or another `selected*?.let` block.
- **Keep click targets isolated**: On cards with an outer `.clickable { ... }`, child action rows (notes, favorites, alerts, dismiss `✕`) must either sit outside the outer clickable area or explicitly consume clicks so taps don't silently fail or open the wrong modal.

## 3. SQLite & API Contract Discipline
- **Verify exact column names in `scripts/paper_db.py` before writing SQL**: Never guess column names (e.g. `trades` uses `avg_exit_price`, not `exit_price`; `setup_snapshot`, `r_multiple`, etc.).
- **Shared DB connection pattern**: Functions in `scripts/app_entry.py` must resolve the DB via `root = setup_env(data_dir); conn = db.connect(root / "data" / "paper" / "paper.db")`—never invent helper names like `get_conn`.
- **Resilient Mac HTTP handlers**: Every route in `scripts/dashboard_server.py` must be wrapped so unexpected exceptions return structured JSON `500` rather than dropping connections (`ERR_EMPTY_RESPONSE`).

## 4. 1:1 Android ↔ Mac Webview ↔ Specs Sync
- **Single source of truth for Python**: Edit `scripts/` and `prompts/`, then run `.venv/bin/python scripts/check_sync_parity.py --fix` to mirror into `android/app/src/main/python/`. Never edit `android/app/src/main/python/` directly without syncing `scripts/`.
- **Webview parity**: Every tab, card field, modal, or API endpoint added/changed on Android must be matched in `scripts/web_dashboard.html` and `scripts/dashboard_server.py` in the same task.
- **Keep `specs/0*.md` living**: Update the affected `specs/01-*.md`..`specs/06-*.md` files in place whenever architecture, thresholds, schedules, or contracts change.

## 5. Mandatory Verification Gates Before Claiming Done
Run and observe **0 failures** on all of the following after your final edit:
1. `.venv/bin/python scripts/check_sync_parity.py` *(checks Python sync, `get_status()` JSON contract, Mac mirror mode, Python AST syntax, Kotlin→Python `callAttr` bridge, Compose dialog brace scopes, and `web_dashboard.html` JS syntax via `node --check`)*
2. `.venv/bin/python -m unittest discover -s tests -p "test_*.py" -v` *(or all relevant suites: `test_price_alerts`, `test_reward_forensics`, `test_autonomous_agent`, `test_specs_core`)*
3. `.venv/bin/python tests/test_paper_engine.py`
4. `cd android && ./gradlew testDebugUnitTest assembleDebug` *(or `assembleRelease` when deploying)*
5. **Live verification for UI/API fixes**: Compilation is not enough—verify tapped modals/flows on the connected Android device (`adb` UI dump / screenshot) and/or `http://127.0.0.1:8765` endpoints before reporting fixed.

## 6. Dry-Run Against Latest Google Drive Database (Before Tuning Rules)
- Whenever referencing the **Drive DB** (`/Users/satish.dappure/Library/CloudStorage/GoogleDrive-adsatish47@gmail.com/My Drive/VCP_Sync/paper.db`) — for analyzing trading thresholds, filter/ranking behavior, agent rules, or bugs that depend on real scan/trade data — **always refresh/hydrate the file first** to pull the latest cloud data before reading or copying it.
- Google Drive's File Provider path may show stale cloud-only placeholders (and `brctl download` rejects non-CloudDocs paths). **Always check `sync_meta.json` / mtime and read bytes into `/tmp`** (e.g. `Path(...).read_bytes()` into `/tmp/vcp_dryrun_paper.db`) to force hydration of the latest cloud snapshot before opening with SQLite, and never lock or modify the live Drive file.
