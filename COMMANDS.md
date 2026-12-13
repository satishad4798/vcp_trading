# VCP Trading — Quick Commands

## 1. Push APK to Mobile

Check connected device:

```bash
adb devices -l
```

Build release APK, install on device, and launch:

```bash
JAVA_HOME="/opt/homebrew/Cellar/openjdk@17/17.0.21.1/libexec/openjdk.jdk/Contents/Home" bash -c 'cd android && ./gradlew testDebugUnitTest assembleRelease'
adb install -r android/app/build/outputs/apk/release/app-release.apk
adb shell monkey -p com.vcp.trading -c android.intent.category.LAUNCHER 1
```

## 2. Git Commit & Release (`v1.0.5`)

Stage, scan for secrets, commit, push `main`, and force-update `v1.0.5`:

```bash
git add -A
git diff --cached | grep -iE "api_key|secret|password|token|private_key" || echo "NO_SECRETS_FOUND"
git commit -m "chore: update release"
git push origin main
git tag -f v1.0.5
git push origin v1.0.5 --force
```

## 3. Tests & Sync Parity

```bash
.venv/bin/python scripts/check_sync_parity.py --fix && .venv/bin/python scripts/check_sync_parity.py
.venv/bin/python -m unittest discover -s tests -p "test_specs*.py" -v
.venv/bin/python tests/test_paper_engine.py
```

## 4. Mac Webview Dashboard

Restart local dashboard (`http://127.0.0.1:8765`):

```bash
launchctl kickstart -k gui/$(id -u)/com.vcp.dashboard
```

## 5. capture mobile screenshot

adb exec-out screencap -p > screen.png
