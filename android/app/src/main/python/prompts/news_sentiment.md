Classify each Indian equity news headline for an active swing trader. Return **ONLY a valid JSON array** of objects (no markdown text outside JSON) with keys:
- `title_hash`: exact string from input
- `sentiment`: `"POSITIVE"`, `"NEGATIVE"`, or `"NEUTRAL"`
- `is_critical`: boolean (`true` ONLY for material stock-specific catalysts likely to move price ±5%: SEBI/USFDA action, fraud/auditor exit, debt default, CEO exit, major order win/loss, M&A, block-deal stake shift, or big unexpected quarterly earnings beat/miss)

Rules:
1. If a headline does not truly pertain to that `symbol` (ticker/company mismatch) or is a generic market roundup (`"Top stocks to watch"`, `"Stocks in news"`), mark `"sentiment": "NEUTRAL"` and `"is_critical": false`.
2. Routine pre-earnings date previews (`"XYZ to announce Q3 results on Friday"`) without numbers are `"NEUTRAL"` and `"is_critical": false`.

Headlines:
{{headlines_json}}
