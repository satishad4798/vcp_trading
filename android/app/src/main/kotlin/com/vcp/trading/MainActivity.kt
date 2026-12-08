package com.vcp.trading

import com.vcp.trading.ui.fmtIn

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.Python
import com.vcp.trading.bridge.VcpBridge
import com.vcp.trading.service.KiteConnectService
import com.vcp.trading.ui.screens.NotificationReaderDialog
import com.vcp.trading.ui.screens.NotificationsSheet
import com.vcp.trading.ui.screens.OrdersScreen
import com.vcp.trading.ui.screens.PortfolioScreen
import com.vcp.trading.ui.screens.SettingsScreen
import com.vcp.trading.ui.screens.TradePlanScreen
import com.vcp.trading.ui.theme.VCPTradingTheme
import androidx.compose.material.icons.filled.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    private lateinit var bridge: VcpBridge
    private var refreshTrigger by mutableIntStateOf(0)
    private var requestedTab by mutableIntStateOf(-1)
    private var pushedNotifPreview by mutableStateOf<JSONObject?>(null)

    private fun handleIntentExtras(intent: Intent?) {
        if (intent == null) return
        val data = intent.data
        if (data != null && data.scheme == "vcptrading" && data.host == "kite-callback") {
            val reqToken = data.getQueryParameter("request_token").orEmpty()
            val status = data.getQueryParameter("status").orEmpty()
            if (reqToken.isNotBlank() && status != "cancelled") {
                lifecycleScope.launch {
                    val res = KiteConnectService.exchangeSessionToken(this@MainActivity, reqToken)
                    res.onSuccess { userName ->
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            "Kite Connected (${userName.ifBlank { "Active today" }})!",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        refreshTrigger++
                    }.onFailure { err ->
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            "Kite login failed: ${err.message}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } else {
                android.widget.Toast.makeText(this, "Kite login cancelled.", android.widget.Toast.LENGTH_SHORT).show()
            }
            return
        }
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
            var themeMode by remember { mutableStateOf(prefs.getString("theme_mode", "system") ?: "system") }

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
    // Default to Actionable Plan (tab 0 -> Plan), matching Mac Webview
    var selectedTab by remember { mutableIntStateOf(if (requestedTab in 0..4) requestedTab else 0) }
    var statusJson by remember { mutableStateOf<JSONObject?>(null) }
    var loading by remember { mutableStateOf(true) }
    var showNotificationsSheet by remember { mutableStateOf(false) }
    var showSettingsModal by remember { mutableStateOf(false) }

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
                    statusJson = JSONObject(res)
                    loading = false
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

    val portfolio = statusJson?.optJSONObject("portfolio")
    val benchClose = portfolio?.optDouble("bench_close", 0.0) ?: 0.0
    val marketState = portfolio?.optString("market_state", "STRONG") ?: "STRONG"
    val runDate = portfolio?.optString("run_date", "") ?: ""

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
                        .padding(horizontal = 14.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Left: Benchmark Ticker + Date
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "NIFTY 500",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            if (benchClose > 0) fmtIn(benchClose) else "23,949.35",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                        if (runDate.length >= 10) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                "• ${runDate.substring(5)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    // Right: Notifications Bell, Settings Gear & Market Regime Badge
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val unreadNotifs = statusJson?.optInt("unread_notifications", 0) ?: 0
                        IconButton(
                            onClick = { showNotificationsSheet = true },
                            modifier = Modifier.size(28.dp)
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
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        IconButton(
                            onClick = { showSettingsModal = true },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                Icons.Filled.Settings,
                                contentDescription = "Settings",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(6.dp))

                        Badge(
                            containerColor = if (marketState == "STRONG") Color(0xFF00C087).copy(alpha = 0.2f)
                            else Color(0xFFFAB219).copy(alpha = 0.2f)
                        ) {
                            Text(
                                marketState,
                                color = if (marketState == "STRONG") Color(0xFF00C087) else Color(0xFFFAB219),
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.5.sp,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Filled.AutoAwesome, contentDescription = "Plan") },
                    label = { Text("Plan", maxLines = 1, softWrap = false, fontSize = 11.sp) }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Filled.AccountBalanceWallet, contentDescription = "Portfolio") },
                    label = { Text("Portfolio", maxLines = 1, softWrap = false, fontSize = 11.sp) }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Filled.Bookmark, contentDescription = "Shadow") },
                    label = { Text("Shadow", maxLines = 1, softWrap = false, fontSize = 11.sp) }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Filled.Visibility, contentDescription = "Watch") },
                    label = { Text("Watch", maxLines = 1, softWrap = false, fontSize = 11.sp) }
                )
                NavigationBarItem(
                    selected = selectedTab == 4,
                    onClick = { selectedTab = 4 },
                    icon = { Icon(Icons.Filled.ReceiptLong, contentDescription = "Orders") },
                    label = { Text("Orders", maxLines = 1, softWrap = false, fontSize = 11.sp) }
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
            when (selectedTab) {
                0 -> TradePlanScreen(
                    bridge = bridge,
                    statusJson = statusJson,
                    onRefresh = { onRefreshRequested() },
                    mode = "actionable"
                )
                1 -> PortfolioScreen(
                    bridge = bridge,
                    statusJson = statusJson,
                    onRefresh = { onRefreshRequested() },
                    mode = "real"
                )
                2 -> PortfolioScreen(
                    bridge = bridge,
                    statusJson = statusJson,
                    onRefresh = { onRefreshRequested() },
                    mode = "shadow"
                )
                3 -> TradePlanScreen(
                    bridge = bridge,
                    statusJson = statusJson,
                    onRefresh = { onRefreshRequested() },
                    mode = "watchlist"
                )
                4 -> OrdersScreen(
                    bridge = bridge,
                    statusJson = statusJson,
                    onRefresh = { onRefreshRequested() }
                )
            }

            if (showNotificationsSheet) {
                NotificationsSheet(
                    onDismiss = { showNotificationsSheet = false },
                    onNotificationUpdated = { onRefreshRequested() },
                    onOpenTab = { tab -> selectedTab = tab }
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

            if (showSettingsModal) {
                Dialog(
                    onDismissRequest = { showSettingsModal = false },
                    properties = DialogProperties(usePlatformDefaultWidth = false)
                ) {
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
                                onThemeModeChanged = onThemeModeChanged
                            )
                        }
                    }
                }
            }
        }
    }
}
