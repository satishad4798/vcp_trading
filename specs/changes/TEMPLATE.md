# Change Spec: <Title>

- **Slug:** `<short-slug>`
- **Status:** Draft | In Review | Implemented | Merged
- **Baseline Spec Affected:** `specs/0X-*.md`

## 1. Problem & Goal
Describe what is broken or missing and why this change is needed.

## 2. Acceptance Criteria (Testable)
- **Given** ... **When** ... **Then** ...
- **Given** ... **When** ... **Then** ...

## 3. Edge Cases & Failure Modes
- List boundary inputs, network/API errors, empty/NaN states, and backwards compatibility.

## 4. Contract & Parity Impact
- [ ] `scripts/app_entry.py` / `paper.db` schema changes
- [ ] Android UI (`android/app/src/main/kotlin/...`)
- [ ] Mac Webview (`scripts/web_dashboard.html`)
- [ ] Chaquopy sync (`scripts/check_sync_parity.py --fix`)

## 5. Test Plan (Written Before Implementation)
- Python tests (`tests/`): ...
- Kotlin tests (`android/app/src/test/`): ...

## 6. Verification & Deploy Checklist
- [ ] `.venv/bin/python -m unittest discover -s tests -v`
- [ ] `.venv/bin/python scripts/check_sync_parity.py`
- [ ] `cd android && ./gradlew testDebugUnitTest assembleDebug`
- [ ] Deployed (`adb install` / `launchctl kickstart`) and merged into `specs/0*.md`
