#!/bin/bash
# Daily 14:00 IST paper-trading job (launchd: launchd/com.vcp.papertrade.plist).
# fetch Chartink sam47 -> paper_trader (exits, orders, entries, signals) -> report/dashboard -> notification
set -uo pipefail
cd "$(dirname "$0")/.."
D=$(date +%F)
mkdir -p logs data/screener reports
LOG="logs/$D.log"
PY=.venv/bin/python

notify() {  # title, message
  local msg
  msg=$(printf '%s' "$2" | tr -d '"\\' | cut -c1-230)
  /usr/bin/osascript -e "display notification \"$msg\" with title \"$1\" sound name \"Glass\"" >/dev/null 2>&1 || true
}

# weekend / NSE holiday: do nothing (paper_trader double-checks, plus "no bar for today" guard)
if [ "$(date +%u)" -gt 5 ] || grep -q "\"$D\"" config/nse_holidays_2026.json; then
  echo "$(date '+%F %T') skip: weekend/holiday" >> "$LOG"; exit 0
fi

{
  echo "=== run $(date '+%F %T') ==="
  if $PY scripts/chartink_fetch.py sam47 | tail -1; then
    cp data/screener_sam47.csv "data/screener/sam47_$D.csv"
  else
    echo "WARN: Chartink fetch failed - using previous screener list"
  fi
} >> "$LOG" 2>&1

OUT=$($PY scripts/paper_trader.py "$@" 2>>"$LOG"); RC=$?
echo "$OUT" >> "$LOG"
$PY scripts/stock_dossier.py --charts-only --top 25 >> "$LOG" 2>&1   # chart thumbnails for the plan cards
$PY scripts/broker_sync.py >> "$LOG" 2>&1 || echo "WARN: Zerodha sync skipped (bridge unreachable / Kite not logged in)" >> "$LOG"
$PY scripts/holding_charts.py >> "$LOG" 2>&1 || true
$PY scripts/paper_report.py >> "$LOG" 2>&1

if [ $RC -ne 0 ]; then
  notify "VCP paper trade: FAILED" "$(tail -1 "$LOG") - see logs/$D.log"
  exit $RC
fi
MSG=$(printf '%s\n' "$OUT" | tail -1)
notify "VCP paper trade $D" "$MSG"
echo "=== done $(date '+%T') ===" >> "$LOG"
