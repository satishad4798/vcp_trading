# ADR-002: GTT Limit Price as Stop-Loss & Single-Leg GTT Design

- **Status:** Accepted
- **Context:**
  1. Zerodha GTT orders carry both a Trigger Price and a Limit Price; using Trigger Price as the Portfolio stop-loss overstates downside protection when execution occurs at the lower Limit Price.
  2. Coupling an upper target leg (two-leg OCO) with a trailing stop-loss conflicts with manual stop-trailing and letting winners run.
  3. NSE equity orders and GTTs via Kite Connect require `0.10` tick alignment.
- **Decision:**
  - Snap all order/GTT prices to `0.10` tick increments and default GTT Limit Price to `-0.5%` below GTT Trigger.
  - Store and display **GTT Limit Price** as the active stop-loss (`current_stop`) in `paper.db` and Portfolio UI.
  - Place **single-leg Stop-Loss GTTs** (`type = "single"`) from the order sheet without an OCO target leg.
- **Consequences:** Portfolio risk calculations reflect actual GTT limit execution levels, and trailing stops can be adjusted freely without managing a second OCO leg.
