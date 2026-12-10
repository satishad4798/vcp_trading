# VCP Trading Assistant

A simple, standalone Android swing-trading assistant for Indian (NSE) stocks based on Mark Minervini's **VCP (Volatility Contraction Pattern)** method.

> **Disclaimer:** Educational and decision-support tool only — not SEBI-registered investment advice.

---

## Quick Start (Bare Minimum — Works Out of the Box)

No API keys or server setup required to start:

1. **Install the App:** Download the latest **`.apk`** from [**GitHub Releases**](https://github.com/satishad4798/vcp_trading/releases/latest) and install it on Android *(allow "Install unknown apps" if asked)*.
2. **Allow Notifications:** Grant notification permission so daily picks, stop-loss hits, and breaking news alerts reach you.
3. **Open the App:** Your **first VCP scan runs automatically** on launch, and a quick interactive walkthrough highlights each button. Future scans run automatically at **12:00 PM & 15:05 IST (Mon–Fri)**.

---

## What It Gives You

- **Plan & Watch:** Top-ranked `BUY` and `WAIT-TRIGGER` setups with entry pivot, 1%-risk stop-loss, position size, candlestick charts, and live TradingView links.
- **Portfolio & Shadow Book:** Track your real trades alongside a ₹1,00,000-per-trade Shadow Book to verify strategy edge and R-multiples.
- **Action Alerts & Search:** Instant alerts for stop hits, `+10%` breakeven, `+20%` trim, and today-only breaking news (with source & article link), plus top-bar stock search across all tabs.

---

## App Preview

### Mobile App (Android)

| Portfolio & AI Review | Charts (1-Row & Bought/P&L Overlay) |
| :---: | :---: |
| ![Mobile Portfolio](docs/images/mobile-portfolio.jpeg) | ![Mobile Charts](docs/images/mobile-charts.jpeg) |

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
4. Tap **↻ Sync Kite** on the **Portfolio** tab to import holdings and active SELL GTTs.
   - *Note on Static IP:* Zerodha requires a whitelisted Static IP for API `BUY` order placement ([Zerodha Static IP Guide](https://support.zerodha.com/category/trading-and-markets/general-kite/kite-api/articles/static-ip)). Without a static IP, **Sync Kite** and **Open Kite Basket (Browser Fallback)** still work directly from mobile.

### 3. Notification Noise Controls

In **Settings → Daily Schedule & Action Alerts**, you can customize:

- **Intraday Holding Move Alerts:** `Off` | `±1%` | `±2%` | `±3%`
- **AI "HOLD" Notifications:** Off by default (notifies only on `EXIT`, `SELL`, `TRIM`, `RAISE_STOP`)
- **Breaking News Alerts:** Toggle today-only Google News RSS alerts on/off

### 4. Mac Read-Only Mirror & Developer Docs

- **Google Drive Sync & Mac Dashboard (`http://127.0.0.1:8765`):** See the [**Technical Setup & Architecture Guide**](docs/SETUP_AND_ARCHITECTURE.md).
- **Specs & Architecture Decisions:** See [**`specs/`**](specs/README.md).
