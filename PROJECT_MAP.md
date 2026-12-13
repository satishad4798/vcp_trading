# VCP Trading — Screen & Feature Code Map

Quick navigation guide mapping every screen, button, and backend feature to its exact source file.

---

## 1. Android UI (`android/app/src/main/kotlin/com/vcp/trading/`)

| Screen / Component | File | What's Inside |
|---|---|---|
| **Top Nav Bar & Bottom Tabs** | `MainActivity.kt` | `NIFTY 50` ticker + `%`, Regime badge, Search, News, Notifications, Settings, bottom tab bar (`Plan`, `Portfolio`, `Shadow`, `Watch`, `Charts`, `Orders`) |
| **Portfolio Tab** | `ui/screens/PortfolioScreen.kt` | Summary card (`Sync Kite`, `AI Review`, `Prompt`, `📋 Reports`), AI Holdings Advice, Holding cards, Holding detail dialog (6M candle+volume chart, `📐 VCP`, `📈 Live`, `TV ↗`, `Update GTT`, `Sell in Kite`), `ReportsDialog` (`EOD Reports`, `Strategy`, `AI Advice`) |
| **Actionable Plan & Favourites** | `ui/screens/PlanScreen.kt` | `Actionable Plan` / `Favourites` tabs, sort/filter chips, stock cards |
| **Watchlist Tab** | `ui/screens/WatchlistScreen.kt` | Watchlist stocks, filters, search |
| **Charts Tab (Multi-Chart / Focus)** | `ui/screens/ChartsHubDialog.kt` | 1-row / 4-grid / Focus carousel charts |
| **Orders & History Tab** | `ui/screens/OrdersScreen.kt` | Real & Shadow orders/history |
| **Stock Card Detail Popup** | `ui/components/StockDecisionDialog.kt` | `Overview` (VCP/1Y/All/Dossier chart, 1% Risk Sizing, VCP Breakdown), `AI Report`, `Key News`, bottom bar (`📐 VCP`, `📈 Live`, `TV ↗`, `Log Real`, `🚀 Kite`) |
| **Full-Screen VCP Chart** | `ui/screens/InteractiveChartDialog.kt` | Full-screen VCP/1Y/All/TV In-App/Dossier chart + `buildVcpCanvasHtml()` |
| **Settings & Advanced Settings** | `ui/screens/SettingsScreen.kt` | Capital, Ideal Allocation per Stock, Kite auth, notifications, Advanced Settings |
| **TradingView Helpers** | `ui/UiHelpers.kt` | `tradingViewChartUrl()`, `openTradingViewExternal()`, `configureTradingViewWebView()` |
| **Background Worker & Service** | `service/TradingService.kt`, `worker/CatchupWorker.kt` | Daily scan, notifications, Google Drive sync |

---

## 2. Mac Webview (`http://127.0.0.1:8765`)

| Component | File |
|---|---|
| **Dashboard UI (HTML/CSS/JS)** | `scripts/web_dashboard.html` |
| **Local HTTP Server & API** | `scripts/dashboard_server.py` |

---

## 3. Python Backend & Data (`scripts/`)

| Feature | File |
|---|---|
| **App Entry & API Bridge** | `scripts/app_entry.py` (`get_status`, `get_reports`, `generate_eod_report`, `get_stock_chart_data`, `run_daily`) |
| **SQLite Schema (`paper.db`)** | `scripts/paper_db.py` (`trades`, `orders`, `notifications`, `stock_news`, `reports`, `ai_reviews`, `ai_briefs`) |
| **News Monitor & RSS Feeds** | `scripts/real_monitor.py` (`MARKET_RSS_FEEDS` incl. Zerodha Pulse, sentiment/impact scoring, 7-day pruning) |
| **Market Data (Yahoo Finance)** | `scripts/yahoo_fetch.py` (`fetch_live_quotes`, OHLCV history) |
| **VCP Scanner & Trade Plan** | `scripts/vcp_scanner.py`, `scripts/trade_plan.py`, `scripts/paper_engine.py` |
| **AI Prompts** | `prompts/` (`.md` prompt templates) |

---

## 4. Tests & Commands

| Purpose | File |
|---|---|
| **Core Spec Tests** | `tests/test_specs_core.py` |
| **Paper Engine Tests** | `tests/test_paper_engine.py` |
| **Android/Mac Parity Check** | `scripts/check_sync_parity.py` |
| **Build, Mobile Push & Release** | `COMMANDS.md` |
