---
name: spec-driven-development
description: >-
  Enforces industry Spec-Driven Development (Spec -> Test -> Code -> Verify & Deploy)
  for all feature additions, behavior changes, and bugfixes in vcp_trading.
---

# Spec-Driven Development Workflow (`specs/`)

Before writing or modifying feature/business-logic code in `scripts/`, `android/`, or `config/`:

1. **Read the living spec** in `specs/0*.md` and `specs/decisions/`.
2. **Update the Spec first (High-Level, In-Place):**
   - Modify the affected `specs/0*.md` directly (or stage in `specs/changes/<slug>.md` for large work, then fold in and delete).
   - Capture architecture, domain rules, contracts, and **Given / When / Then** acceptance criteria — never minor UI tweaks, code variable names, or "enhancement/patch" logs. Always keep `specs/` reading like a clean day-1 specification.
3. **Write failing tests first (Red):**
   - Python: add `unittest` cases in `tests/test_specs_*.py`.
   - Android Kotlin: add JUnit tests in `android/app/src/test/kotlin/com/vcp/trading/`.
4. **Implement (Green) with parity:**
   - Keep shared calculations in `scripts/app_entry.py` (never duplicate in Kotlin or JS).
   - Sync Python into Chaquopy: `.venv/bin/python scripts/check_sync_parity.py --fix`.
5. **Verify & Deploy Gate:**
   - `.venv/bin/python -m unittest discover -s tests -p "test_specs*.py" -v`
   - `.venv/bin/python tests/test_paper_engine.py`
   - `.venv/bin/python scripts/check_sync_parity.py`
   - `cd android && ./gradlew testDebugUnitTest assembleDebug`
   - Deploy (`adb install -r ...` / `launchctl kickstart ...`).
