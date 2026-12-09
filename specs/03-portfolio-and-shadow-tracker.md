# 03 — Portfolio, Shadow Tracker & Formatting

## 1. Shadow Tracker

- **Standardized Sizing:** Evaluates every VCP signal with a uniform **₹1,00,000** allocation (`qty`, `invested`, `current_val`, `pnl_amount`, `current_pnl_pct`, `current_r`).
- **Noise Pullback Detection:** Flags shallow pullbacks within normal volatility (`is_noise_pullback`) to distinguish healthy consolidation from breakdowns.
- **Lifecycle Events:** Chronological numbered event trace (`ENTRY`, `STOP_MOVE`, `PARTIAL_SELL`, `EXIT`) rendered identically across Android and Mac Webview.

## 2. Real Portfolio & Strategy Analytics

- Aggregates open real positions, invested capital, unrealized P&L, and closed/partial realized P&L, win rate, and average R-multiple.
- Active risk/trail alerts on Portfolio require explicit user confirmation before dismissal.

## 3. Number Formatting

- All currency and quantity displays use **`en-IN`** grouping (e.g., `1,00,000.00`, `12,34,567.50`).
- Non-finite values (`NaN`, `Infinity`) safely format as `0.00`.

### Acceptance Criteria
- **Given** `123456.7` with `2` decimals, **When** formatted in `en-IN`, **Then** it renders as `"1,23,456.70"`.
- **Given** `NaN` or `Infinity`, **When** formatted, **Then** it renders as `"0.00"`.
- **Given** a closed real trade (`entry = 100`, `initial_stop = 90`, `qty = 10`, `exit = 120`), **When** closed, **Then** `realized_pnl = 200.0` and `r_multiple = 2.0`.
