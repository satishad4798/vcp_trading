# VCP Trading Assistant

A simple, standalone Android swing-trading assistant for Indian (NSE) stocks based on Mark Minervini's **VCP (Volatility Contraction Pattern)** method.

> **Disclaimer:** Educational and decision-support tool only — not SEBI-registered investment advice.

---

## Quick Start (Bare Minimum — Works Out of the Box)

No API keys or server setup required to start:

1. **Install the App:** Download the latest **`.apk`** from [**GitHub Releases**](https://github.com/satishad4798/vcp_trading/releases/latest) and install it on Android *(allow "Install unknown apps" if asked)*.
2. **Allow Notifications:** Grant notification permission so daily picks, stop-loss hits, and breaking news alerts reach you.
3. **Open the App:** Your **first VCP scan runs automatically** on launch, and a quick interactive walkthrough highlights each button. Future scans run automatically at **11:00 AM & 15:05 IST (Mon–Fri)** (plus the daily Autonomous Agent run). Defaults to **Dark mode**.

---

## What It Gives You

- **Plan & Watch:** Top-ranked `BUY` and `WAIT-TRIGGER` setups with entry pivot, stop-loss, position size, candlestick charts, TradingView links, optional **`📈 Kite`** chart shortcut, and Favourites.
- **Portfolio (Real Trades):** Sync live Zerodha Kite holdings, active SELL GTTs, chunked buy average prices, and same-day executed `SELL` fills (`GET /trades`) for exact exit prices and realized profit. Includes personal notes and AI holdings reviews.
- **30-Day Post-Exit Tracker:** Automatically tracks completely exited Real trades for 30 days (collapsed by default inside **Portfolio → Real Trades**), showing sold-price baseline (`%` & `₹` if held in green/red), post-exit `L / H` range, live quote refresh on expand, `📈 Kite` / `TV` links, and `✕` delete.
- **Autonomous Swing Agent:** Isolated virtual portfolio (`₹10,00,000` default, configurable in Settings) with an **`8.0%` structural stop-loss ceiling** (`1.5%` account risk sizing), pre-computed `buy_eligible` / `blocked_reason` funnel, real web-grounded Deep AI report reuse (`< 5d`), preserved Run Report summaries, **Copy/Paste Claude** fallback, Pending Lessons approval queue, and multi-model Gemini failover (1 compact call per cycle).
- **Custom Price Alerts & Orders:** Add above/below/`%` alerts from any stock card (one-time or repeat on fresh cross), checked hourly with trigger history in **Orders → Alerts**.
- **Action Alerts & Search:** Alerts for stop hits, `+10%` breakeven, `+20%` trim, breaking news (with source & article link), and top-bar stock search that jumps straight to the matching stock card.

---

## App Preview

### Mobile App (Android)

| Portfolio & AI Review | Autonomous Swing Agent | Charts (1-Row & Bought/P&L Overlay) |
| :---: | :---: | :---: |
| ![Mobile Portfolio](docs/images/mobile-portfolio.png) | ![Mobile Autonomous Agent](docs/images/mobile-agent.png) | ![Mobile Charts](docs/images/mobile-charts.png) |

### Mac Webview (`http://127.0.0.1:8765`)

| Actionable Plan & AI Grades | Charts Wall (4-Grid & Focus Carousel) |
| :---: | :---: |
| ![Web Trade Plan](docs/images/web-plan.png) | ![Web Charts Wall](docs/images/web-charts.png) |

---

## Advanced / Optional Setup

All features below are **optional** and configured inside **Settings** (gear icon, top-right):

### 1. AI Stock Reviews (Free Gemini API Key)

1. Open [**Google AI Studio**](https://aistudio.google.com/apikey) and create a free API key.
2. In the app, go to **Settings → AI Review API Key**, paste the key, and tap **Save**.
*(If skipped, you can still use the **Claude** button to copy/share formatted prompts for free.)*

### 2. Zerodha Kite Sync & GTT Stop-Loss

1. Log in to the [**Kite Connect Developer Console**](https://developers.kite.trade/) ([Kite Connect Docs](https://kite.trade/docs/connect/v3/)) and create an app:
   - Set **Redirect URL** to `vcptrading://kite-callback`.
   - Copy your **API Key** and **API Secret**.
2. In **Settings → Zerodha Kite Connect**, paste **API Key** & **API Secret** and tap **Save**.
3. *(Optional, for hands-free daily login)* Enable **External TOTP** in Kite (**My Profile → Password & Security → Enable External TOTP → "Can't scan? Copy key"** — [Zerodha TOTP Guide](https://support.zerodha.com/category/your-zerodha-account/login-credentials/login-problems/articles/totp-login)), then enter your **User ID**, **Password**, and **TOTP Key** in Settings. All secrets are stored using Android Keystore encryption (`EncryptedSharedPreferences`).
4. Tap **↻ Sync Kite** on the **Portfolio** tab to import holdings, active SELL GTTs, chunked buy average prices, and same-day executed `SELL` fills (`GET /trades`) for exact exit prices & profit *(sync on the same trading day you sell — Kite's `/trades` clears before the next market day)*.
   - *Note on Static IP:* Zerodha requires a whitelisted Static IP for API `BUY` order placement ([Zerodha Static IP Guide](https://support.zerodha.com/category/trading-and-markets/general-kite/kite-api/articles/static-ip)). Without a static IP, **Sync Kite** and **Open Kite Basket (Browser Fallback)** still work directly from mobile.

### 3. Notification, News & Display Controls

In **Settings → Daily Schedule & Action Alerts**, you can customize:

- **Intraday Holding Move Alerts:** `Off` | `±1%` | `±2%` | `±3%`
- **Breaking News Alerts:** Toggle hourly news fetching and push alerts on/off
- **Show News Banners:** Independently show or hide news banner cards on **Portfolio**, **Plan**, and **Watch**
- **Advanced Settings:** Configure Chartink screener URL (default `https://chartink.com/screener/sam47`) and toggle the optional **`📈 Kite`** link chip on stock cards (off by default; copies ticker and opens `kite://home`).

### 4. Mac Read-Only Mirror & Developer Docs

- **Google Drive Sync & Mac Dashboard (`http://127.0.0.1:8765`):** See the [**Technical Setup & Architecture Guide**](docs/SETUP_AND_ARCHITECTURE.md).
- **Specs & Architecture Decisions:** See [**`specs/`**](specs/README.md).
