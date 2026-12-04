"""Store AI review grades (from the stock-review skill) in data/paper/paper.db -> table ai_reviews.

    python scripts/record_review.py reports/ai_review/2026-11-23.json

JSON: a list of {symbol, grade, verdict, entry, stop, target, size_mult, conviction, scores:{...},
                 thesis, risks, invalidation}; review_date defaults to the file name or today.
"""
import json
import sys
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import paper_db as db  # noqa: E402

GRADES = {"A+", "A", "B", "C", "PASS"}
VERDICTS = {"BUY_NOW", "BUY_STOP", "WAIT", "HOLD", "TRIM", "SELL", "PASS"}


def main():
    path = Path(sys.argv[1])
    items = json.loads(path.read_text())
    review_date = path.stem if path.stem[:4].isdigit() else str(date.today())
    conn = db.connect(sys.argv[2] if len(sys.argv) > 2 else db.DEFAULT_DB)
    for r in items:
        if r["grade"] not in GRADES or r["verdict"] not in VERDICTS:
            sys.exit(f"bad grade/verdict for {r.get('symbol')}: {r.get('grade')} / {r.get('verdict')}")
        conn.execute(
            "INSERT OR REPLACE INTO ai_reviews(review_date,symbol,grade,verdict,entry,stop,target,size_mult,conviction,"
            "scores_json,thesis,risks,invalidation) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (r.get("review_date", review_date), r["symbol"], r["grade"], r["verdict"], r.get("entry"), r.get("stop"),
             r.get("target"), r.get("size_mult"), r.get("conviction"), json.dumps(r.get("scores", {})),
             r.get("thesis"), r.get("risks"), r.get("invalidation")))
    conn.commit()
    print(f"recorded {len(items)} reviews for {review_date}")


if __name__ == "__main__":
    main()
