Classify each Indian stock news headline for an equity swing trader. Return ONLY a JSON array of objects with keys:
- `title_hash` (exact string)
- `sentiment` (`POSITIVE`, `NEGATIVE`, or `NEUTRAL`)
- `is_critical` (boolean: `true` ONLY for ±5% price-moving catalysts like SEBI action/fraud, USFDA warning/approval, debt default, CEO/auditor exit, major order win/cancellation, M&A, or big earnings shock)

Headlines:
{{headlines_json}}
