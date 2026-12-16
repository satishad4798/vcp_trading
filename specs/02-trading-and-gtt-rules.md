# 02 — Trading, Stop-Loss & Kite GTT Rules

## 1. VCP Strategy & Paper Engine (`config/paper.json`)

- **Capital & Risk:** Paper capital ₹5,00,000, `1.0%` risk per trade, `25%` max position size, `0.1%` slippage, and transaction costs (`0.12%` buy, `0.12%` + ₹16 flat sell).
- **Market State Sizing:** `1.0x` in `STRONG` / `RECOVERING`, `0.5x` in `WEAK` / `UNKNOWN`.
- **VCP Setup Rules:** Minimum 2 contractions (`MAX_FIRST_CONTRACTION: 0.35`, `MAX_LAST_CONTRACTION: 0.12`), 20–260 day base, max `8%` stop, `5%` buy zone, `1.4x` breakout volume multiplier.
- **Setup Identity:** A setup is uniquely identified by `(symbol, pivot)` to prevent duplicate entries or re-entries on the same pivot during cooldown.
- **Paper Exits:** Move stop to breakeven at `+10%`; trim `1/3` at `+20%` unless the 8-week hold rule (`>= +25%` within 15 days -> hold 40 days) triggers; exit failed breakouts (`>3%` below pivot within 5 days); trail remaining shares with the 21-EMA.

## 2. Real Trades Lifecycle (`account = 'REAL'`)

- Configurable real capital (default ₹10,00,000).
- Supports full trade lifecycle: entry (`OPEN`), trailing stop/target updates (`MANUAL_TRAIL`), partial profit booking (reduces open quantity and accumulates realized P&L), and full close (`CLOSED` with `avg_exit_price`, realized P&L, and R-multiple).
- **Kite Sold Sync:** When `sync_kite_holdings()` detects an `OPEN` `REAL` holding is no longer present in a non-empty Kite holdings snapshot (`qty == 0`), it closes the trade with `exit_reason='KITE_SOLD'`, `avg_exit_price` (`last_ltp` / `max_price` / `entry_price`), `realized_pnl`, and `r_multiple`.

## 3. Kite Connect Orders & Stop-Loss GTT

- **Tick Size:** All NSE order and GTT prices are snapped to `0.10` tick increments.
- **Single-Leg Stop-Loss GTT:** Orders from the app place single-leg (`single`) SELL GTTs for downside protection (no upper OCO target leg, preserving manual trailing flexibility).
- **Trigger & Limit Price:** Stop-loss GTTs specify a **GTT Trigger** and a **GTT Limit Price** (defaulting to `-0.5%` below Trigger, snapped to `0.10` tick).
- **Portfolio Stop-Loss Source:** The **GTT Limit Price** is stored and displayed as the active stop-loss (`current_stop`) on Portfolio cards and synced from active Kite SELL GTTs.
- **One Stop GTT Per Stock:** Before writing, the app refetches Kite GTTs. No active stop GTT → create; exactly one → modify it in place (same id); several, two-leg, trailing, or a failed fetch → block with a message. A failed modify never falls back to create. A BUY on a stock that already has a stop GTT keeps the existing GTT. A single-leg SELL GTT triggering above LTP is a target, not a stop.
- **GTT State Sync:** `real_holdings[].gtt` exposes `id`, `trigger`, `limit`, `qty`, `count`, `trailing`. A successful fetch with no stop GTT clears it; a failed fetch keeps the last known state. The order sheet pre-fills Trigger and Limit from it; LTP is reference data only, never an editable GTT field.
- **Trailing GTT:** Detected from the Kite payload, or marked by the user for that GTT id. While active, Kite owns the stop: the app never modifies it, and no Raise Stop advice, AI action or notification is produced. Exit and trim actions still apply.
- **Biometric / Device PIN Gate:** Submitting a live Kite order or GTT modification requires Android Biometric / Device PIN confirmation (`BiometricPrompt`) when a screen lock is enrolled.

### Acceptance Criteria
- **Given** a GTT Trigger of `₹1000.00` without a manual Limit override, **When** the GTT Limit Price is computed, **Then** it defaults to `₹995.00` (`-0.5%` snapped to `0.10` tick).
- **Given** one active stop GTT, **When** the user updates the stop, **Then** that GTT id is modified and no new GTT is created.
- **Given** a trailing GTT, **When** a holding qualifies for Raise Stop, **Then** no Raise Stop action appears; a stop breach still shows `EXIT`.
- **Given** a BUY + GTT submission, **When** the GTT is created via Kite Connect, **Then** it is placed as a single-leg (`single`) Stop-Loss GTT.
- **Given** an active Kite SELL GTT with trigger `434.10` and limit `431.90`, **When** Kite holdings sync runs, **Then** the open real trade's `current_stop` is set to `431.90`.
