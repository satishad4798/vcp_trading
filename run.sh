#!/usr/bin/env bash
# Pull Chartink sam47 screener, then run VCP analysis. Extra args go to vcp_analyzer.py
set -euo pipefail
cd "$(dirname "$0")"
[ -d .venv ] || { python3 -m venv .venv && .venv/bin/pip install -q -r requirements.txt; }
.venv/bin/python scripts/chartink_fetch.py sam47 | tail -1
.venv/bin/python scripts/vcp_analyzer.py "$@"
