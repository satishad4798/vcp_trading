# VCP Trading — Spec-Driven Development (SDD)

`specs/` is the **living baseline specification** of `vcp_trading`, written as a clean, unified system design.

## Principles
1. **High-Level & Testable:** Document architecture, domain rules, data/API contracts, and `Given / When / Then` acceptance criteria — not minor UI tweaks or code-level minutiae.
2. **Modify in Place:** When a design or rule changes, update the existing `specs/0*.md` directly. Never append "enhancement" logs or preserve obsolete behavior (Git tracks history).
3. **Spec Before Code:** Every new feature or behavior change starts with a spec update and failing tests before implementation.

## Directory Layout
- `specs/01-architecture-and-sync.md` — System topology, data ownership, `get_status()` contract, and Android ↔ Mac parity.
- `specs/02-trading-and-gtt-rules.md` — VCP setup rules, paper engine, real-trade lifecycle, and Kite GTT stop-loss rules.
- `specs/03-portfolio-and-shadow-tracker.md` — Shadow Tracker (₹1,00,000 sizing), Real Trades P&L, Strategy Analytics, and `en-IN` formatting.
- `specs/04-notifications-and-schedules.md` — Daily 12:00 IST scan, hourly monitor, news deduplication, and Notification Read View.
- `specs/05-autonomous-agent.md` — Isolated Autonomous Swing Trading Agent (configurable Settings capital/per-stock cap, 5% firm SL, ATR/news/earnings gates, Pending Lessons approval queue, 1:1 Agent & Orders UI).
- `specs/06-price-alerts.md` — Kite-style Price Alerts across all stock cards, hourly fresh-cross checks, Orders → Alerts tab, and Alert History navigation.
- `specs/decisions/` — Architecture Decision Records (`ADR-NNN-*.md`) explaining *why* key choices were made.
- `specs/changes/` — Optional staging area (`TEMPLATE.md`) for multi-step changes in progress; delete once merged into `specs/0*.md`.

## Workflow (Every Change)
1. **Spec First:** Update the affected `specs/0*.md` (or draft `specs/changes/<slug>.md` for large work) with acceptance criteria and parity impact.
2. **Test First (Red):** Add failing `unittest` cases in `tests/` and/or JUnit tests in `android/app/src/test/` matching the acceptance criteria.
3. **Implement (Green):** Keep shared business logic in `scripts/app_entry.py`, update Android + Mac Webview together, and sync Python (`scripts/check_sync_parity.py --fix`).
4. **Verify & Deploy Gate:**
   - `.venv/bin/python -m unittest discover -s tests -p "test_specs*.py" -v`
   - `.venv/bin/python tests/test_paper_engine.py`
   - `.venv/bin/python scripts/check_sync_parity.py`
   - `cd android && ./gradlew testDebugUnitTest assembleDebug`
   - Deploy (`adb install -r ...` / `launchctl kickstart ...`) and fold any `specs/changes/<slug>.md` into `specs/0*.md`.
