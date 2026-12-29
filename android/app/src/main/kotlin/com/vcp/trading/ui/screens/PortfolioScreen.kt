package com.vcp.trading.ui.screens

import com.vcp.trading.ui.fmtCurrencyOrMasked
import com.vcp.trading.ui.fmtIn
import com.vcp.trading.ui.highlightAiText
import com.vcp.trading.ui.isKiteChartEnabled
import com.vcp.trading.ui.openKiteChart
import com.vcp.trading.ui.splitAiBullets

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import com.vcp.trading.ui.theme.LocalIsDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.bridge.VcpBridge
import com.vcp.trading.service.KiteConnectService
import com.vcp.trading.sync.DriveSyncManager
import com.vcp.trading.ui.components.KiteLoginDialog
import com.vcp.trading.ui.components.KiteOrderConfirmDialog
import com.vcp.trading.ui.components.KiteOrderPrefill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun PortfolioScreen(
    bridge: VcpBridge,
    statusJson: JSONObject?,
    onRefresh: () -> Unit,
    mode: String = "shadow",
    onOpenChartsHub: (String, Boolean) -> Unit = { _, _ -> },
    targetScrollSymbol: String? = null,
    onTargetScrollHandled: () -> Unit = {}
) {
    val context = LocalContext.current
    val dataDir = remember { VcpApp.getDataDir(context) }
    val scope = rememberCoroutineScope()
    val isDark = LocalIsDarkTheme.current

    var selectedTab by remember { mutableIntStateOf(0) } // 0: Shadow Book, 1: Capital & Stats (when mode == "shadow")
    var shadowFilter by remember { mutableStateOf("OPEN") } // OPEN, ALL, BUY_ZONE, WINNING, CLOSED
    var selectedHolding by remember { mutableStateOf<JSONObject?>(null) }
    var showReportsDialog by remember { mutableStateOf(false) }
    var showHoldingFullTv by remember { mutableStateOf<String?>(null) }
    var selectedShadowItem by remember { mutableStateOf<JSONObject?>(null) }
    var viewingChartFor by remember { mutableStateOf<JSONObject?>(null) }
    var closingTrade by remember { mutableStateOf<JSONObject?>(null) }
    var editingRealTrade by remember { mutableStateOf<JSONObject?>(null) }
    var partialSellingTrade by remember { mutableStateOf<JSONObject?>(null) }
    var isRunningRealAi by remember { mutableStateOf(false) }
    var isSyncingKite by remember { mutableStateOf(false) }
    var kitePrefill by remember { mutableStateOf<KiteOrderPrefill?>(null) }
    var showKiteLoginDialog by remember { mutableStateOf(false) }
    val vcpPrefs = remember { context.getSharedPreferences("vcp_prefs", android.content.Context.MODE_PRIVATE) }
    // Optimistic only: the lasting dismissal lives in action_log and is applied by get_status()
    var dismissedAlerts by remember(statusJson) { mutableStateOf(emptySet<String>()) }
    var confirmingDismissAlert by remember { mutableStateOf<Triple<String, Int, Int>?>(null) }
    var dismissMathInput by remember { mutableStateOf("") }
    var dismissMathError by remember { mutableStateOf<String?>(null) }
    var privacyMode by remember { mutableStateOf(vcpPrefs.getBoolean("portfolio_privacy_mode", false)) }
    var editingNoteFor by remember { mutableStateOf<Pair<String, String>?>(null) }
    var actionFilter by remember { mutableStateOf("ALL") }
    var readingArticle by remember { mutableStateOf<Pair<String, String>?>(null) }
    var alertingStock by remember { mutableStateOf<Pair<String, Double>?>(null) }

    // Real Trades Data
    val realPortfolio = statusJson?.optJSONObject("real_portfolio")
    val realHoldings = statusJson?.optJSONArray("real_holdings") ?: JSONArray()
    LaunchedEffect(targetScrollSymbol, realHoldings.length()) {
        val tSym = targetScrollSymbol?.trim()
        if (!tSym.isNullOrBlank()) {
            val match = (0 until realHoldings.length())
                .map { realHoldings.getJSONObject(it) }
                .firstOrNull { it.optString("symbol", "").equals(tSym, ignoreCase = true) }
            if (match != null) {
                selectedHolding = match
            }
            onTargetScrollHandled()
        }
    }
    val realAlerts = statusJson?.optJSONArray("real_alerts") ?: JSONArray()
    val realNews = statusJson?.optJSONArray("real_news") ?: JSONArray()
    val criticalNewsAlerts = statusJson?.optJSONArray("critical_news_alerts") ?: JSONArray()
    var dismissedCriticalHashes by remember { mutableStateOf(emptySet<String>()) }
    val swapSuggestions = statusJson?.optJSONArray("swap_suggestions") ?: JSONArray()
    val realCapital = realPortfolio?.optDouble("capital", 1000000.0) ?: 1000000.0
    val realDeployedPct = realPortfolio?.optDouble("deployed_pct", 0.0) ?: 0.0
    val realAvailCash = realPortfolio?.optDouble("available_cash", realCapital) ?: realCapital
    val realInvested = realPortfolio?.optDouble("total_invested", 0.0) ?: 0.0
    val realCurrent = realPortfolio?.optDouble("total_current", 0.0) ?: 0.0
    val realPnl = realPortfolio?.optDouble("total_pnl", 0.0) ?: 0.0
    val realPnlPct = realPortfolio?.optDouble("total_pnl_pct", 0.0) ?: 0.0
    val realDayPnl = realPortfolio?.optDouble("day_pnl", 0.0) ?: 0.0
    val realDayPnlPct = realPortfolio?.optDouble("day_pnl_pct", 0.0) ?: 0.0

    // Shadow Book Data (Automated VCP Strategy Engine)
    val shadowTrackerObj = statusJson?.optJSONObject("shadow_tracker")
    val shadowSummary = shadowTrackerObj?.optJSONObject("summary")
    val shadowItemsArr = shadowTrackerObj?.optJSONArray("items") ?: JSONArray()
    val shadowList = remember(shadowItemsArr) {
        (0 until shadowItemsArr.length()).map { shadowItemsArr.getJSONObject(it) }
    }

    val openShadowList = remember(shadowList) {
        shadowList.filter { it.optString("status") != "STOPPED_OUT" }
    }
    val inBuyZoneShadowList = remember(shadowList) {
        shadowList.filter { it.optString("status") == "IN_BUY_ZONE" }
    }
    val winningShadowList = remember(shadowList) {
        shadowList.filter { it.optDouble("current_pnl_pct", 0.0) > 0.0 && it.optString("status") != "PENDING" }
    }
    val closedShadowList = remember(shadowList) {
        shadowList.filter { it.optString("status") == "STOPPED_OUT" }
    }

    val displayedShadowList = remember(shadowList, shadowFilter) {
        when (shadowFilter) {
            "BUY_ZONE" -> inBuyZoneShadowList
            "WINNING" -> winningShadowList
            "CLOSED" -> closedShadowList
            "ALL" -> shadowList
            else -> openShadowList
        }
    }

    val shadowInvested = remember(openShadowList) {
        openShadowList.sumOf { it.optDouble("invested", 100000.0) }
    }
    val shadowCurrent = remember(openShadowList) {
        openShadowList.sumOf { it.optDouble("current_val", 100000.0) }
    }
    val shadowPnl = shadowCurrent - shadowInvested
    val shadowPnlPct = if (shadowInvested > 0) (shadowPnl / shadowInvested) * 100.0 else 0.0

    val winRate = shadowSummary?.optDouble("win_rate", 0.0) ?: 0.0
    val avgReturn = shadowSummary?.optDouble("avg_return", 0.0) ?: 0.0

    // Legacy / Capital Data
    val mockPortfolio = statusJson?.optJSONObject("portfolio")
    val cash = mockPortfolio?.optDouble("cash", 0.0) ?: 0.0
    val exposurePct = mockPortfolio?.optDouble("exposure_pct", 0.0) ?: 0.0

    val greenColor = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
    val redColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)

    fun openTradingView(sym: String) {
        com.vcp.trading.ui.openTradingViewExternal(context, sym)
    }

    fun updateRealTradeParams(tid: Int, newStop: Double, targetPct: Double?) {
        scope.launch(Dispatchers.IO) {
            try {
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                appEntry.callAttr("update_real_trade", dataDir.absolutePath, tid, newStop, targetPct)
                DriveSyncManager.pushIfEnabledAsync(context, "update_real_trade")
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Updated Stop / Target!", Toast.LENGTH_SHORT).show()
                    editingRealTrade = null
                    selectedHolding = null
                    onRefresh()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Error updating: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun partialSellRealTrade(tid: Int, sellQty: Int, sellPrice: Double, reason: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                appEntry.callAttr("partial_sell_real_trade", dataDir.absolutePath, tid, sellQty, sellPrice, reason)
                DriveSyncManager.pushIfEnabledAsync(context, "partial_sell_real_trade")
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Recorded partial sell ($sellQty sh)!", Toast.LENGTH_SHORT).show()
                    partialSellingTrade = null
                    selectedHolding = null
                    onRefresh()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Error selling partial: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun closeRealTrade(tid: Int, exitPrice: Double, reason: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                appEntry.callAttr("close_real_trade", dataDir.absolutePath, tid, "", exitPrice, reason)
                DriveSyncManager.pushIfEnabledAsync(context, "close_real_trade")
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Closed real trade!", Toast.LENGTH_SHORT).show()
                    closingTrade = null
                    selectedHolding = null
                    onRefresh()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Error closing: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            if (mode == "shadow") {
                TabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = {
                            Text(
                                "Shadow Book (${openShadowList.size})",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = {
                            Text(
                                "Capital & Stats",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    )
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (mode == "shadow" && selectedTab == 0) {
                // SHADOW BOOK TAB (Automated Strategy Engine - ₹1 Lakh / setup)
                LazyColumn(
                    modifier = Modifier.fillMaxSize()
                ) {
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isDark) Color(0xFF1E2225) else Color(0xFFF1F3F5)
                            )
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column {
                                        Text(
                                            "Shadow Invested (Open)",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            "₹${fmtIn(shadowInvested, 0)}",
                                            fontSize = 17.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text(
                                            "Current Value",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            "₹${fmtIn(shadowCurrent, 0)}",
                                            fontSize = 17.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(10.dp))
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                                Spacer(modifier = Modifier.height(8.dp))

                                val sClosedRealized = closedShadowList.sumOf { it.optDouble("pnl_amount", 0.0) }
                                val sNetTotal = shadowPnl + sClosedRealized
                                val pnlPrefix = if (shadowPnl >= 0) "+" else "-"
                                val pnlTextColor = if (shadowPnl >= 0) greenColor else redColor
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "Open Shadow P&L",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            "$pnlPrefix₹${fmtIn(kotlin.math.abs(shadowPnl), 0)}",
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = pnlTextColor,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                        Surface(
                                            color = pnlTextColor.copy(alpha = 0.16f),
                                            shape = RoundedCornerShape(4.dp)
                                        ) {
                                            Text(
                                                "${if (shadowPnlPct >= 0) "+" else ""}${String.format("%.2f", shadowPnlPct)}%",
                                                color = pnlTextColor,
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    "Realized (${closedShadowList.size} closed): ${if (sClosedRealized >= 0) "+" else "-"}₹${fmtIn(kotlin.math.abs(sClosedRealized), 0)}  •  Net: ${if (sNetTotal >= 0) "+" else "-"}₹${fmtIn(kotlin.math.abs(sNetTotal), 0)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (sNetTotal >= 0) greenColor else redColor
                                )
                            }
                        }
                    }

                    stickyHeader {
                        // Shadow Book Filter Chips
                        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxWidth()) {
                            LazyRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                item {
                                    FilterChip(
                                        selected = shadowFilter == "OPEN",
                                        onClick = { shadowFilter = "OPEN" },
                                        label = { Text("Open (${openShadowList.size})", fontSize = 12.sp) }
                                    )
                                }
                                item {
                                    FilterChip(
                                        selected = shadowFilter == "BUY_ZONE",
                                        onClick = { shadowFilter = "BUY_ZONE" },
                                        label = { Text("In Buy Zone (${inBuyZoneShadowList.size})", fontSize = 12.sp) }
                                    )
                                }
                                item {
                                    FilterChip(
                                        selected = shadowFilter == "WINNING",
                                        onClick = { shadowFilter = "WINNING" },
                                        label = { Text("Winning (${winningShadowList.size})", fontSize = 12.sp) }
                                    )
                                }
                                item {
                                    FilterChip(
                                        selected = shadowFilter == "CLOSED",
                                        onClick = { shadowFilter = "CLOSED" },
                                        label = { Text("Closed (${closedShadowList.size})", fontSize = 12.sp) }
                                    )
                                }
                                item {
                                    FilterChip(
                                        selected = shadowFilter == "ALL",
                                        onClick = { shadowFilter = "ALL" },
                                        label = { Text("All (${shadowList.size})", fontSize = 12.sp) }
                                    )
                                }
                            }
                        }
                    }

                    if (displayedShadowList.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "No setups found under '$shadowFilter' filter.",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else {
                        items(
                            items = displayedShadowList,
                            key = { "shadow_${it.optString("symbol")}_${it.optString("signal_date")}" }
                        ) { item ->
                            val sym = item.optString("symbol")
                            ShadowHoldingItemRow(
                                item = item,
                                isDark = isDark,
                                onClick = { selectedShadowItem = item },
                                onOpenLiveChart = { viewingChartFor = item },
                                onOpenTradingView = { openTradingView(sym) }
                            )
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                                thickness = 0.5.dp
                            )
                        }
                    }
                }

            } else if (mode == "real") {
                // REAL TRADES TAB (User's actual broker money)
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 96.dp)
                ) {
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isDark) Color(0xFF1E2225) else Color(0xFFF1F3F5)
                            )
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                            Text(
                                                "Invested",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 10.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Icon(
                                                if (privacyMode) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                                contentDescription = if (privacyMode) "Show Amounts" else "Hide Amounts",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier
                                                    .size(14.dp)
                                                    .clickable {
                                                        privacyMode = !privacyMode
                                                        vcpPrefs.edit().putBoolean("portfolio_privacy_mode", privacyMode).apply()
                                                    }
                                            )
                                        }
                                        Text(
                                            fmtCurrencyOrMasked(realInvested, 0, "", privacyMode),
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text(
                                            "Current",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            fmtCurrencyOrMasked(realCurrent, 0, "", privacyMode),
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(6.dp))
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                                Spacer(modifier = Modifier.height(6.dp))

                                val pnlPrefix = if (realPnl >= 0) "+" else ""
                                val pnlTextColor = if (realPnl >= 0) greenColor else redColor
                                val dayPrefix = if (realDayPnl >= 0) "+" else ""
                                val dayColor = if (realDayPnl >= 0) greenColor else redColor
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Text("P&L", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(
                                            fmtCurrencyOrMasked(realPnl, 0, pnlPrefix, privacyMode),
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false,
                                            color = pnlTextColor
                                        )
                                        Text(
                                            "($pnlPrefix${String.format("%.2f", realPnlPct)}%)",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            softWrap = false,
                                            color = pnlTextColor
                                        )
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("Day", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(
                                            "${fmtCurrencyOrMasked(realDayPnl, 0, dayPrefix, privacyMode)} ($dayPrefix${String.format("%.2f", realDayPnlPct)}%)",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            softWrap = false,
                                            color = dayColor
                                        )
                                    }
                                }
                                val openRiskInr = realPortfolio?.optDouble("open_risk_inr", 0.0) ?: 0.0
                                val openRiskPct = realPortfolio?.optDouble("open_risk_pct", 0.0) ?: 0.0
                                if (openRiskInr > 0) {
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        "At Risk to SL: ${fmtCurrencyOrMasked(openRiskInr, 0, "", privacyMode)} (${String.format("%.2f", openRiskPct)}% of cap)",
                                        fontSize = 10.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                                val topSectors = realPortfolio?.optJSONArray("top_sectors")
                                if (topSectors != null && topSectors.length() > 0) {
                                    val secSummary = (0 until minOf(3, topSectors.length())).mapNotNull { idx ->
                                        val so = topSectors.optJSONObject(idx) ?: return@mapNotNull null
                                        val sn = so.optString("sector", "")
                                        val sp = so.optDouble("pct", 0.0)
                                        if (sn.isNotBlank() && sp > 0) "$sn ${sp.toInt()}%" else null
                                    }.joinToString(" · ")
                                    if (secSummary.isNotBlank()) {
                                        Text(
                                            "Sectors: $secSummary",
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(7.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            if (!KiteConnectService.isSessionValidToday(context) && !KiteConnectService.hasAutoLoginCredentials(context)) {
                                                if (KiteConnectService.getApiKey(context).isBlank()) {
                                                    Toast.makeText(context, "Set Kite API Key in Settings first.", Toast.LENGTH_LONG).show()
                                                } else {
                                                    showKiteLoginDialog = true
                                                }
                                            } else if (!isSyncingKite) {
                                                isSyncingKite = true
                                                scope.launch {
                                                    val res = KiteConnectService.syncHoldingsToDb(context)
                                                    isSyncingKite = false
                                                    res.onSuccess { js ->
                                                        val addCnt = js.optJSONArray("added")?.length() ?: 0
                                                        val updCnt = js.optJSONArray("updated")?.length() ?: 0
                                                        val tot = js.optInt("total_kite", 0)
                                                        Toast.makeText(context, "Kite synced: $tot holdings (+$addCnt new, $updCnt updated)", Toast.LENGTH_LONG).show()
                                                        onRefresh()
                                                    }.onFailure { err ->
                                                        Toast.makeText(context, err.message ?: "Kite sync failed", Toast.LENGTH_LONG).show()
                                                    }
                                                }
                                            }
                                        },
                                        enabled = !isSyncingKite,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        modifier = Modifier.height(32.dp)
                                    ) {
                                        Text(if (isSyncingKite) "Syncing…" else "↻ Sync Kite", fontSize = 11.5.sp)
                                    }
                                    if (realHoldings.length() > 0) {
                                        Button(
                                            onClick = {
                                                if (!isRunningRealAi) {
                                                    isRunningRealAi = true
                                                    bridge.realHoldingsAiReview("") { isRunningRealAi = false }
                                                }
                                            },
                                            enabled = !isRunningRealAi,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.weight(1f).height(32.dp)
                                        ) {
                                            if (isRunningRealAi) {
                                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                                                Spacer(modifier = Modifier.width(6.dp))
                                            }
                                            Text(if (isRunningRealAi) "Analyzing..." else "✨ AI Review", fontSize = 11.5.sp, maxLines = 1)
                                        }
                                        OutlinedButton(
                                            onClick = { bridge.exportRealPromptAndShare("") },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Text("Prompt", fontSize = 11.5.sp)
                                        }
                                        OutlinedButton(
                                            onClick = { showReportsDialog = true },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Text("📋 Reports", fontSize = 11.5.sp, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // AI Holdings Advice + Exit / Trim Alerts & Capital Rotation Swap Advisor
                    val aiBriefObj = statusJson?.optJSONObject("ai_brief")
                    val aiPortfolioAdvice = aiBriefObj?.optString("portfolio_advice", "")?.takeIf { it != "null" && it.isNotBlank() } ?: ""
                    val aiBriefDate = aiBriefObj?.optString("review_date", "")?.takeIf { it != "null" } ?: ""
                    if (aiPortfolioAdvice.isNotBlank()) {
                        item {
                            var aiAdviceExpanded by remember { mutableStateOf(false) }
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 3.dp)
                                    .clickable { aiAdviceExpanded = !aiAdviceExpanded },
                                shape = RoundedCornerShape(10.dp),
                                border = androidx.compose.foundation.BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isDark) Color(0xFF141E2B) else Color(0xFFEAF2FD)
                                )
                            ) {
                                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = if (aiAdviceExpanded) 10.dp else 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        "${if (aiAdviceExpanded) "▾" else "▸"} 💼 AI Holdings Advice${if (aiBriefDate.isNotBlank()) " ($aiBriefDate)" else ""}",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
                                    )
                                    if (aiAdviceExpanded) {
                                        val bulletArr = aiBriefObj?.optJSONArray("advice_bullets")
                                        val bullets = if (bulletArr != null && bulletArr.length() > 0) {
                                            (0 until bulletArr.length()).map { bulletArr.optString(it) }
                                        } else splitAiBullets(aiPortfolioAdvice)
                                        val primaryClr = MaterialTheme.colorScheme.primary
                                        bullets.forEach { b ->
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text("•", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = primaryClr)
                                                Text(
                                                    highlightAiText(b, isDark, primaryClr),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    lineHeight = 18.sp,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val dismissNews: (String) -> Unit = { th ->
                        if (th.isNotBlank()) {
                            dismissedCriticalHashes = dismissedCriticalHashes + th
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    runCatching {
                                        Python.getInstance().getModule("app_entry")
                                            .callAttr("dismiss_critical_news", VcpApp.getDataDir(context).absolutePath, th)
                                    }
                                }
                                DriveSyncManager.pushIfEnabledAsync(context, "news_dismiss")
                                onRefresh()
                            }
                        }
                    }

                    // Merged Holdings News & Critical Alerts (CRIT items first, deduplicated by title_hash)
                    val visibleCritNews = (0 until criticalNewsAlerts.length())
                        .map { criticalNewsAlerts.getJSONObject(it) }
                        .filter {
                            it.optString("scope", "HOLDING").uppercase() == "HOLDING" &&
                                it.optString("title_hash", "") !in dismissedCriticalHashes
                        }
                        .map { JSONObject(it.toString()).put("_is_crit", true) }
                    val critHashes = visibleCritNews.mapNotNull { it.optString("title_hash", "").takeIf { h -> h.isNotBlank() } }.toSet()
                    val realNewsList = (0 until realNews.length())
                        .map { realNews.getJSONObject(it) }
                        .filter {
                            val th = it.optString("title_hash", "")
                            th !in dismissedCriticalHashes && th !in critHashes
                        }
                    val showNewsBanners = statusJson?.optJSONObject("notification_prefs")?.optBoolean("show_news_banners", true) ?: true
                    val mergedHoldingsNews = visibleCritNews + realNewsList
                    if (showNewsBanners && mergedHoldingsNews.isNotEmpty()) {
                        item {
                            GroupedNewsCard(
                                titlePrefix = if (visibleCritNews.isNotEmpty()) "🚨 Holdings News & Critical Alerts" else "📰 Breaking News on Holdings",
                                items = mergedHoldingsNews,
                                containerColor = if (isDark) Color(0xFF17202A) else Color(0xFFEAF2F8),
                                titleColor = if (visibleCritNews.isNotEmpty()) redColor else MaterialTheme.colorScheme.primary,
                                greenColor = greenColor,
                                redColor = redColor,
                                showScopeBadge = false,
                                neutralTag = "• NEWS",
                                neutralColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                onDismissItem = dismissNews,
                                onOpenLink = { link ->
                                    if (link.startsWith("http")) {
                                        readingArticle = "Stock News" to link
                                    }
                                },
                                horizontalPadding = 12.dp,
                                defaultCollapsed = true
                            )
                        }
                    }

                    // Exit / Trim Alerts & Capital Rotation Swap Advisor
                    val visibleRealAlerts = (0 until realAlerts.length())
                        .map { realAlerts.getJSONObject(it) }
                        .filter { al ->
                            val k = "${al.optString("symbol")}:${al.optString("type")}"
                            k !in dismissedAlerts
                        }
                    if (visibleRealAlerts.isNotEmpty() || swapSuggestions.length() > 0) {
                        item {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(10.dp),
                                border = androidx.compose.foundation.BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isDark) Color(0xFF282012) else Color(0xFFFFF8E1)
                                )
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (visibleRealAlerts.isNotEmpty()) {
                                        Text("⚡ Action Required on Holdings", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFFEB5757))
                                        visibleRealAlerts.forEach { al ->
                                            val k = "${al.optString("symbol")}:${al.optString("type")}"
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.Top
                                            ) {
                                                Text(
                                                    "• ${al.optString("symbol")}: ${al.optString("message")}",
                                                    fontSize = 11.5.sp,
                                                    modifier = Modifier.weight(1f).padding(end = 6.dp)
                                                )
                                                Box(
                                                    modifier = Modifier
                                                        .size(36.dp)
                                                        .clickable {
                                                            val a = (2..9).random()
                                                            val b = (2..9).random()
                                                            dismissMathInput = ""
                                                            dismissMathError = null
                                                            confirmingDismissAlert = Triple(k, a, b)
                                                        },
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Text("✕", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                            }
                                        }
                                    }
                                    if (swapSuggestions.length() > 0) {
                                        Text("⚖️ Capital Swap Suggestions", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFAB219))
                                        for (i in 0 until swapSuggestions.length()) {
                                            val sw = swapSuggestions.getJSONObject(i)
                                            val closeSym = sw.optString("close_symbol")
                                            val closeTid = sw.optInt("close_trade_id", 0)
                                            Text(sw.optString("reason", ""), fontSize = 11.5.sp)
                                            val matchHolding = (0 until realHoldings.length())
                                                .map { realHoldings.getJSONObject(it) }
                                                .firstOrNull { it.optInt("id", -1) == closeTid }
                                            if (matchHolding != null) {
                                                OutlinedButton(
                                                    onClick = { closingTrade = matchHolding },
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                                    modifier = Modifier.height(28.dp)
                                                ) {
                                                    Text("Close $closeSym", fontSize = 11.sp, color = redColor)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (realHoldings.length() == 0) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "No real trades logged yet.\nTap '+' below or '↻ Sync Kite' above to import holdings.",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )
                            }
                        }
                    } else {
                        val allRealItems = (0 until realHoldings.length()).map { realHoldings.getJSONObject(it) }
                        fun resolveEffAction(h: JSONObject): String {
                            val eff = h.optString("effective_action", "").uppercase()
                            if (eff.isNotBlank()) return eff
                            if (h.optString("advice_type", "").uppercase() == "EXIT") return "EXIT"
                            val ar = h.optJSONObject("ai_review")?.optString("action", "")?.uppercase() ?: ""
                            val raw = ar.ifBlank { h.optString("advice_type", "HOLD").uppercase() }
                            return when (raw) {
                                "EXIT", "SELL" -> "EXIT"
                                "RAISE_STOP", "STOP_MOVE", "MOVE_STOP" -> "RAISE_STOP"
                                "PARTIAL_TRIM", "BOOK_PROFIT", "TRIM" -> "PARTIAL_TRIM"
                                "ADD_MORE", "PYRAMID" -> "ADD_MORE"
                                else -> "HOLD"
                            }
                        }
                        fun actUrgencyRank(act: String): Int = when (act) {
                            "EXIT" -> 0
                            "RAISE_STOP" -> 1
                            "PARTIAL_TRIM" -> 2
                            "ADD_MORE" -> 3
                            else -> 4
                        }
                        val sortedRealItems = allRealItems.sortedWith(
                            compareBy<JSONObject>({ actUrgencyRank(resolveEffAction(it)) }, { -it.optDouble("pnl_pct", 0.0) })
                        )
                        val exitCnt = sortedRealItems.count { resolveEffAction(it) == "EXIT" }
                        val stopCnt = sortedRealItems.count { resolveEffAction(it) == "RAISE_STOP" }
                        val trimCnt = sortedRealItems.count { resolveEffAction(it) == "PARTIAL_TRIM" }
                        val addCnt = sortedRealItems.count { resolveEffAction(it) == "ADD_MORE" }
                        val holdCnt = sortedRealItems.count { resolveEffAction(it) == "HOLD" }
                        val needActCnt = exitCnt + stopCnt + trimCnt + addCnt

                        stickyHeader {
                            val filterChips = buildList {
                                add("ALL" to "All (${sortedRealItems.size})")
                                if (needActCnt > 0) add("NEEDS_ACTION" to "⚡ Action ($needActCnt)")
                                if (exitCnt > 0) add("EXIT" to "🚨 Exit ($exitCnt)")
                                if (stopCnt > 0) add("RAISE_STOP" to "🛡 Stop ($stopCnt)")
                                if (trimCnt > 0) add("PARTIAL_TRIM" to "💰 Profit ($trimCnt)")
                                if (addCnt > 0) add("ADD_MORE" to "➕ Add ($addCnt)")
                                add("HOLD" to "✓ Hold ($holdCnt)")
                            }
                            Surface(
                                color = MaterialTheme.colorScheme.background,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                androidx.compose.foundation.lazy.LazyRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    items(filterChips) { (key, label) ->
                                        FilterChip(
                                            selected = actionFilter == key,
                                            onClick = { actionFilter = key },
                                            label = { Text(label, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold) }
                                        )
                                    }
                                }
                            }
                        }

                        val filteredRealItems = sortedRealItems.filter { h ->
                            val ea = resolveEffAction(h)
                            when (actionFilter) {
                                "NEEDS_ACTION" -> ea != "HOLD"
                                "ALL" -> true
                                else -> ea == actionFilter
                            }
                        }

                        items(
                            items = filteredRealItems,
                            key = { "real_${it.optString("symbol")}" }
                        ) { item ->
                            HoldingItemRow(
                                item = item,
                                isDark = isDark,
                                privacyMode = privacyMode,
                                onToggleFavorite = {
                                    val sym = item.optString("symbol", "").uppercase()
                                    if (sym.isNotBlank()) {
                                        scope.launch(Dispatchers.IO) {
                                            runCatching {
                                                val snap = JSONObject()
                                                    .put("symbol", sym)
                                                    .put("close", item.optDouble("ltp", 0.0))
                                                    .put("stop", item.optDouble("stop", 0.0))
                                                    .put("rs", item.optDouble("rs", 0.0))
                                                    .put("action", "HOLDING")
                                                val res = JSONObject(
                                                    Python.getInstance().getModule("app_entry")
                                                        .callAttr("toggle_favorite", VcpApp.getDataDir(context).absolutePath, sym, "PORTFOLIO", snap.toString())
                                                        .toString()
                                                )
                                                DriveSyncManager.pushIfEnabledAsync(context, "favorite_toggle")
                                                val isFav = res.optBoolean("is_favorite", false)
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(context, if (isFav) "★ Added $sym to Favourites" else "Removed $sym from Favourites", Toast.LENGTH_SHORT).show()
                                                    onRefresh()
                                                }
                                            }
                                        }
                                    }
                                },
                                onEditNote = { editingNoteFor = item.optString("symbol", "") to item.optString("user_note", "") },
                                onCreateAlert = { alertingStock = item.optString("symbol", "") to item.optDouble("ltp", 0.0) },
                                onQuickAddGtt = {
                                    val hSym = item.optString("symbol", "")
                                    val hLtp = item.optDouble("ltp", 0.0)
                                    val hStop = item.optDouble("stop", 0.0)
                                    kitePrefill = KiteOrderPrefill(
                                        symbol = hSym,
                                        transactionType = "SELL",
                                        qty = item.optInt("qty", 1),
                                        price = hLtp,
                                        stopPrice = if (hStop > 0) hStop else (hLtp * 0.92),
                                        stopLimit = if (hStop > 0) hStop else 0.0,
                                        gttOnly = true,
                                        tradeId = item.optInt("id", 0)
                                    )
                                },
                                onClick = { selectedHolding = item }
                            )
                        }
                    }

                    val postExitArr = statusJson?.optJSONArray("post_exit_tracking") ?: JSONArray()
                    item(key = "post_exit_tracker_card") {
                        var peExpanded by remember { mutableStateOf(false) }
                        var peRefreshAttempted by remember { mutableStateOf(false) }
                        val peList = (0 until postExitArr.length()).map { postExitArr.getJSONObject(it) }
                        LaunchedEffect(peExpanded, peList.size) {
                            if (peExpanded && !peRefreshAttempted && peList.any { it.optString("status", "ACTIVE") == "ACTIVE" }) {
                                peRefreshAttempted = true
                                withContext(Dispatchers.IO) {
                                    runCatching {
                                        Python.getInstance().getModule("app_entry")
                                            .callAttr("refresh_post_exit_prices", dataDir.absolutePath)
                                        withContext(Dispatchers.Main) { onRefresh() }
                                    }
                                }
                            }
                        }
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable { peExpanded = !peExpanded },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        "🔭 Post-Exit Tracker (${peList.size})",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.5.sp
                                    )
                                    Text(
                                        if (peExpanded) "Collapse ▲" else "Expand ▼",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (peExpanded) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    if (peList.isEmpty()) {
                                        Text(
                                            "No closed Real trades tracked yet. Completely exited Real trades auto-track here for 30 days.",
                                            fontSize = 11.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    } else {
                                        peList.forEachIndexed { idx, pe ->
                                            if (idx > 0) {
                                                HorizontalDivider(
                                                    modifier = Modifier.padding(vertical = 8.dp),
                                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                                )
                                            }
                                            val peId = pe.optInt("id", 0)
                                            val peSym = pe.optString("symbol", "")
                                            val exDate = pe.optString("exit_date", "")
                                            val exPx = pe.optDouble("exit_price", 0.0)
                                            val curPx = pe.optDouble("last_price", exPx)
                                            val chgPct = pe.optDouble("change_pct", 0.0)
                                            val deltaInr = pe.optDouble("delta_inr", 0.0)
                                            val hiPx = pe.optDouble("high_after_exit", curPx)
                                            val loPx = pe.optDouble("low_after_exit", curPx)
                                            val hiPct = pe.optDouble("high_pct", 0.0)
                                            val loPct = pe.optDouble("low_pct", 0.0)
                                            val daysElapsed = pe.optInt("days_elapsed", 0)
                                            val peStatus = pe.optString("status", "ACTIVE")
                                            val verdict = pe.optString("verdict", "FLAT")
                                            val vColor = when (verdict) {
                                                "GOOD EXIT" -> greenColor
                                                "SOLD EARLY" -> if (isDark) Color(0xFFFBBF24) else Color(0xFFB45309)
                                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                            val ifHeldColor = if (chgPct > 0.0) greenColor else if (chgPct < 0.0) redColor else MaterialTheme.colorScheme.onSurfaceVariant
                                            Column(modifier = Modifier.fillMaxWidth()) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.SpaceBetween
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                        modifier = Modifier.weight(1f)
                                                    ) {
                                                        Text(peSym, fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                                                        Surface(
                                                            shape = RoundedCornerShape(4.dp),
                                                            color = vColor.copy(alpha = 0.16f)
                                                        ) {
                                                            Text(
                                                                verdict,
                                                                fontSize = 9.5.sp,
                                                                fontWeight = FontWeight.Bold,
                                                                color = vColor,
                                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                                            )
                                                        }
                                                        Text(
                                                            if (peStatus == "DONE") "30d Done" else "Day $daysElapsed/30",
                                                            fontSize = 10.sp,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                                    ) {
                                                        if (isKiteChartEnabled(context)) {
                                                            Surface(
                                                                onClick = { openKiteChart(context, scope, peSym) },
                                                                shape = RoundedCornerShape(6.dp),
                                                                color = Color.Transparent,
                                                                border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                                                            ) {
                                                                Text(
                                                                    "📈 Kite",
                                                                    fontSize = 10.sp,
                                                                    fontWeight = FontWeight.Medium,
                                                                    color = MaterialTheme.colorScheme.onSurface,
                                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                                )
                                                            }
                                                        }
                                                        Surface(
                                                            onClick = { openTradingView(peSym) },
                                                            shape = RoundedCornerShape(6.dp),
                                                            color = Color.Transparent,
                                                            border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                                                        ) {
                                                            Text(
                                                                "TV",
                                                                fontSize = 10.sp,
                                                                fontWeight = FontWeight.SemiBold,
                                                                color = MaterialTheme.colorScheme.primary,
                                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                            )
                                                        }
                                                        Box(
                                                            modifier = Modifier
                                                                .size(26.dp)
                                                                .clickable {
                                                                    if (peId > 0) bridge.deletePostExitTracking(peId)
                                                                },
                                                            contentAlignment = Alignment.Center
                                                        ) {
                                                            Text("✕", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                        }
                                                    }
                                                }
                                                Spacer(modifier = Modifier.height(3.dp))
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        "Sold $exDate @ ₹${fmtIn(exPx)} → ₹${fmtIn(curPx)}",
                                                        fontSize = 11.sp,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                                                        maxLines = 1,
                                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                                    )
                                                    Text(
                                                        "${if (chgPct >= 0) "+" else ""}${String.format("%.1f", chgPct)}% (${if (deltaInr >= 0) "+" else ""}₹${fmtIn(deltaInr)})",
                                                        fontSize = 11.5.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = ifHeldColor,
                                                        maxLines = 1,
                                                        softWrap = false
                                                    )
                                                }
                                                Text(
                                                    "Post-exit range: L ₹${fmtIn(loPx)} (${if (loPct >= 0) "+" else ""}${String.format("%.1f", loPct)}%) · H ₹${fmtIn(hiPx)} (${if (hiPct >= 0) "+" else ""}${String.format("%.1f", hiPct)}%)",
                                                    fontSize = 10.5.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

            } else {
                // Capital & Strategy Stats Tab (Real Post-Close + VCP Edge Breakdown)
                val analytics = statusJson?.optJSONObject("strategy_analytics")
                val rStats = analytics?.optJSONObject("real")
                val sStats = analytics?.optJSONObject("shadow")
                val closedRealArr = rStats?.optJSONArray("closed_trades") ?: JSONArray()
                val byVcpArr = sStats?.optJSONArray("by_vcp_score") ?: JSONArray()
                val byRegArr = sStats?.optJSONArray("by_regime") ?: JSONArray()

                val realizedPnl = rStats?.optDouble("realized_pnl", 0.0) ?: 0.0
                val openUnrealizedPnl = rStats?.optDouble("open_unrealized_pnl", realPnl) ?: realPnl
                val netTotalPnl = rStats?.optDouble("net_total_pnl", realizedPnl + openUnrealizedPnl) ?: (realizedPnl + openUnrealizedPnl)
                val rClosedCount = rStats?.optInt("closed_count", 0) ?: 0
                val rWinCount = rStats?.optInt("win_count", 0) ?: 0
                val rLossCount = rStats?.optInt("loss_count", 0) ?: 0
                val rWinRate = rStats?.optDouble("win_rate", 0.0) ?: 0.0
                val rPf = rStats?.optDouble("profit_factor", 0.0) ?: 0.0
                val rAvgWin = rStats?.optDouble("avg_win", 0.0) ?: 0.0
                val rAvgLoss = rStats?.optDouble("avg_loss", 0.0) ?: 0.0
                val rAvgR = rStats?.optDouble("avg_r", 0.0) ?: 0.0
                val rAvgDays = rStats?.optDouble("avg_hold_days", 0.0) ?: 0.0

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1))
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text("💼 Real Trades Performance (Post-Close)", fontWeight = FontWeight.Bold, fontSize = 15.5.sp)
                                Spacer(modifier = Modifier.height(10.dp))
                                DetailRow("Total Realized P&L (Closed + Partial)", "${if (realizedPnl >= 0) "+" else ""}₹${fmtIn(realizedPnl)}")
                                DetailRow("Open Unrealized P&L", "${if (openUnrealizedPnl >= 0) "+" else ""}₹${fmtIn(openUnrealizedPnl)}")
                                DetailRow("Net Total P&L", "${if (netTotalPnl >= 0) "+" else ""}₹${fmtIn(netTotalPnl)}")
                                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                                DetailRow("Closed Trades", "$rClosedCount (${rWinCount}W / ${rLossCount}L)")
                                DetailRow("Real Win Rate", "${rWinRate}%")
                                DetailRow("Profit Factor", if (rPf >= 99.0) "∞" else "$rPf")
                                DetailRow("Avg Win / Avg Loss", "+₹${fmtIn(rAvgWin, 0)} / ₹${fmtIn(rAvgLoss, 0)}")
                                DetailRow("Avg R-Multiple / Hold Days", "${if (rAvgR >= 0) "+" else ""}${rAvgR}R · ${rAvgDays}d")
                                rStats?.optJSONObject("best_trade")?.let { bt ->
                                    DetailRow("Best Closed Trade", "${bt.optString("symbol")} (+₹${fmtIn(bt.optDouble("pnl", 0.0), 0)})")
                                }
                                rStats?.optJSONObject("worst_trade")?.let { wt ->
                                    DetailRow("Worst Closed Trade", "${wt.optString("symbol")} (₹${fmtIn(wt.optDouble("pnl", 0.0), 0)})")
                                }
                            }
                        }
                    }

                    if (closedRealArr.length() > 0) {
                        item {
                            Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1))
                        ) {
                                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("📜 Closed Real Trades (${closedRealArr.length()})", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                    for (i in 0 until closedRealArr.length()) {
                                        val ct = closedRealArr.getJSONObject(i)
                                        val cpnl = ct.optDouble("realized_pnl", 0.0)
                                        val cCol = if (cpnl >= 0) greenColor else redColor
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    "${ct.optString("symbol")} (${ct.optString("exit_reason", "CLOSED")})",
                                                    fontWeight = FontWeight.SemiBold,
                                                    fontSize = 13.sp
                                                )
                                                Text(
                                                    "${ct.optString("entry_date")} → ${ct.optString("exit_date")} · ₹${fmtIn(ct.optDouble("entry_price", 0.0), 1)} → ₹${fmtIn(ct.optDouble("exit_price", 0.0), 1)}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            Column(horizontalAlignment = Alignment.End) {
                                                Text(
                                                    "${if (cpnl >= 0) "+" else ""}₹${fmtIn(cpnl, 0)}",
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 13.sp,
                                                    color = cCol
                                                )
                                                if (!ct.isNull("r_multiple")) {
                                                    val cr = ct.optDouble("r_multiple", 0.0)
                                                    Text(
                                                        "${if (cr >= 0) "+" else ""}${cr}R",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = cCol
                                                    )
                                                }
                                            }
                                        }
                                        if (i < closedRealArr.length() - 1) {
                                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1))
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                val sRealized = sStats?.optDouble("realized_pnl", 0.0) ?: 0.0
                                val sOpenUnrealized = sStats?.optDouble("open_unrealized_pnl", shadowPnl) ?: shadowPnl
                                val sNetTotal = sStats?.optDouble("net_total_pnl", sRealized + sOpenUnrealized) ?: (sRealized + sOpenUnrealized)
                                val sClosedCnt = sStats?.optInt("closed_count", closedShadowList.size) ?: closedShadowList.size
                                Text("📊 VCP Strategy Edge (Shadow)", fontWeight = FontWeight.Bold, fontSize = 15.5.sp)
                                Spacer(modifier = Modifier.height(10.dp))
                                DetailRow("Shadow Realized P&L ($sClosedCnt closed)", "${if (sRealized >= 0) "+" else ""}₹${fmtIn(sRealized)}")
                                DetailRow("Shadow Open Unrealized P&L", "${if (sOpenUnrealized >= 0) "+" else ""}₹${fmtIn(sOpenUnrealized)}")
                                DetailRow("Shadow Net Total P&L", "${if (sNetTotal >= 0) "+" else ""}₹${fmtIn(sNetTotal)}")
                                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                                DetailRow("Win Rate (Triggered)", "${sStats?.optDouble("win_rate", winRate) ?: winRate}% (${sStats?.optInt("win_count", 0) ?: 0}W / ${sStats?.optInt("loss_count", 0) ?: 0}L)")
                                DetailRow("Avg Yield / Setup", "${if (avgReturn >= 0) "+" else ""}${sStats?.optDouble("avg_return_pct", avgReturn) ?: avgReturn}%")
                                DetailRow("Expectancy / Profit Factor", "${sStats?.optDouble("expectancy_r", 0.0) ?: 0.0}R · PF ${sStats?.optDouble("profit_factor", 0.0) ?: 0.0}")
                                DetailRow("Triggered / Pending", "${sStats?.optInt("triggered_count", 0) ?: 0} triggered · ${sStats?.optInt("pending_count", 0) ?: 0} pending")
                                DetailRow("Setups in Safe Buy Zone", "${inBuyZoneShadowList.size}")
                                sStats?.optJSONObject("best_setup")?.let { bs ->
                                    DetailRow("Best Setup", "${bs.optString("symbol")} (+${bs.optDouble("pnl_pct", 0.0)}%, +${bs.optDouble("r", 0.0)}R)")
                                }
                                sStats?.optJSONObject("worst_setup")?.let { ws ->
                                    DetailRow("Worst Setup", "${ws.optString("symbol")} (${ws.optDouble("pnl_pct", 0.0)}%, ${ws.optDouble("r", 0.0)}R)")
                                }
                            }
                        }
                    }

                    if (byVcpArr.length() > 0 || byRegArr.length() > 0) {
                        item {
                            Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1))
                        ) {
                                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("🎯 Edge by VCP Score & Regime", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                    for (i in 0 until byVcpArr.length()) {
                                        val row = byVcpArr.getJSONObject(i)
                                        DetailRow(
                                            "VCP ${row.optInt("vcp_score")}/5 (${row.optInt("count")})",
                                            "${row.optDouble("win_rate")}% win · ${if (row.optDouble("avg_return_pct") >= 0) "+" else ""}${row.optDouble("avg_return_pct")}%"
                                        )
                                    }
                                    if (byVcpArr.length() > 0 && byRegArr.length() > 0) {
                                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                                    }
                                    for (i in 0 until byRegArr.length()) {
                                        val row = byRegArr.getJSONObject(i)
                                        DetailRow(
                                            "${row.optString("regime")} (${row.optInt("count")})",
                                            "${row.optDouble("win_rate")}% win · ${if (row.optDouble("avg_return_pct") >= 0) "+" else ""}${row.optDouble("avg_return_pct")}%"
                                        )
                                    }
                                }
                            }
                        }
                    }

                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1))
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text("Portfolio Liquidity & Benchmark", fontWeight = FontWeight.Bold, fontSize = 15.5.sp)
                                Spacer(modifier = Modifier.height(10.dp))
                                DetailRow("Available Paper Cash", "₹${fmtIn(cash)}")
                                DetailRow("Real Trades Open", "${realHoldings.length()}")
                                DetailRow("Exposure Ratio", "${exposurePct}%")
                                DetailRow("Benchmark (Nifty 500)", "${mockPortfolio?.optDouble("bench_close", 0.0) ?: 0.0}")
                            }
                        }
                    }
                }
            }
        }
    }

    // Shadow Book Detail & Lifecycle Dialog
    selectedShadowItem?.let { s ->
        val sym = s.optString("symbol")
        val status = s.optString("status")
        val pivot = s.optDouble("pivot", 0.0)
        val ltp = s.optDouble("current_price", 0.0)
        val stop = s.optDouble("stop", 0.0)
        val stopPct = s.optDouble("stop_pct", 0.0)
        val currentPnlPct = s.optDouble("current_pnl_pct", 0.0)
        val currentR = s.optDouble("current_r", 0.0)
        val qty = s.optInt("qty", 10)
        val invested = s.optDouble("invested", 100000.0)
        val pnlAmount = s.optDouble("pnl_amount", 0.0)
        val triggerDate = s.optString("trigger_date", s.optString("setup_date", ""))
        val events = s.optJSONArray("lifecycle_events") ?: JSONArray()
        val isNoise = s.optBoolean("is_noise_pullback", false)
        val chartPath = s.optString("chart_path", "")

        val pnlPrefix = if (currentPnlPct >= 0) "+" else ""
        val pnlColor = if (currentPnlPct >= 0) greenColor else redColor
        var showPlanDetails by remember(sym) { mutableStateOf(false) }

        val tpAction = s.optString("action", "")
        val tpOrderSpec = s.optString("order_spec", "")
        val tpTt = s.optString("tt", "")
        val tpRs = s.optDouble("rs_rating", 0.0)
        val tpVcp = s.optInt("vcp_score", 0)
        val tpVolDry = s.optDouble("vol_dryup", 0.0)
        val tpContractions = s.optString("contractions", "")
        val tpBaseDays = s.optInt("base_days", 0)
        val tpWhy = s.optJSONArray("why_bullets") ?: JSONArray()
        val tpCautions = s.optJSONArray("cautions") ?: JSONArray()
        val tpQty = s.optInt("suggested_qty", 0)
        val tpAlloc = s.optDouble("suggested_alloc", 0.0)
        val aiGrade = s.optString("ai_grade", "").let { if (it == "null") "" else it }
        val aiVerdict = s.optString("ai_verdict", "").let { if (it == "null") "" else it }
        val aiCatalyst = s.optString("ai_catalyst", "").let { if (it == "null") "" else it }
        val aiThesis = s.optString("ai_thesis", "").let { if (it == "null") "" else it }
        val aiRisks = s.optString("ai_risks", "").let { if (it == "null") "" else it }

        AlertDialog(
            onDismissRequest = { selectedShadowItem = null },
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(sym, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Badge(
                        containerColor = when (status) {
                            "IN_BUY_ZONE" -> if (isNoise) Color(0xFF1565C0) else Color(0xFF00C087)
                            "EXTENDED" -> Color(0xFFFAB219)
                            "STOPPED_OUT" -> Color(0xFFEB5757)
                            else -> MaterialTheme.colorScheme.surfaceVariant
                        }
                    ) {
                        Text(
                            when {
                                isNoise -> "NOISE PULLBACK"
                                status == "IN_BUY_ZONE" -> "BUY ZONE"
                                status == "EXTENDED" -> "EXTENDED"
                                status == "STOPPED_OUT" -> "STOPPED"
                                else -> status
                            },
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DetailRow("Standard Position", "₹1,00,000 ($qty shares)")
                    DetailRow("Trigger / Pivot", "₹${fmtIn(pivot)}")
                    DetailRow("LTP", "₹${fmtIn(ltp)}")
                    DetailRow("P&L Amount", "$pnlPrefix₹${fmtIn(pnlAmount, 0)}")
                    DetailRow("Yield / Return", "$pnlPrefix${String.format("%.2f", currentPnlPct)}% ($pnlPrefix${String.format("%.2f", currentR)}R)")
                    DetailRow("Stop Loss", "₹${fmtIn(stop)} (-${stopPct}%)")
                    DetailRow("Trigger Date", triggerDate)

                    // Optional Dossier Chart Thumbnail
                    if (chartPath.isNotBlank()) {
                        val chartFile = remember(chartPath) { File(chartPath) }
                        if (chartFile.exists()) {
                            val bitmap = remember(chartFile) { BitmapFactory.decodeFile(chartFile.absolutePath) }
                            if (bitmap != null) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = "VCP Chart",
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(150.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            viewingChartFor = s
                                        },
                                    contentScale = ContentScale.Fit
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "Numbered Lifecycle Events:",
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    (0 until events.length()).forEach { idx ->
                        Text(
                            events.getString(idx),
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 11.sp
                        )
                    }

                    // Collapsible Trade Plan Setup & AI Analysis (collapsed by default)
                    Spacer(modifier = Modifier.height(4.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showPlanDetails = !showPlanDetails }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (showPlanDetails) "▼ Trade Plan Setup & AI Analysis" else "▶ Trade Plan Setup & AI Analysis",
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (showPlanDetails) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(start = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (tpAction.isNotBlank()) {
                                Text(
                                    "$tpAction · VCP $tpVcp/5 · RS ${tpRs.toInt()} · TT $tpTt · DryUp ${tpVolDry}x · ${tpBaseDays}d",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            if (tpContractions.isNotBlank()) {
                                Text("Contractions: $tpContractions", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (tpOrderSpec.isNotBlank()) {
                                Text(tpOrderSpec, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                            }
                            for (i in 0 until tpWhy.length()) {
                                Text("• ${tpWhy.getString(i)}", fontSize = 11.sp)
                            }
                            for (i in 0 until tpCautions.length()) {
                                Text("⚠ ${tpCautions.getString(i)}", fontSize = 11.sp, color = Color(0xFFFAB219))
                            }
                            if (tpQty > 0) {
                                Text(
                                    "1% Risk Sizing: Buy $tpQty sh (Alloc ₹${fmtIn(tpAlloc, 0)})",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            if (aiGrade.isNotBlank() || aiThesis.isNotBlank()) {
                                Text(
                                    "✨ AI: $aiGrade $aiVerdict${if (aiCatalyst.isNotBlank()) " • 📰 $aiCatalyst" else ""}",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                if (aiThesis.isNotBlank()) {
                                    Text(aiThesis, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (aiRisks.isNotBlank()) {
                                    Text("⚠ AI Risk: $aiRisks", fontSize = 11.sp, color = Color(0xFFFAB219))
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                viewingChartFor = s
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                        ) {
                            Text("📊 Live Chart", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { openTradingView(sym) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                        ) {
                            Text("TradingView ↗", fontSize = 12.sp)
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Spacer(modifier = Modifier.height(6.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { selectedShadowItem = null }) {
                            Text("Close")
                        }
                    }
                }
            }
        )
    }

    // Real Holding Detail Dialog
    selectedHolding?.let { h ->
        val isReal = h.optString("account", "") == "REAL"
        val tid = h.optInt("id", 0)
        val sym = h.optString("symbol")
        val ltp = h.optDouble("ltp", 0.0)
        val gtt = h.optJSONObject("gtt")

        androidx.compose.ui.window.Dialog(
            onDismissRequest = { selectedHolding = null },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth(0.95f)
                    .wrapContentHeight(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp
            ) {
                Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(sym, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                            if (isReal) {
                                Spacer(modifier = Modifier.width(8.dp))
                                Badge(containerColor = Color(0xFF00C087)) {
                                    Text("REAL BOOK", color = Color.White)
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (isReal && tid > 0) {
                                TextButton(
                                    onClick = { closingTrade = h },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFEB5757))
                                ) {
                                    Text("Close Full Trade", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            IconButton(onClick = { selectedHolding = null }, modifier = Modifier.size(32.dp)) {
                                Text("✕", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Spacer(modifier = Modifier.height(6.dp))

                    var holdingChartJson by remember(sym) { mutableStateOf<String?>(null) }
                    var holdingChartLoading by remember(sym) { mutableStateOf(true) }
                    LaunchedEffect(sym) {
                        holdingChartLoading = true
                        val raw = withContext(Dispatchers.IO) {
                            runCatching {
                                Python.getInstance().getModule("app_entry")
                                    .callAttr(
                                        "get_stock_chart_data",
                                        VcpApp.getDataDir(context).absolutePath,
                                        sym,
                                        "6m"
                                    ).toString()
                            }.getOrNull()
                        }
                        holdingChartJson = raw
                        holdingChartLoading = false
                    }

                    val isDarkTheme = MaterialTheme.colorScheme.background.red < 0.5f
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(230.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isDarkTheme) Color(0xFF0F1215) else Color(0xFFFFFFFF))
                    ) {
                        androidx.compose.ui.viewinterop.AndroidView(
                            factory = { ctx ->
                                android.webkit.WebView(ctx).apply {
                                    layoutParams = android.view.ViewGroup.LayoutParams(
                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    isNestedScrollingEnabled = false
                                    webViewClient = object : android.webkit.WebViewClient() {
                                        override fun onPageFinished(view: android.webkit.WebView?, url: String?) {
                                            holdingChartJson?.let { raw ->
                                                view?.evaluateJavascript("if (window.renderMaChart) window.renderMaChart($raw);", null)
                                            }
                                        }
                                    }
                                    loadDataWithBaseURL(null, buildMaCanvasHtml(isDarkTheme), "text/html", "UTF-8", null)
                                }
                            },
                            update = { web ->
                                holdingChartJson?.let { raw ->
                                    web.evaluateJavascript("if (window.renderMaChart) window.renderMaChart($raw);", null)
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                        if (holdingChartLoading) {
                            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Column(
                        modifier = Modifier
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        DetailRow("Quantity", "${h.optInt("qty")}")
                        DetailRow("Avg Price", "₹${h.optDouble("avg")}")
                        DetailRow("LTP", "₹$ltp")
                        DetailRow("Invested", "₹${fmtIn(h.optDouble("invested"))}")
                        DetailRow("Current Value", "₹${fmtIn(h.optInt("qty") * ltp)}")
                        DetailRow("P&L", "₹${fmtIn(h.optDouble("pnl"))} (${h.optDouble("pnl_pct")}%)")
                        DetailRow("Current Stop", "₹${h.optDouble("stop")}")
                        if (gtt?.optBoolean("trailing", false) == true) {
                            DetailRow("GTT", "Trailing active, edit in Kite")
                        }
                        if (!h.isNull("target_pct")) {
                            DetailRow("Custom Target", "+${h.optDouble("target_pct")}%")
                        }
                        val rawStopReason = h.optString("stop_type", "Initial Stop")
                        val stopReasonLabel = when (rawStopReason.uppercase()) {
                            "KITE_GTT_OR_8PCT" -> "Synced Kite GTT (or 8% fallback)"
                            "INITIAL_STOP" -> "Initial Stop"
                            "MANUAL_TRAIL" -> "Manual Trailing Stop"
                            else -> rawStopReason.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }
                        }
                        DetailRow("Stop Reason", stopReasonLabel)
                        DetailRow("Holding Days", "${h.optInt("days")} days")
                        DetailRow("Entry Date", h.optString("entry_date", ""))
                        val hRiskSl = h.optDouble("risk_to_sl", 0.0)
                        if (hRiskSl > 0) {
                            DetailRow("Risk to SL", fmtCurrencyOrMasked(hRiskSl, 0, "", privacyMode))
                        }
                        val hMilestone = h.optString("next_milestone", "").takeIf { it.isNotBlank() && it != "null" }
                        if (hMilestone != null) {
                            DetailRow("Next Milestone", hMilestone)
                        }
                        val hEarn = h.optString("next_earnings_date", "").takeIf { it.isNotBlank() && it != "null" }
                        if (hEarn != null) {
                            DetailRow("Next Earnings", hEarn)
                        }
                        val hAi = h.optJSONObject("ai_review")
                        if (hAi != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        "🤖 AI: ${hAi.optString("action", "HOLD")} (${hAi.optString("review_date", "")})",
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    val hSum = hAi.optString("action_summary", "").ifBlank { hAi.optString("hold_horizon", "") }
                                    if (hSum.isNotBlank()) {
                                        Text(hSum, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    val hStopPlan = hAi.optString("stop_plan", "")
                                    if (hStopPlan.isNotBlank()) {
                                        Text("🛡 $hStopPlan", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { viewingChartFor = h },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.weight(0.95f)
                        ) {
                            Text("📐 VCP", fontSize = 12.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { showHoldingFullTv = sym },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("📈 Live", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { openTradingView(sym) },
                            modifier = Modifier.weight(0.85f)
                        ) {
                            Text("TV ↗", fontSize = 12.sp)
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { alertingStock = sym to ltp },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("🔔 Alert", fontSize = 11.5.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { editingNoteFor = sym to h.optString("user_note", "") },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("📝 Note", fontSize = 11.5.sp, maxLines = 1)
                        }
                        if (isKiteChartEnabled(context)) {
                            OutlinedButton(
                                onClick = { openKiteChart(context, scope, sym) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("📈 Kite", fontSize = 11.5.sp, maxLines = 1)
                            }
                        }
                    }

                    if (isReal && tid > 0) {
                        Spacer(modifier = Modifier.height(6.dp))

                    Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    kitePrefill = KiteOrderPrefill(
                                        symbol = sym,
                                        transactionType = "SELL",
                                        qty = h.optInt("qty", 1),
                                        price = ltp,
                                        stopPrice = gtt?.optDouble("trigger", Double.NaN)?.takeIf { it > 0 } ?: h.optDouble("stop", 0.0),
                                        stopLimit = gtt?.optDouble("limit", 0.0) ?: 0.0,
                                        gttOnly = true,
                                        tradeId = tid
                                    )
                                    selectedHolding = null
                                },
                                enabled = gtt?.optBoolean("trailing", false) != true,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(if (gtt?.optBoolean("trailing", false) == true) "🛡 GTT (Trailing)" else "🛡 Update GTT", fontSize = 11.5.sp)
                            }
                            Button(
                                onClick = {
                                    kitePrefill = KiteOrderPrefill(
                                        symbol = sym,
                                        transactionType = "SELL",
                                        qty = h.optInt("qty", 1),
                                        price = ltp,
                                        stopPrice = h.optDouble("stop", 0.0),
                                        orderType = "LIMIT",
                                        tradeId = tid
                                    )
                                    selectedHolding = null
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Sell in Kite", fontSize = 11.5.sp)
                            }
                        }
                        // Manual fallback: Kite's API does not document a trailing flag
                        if (gtt != null && !gtt.optBoolean("trailing_auto", false)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = gtt.optBoolean("trailing", false),
                                    onCheckedChange = { on ->
                                        selectedHolding = null
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                runCatching {
                                                    Python.getInstance().getModule("app_entry")
                                                        .callAttr("set_gtt_trailing", VcpApp.getDataDir(context).absolutePath, tid, on)
                                                }
                                            }
                                            DriveSyncManager.pushIfEnabledAsync(context, "gtt_trailing")
                                            onRefresh()
                                        }
                                    }
                                )
                                Text("GTT is trailing in Kite", fontSize = 12.sp)
                            }
                        }
                    }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Spacer(modifier = Modifier.height(6.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { selectedHolding = null }) {
                            Text("Dismiss")
                        }
                    }
                }
            }
        }
    }

    showHoldingFullTv?.let { tvSym ->
        val tvUrl = com.vcp.trading.ui.tradingViewChartUrl(tvSym)
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { showHoldingFullTv = null },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF0F1215))
            ) {
                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { ctx ->
                        android.webkit.WebView(ctx).apply {
                            layoutParams = android.view.ViewGroup.LayoutParams(
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            com.vcp.trading.ui.configureTradingViewWebView(this)
                            webViewClient = android.webkit.WebViewClient()
                            tag = tvUrl
                            loadUrl(tvUrl)
                        }
                    },
                    update = { wv ->
                        if (wv.tag != tvUrl) {
                            wv.tag = tvUrl
                            wv.loadUrl(tvUrl)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                FilledTonalIconButton(
                    onClick = { showHoldingFullTv = null },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp)
                        .size(38.dp)
                ) {
                    Text("✕", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    if (showReportsDialog) {
        ReportsDialog(onDismiss = { showReportsDialog = false })
        return
    }

    confirmingDismissAlert?.let { (alertKey, a, b) ->
        AlertDialog(
            onDismissRequest = { confirmingDismissAlert = null },
            title = { Text("Confirm Dismiss Alert", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Solve this quick sum to confirm dismissing (prevents misclicks):")
                    Text("What is $a + $b ?", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(
                        value = dismissMathInput,
                        onValueChange = {
                            dismissMathInput = it
                            dismissMathError = null
                        },
                        label = { Text("Enter sum") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (dismissMathError != null) {
                        Text(dismissMathError!!, color = Color(0xFFEB5757), fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    if (dismissMathInput.trim().toIntOrNull() == a + b) {
                        dismissedAlerts = dismissedAlerts + alertKey
                        confirmingDismissAlert = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    Python.getInstance().getModule("app_entry").callAttr(
                                        "dismiss_real_action",
                                        VcpApp.getDataDir(context).absolutePath,
                                        alertKey.substringBeforeLast(":"),
                                        alertKey.substringAfterLast(":")
                                    )
                                }
                            }
                            DriveSyncManager.pushIfEnabledAsync(context, "action_dismiss")
                            onRefresh()
                        }
                    } else {
                        dismissMathError = "Incorrect sum — try again."
                    }
                }) {
                    Text("Confirm Dismiss")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingDismissAlert = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    kitePrefill?.let { pre ->
        KiteOrderConfirmDialog(
            prefill = pre,
            onCompleted = {
                kitePrefill = null
                onRefresh()
            },
            onDismiss = { kitePrefill = null }
        )
    }

    if (showKiteLoginDialog) {
        KiteLoginDialog(
            onSuccess = {
                showKiteLoginDialog = false
                if (!isSyncingKite) {
                    isSyncingKite = true
                    scope.launch {
                        val res = KiteConnectService.syncHoldingsToDb(context)
                        isSyncingKite = false
                        res.onSuccess { js ->
                            val addCnt = js.optJSONArray("added")?.length() ?: 0
                            val updCnt = js.optJSONArray("updated")?.length() ?: 0
                            val tot = js.optInt("total_kite", 0)
                            Toast.makeText(context, "Kite synced: $tot holdings (+$addCnt new, $updCnt updated)", Toast.LENGTH_LONG).show()
                            onRefresh()
                        }.onFailure { err ->
                            Toast.makeText(context, err.message ?: "Kite sync failed", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            },
            onDismiss = { showKiteLoginDialog = false }
        )
    }

    // Interactive In-App Chart Dialog (TradingView + Minervini VCP)
    viewingChartFor?.let { item ->
        InteractiveChartDialog(
            symbol = item.optString("symbol"),
            chartPath = item.optString("chart_path", ""),
            pivot = item.optDouble("pivot", item.optDouble("avg", 0.0)),
            stop = item.optDouble("stop", 0.0),
            ltp = item.optDouble("current_price", item.optDouble("ltp", 0.0)),
            onDismiss = { viewingChartFor = null }
        )
    }

    // Edit Real Trade Stop Loss / Target % Dialog
    editingRealTrade?.let { h ->
        val tid = h.optInt("id", 0)
        val sym = h.optString("symbol")
        var stopEditText by remember { mutableStateOf(String.format("%.2f", h.optDouble("stop", 0.0))) }
        var targetEditText by remember {
            mutableStateOf(if (!h.isNull("target_pct")) String.format("%.1f", h.optDouble("target_pct")) else "")
        }

        AlertDialog(
            onDismissRequest = { editingRealTrade = null },
            title = { Text("Edit Stop / Target: $sym", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Entry: ₹${fmtIn(h.optDouble("avg"))} · LTP: ₹${fmtIn(h.optDouble("ltp"))}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = stopEditText,
                        onValueChange = { stopEditText = it },
                        label = { Text("New Stop Loss (₹)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = targetEditText,
                        onValueChange = { targetEditText = it },
                        label = { Text("Custom Target % (leave blank for +20% rule)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val ns = stopEditText.toDoubleOrNull() ?: h.optDouble("stop", 0.0)
                    val tp = targetEditText.toDoubleOrNull()
                    updateRealTradeParams(tid, ns, tp)
                }) {
                    Text("Save Changes")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingRealTrade = null }) { Text("Cancel") }
            }
        )
    }

    // Partial Sell Real Trade Dialog
    partialSellingTrade?.let { h ->
        val tid = h.optInt("id", 0)
        val sym = h.optString("symbol")
        val openQty = h.optInt("qty", 1)
        val ltp = h.optDouble("ltp", 0.0)
        var sellQtyText by remember { mutableStateOf(maxOf(1, openQty / 2).toString()) }
        var sellPriceText by remember { mutableStateOf(String.format("%.2f", ltp)) }
        var reasonText by remember { mutableStateOf("PARTIAL_PROFIT") }

        AlertDialog(
            onDismissRequest = { partialSellingTrade = null },
            title = { Text("Partial Sell: $sym", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Open Qty: $openQty shares. Remaining shares stay open with updated P&L.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = sellQtyText,
                        onValueChange = { sellQtyText = it },
                        label = { Text("Qty to Sell (max $openQty)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = sellPriceText,
                        onValueChange = { sellPriceText = it },
                        label = { Text("Sell Price (₹)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = reasonText,
                        onValueChange = { reasonText = it },
                        label = { Text("Note / Reason") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val sq = (sellQtyText.toIntOrNull() ?: 1).coerceIn(1, openQty)
                    val sp = sellPriceText.toDoubleOrNull() ?: ltp
                    partialSellRealTrade(tid, sq, sp, reasonText)
                }) {
                    Text("Record Partial Sell")
                }
            },
            dismissButton = {
                TextButton(onClick = { partialSellingTrade = null }) { Text("Cancel") }
            }
        )
    }

    // Close Real Trade Confirmation Dialog
    closingTrade?.let { h ->
        val tid = h.optInt("id", 0)
        val sym = h.optString("symbol")
        val ltp = h.optDouble("ltp", 0.0)
        var exitPriceText by remember { mutableStateOf(String.format("%.2f", ltp)) }
        var reasonText by remember { mutableStateOf("MANUAL_EXIT") }

        AlertDialog(
            onDismissRequest = { closingTrade = null },
            title = { Text("Close Real Trade: $sym", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Enter the exit fill price from your broker to record realized P&L and log in Tradebook:",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = exitPriceText,
                        onValueChange = { exitPriceText = it },
                        label = { Text("Exit Price (₹)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = reasonText,
                        onValueChange = { reasonText = it },
                        label = { Text("Exit Reason (e.g. TARGET_HIT, STOP_HIT, MANUAL)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val ep = exitPriceText.toDoubleOrNull() ?: ltp
                        closeRealTrade(tid, ep, reasonText)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEB5757))
                ) {
                    Text("Confirm Exit")
                }
            },
            dismissButton = {
                TextButton(onClick = { closingTrade = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    readingArticle?.let { (artTitle, artUrl) ->
        InAppArticleDialog(
            title = artTitle,
            url = artUrl,
            onDismiss = { readingArticle = null }
        )
    }

    editingNoteFor?.let { (noteSym, existingNote) ->
        var noteText by remember(noteSym) { mutableStateOf(existingNote) }
        AlertDialog(
            onDismissRequest = { editingNoteFor = null },
            title = { Text("📝 Note for $noteSym", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = noteText,
                    onValueChange = { noteText = it },
                    label = { Text("Your custom note (follows stock everywhere)") },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    scope.launch(Dispatchers.IO) {
                        runCatching {
                            Python.getInstance().getModule("app_entry")
                                .callAttr("save_stock_note", VcpApp.getDataDir(context).absolutePath, noteSym, noteText)
                            DriveSyncManager.pushIfEnabledAsync(context, "stock_note")
                        }
                        withContext(Dispatchers.Main) {
                            editingNoteFor = null
                            onRefresh()
                        }
                    }
                }) { Text("Save") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (existingNote.isNotBlank()) {
                        TextButton(onClick = {
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    Python.getInstance().getModule("app_entry")
                                        .callAttr("save_stock_note", VcpApp.getDataDir(context).absolutePath, noteSym, "")
                                    DriveSyncManager.pushIfEnabledAsync(context, "stock_note")
                                }
                                withContext(Dispatchers.Main) {
                                    editingNoteFor = null
                                    onRefresh()
                                }
                            }
                        }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
                    }
                    TextButton(onClick = { editingNoteFor = null }) { Text("Cancel") }
                }
            }
        )
    }
    alertingStock?.let { (aSym, aLtp) ->
        com.vcp.trading.ui.components.CreatePriceAlertDialog(
            initialSymbol = aSym,
            initialLtp = aLtp,
            onDismiss = { alertingStock = null },
            onSaved = {
                alertingStock = null
                onRefresh()
            }
        )
    }
}

@Composable
fun ShadowHoldingItemRow(
    item: JSONObject,
    isDark: Boolean,
    onClick: () -> Unit,
    onOpenLiveChart: () -> Unit,
    onOpenTradingView: () -> Unit
) {
    val greenColor = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
    val redColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)

    val symbol = item.optString("symbol", "")
    val qty = item.optInt("qty", 10)
    val pivot = item.optDouble("pivot", 0.0)
    val ltp = item.optDouble("current_price", 0.0)
    val invested = item.optDouble("invested", 100000.0)
    val pnlAmount = item.optDouble("pnl_amount", 0.0)
    val pnlPct = item.optDouble("current_pnl_pct", 0.0)
    val currentR = item.optDouble("current_r", 0.0)
    val stop = item.optDouble("stop", 0.0)
    val status = item.optString("status", "")
    val isNoise = item.optBoolean("is_noise_pullback", false)

    val isProfit = pnlAmount >= 0
    val pnlColor = if (isProfit) greenColor else redColor
    val prefix = if (isProfit) "+" else ""
    var expanded by remember(symbol) { mutableStateOf(false) }

    val tpAction = item.optString("action", "")
    val tpOrderSpec = item.optString("order_spec", "")
    val tpTt = item.optString("tt", "")
    val tpRs = item.optDouble("rs_rating", 0.0)
    val tpVcp = item.optInt("vcp_score", 0)
    val tpVolDry = item.optDouble("vol_dryup", 0.0)
    val tpContractions = item.optString("contractions", "")
    val tpBaseDays = item.optInt("base_days", 0)
    val tpWhy = item.optJSONArray("why_bullets") ?: JSONArray()
    val tpCautions = item.optJSONArray("cautions") ?: JSONArray()
    val tpQty = item.optInt("suggested_qty", 0)
    val tpAlloc = item.optDouble("suggested_alloc", 0.0)
    val events = item.optJSONArray("lifecycle_events") ?: JSONArray()
    val aiGrade = item.optString("ai_grade", "").let { if (it == "null") "" else it }
    val aiVerdict = item.optString("ai_verdict", "").let { if (it == "null") "" else it }
    val aiCatalyst = item.optString("ai_catalyst", "").let { if (it == "null") "" else it }
    val aiThesis = item.optString("ai_thesis", "").let { if (it == "null") "" else it }
    val aiRisks = item.optString("ai_risks", "").let { if (it == "null") "" else it }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 5.dp),
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(
            1.25.dp,
            if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)
        ),
        colors = CardDefaults.cardColors(
            containerColor = if (isDark) Color(0xFF1B1E21) else Color(0xFFF8F9FA)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(12.dp)
        ) {
        // Line 1: Qty • Trigger Price (left) | Status Badge (right)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Qty. $qty  •  Trigger ₹${fmtIn(pivot)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Badge(
                containerColor = when (status) {
                    "IN_BUY_ZONE" -> if (isNoise) Color(0xFF1565C0) else Color(0xFF00C087)
                    "EXTENDED" -> Color(0xFFFAB219)
                    "STOPPED_OUT" -> Color(0xFFEB5757)
                    else -> MaterialTheme.colorScheme.surfaceVariant
                }
            ) {
                Text(
                    when {
                        isNoise -> "NOISE PULLBACK"
                        status == "IN_BUY_ZONE" -> "BUY ZONE"
                        status == "EXTENDED" -> "EXTENDED"
                        status == "STOPPED_OUT" -> "STOPPED"
                        else -> status
                    },
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(modifier = Modifier.height(3.dp))

        // Line 2: Symbol & Quick Chart Actions (left) | P&L % and R (right)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    symbol,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.width(6.dp))
                IconButton(
                    onClick = onOpenLiveChart,
                    modifier = Modifier.size(24.dp)
                ) {
                    Text("📊", fontSize = 13.sp)
                }
                Spacer(modifier = Modifier.width(2.dp))
                IconButton(
                    onClick = onOpenTradingView,
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        Icons.Filled.OpenInNew,
                        contentDescription = "TradingView",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp)
                    )
                }
                val shCtx = LocalContext.current
                val shScope = rememberCoroutineScope()
                if (isKiteChartEnabled(shCtx)) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Surface(
                        onClick = { openKiteChart(shCtx, shScope, symbol) },
                        shape = RoundedCornerShape(6.dp),
                        color = Color.Transparent,
                        border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Text(
                            "📈 Kite",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }
            Text(
                "$prefix₹${fmtIn(pnlAmount, 0)} ($prefix${String.format("%.2f", pnlPct)}% · $prefix${String.format("%.2f", currentR)}R)",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = pnlColor
            )
        }

        Spacer(modifier = Modifier.height(3.dp))

        // Line 3: Standard ₹1L Invested (left) | Stop & LTP (right)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Cost ₹${fmtIn(invested, 0)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "Stop ₹${fmtIn(stop, 1)}  (LTP ₹${fmtIn(ltp)})",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (expanded) "▼ Hide Trade Plan & Lifecycle" else "▶ Setup, Trade Plan & AI",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            if (tpAction.isNotBlank()) {
                Text(
                    "$tpAction · VCP $tpVcp/5 · RS ${tpRs.toInt()}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (expanded) {
            Spacer(modifier = Modifier.height(6.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            Spacer(modifier = Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (tpOrderSpec.isNotBlank()) {
                    Text(tpOrderSpec, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                }
                if (tpTt.isNotBlank() || tpContractions.isNotBlank()) {
                    Text(
                        "TT $tpTt · DryUp ${tpVolDry}x · ${tpBaseDays}d · Contractions: $tpContractions",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                for (i in 0 until tpWhy.length()) {
                    Text("• ${tpWhy.getString(i)}", fontSize = 11.5.sp)
                }
                for (i in 0 until tpCautions.length()) {
                    Text("⚠ ${tpCautions.getString(i)}", fontSize = 11.sp, color = Color(0xFFFAB219))
                }
                if (tpQty > 0) {
                    Text(
                        "1% Risk Sizing: Buy $tpQty sh @ ₹${fmtIn(ltp, 1)} (Alloc ₹${fmtIn(tpAlloc, 0)})",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (aiGrade.isNotBlank() || aiThesis.isNotBlank()) {
                    Text(
                        "✨ AI: $aiGrade $aiVerdict${if (aiCatalyst.isNotBlank()) " • 📰 $aiCatalyst" else ""}",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (aiThesis.isNotBlank()) {
                        Text(aiThesis, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (aiRisks.isNotBlank()) {
                        Text("⚠ AI Risk: $aiRisks", fontSize = 11.sp, color = Color(0xFFFAB219))
                    }
                }
                if (events.length() > 0) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text("Lifecycle:", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    for (i in 0 until events.length()) {
                        Text(events.getString(i), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        }
    }
}

@Composable
fun HoldingItemRow(
    item: JSONObject,
    isDark: Boolean,
    privacyMode: Boolean = false,
    onToggleFavorite: () -> Unit = {},
    onEditNote: () -> Unit = {},
    onCreateAlert: () -> Unit = {},
    onQuickAddGtt: () -> Unit = {},
    onClick: () -> Unit
) {
    val greenColor = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
    val redColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)

    val symbol = item.optString("symbol", "")
    val isFavorite = item.optBoolean("is_favorite", false)
    val userNote = item.optString("user_note", "").trim()
    val qty = item.optInt("qty", 0)
    val avg = item.optDouble("avg", 0.0)
    val ltp = item.optDouble("ltp", 0.0)
    val invested = item.optDouble("invested", 0.0)
    val pnl = item.optDouble("pnl", 0.0)
    val pnlPct = item.optDouble("pnl_pct", 0.0)
    val dayPnlPct = item.optDouble("day_pnl_pct", 0.0)
    val stop = item.optDouble("stop", 0.0)
    val gtt = item.optJSONObject("gtt")
    val gttTag = (if (gtt?.optBoolean("trailing", false) == true) " 🔁" else "") +
        (if ((gtt?.optInt("count", 1) ?: 1) > 1) " • ⚠${gtt?.optInt("count")}" else "")
    val isReal = item.optString("account", "") == "REAL"
    val days = item.optInt("days", 0)
    val rs = item.optDouble("rs", 0.0)
    val advice = item.optString("advice", "")
    val adviceType = item.optString("advice_type", "HOLD")

    val isProfit = pnl >= 0
    val pnlColor = if (isProfit) greenColor else redColor
    val prefix = if (isProfit) "+" else ""

    val holdingBorderColor = if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 5.dp),
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.25.dp, holdingBorderColor),
        colors = CardDefaults.cardColors(
            containerColor = if (isDark) Color(0xFF1B1E21) else Color(0xFFF8F9FA)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
        Column(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Qty. $qty  •  Avg. ${fmtIn(avg)}  •  ${days}d",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (isReal && rs > 0) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Badge(containerColor = Color(0xFF00C087).copy(alpha = 0.2f)) {
                        Text("RS ${rs.toInt()}", color = Color(0xFF00C087), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Text(
                "$prefix${String.format("%.2f", pnlPct)}%",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = pnlColor
            )
        }

        Spacer(modifier = Modifier.height(3.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (isFavorite) "★" else "☆",
                    fontSize = 15.sp,
                    color = if (isFavorite) Color(0xFFFAB219) else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clickable(onClick = onToggleFavorite)
                        .padding(end = 5.dp)
                )
                Text(
                    symbol,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                fmtCurrencyOrMasked(pnl, 2, prefix, privacyMode),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = pnlColor
            )
        }

        Spacer(modifier = Modifier.height(3.dp))

        val dayPrefix = if (dayPnlPct >= 0) "+" else ""
        val dayColor = if (dayPnlPct >= 0) greenColor else redColor
        val stopDiffPct = if (item.has("stop_diff_pct") && !item.isNull("stop_diff_pct")) item.optDouble("stop_diff_pct") else null
        val stopDiffLabel = stopDiffPct?.let {
            val s = if (it >= 0) "+" else ""
            " ($s${String.format("%.1f", it)}%)"
        } ?: ""
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (privacyMode) "Invested ₹•••••" else "Invested ${fmtIn(invested, 0)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "LTP ${fmtIn(ltp)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    "($dayPrefix${String.format("%.2f", dayPnlPct)}%)",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = dayColor,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        Spacer(modifier = Modifier.height(2.dp))
        }
        if (advice.isNotBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            val advColor = when (adviceType.uppercase()) {
                "EXIT" -> redColor
                "TRIM" -> if (isDark) Color(0xFFB388FF) else Color(0xFF7B1FA2)
                "ADD_MORE" -> if (isDark) Color(0xFF5EA1FF) else Color(0xFF1565C0)
                else -> if (isDark) Color(0xFFFAB219) else Color(0xFFE65100)
            }
            Text(
                advice,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = advColor
            )
        }
        val stopDiffPctTop = if (item.has("stop_diff_pct") && !item.isNull("stop_diff_pct")) item.optDouble("stop_diff_pct") else null
        val stopDiffLabel = stopDiffPctTop?.let {
            val s = if (it >= 0) "+" else ""
            " ($s${String.format("%.1f", it)}%)"
        } ?: ""
        val aiRev = item.optJSONObject("ai_review")
        if (aiRev == null) {
            Spacer(modifier = Modifier.height(3.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isReal && gtt == null) {
                    Text(
                        "Add Stoploss",
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = redColor,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .clickable(onClick = onQuickAddGtt)
                    )
                }
                Text(
                    "SL ₹${fmtIn(stop, 1)}$stopDiffLabel$gttTag",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        if (aiRev != null) {
            val rawAct = aiRev.optString("action", "HOLD").uppercase()
            val aiAct = when (rawAct) {
                "EXIT", "SELL" -> "EXIT"
                "RAISE_STOP", "STOP_MOVE", "MOVE_STOP" -> "RAISE_STOP"
                "PARTIAL_TRIM", "BOOK_PROFIT", "TRIM" -> "PARTIAL_TRIM"
                "ADD_MORE", "PYRAMID" -> "ADD_MORE"
                else -> "HOLD"
            }
            val actLabel = when (aiAct) {
                "EXIT" -> "SELL / EXIT"
                "RAISE_STOP" -> "RAISE STOP"
                "PARTIAL_TRIM" -> "BOOK PROFIT"
                "ADD_MORE" -> "ADD MORE"
                else -> "HOLD"
            }
            val amberColor = if (isDark) Color(0xFFFAB219) else Color(0xFFE65100)
            val profitColor = if (isDark) Color(0xFFB388FF) else Color(0xFF7B1FA2)
            val addColor = if (isDark) Color(0xFF5EA1FF) else Color(0xFF1565C0)
            val actColor = when (aiAct) {
                "EXIT" -> redColor
                "RAISE_STOP" -> amberColor
                "PARTIAL_TRIM" -> profitColor
                "ADD_MORE" -> addColor
                else -> greenColor
            }
            val actionSummary = aiRev.optString("action_summary", "").trim()
            val horizon = aiRev.optString("hold_horizon", "").trim()
            val vp = aiRev.optString("volume_price_action", "").trim()
            val stopPlan = aiRev.optString("stop_plan", "").trim()
            val detail = aiRev.optString("detailed_review", "").trim()
            val revDate = aiRev.optString("review_date", "").trim()
            val vpIsNormal = vp.isBlank() || vp.lowercase() in setOf("normal", "normal / no anomaly", "healthy", "none", "n/a")
            var aiExpanded by remember(symbol) { mutableStateOf(false) }

            val collapsedText = when (aiAct) {
                "EXIT" -> actionSummary.ifBlank { stopPlan.ifBlank { horizon } }.let { if (it.isNotBlank()) "🚨 $it" else "" }
                "RAISE_STOP" -> actionSummary.ifBlank { stopPlan.ifBlank { horizon } }.let { if (it.isNotBlank()) "🛡 $it" else "" }
                "PARTIAL_TRIM" -> actionSummary.ifBlank { horizon.ifBlank { stopPlan } }.let { if (it.isNotBlank()) "💰 $it" else "" }
                "ADD_MORE" -> actionSummary.ifBlank { horizon }.let { if (it.isNotBlank()) "➕ $it" else "" }
                else -> actionSummary.ifBlank { horizon }.let { if (it.isNotBlank()) "⏱ $it" else "" }
            }
            val neutralText = MaterialTheme.colorScheme.onSurfaceVariant
            val collapsedColor = if (aiAct == "HOLD") neutralText else actColor
            val boxBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)

            Spacer(modifier = Modifier.height(4.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { aiExpanded = !aiExpanded }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            "${if (aiExpanded) "▼" else "▶"} 🤖",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Surface(
                            color = if (aiAct == "HOLD") MaterialTheme.colorScheme.surfaceVariant else actColor.copy(alpha = 0.18f),
                            shape = RoundedCornerShape(4.dp)
                        ) {
                            Text(
                                actLabel,
                                color = if (aiAct == "HOLD") neutralText else actColor,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                        if (revDate.isNotBlank()) {
                            Text(
                                "· ${revDate.takeLast(5)}",
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (isReal && gtt == null) {
                            Text(
                                "Add Stoploss",
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = redColor,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.clickable(onClick = onQuickAddGtt)
                            )
                        }
                        Text(
                            "SL ₹${fmtIn(stop, 1)}$stopDiffLabel$gttTag",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                if (aiExpanded) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp),
                        color = boxBg,
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                        )
                    ) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        // First highlight block ONLY for actionable items (not HOLD)
                        if (aiAct != "HOLD" && (actionSummary.isNotBlank() || stopPlan.isNotBlank())) {
                            val planTitle = when (aiAct) {
                                "EXIT" -> "🚨 EXIT / STOP PLAN"
                                "RAISE_STOP" -> "🛡 RAISE STOP PLAN"
                                "PARTIAL_TRIM" -> "💰 PROFIT BOOK PLAN"
                                "ADD_MORE" -> "➕ ADD MORE PLAN"
                                else -> "🛡 STOP PLAN"
                            }
                            val planBody = if (aiAct in listOf("EXIT", "RAISE_STOP")) {
                                stopPlan.ifBlank { actionSummary }
                            } else {
                                actionSummary.ifBlank { horizon }
                            }
                            if (planBody.isNotBlank()) {
                                Surface(
                                    color = actColor.copy(alpha = 0.14f),
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(planTitle, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = actColor)
                                        Text(highlightAiText(planBody, isDark, MaterialTheme.colorScheme.primary), fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                        if (horizon.isNotBlank()) {
                            if (aiAct != "HOLD") HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("⏱ HOLD TILL", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = greenColor)
                                Text(highlightAiText(horizon, isDark, MaterialTheme.colorScheme.primary), fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                        if (!vpIsNormal) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("📊 VOL & PRICE", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                Text(highlightAiText(vp, isDark, MaterialTheme.colorScheme.primary), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (detail.isNotBlank()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("📌 KEY NOTES", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(highlightAiText(detail, isDark, MaterialTheme.colorScheme.primary), fontSize = 11.5.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurface)
                            }
                        }
                        if (stopPlan.isNotBlank() && aiAct !in listOf("EXIT", "RAISE_STOP")) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("🛡 CURRENT STOP", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(highlightAiText(stopPlan, isDark, MaterialTheme.colorScheme.primary), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        }
                    }
                }
            }
        }
        if (userNote.isNotBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "📝 $userNote",
                fontSize = 11.sp,
                color = Color(0xFFFAB219),
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onEditNote)
            )
        }
    }
    }
}

fun buildMaCanvasHtml(isDark: Boolean): String {
    val bg = if (isDark) "#0F1215" else "#FFFFFF"
    val grid = if (isDark) "rgba(255,255,255,0.06)" else "rgba(0,0,0,0.06)"
    val text = if (isDark) "#9AA4B2" else "#52606D"
    return """
<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no"/>
<style>
  html,body{margin:0;padding:0;width:100%;height:100%;background:$bg;overflow:hidden;font-family:-apple-system,sans-serif;}
  canvas{display:block;width:100%;height:100%;}
</style>
</head>
<body>
<canvas id="c"></canvas>
<script>
function calcSma(arr, p) {
  const out = new Array(arr.length).fill(null);
  let sum = 0;
  for (let i = 0; i < arr.length; i++) {
    sum += arr[i];
    if (i >= p) sum -= arr[i - p];
    if (i >= p - 1) out[i] = sum / p;
  }
  return out;
}
function calcEma(arr, p) {
  const out = new Array(arr.length).fill(null);
  if (arr.length < p) return out;
  const k = 2 / (p + 1);
  let ema = arr.slice(0, p).reduce((a, b) => a + b, 0) / p;
  out[p - 1] = ema;
  for (let i = p; i < arr.length; i++) {
    ema = arr[i] * k + ema * (1 - k);
    out[i] = ema;
  }
  return out;
}
window.renderMaChart = function(data) {
  const c = document.getElementById('c');
  const dpr = window.devicePixelRatio || 1;
  const W = c.clientWidth || 340, H = c.clientHeight || 220;
  c.width = W * dpr; c.height = H * dpr;
  const ctx = c.getContext('2d');
  ctx.scale(dpr, dpr);
  ctx.fillStyle = '$bg';
  ctx.fillRect(0, 0, W, H);
  const candles = (data && data.candles) ? data.candles : [];
  if (!candles.length) {
    ctx.fillStyle = '$text';
    ctx.font = '12px sans-serif';
    ctx.fillText('No chart data', 14, H / 2);
    return;
  }
  const padL = 8, padR = 46, padT = 10, padB = 18;
  const plotW = W - padL - padR, totalH = H - padT - padB;
  const priceH = totalH * 0.76, volH = totalH * 0.20, volTop = padT + priceH + totalH * 0.04;
  let minP = Infinity, maxP = -Infinity, maxV = 1;
  for (let i = 0; i < candles.length; i++) {
    minP = Math.min(minP, Number(candles[i].l ?? candles[i].low));
    maxP = Math.max(maxP, Number(candles[i].h ?? candles[i].high));
    maxV = Math.max(maxV, Number(candles[i].v ?? candles[i].volume ?? 0));
  }
  const span = (maxP - minP) || 1;
  minP -= span * 0.04; maxP += span * 0.04;
  const yOf = p => padT + (1 - (p - minP) / (maxP - minP)) * priceH;
  const step = plotW / candles.length;
  const cw = Math.max(1.5, step * 0.65);

  ctx.strokeStyle = '$grid'; ctx.lineWidth = 1;
  for (let g = 0; g <= 3; g++) {
    const y = padT + (priceH * g / 3);
    ctx.beginPath(); ctx.moveTo(padL, y); ctx.lineTo(W - padR, y); ctx.stroke();
    const val = maxP - (maxP - minP) * (g / 3);
    ctx.fillStyle = '$text'; ctx.font = '10px sans-serif';
    ctx.fillText(val.toFixed(0), W - padR + 4, y + 3);
  }

  for (let i = 0; i < candles.length; i++) {
    const k = candles[i];
    const x = padL + i * step + step / 2;
    const o = Number(k.o ?? k.open), cP = Number(k.c ?? k.close), hP = Number(k.h ?? k.high), lP = Number(k.l ?? k.low);
    const v = Number(k.v ?? k.volume ?? 0);
    const up = cP >= o;
    ctx.strokeStyle = up ? '#00C087' : '#FF5252';
    ctx.fillStyle = up ? '#00C087' : '#FF5252';
    ctx.lineWidth = 1;
    ctx.beginPath(); ctx.moveTo(x, yOf(hP)); ctx.lineTo(x, yOf(lP)); ctx.stroke();
    const yO = yOf(o), yC = yOf(cP);
    ctx.fillRect(x - cw / 2, Math.min(yO, yC), cw, Math.max(1.2, Math.abs(yC - yO)));
    const vh = (v / maxV) * volH;
    ctx.fillStyle = up ? 'rgba(0,192,135,0.45)' : 'rgba(255,82,82,0.45)';
    ctx.fillRect(x - cw / 2, volTop + volH - vh, cw, Math.max(1, vh));
  }

  // X-axis date labels
  ctx.fillStyle = '$text';
  ctx.font = '9.5px sans-serif';
  const tickCount = Math.min(5, candles.length);
  for (let t = 0; t < tickCount; t++) {
    const idx = Math.round(t * (candles.length - 1) / Math.max(1, tickCount - 1));
    const rawD = String(candles[idx].t ?? candles[idx].date ?? '');
    const lbl = rawD.length >= 10 ? rawD.slice(5, 10) : rawD;
    if (!lbl) continue;
    const tx = padL + idx * step + step / 2;
    ctx.textAlign = t === 0 ? 'left' : (t === tickCount - 1 ? 'right' : 'center');
    ctx.fillText(lbl, tx, H - 4);
  }
  ctx.textAlign = 'left';
};
</script>
</body>
</html>
""".trimIndent()
}

@Composable
fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupedNewsCard(
    titlePrefix: String,
    items: List<JSONObject>,
    containerColor: Color,
    titleColor: Color,
    greenColor: Color,
    redColor: Color,
    showScopeBadge: Boolean,
    neutralTag: String,
    neutralColor: Color,
    onDismissItem: ((String) -> Unit)?,
    onOpenLink: (String) -> Unit,
    horizontalPadding: androidx.compose.ui.unit.Dp = 12.dp,
    defaultCollapsed: Boolean = false,
) {
    val grouped = remember(items) {
        val map = LinkedHashMap<String, MutableList<JSONObject>>()
        for (it in items) {
            val s = it.optString("symbol", "NEWS").ifBlank { "NEWS" }
            map.getOrPut(s) { mutableListOf() }.add(it)
        }
        map.entries.map { it.key to it.value.toList() }
    }
    var showPopup by remember { mutableStateOf(false) }
    var isExpanded by remember { mutableStateOf(!defaultCollapsed) }
    val newsCardBorder = if (LocalIsDarkTheme.current) Color(0xFF3E4C63) else Color(0xFFCBD5E1)
    val newsList: @Composable (Modifier) -> Unit = { listModifier ->
        Column(
            modifier = listModifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            grouped.forEachIndexed { gIdx, (sym, stockItems) ->
                if (gIdx > 0) {
                    HorizontalDivider(color = newsCardBorder.copy(alpha = 0.65f), thickness = 0.75.dp)
                }
                val scopeTag = stockItems.firstOrNull()?.optString("scope", "HOLDING") ?: "HOLDING"
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(sym, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        if (showScopeBadge) {
                            Surface(
                                color = titleColor.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    scopeTag,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = titleColor,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                        if (stockItems.size > 1) {
                            Text(
                                "(${stockItems.size})",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    stockItems.forEachIndexed { itemIdx, item ->
                        val th = item.optString("title_hash", "")
                        val sent = item.optString("sentiment", "NEUTRAL").uppercase()
                        val isCritItem = item.optBoolean("_is_crit", false) || item.optInt("is_critical", 0) == 1
                        val link = item.optString("link", "").trim()
                        val src = item.optString("source", "").ifBlank { item.optString("pub_date", "") }
                        val headline = item.optString("title", "").substringBeforeLast(" - ").trim()
                        val summary = item.optString("summary", "").trim()
                        val (tagLabel, tagColor) = when (sent) {
                            "NEGATIVE" -> "▼ NEG" to redColor
                            "POSITIVE" -> "▲ POS" to greenColor
                            else -> neutralTag to neutralColor
                        }
                        val newsRow: @Composable () -> Unit = {
                            Surface(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                shape = RoundedCornerShape(8.dp),
                                color = containerColor,
                                border = androidx.compose.foundation.BorderStroke(0.85.dp, newsCardBorder.copy(alpha = 0.75f))
                            ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Surface(
                                        color = tagColor.copy(alpha = 0.16f),
                                        shape = RoundedCornerShape(4.dp)
                                    ) {
                                        Text(
                                            tagLabel,
                                            color = tagColor,
                                            fontSize = 9.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                        )
                                    }
                                    if (isCritItem) {
                                        Surface(
                                            color = Color(0xFFFAB219).copy(alpha = 0.18f),
                                            shape = RoundedCornerShape(4.dp)
                                        ) {
                                            Text(
                                                "CRIT",
                                                color = Color(0xFFFAB219),
                                                fontSize = 8.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                }
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .let { m -> if (link.startsWith("http")) m.clickable { onOpenLink(link) } else m },
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        "$headline${if (src.isNotBlank()) " ($src)" else ""}${if (link.startsWith("http")) " →" else ""}",
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    if (summary.isNotBlank()) {
                                        Text(
                                            summary,
                                            fontSize = 10.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2
                                        )
                                    }
                                }
                                if (onDismissItem != null && th.isNotBlank()) {
                                    Box(
                                        modifier = Modifier
                                            .size(28.dp)
                                            .clickable { onDismissItem(th) },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text("✕", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            }
                        }
                        if (onDismissItem != null && th.isNotBlank()) {
                            key(th) {
                                val swipeState = rememberSwipeToDismissBoxState()
                                LaunchedEffect(swipeState.currentValue) {
                                    if (swipeState.currentValue != SwipeToDismissBoxValue.Settled) onDismissItem(th)
                                }
                                SwipeToDismissBox(
                                    state = swipeState,
                                    enableDismissFromStartToEnd = false,
                                    backgroundContent = {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .background(redColor.copy(alpha = 0.16f), RoundedCornerShape(6.dp))
                                                .padding(horizontal = 10.dp),
                                            contentAlignment = Alignment.CenterEnd
                                        ) {
                                            Text("🗑 Delete", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = redColor)
                                        }
                                    }
                                ) { newsRow() }
                            }
                        } else {
                            newsRow()
                        }
                    }
                }
            }
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.25.dp, newsCardBorder),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = if (isExpanded) 12.dp else 9.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { isExpanded = !isExpanded },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "${if (isExpanded) "▾" else "▸"} $titlePrefix (${items.size} · ${grouped.size} ${if (grouped.size == 1) "stock" else "stocks"})",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = titleColor,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { showPopup = true },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(22.dp)
                ) {
                    Text("⛶ Expand", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = titleColor)
                }
            }

            if (isExpanded) {
                newsList(Modifier.heightIn(max = 240.dp))
            }
        }
    }

    if (showPopup) {
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { showPopup = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(0.95f).fillMaxHeight(0.85f),
                shape = RoundedCornerShape(14.dp),
                color = containerColor
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "$titlePrefix (${items.size})",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = titleColor,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { showPopup = false }) { Text("Close") }
                    }
                    newsList(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
fun ReportsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) }
    var reportsJson by remember { mutableStateOf<JSONObject?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var isGenerating by remember { mutableStateOf(false) }

    fun loadReports() {
        scope.launch {
            isLoading = true
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val raw = Python.getInstance().getModule("app_entry")
                        .callAttr("get_reports", VcpApp.getDataDir(context).absolutePath).toString()
                    JSONObject(raw)
                }.getOrNull()
            }
            reportsJson = res
            isLoading = false
        }
    }

    LaunchedEffect(Unit) { loadReports() }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                        Text("←", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("📋 Reports", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                }
                TextButton(
                    enabled = !isGenerating,
                    onClick = {
                        scope.launch {
                            isGenerating = true
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    Python.getInstance().getModule("app_entry")
                                        .callAttr("generate_eod_report", VcpApp.getDataDir(context).absolutePath, false)
                                }
                            }
                            isGenerating = false
                            loadReports()
                        }
                    }
                ) {
                    Text(if (isGenerating) "Generating..." else "↻ Refresh EOD", fontSize = 12.sp)
                }
            }

                TabRow(selectedTabIndex = selectedTab) {
                    Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("EOD Reports", fontSize = 12.sp) })
                    Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Strategy", fontSize = 12.sp) })
                    Tab(selected = selectedTab == 2, onClick = { selectedTab = 2 }, text = { Text("AI Advice", fontSize = 12.sp) })
                }

                Spacer(modifier = Modifier.height(10.dp))

                if (isLoading) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        when (selectedTab) {
                            0 -> {
                                val arr = reportsJson?.optJSONArray("eod_reports")
                                if (arr == null || arr.length() == 0) {
                                    Text(
                                        "No EOD reports yet. Tap '↻ Refresh EOD' above to generate today's report.",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontSize = 13.sp
                                    )
                                } else {
                                    for (i in 0 until arr.length()) {
                                        val r = arr.getJSONObject(i)
                                        val payload = r.optJSONObject("payload")
                                        val mkt = payload?.optJSONObject("market")
                                        val port = payload?.optJSONObject("portfolio")
                                        val movers = payload?.optJSONObject("movers")
                                        Card(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(10.dp),
                                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                        ) {
                                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text(r.optString("title", "EOD Report"), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                                Text(r.optString("summary_text", ""), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                if (mkt != null) {
                                                    val chg = mkt.optDouble("nifty50_chg_pct", 0.0)
                                                    val chgColor = if (chg >= 0) Color(0xFF00C087) else Color(0xFFFF5252)
                                                    Text(
                                                        "Market: NIFTY 50 ${fmtIn(mkt.optDouble("nifty50_close", 0.0))} (${if (chg >= 0) "+" else ""}${String.format("%.2f", chg)}%) • ${mkt.optString("regime", "")}",
                                                        fontSize = 12.sp,
                                                        color = chgColor,
                                                        fontWeight = FontWeight.SemiBold
                                                    )
                                                }
                                                if (port != null) {
                                                    val topG = port.optJSONObject("top_gainer")
                                                    val topL = port.optJSONObject("top_loser")
                                                    if (topG != null || topL != null) {
                                                        Text(
                                                            "Holdings: Top ${topG?.optString("symbol") ?: "-"} (${topG?.optDouble("pct") ?: 0.0}%) | Low ${topL?.optString("symbol") ?: "-"} (${topL?.optDouble("pct") ?: 0.0}%)",
                                                            fontSize = 11.5.sp
                                                        )
                                                    }
                                                }
                                                if (movers != null) {
                                                    val gainers = movers.optJSONArray("top_gainers")
                                                    val losers = movers.optJSONArray("top_losers")
                                                    if (gainers != null && gainers.length() > 0) {
                                                        val gList = (0 until gainers.length()).joinToString(", ") { idx ->
                                                            val o = gainers.getJSONObject(idx)
                                                            "${o.optString("symbol")} (${o.optDouble("chg_pct")}%)"
                                                        }
                                                        Text("▲ Top Gainers: $gList", fontSize = 11.5.sp, color = Color(0xFF00C087))
                                                    }
                                                    if (losers != null && losers.length() > 0) {
                                                        val lList = (0 until losers.length()).joinToString(", ") { idx ->
                                                            val o = losers.getJSONObject(idx)
                                                            "${o.optString("symbol")} (${o.optDouble("chg_pct")}%)"
                                                        }
                                                        Text("▼ Top Losers: $lList", fontSize = 11.5.sp, color = Color(0xFFFF5252))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            1 -> {
                                val strat = reportsJson?.optJSONObject("strategy_analytics")
                                if (strat == null || strat.length() == 0) {
                                    Text("No strategy analytics available yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else {
                                    Card(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(10.dp),
                                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                    ) {
                                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            DetailRow("Total Closed Trades", "${strat.optInt("total_trades", 0)}")
                                            DetailRow("Win Rate", "${strat.optDouble("win_rate", 0.0)}%")
                                            DetailRow("Avg R-Multiple", "${strat.optDouble("avg_r", 0.0)}R")
                                            DetailRow("Profit Factor", "${strat.optDouble("profit_factor", 0.0)}")
                                        }
                                    }
                                }
                            }
                            2 -> {
                                val briefs = reportsJson?.optJSONArray("ai_advice_history")
                                if (briefs == null || briefs.length() == 0) {
                                    Text("No AI advice history yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else {
                                    for (i in 0 until briefs.length()) {
                                        val b = briefs.getJSONObject(i)
                                        Card(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(10.dp),
                                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                        ) {
                                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text(b.optString("review_date", ""), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                                val advice = b.optString("portfolio_advice", "")
                                                if (advice.isNotBlank() && advice != "null") {
                                                    Text(advice, fontSize = 12.sp)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
