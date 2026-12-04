"""Draw dossier charts for your real holdings (so the 'My Zerodha portfolio' cards show them)."""
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import holding_advisor as ha  # noqa: E402

rows, _ = ha.load_portfolio()
syms = [r["symbol"] for r in rows]
if syms:
    sys.exit(subprocess.call([sys.executable, str(Path(__file__).parent / "stock_dossier.py"), "--charts-only",
                              "--symbols", *syms]))
print("no holdings to chart")
