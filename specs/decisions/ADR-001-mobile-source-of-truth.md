# ADR-001: Mobile as Single Source of Truth, Mac as Read-Only Mirror

- **Status:** Accepted
- **Context:** Running daily scans independently on both Mac (`launchd`) and Android caused DB divergence, duplicate alerts, and conflicting trade histories.
- **Decision:** Android owns all `paper.db` writes (12:00 IST scans, AI reviews, Real Trades). Android pushes a consistent SQLite snapshot to Google Drive (`VCP_Sync/paper.db`), and Mac (`scripts/dashboard_server.py`) pulls newer snapshots as a strictly read-only mirror using the same `scripts/app_entry.py` engine.
- **Consequences:** All business logic must live in `scripts/app_entry.py` (synced to `android/app/src/main/python/` via `check_sync_parity.py --fix`), never duplicated in Kotlin or JS.
