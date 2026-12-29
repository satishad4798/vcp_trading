package com.vcp.trading

import com.vcp.trading.ui.fmtIn

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.fragment.app.FragmentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.Python
import com.vcp.trading.bridge.VcpBridge
import com.vcp.trading.service.KiteConnectService
import com.vcp.trading.service.TradingService
import com.vcp.trading.ui.components.SpotlightTourOverlay
import com.vcp.trading.ui.components.StockSearchDialog
import com.vcp.trading.ui.components.TOUR_STEPS
import com.vcp.trading.ui.components.shouldAutoRunFirstScan
import com.vcp.trading.ui.components.shouldShowOnboarding
import com.vcp.trading.ui.screens.AgentScreen
import com.vcp.trading.ui.screens.ChartsHubDialog
import com.vcp.trading.ui.screens.NewsFeedScreen
import com.vcp.trading.ui.screens.NotificationReaderDialog
import com.vcp.trading.ui.screens.NotificationsSheet
import com.vcp.trading.ui.screens.OrdersScreen
import com.vcp.trading.ui.screens.PortfolioScreen
import com.vcp.trading.ui.screens.SettingsScreen
import com.vcp.trading.ui.screens.TradePlanScreen
import com.vcp.trading.ui.theme.VCPTradingTheme
import androidx.compose.material.icons.filled.CandlestickChart
import androidx.compose.material.icons.filled.Newspaper
import androidx.compose.material.icons.filled.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : FragmentActivity() {

    private lateinit var bridge: VcpBridge
    private var refreshTrigger by mutableIntStateOf(0)
    private var requestedTab by mutableIntStateOf(-1)
    private var pushedNotifPreview by mutableStateOf<JSONObject?>(null)

    private fun handleIntentExtras(intent: Intent?) {
        if (intent == null) return
        val tab = intent.getIntExtra("open_tab", -1)
        if (tab in 0..4) requestedTab = tab
        val nTitle = intent.getStringExtra("notif_title").orEmpty()
        val nBody = intent.getStringExtra("notif_body").orEmpty()
        if (nTitle.isNotBlank() || nBody.isNotBlank()) {
            pushedNotifPreview = JSONObject().apply {
                put("title", nTitle.ifBlank { "VCP Alert" })
                put("body", nBody)
                put("symbol", intent.getStringExtra("notif_symbol").orEmpty())
                put("category", intent.getStringExtra("notif_category").orEmpty())
            }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* granted/denied handled gracefully */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        handleIntentExtras(intent)

        bridge = VcpBridge(this, lifecycleScope) {
            refreshTrigger++
        }

        setContent {
            val context = LocalContext.current
            val prefs = remember { context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE) }
            var themeMode by remember { mutableStateOf(prefs.getString("theme_mode", "dark") ?: "dark") }

            val systemInDark = isSystemInDarkTheme()
            val isDark = when (themeMode) {
                "dark" -> true
                "light" -> false
                else -> systemInDark
            }

            VCPTradingTheme(darkTheme = isDark) {
                MainAppScaffold(
                    bridge = bridge,
                    darkTheme = isDark,
                    themeMode = themeMode,
                    refreshTrigger = refreshTrigger,
                    requestedTab = requestedTab,
                    onRequestedTabHandled = { requestedTab = -1 },
                    pushedNotifPreview = pushedNotifPreview,
                    onDismissPushedNotif = { pushedNotifPreview = null },
                    onRefreshRequested = { refreshTrigger++ },
                    onThemeModeChanged = { themeMode = it }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentExtras(intent)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainAppScaffold(
    bridge: VcpBridge,
    darkTheme: Boolean,
    themeMode: String,
    refreshTrigger: Int,
    requestedTab: Int,
    onRequestedTabHandled: () -> Unit,
    pushedNotifPreview: JSONObject?,
    onDismissPushedNotif: () -> Unit,
    onRefreshRequested: () -> Unit,
    onThemeModeChanged: (String) -> Unit
) {
    val context = LocalContext.current
    val dataDir = remember { VcpApp.getDataDir(context) }
    // Default to Portfolio (tab 1 -> Portfolio)
    var selectedTab by remember { mutableIntStateOf(if (requestedTab in 0..4) requestedTab else 1) }
    var statusJson by remember { mutableStateOf<JSONObject?>(null) }
    var loading by remember { mutableStateOf(true) }
    var showNotificationsSheet by remember { mutableStateOf(false) }
    var showNewsFeed by remember { mutableStateOf(false) }
    var showChartsHub by remember { mutableStateOf(false) }
    var chartsHubInitialSource by remember { mutableStateOf("PORTFOLIO") }
    var chartsHubStartFocus by remember { mutableStateOf(false) }
    var showSearchDialog by remember { mutableStateOf(false) }
    var showSettingsModal by remember { mutableStateOf(false) }
    var showOnboardingDemo by remember { mutableStateOf(false) }
    var tourStepIndex by remember { mutableIntStateOf(0) }
    var onboardingChecked by remember { mutableStateOf(false) }
    val tourTargets = remember { mutableStateMapOf<String, Rect>() }

    LaunchedEffect(requestedTab) {
        if (requestedTab in 0..4) {
            selectedTab = requestedTab
            onRequestedTabHandled()
        }
    }

    val coroutineScope = rememberCoroutineScope()

    fun loadStatus() {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                val res = appEntry.callAttr("get_status", dataDir.absolutePath).toString()
                withContext(Dispatchers.Main) {
                    val parsed = JSONObject(res)
                    statusJson = parsed
                    loading = false
                    if (!onboardingChecked) {
                        onboardingChecked = true
                        val prefs = context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE)
                        val isInit = parsed.optBoolean("initialized", false)
                        val dismissed = prefs.getBoolean("onboarding_dismissed", false)
                        val autoScanDone = prefs.getBoolean("first_auto_scan_done", false)
                        if (shouldAutoRunFirstScan(isInit, autoScanDone)) {
                            prefs.edit().putBoolean("first_auto_scan_done", true).apply()
                            bridge.runToday()
                        }
                        if (shouldShowOnboarding(isInit, dismissed)) {
                            selectedTab = 0
                            showOnboardingDemo = true
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    loading = false
                }
            }
        }
    }

    LaunchedEffect(refreshTrigger) {
        loadStatus()
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == TradingService.ACTION_RUN_FINISHED) {
                    onRefreshRequested()
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(TradingService.ACTION_RUN_FINISHED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    val portfolio = statusJson?.optJSONObject("portfolio")
    val benchClose = portfolio?.optDouble("bench_close", 0.0) ?: 0.0
    val marketState = portfolio?.optString("market_state", "STRONG") ?: "STRONG"
    val runDate = portfolio?.optString("run_date", "") ?: ""

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
        topBar = {
            // Compact Indices / Market Ticker Header
            Surface(
                color = if (darkTheme) Color(0xFF14171A) else Color(0xFFF1F3F5),
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth().statusBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Left: Benchmark Ticker + Market Regime Badge
                    val nifty50Close = portfolio?.optDouble("nifty50_close", 0.0)?.takeIf { it > 0 } ?: benchClose
                    val nifty50ChgPct = portfolio?.optDouble("nifty50_chg_pct", 0.0) ?: 0.0
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            "NIFTY",
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            if (nifty50Close > 0) fmtIn(nifty50Close, 0) else "--",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                        if (nifty50Close > 0) {
                            Spacer(modifier = Modifier.width(3.dp))
                            val chgColor = if (nifty50ChgPct >= 0) Color(0xFF00C087) else Color(0xFFFF5252)
                            val sign = if (nifty50ChgPct >= 0) "+" else ""
                            Text(
                                "(${sign}${String.format("%.2f", nifty50ChgPct)}%)",
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = chgColor,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Badge(
                            containerColor = if (marketState == "STRONG") Color(0xFF00C087).copy(alpha = 0.2f)
                            else Color(0xFFFAB219).copy(alpha = 0.2f),
                            modifier = Modifier.onGloballyPositioned { tourTargets["market_badge"] = it.boundsInRoot() }
                        ) {
                            Text(
                                marketState,
                                color = if (marketState == "STRONG") Color(0xFF00C087) else Color(0xFFFAB219),
                                fontWeight = FontWeight.Bold,
                                fontSize = 9.5.sp,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                            )
                        }
                    }

                    // Right: Search, Notifications Bell & Settings Gear
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        IconButton(
                            onClick = { showSearchDialog = true },
                            modifier = Modifier
                                .size(36.dp)
                                .onGloballyPositioned { tourTargets["search"] = it.boundsInRoot() }
                        ) {
                            Icon(
                                Icons.Filled.Search,
                                contentDescription = "Search Stock",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(22.dp)
                            )
                        }

                        IconButton(
                            onClick = { showNewsFeed = true },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                Icons.Filled.Newspaper,
                                contentDescription = "Stock News",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(21.dp)
                            )
                        }

                        val unreadNotifs = statusJson?.optInt("unread_notifications", 0) ?: 0
                        IconButton(
                            onClick = { showNotificationsSheet = true },
                            modifier = Modifier
                                .size(36.dp)
                                .onGloballyPositioned { tourTargets["notifications"] = it.boundsInRoot() }
                        ) {
                            BadgedBox(
                                badge = {
                                    if (unreadNotifs > 0) {
                                        Badge(containerColor = MaterialTheme.colorScheme.error) {
                                            Text("$unreadNotifs", color = MaterialTheme.colorScheme.onError, fontSize = 9.sp)
                                        }
                                    }
                                }
                            ) {
                                Icon(
                                    Icons.Filled.Notifications,
                                    contentDescription = "Notifications",
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        IconButton(
                            onClick = { showSettingsModal = true },
                            modifier = Modifier
                                .size(36.dp)
                                .onGloballyPositioned { tourTargets["settings"] = it.boundsInRoot() }
                        ) {
                            Icon(
                                Icons.Filled.Settings,
                                contentDescription = "Settings",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = !showChartsHub && selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Filled.AutoAwesome, contentDescription = "Plan") },
                    label = { Text("Plan", maxLines = 1, softWrap = false, fontSize = 10.sp) }
                )
                NavigationBarItem(
                    selected = !showChartsHub && selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Filled.AccountBalanceWallet, contentDescription = "Portfolio") },
                    label = { Text("Portfolio", maxLines = 1, softWrap = false, fontSize = 10.sp) },
                    modifier = Modifier.onGloballyPositioned { tourTargets["nav_portfolio"] = it.boundsInRoot() }
                )
                NavigationBarItem(
                    selected = !showChartsHub && selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Filled.AutoAwesome, contentDescription = "Agent") },
                    label = { Text("Agent", maxLines = 1, softWrap = false, fontSize = 10.sp) },
                    modifier = Modifier.onGloballyPositioned { tourTargets["nav_shadow"] = it.boundsInRoot() }
                )
                NavigationBarItem(
                    selected = !showChartsHub && selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Filled.Visibility, contentDescription = "Watch") },
                    label = { Text("Watch", maxLines = 1, softWrap = false, fontSize = 10.sp) },
                    modifier = Modifier.onGloballyPositioned { tourTargets["nav_watch"] = it.boundsInRoot() }
                )
                NavigationBarItem(
                    selected = showChartsHub,
                    onClick = {
                        chartsHubInitialSource = "PORTFOLIO"
                        chartsHubStartFocus = false
                        showChartsHub = true
                    },
                    icon = { Icon(Icons.Filled.CandlestickChart, contentDescription = "Charts") },
                    label = { Text("Charts", maxLines = 1, softWrap = false, fontSize = 10.sp) }
                )
                NavigationBarItem(
                    selected = !showChartsHub && selectedTab == 4,
                    onClick = { selectedTab = 4 },
                    icon = { Icon(Icons.Filled.ReceiptLong, contentDescription = "Orders") },
                    label = { Text("Orders", maxLines = 1, softWrap = false, fontSize = 10.sp) },
                    modifier = Modifier.onGloballyPositioned { tourTargets["nav_orders"] = it.boundsInRoot() }
                )
            }
        }
    ) { padding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            color = MaterialTheme.colorScheme.background
        ) {
            var targetScrollSymbol by remember { mutableStateOf<String?>(null) }
            fun navigateToStock(sym: String, preferredTab: Int? = null) {
                val symU = sym.trim().uppercase()
                if (symU.isBlank()) return
                val tab = preferredTab ?: run {
                    val realArr = statusJson?.optJSONArray("real_holdings")
                    val inReal = realArr != null && (0 until realArr.length()).any {
                        realArr.optJSONObject(it)?.optString("symbol")?.equals(symU, ignoreCase = true) == true
                    }
                    val ab = statusJson?.optJSONObject("agent_book")
                    val abOpen = ab?.optJSONArray("open_positions")
                    val abWatch = ab?.optJSONArray("watchlist")
                    val inAgent = (abOpen != null && (0 until abOpen.length()).any { abOpen.optJSONObject(it)?.optString("symbol")?.equals(symU, ignoreCase = true) == true }) ||
                        (abWatch != null && (0 until abWatch.length()).any { abWatch.optJSONObject(it)?.optString("symbol")?.equals(symU, ignoreCase = true) == true })
                    val sigArr = statusJson?.optJSONArray("latest_signals")
                    val sigMatch = if (sigArr != null) (0 until sigArr.length()).mapNotNull { sigArr.optJSONObject(it) }.firstOrNull {
                        it.optString("symbol").equals(symU, ignoreCase = true)
                    } else null
                    val sigAct = sigMatch?.optString("action", "")?.uppercase() ?: ""
                    when {
                        inReal -> 1
                        inAgent -> 2
                        sigAct in listOf("BUY", "WAIT-TRIGGER") -> 0
                        sigMatch != null -> 3
                        else -> 0
                    }
                }
                targetScrollSymbol = symU
                selectedTab = tab
            }

            when (selectedTab) {
                0 -> TradePlanScreen(
                    bridge = bridge,
                    statusJson = statusJson,
                    onRefresh = { onRefreshRequested() },
                    mode = "actionable",
                    onRegisterTourTarget = { key, rect -> tourTargets[key] = rect },
                    onOpenChartsHub = { src, focus ->
                        chartsHubInitialSource = src
                        chartsHubStartFocus = focus
                        showChartsHub = true
                    },
                    targetScrollSymbol = targetScrollSymbol,
                    onTargetScrollHandled = { targetScrollSymbol = null }
                )
                1 -> PortfolioScreen(
                    bridge = bridge,
                    statusJson = statusJson,
                    onRefresh = { onRefreshRequested() },
                    mode = "real",
                    onOpenChartsHub = { src, focus ->
                        chartsHubInitialSource = src
                        chartsHubStartFocus = focus
                        showChartsHub = true
                    },
                    targetScrollSymbol = targetScrollSymbol,
                    onTargetScrollHandled = { targetScrollSymbol = null }
                )
                2 -> AgentScreen(
                    bridge = bridge,
                    statusJson = statusJson,
                    onRefresh = { onRefreshRequested() },
                    targetScrollSymbol = targetScrollSymbol,
                    onTargetScrollHandled = { targetScrollSymbol = null }
                )
                3 -> TradePlanScreen(
                    bridge = bridge,
                    statusJson = statusJson,
                    onRefresh = { onRefreshRequested() },
                    mode = "watchlist",
                    onOpenChartsHub = { src, focus ->
                        chartsHubInitialSource = src
                        chartsHubStartFocus = focus
                        showChartsHub = true
                    },
                    targetScrollSymbol = targetScrollSymbol,
                    onTargetScrollHandled = { targetScrollSymbol = null }
                )
                4 -> OrdersScreen(
                    bridge = bridge,
                    statusJson = statusJson,
                    onRefresh = { onRefreshRequested() },
                    onNavigateToSymbol = { sym -> navigateToStock(sym) }
                )
            }

            if (showSearchDialog) {
                StockSearchDialog(
                    statusJson = statusJson,
                    onSelectTab = { tab -> selectedTab = tab },
                    onDismiss = { showSearchDialog = false },
                    onNavigateToMatch = { tab, sym -> navigateToStock(sym, preferredTab = tab) },
                    onRefresh = { onRefreshRequested() }
                )
            }

            if (showNotificationsSheet) {
                NotificationsSheet(
                    onDismiss = { showNotificationsSheet = false },
                    onNotificationUpdated = { onRefreshRequested() },
                    onOpenTab = { tab -> selectedTab = tab },
                    priceAlertHistory = statusJson?.optJSONArray("price_alert_history") ?: org.json.JSONArray(),
                    onNavigateToSymbol = { sym -> navigateToStock(sym) }
                )
            }

            if (showNewsFeed) {
                NewsFeedScreen(
                    statusJson = statusJson,
                    onDismiss = { showNewsFeed = false }
                )
            }

            if (showChartsHub) {
                ChartsHubDialog(
                    statusJson = statusJson,
                    initialSource = chartsHubInitialSource,
                    startInFocus = chartsHubStartFocus,
                    onRefreshParent = { onRefreshRequested() },
                    onDismiss = { showChartsHub = false }
                )
            }

            pushedNotifPreview?.let { pn ->
                NotificationReaderDialog(
                    title = pn.optString("title", "VCP Alert"),
                    body = pn.optString("body", ""),
                    category = pn.optString("category", ""),
                    symbol = pn.optString("symbol", ""),
                    createdAt = "Just now",
                    isDark = darkTheme,
                    onOpenTargetTab = {
                        onDismissPushedNotif()
                        showNotificationsSheet = true
                    },
                    targetTabLabel = "All Notifications",
                    onDismiss = onDismissPushedNotif
                )
            }

        }
    }

        if (showSettingsModal) {
            BackHandler { showSettingsModal = false }
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(50f),
                color = MaterialTheme.colorScheme.background
            ) {
                val activeTourKey = if (showOnboardingDemo) TOUR_STEPS.getOrNull(tourStepIndex)?.targetKey else null
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text("Settings", fontWeight = FontWeight.Bold) },
                            navigationIcon = {
                                IconButton(onClick = { showSettingsModal = false }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close Settings")
                                }
                            }
                        )
                    }
                ) { settingsPadding ->
                    Box(modifier = Modifier.fillMaxSize().padding(settingsPadding)) {
                        SettingsScreen(
                            currentThemeMode = themeMode,
                            onThemeModeChanged = onThemeModeChanged,
                            onShowDemo = {
                                showSettingsModal = false
                                selectedTab = 0
                                tourStepIndex = 0
                                showOnboardingDemo = true
                            },
                            activeTourTarget = activeTourKey,
                            onRegisterTourTarget = { key, rect -> tourTargets[key] = rect },
                            bridge = bridge
                        )
                    }
                }
            }
        }

        val currentStepKey = TOUR_STEPS.getOrNull(tourStepIndex)?.targetKey
        val isSettingsStep = currentStepKey?.startsWith("settings_") == true
        if (showOnboardingDemo && !showSearchDialog && !showNotificationsSheet && (!showSettingsModal || isSettingsStep)) {
            fun markOnboardingDismissed() {
                showOnboardingDemo = false
                if (isSettingsStep) showSettingsModal = false
                context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE)
                    .edit().putBoolean("onboarding_dismissed", true).apply()
            }
            SpotlightTourOverlay(
                targets = tourTargets,
                stepIndex = tourStepIndex,
                onStepChange = { nextIdx ->
                    tourStepIndex = nextIdx
                    val nextKey = TOUR_STEPS.getOrNull(nextIdx)?.targetKey
                    showSettingsModal = nextKey?.startsWith("settings_") == true
                },
                onTriggerAction = { key ->
                    when (key) {
                        "scan" -> bridge.runToday()
                        "gemini_ai" -> bridge.aiReview()
                        "claude_ai" -> bridge.exportPromptAndShare()
                        "search" -> showSearchDialog = true
                        "notifications" -> showNotificationsSheet = true
                        "settings" -> showSettingsModal = true
                        "nav_portfolio" -> selectedTab = 1
                        "nav_shadow" -> selectedTab = 2
                        "nav_watch" -> selectedTab = 3
                        "nav_orders" -> selectedTab = 4
                    }
                },
                onDismiss = { markOnboardingDismissed() }
            )
        }
    }
}
