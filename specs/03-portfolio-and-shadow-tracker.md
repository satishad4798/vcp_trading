# 03 — Portfolio, Shadow Tracker & Formatting

## 1. Shadow Tracker

- **Standardized Sizing:** Evaluates every VCP signal with a uniform **₹1,00,000** allocation (`qty`, `invested`, `current_val`, `pnl_amount`, `current_pnl_pct`, `current_r`).
- **Noise Pullback Detection:** Flags shallow pullbacks within normal volatility (`is_noise_pullback`) to distinguish healthy consolidation from breakdowns.
- **Lifecycle Events:** Chronological numbered event trace (`ENTRY`, `STOP_MOVE`, `PARTIAL_SELL`, `EXIT`) rendered identically across Android and Mac Webview.

## 2. Real Portfolio & Strategy Analytics

- Aggregates open real positions, invested capital, current value, **Day's P&L** (`day_pnl`, `day_pnl_pct`), **Total P&L**, and closed/partial realized P&L, win rate, and average R-multiple.
- **Privacy Mode:** Persistent toggle in Portfolio (`portfolio_privacy_mode`) masks total portfolio ₹ amounts (`Real Invested`, `Current Value`, `Day's P&L ₹`, `Total P&L ₹`) and per-stock invested / ₹ P&L (`₹•••••`), while keeping all `%` returns (including Day `%` and Total `%`) and `R` multiples visible.
- Active risk/trail alerts on Portfolio require explicit user confirmation before dismissal.
- **Breaking News on Holdings:** Displays recent today-only news for held real stocks with a **Positive / Negative / News** sentiment tag (`POS` / `NEG` / `NEWS`) and a clickable headline link to the source article (1:1 parity across Android and Mac Webview).

## 3. Number Formatting

- All currency and quantity displays use **`en-IN`** grouping (e.g., `1,00,000.00`, `12,34,567.50`).
- Non-finite values (`NaN`, `Infinity`) safely format as `0.00`.

### Acceptance Criteria
- **Given** `123456.7` with `2` decimals, **When** formatted in `en-IN`, **Then** it renders as `"1,23,456.70"`.
- **Given** `NaN` or `Infinity`, **When** formatted, **Then** it renders as `"0.00"`.
- **Given** `privacyMode = true`, **When** `fmtCurrencyOrMasked(125000.0, 2, "+", true)` is called, **Then** it returns `"₹•••••"`, while `%` metrics remain unmasked.
- **Given** an open real holding (`qty = 10`, `prev_close = 100.0`, `ltp = 105.0`), **When** `get_status()` runs, **Then** `real_holdings[0]` and `real_portfolio` report `day_pnl = 50.0` and `day_pnl_pct = 5.0`.
- **Given** a closed real trade (`entry = 100`, `initial_stop = 90`, `qty = 10`, `exit = 120`), **When** closed, **Then** `realized_pnl = 200.0` and `r_multiple = 2.0`.
- **Given** a `real_news` item in `get_status()`, **When** classified, **Then** it includes `sentiment` (`"POSITIVE"`, `"NEGATIVE"`, or `"NEUTRAL"`), `source`, and `link`.
