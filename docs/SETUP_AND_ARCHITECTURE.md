# Technical Setup & Architecture Guide

This guide is for developers or users who want to build from source, run the Mac mirror server, or configure Google Drive sync.

For a high-level overview and APK download, see the main [README](../README.md).

---

## Architecture

```text
┌──────────────────────────────────────────────────────────┐
│ Android App (Single Source of Truth)                     │
│  • 12:00 IST Daily VCP Scan + Hourly Real Monitor        │
│  • Local SQLite (paper.db) + Push Notifications          │
│  • Pushes consistent DB backup via Google Apps Script    │
└───────────────────────────┬──────────────────────────────┘
                            │ HTTPS POST (SYNC_SECRET)
                            ▼
┌──────────────────────────────────────────────────────────┐
│ Google Drive (My Drive/VCP_Sync/paper.db + sync_meta)    │
└───────────────────────────┬──────────────────────────────┘
                            │ Google Drive for Desktop
                            ▼
┌──────────────────────────────────────────────────────────┐
│ Mac Local Dashboard (http://127.0.0.1:8765, Read-Only)   │
│  • Auto-pulls newer snapshots every 60s                  │
│  • Renders 1:1 mirror over shared Python engine          │
└──────────────────────────────────────────────────────────┘
```

---

## 1. Build Android App from Source

Requires Android Studio or JDK 17 + Android SDK (`Chaquopy` embeds Python 3.11 + `numpy`, `pandas`, `matplotlib`):

```bash
cd android
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## 2. Google Drive Sync Setup (Optional, for Mac Mirror)

1. Go to [Google Apps Script](https://script.google.com/) under the same Google account used by Google Drive for Desktop on your Mac, and create a new project.
2. Paste [scripts/drive_sync_apps_script.gs](../scripts/drive_sync_apps_script.gs) and replace `SYNC_SECRET = "CHANGE_ME_TO_YOUR_SECRET"` with your own secret.
3. Deploy as **Web app** (`Execute as: Me`, `Who has access: Anyone`) and paste the `/exec` URL + secret into the Android app's **Settings**.
4. *(macOS Tip)* In **Finder → Google Drive → My Drive**, right-click **`VCP_Sync`** → **Offline access → Available offline** so new snapshots download immediately rather than staying as cloud-only placeholders.

---

## 3. Mac Read-Only Web Dashboard

1. Create a Python 3.11+ virtual environment and install dependencies:
   ```bash
   python3 -m venv .venv
   .venv/bin/pip install -r requirements.txt
   ```
2. Start the local dashboard server:
   ```bash
   .venv/bin/python scripts/dashboard_server.py
   ```
3. Open **http://127.0.0.1:8765/** in your browser. Use **↻ Sync Drive** anytime to pull the latest snapshot from Google Drive.

---

## 4. Parity & Tests (For Contributors)

Both Android and Mac share the exact same Python analytics engine (`scripts/*.py` ↔ `android/app/src/main/python/*.py`). Whenever modifying shared Python files, run:

```bash
.venv/bin/python scripts/check_sync_parity.py --fix
.venv/bin/python scripts/check_sync_parity.py
.venv/bin/python tests/test_paper_engine.py
```

---

## Project Structure

- `scripts/` — Core VCP scanner, paper/real portfolio engine (`app_entry.py`), live quote fetcher (`yahoo_fetch.py`), hourly monitor (`real_monitor.py`), Mac dashboard (`dashboard_server.py`, `web_dashboard.html`), and parity checker (`check_sync_parity.py`).
- `android/` — Jetpack Compose Android app + Chaquopy Python bridge + WorkManager/Alarm schedulers.
- `config/` — Strategy parameters (`paper.json`) and NSE holiday calendar (`nse_holidays_2026.json`).
- `tests/` — Paper trading engine unit tests (`test_paper_engine.py`).
- `docs/images/` — Reference UI screenshots.
