#!/bin/bash
# Install / remove the background agents:
#   com.vcp.papertrade - scheduler tick (login, every 30 min, 14:00 Mon-Fri; catches up missed days)
#   com.vcp.dashboard  - local dashboard server http://127.0.0.1:8765 (Run / AI review buttons)
# usage: scripts/install_schedule.sh [install|uninstall|status|run-now|open]
set -euo pipefail
cd "$(dirname "$0")/.."
DOMAIN="gui/$(id -u)"
AGENTS="com.vcp.papertrade com.vcp.dashboard"
case "${1:-install}" in
  install)
    mkdir -p logs "$HOME/Library/LaunchAgents"
    for L in $AGENTS; do
      cp "launchd/$L.plist" "$HOME/Library/LaunchAgents/$L.plist"
      launchctl bootout "$DOMAIN/$L" 2>/dev/null || true
      launchctl bootstrap "$DOMAIN" "$HOME/Library/LaunchAgents/$L.plist"
    done
    echo "installed: paper-trading scheduler + dashboard at http://127.0.0.1:8765";;
  uninstall)
    for L in $AGENTS; do launchctl bootout "$DOMAIN/$L" 2>/dev/null || true; rm -f "$HOME/Library/LaunchAgents/$L.plist"; done
    echo "removed";;
  status)
    for L in $AGENTS; do echo "[$L]"; launchctl print "$DOMAIN/$L" 2>/dev/null | grep -E "^\s+state =|last exit|runs =" | head -3 || echo "  not installed"; done
    .venv/bin/python scripts/scheduler.py --status
    echo "--- last ticks"; tail -5 logs/scheduler.log 2>/dev/null;;
  run-now)
    launchctl kickstart "$DOMAIN/com.vcp.papertrade" && echo "triggered; see logs/scheduler.log";;
  open)
    open "http://127.0.0.1:8765/";;
esac
