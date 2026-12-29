package com.vcp.trading.ui.screens

import com.vcp.trading.ui.fmtIn
import com.vcp.trading.ui.highlightAiText
import com.vcp.trading.ui.isKiteChartEnabled
import com.vcp.trading.ui.openKiteChart
import com.vcp.trading.ui.splitAiBullets

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.bridge.VcpBridge
import com.vcp.trading.sync.DriveSyncManager
import com.vcp.trading.ui.components.CreatePriceAlertDialog
import com.vcp.trading.ui.components.KiteOrderConfirmDialog
import com.vcp.trading.ui.components.KiteOrderPrefill
import com.vcp.trading.ui.components.StockDecisionDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun TradePlanScreen(
    bridge: VcpBridge,
    statusJson: JSONObject?,
    onRefresh: () -> Unit,
    mode: String = "actionable",
    onRegisterTourTarget: (String, Rect) -> Unit = { _, _ -> },
    onOpenChartsHub: (String, Boolean) -> Unit = { _, _ -> },
    targetScrollSymbol: String? = null,
    onTargetScrollHandled: () -> Unit = {}
) {
    val context = LocalContext.current
    val dataDir = remember { VcpApp.getDataDir(context) }
    val scope = rememberCoroutineScope()
    val isDark = LocalIsDarkTheme.current

    var selectedSort by remember { mutableStateOf("RANK") } // RANK, VCP, RS, STOP
    var planSubTab by remember { mutableStateOf("PLAN") } // PLAN, FAV
    var editingNoteFor by remember { mutableStateOf<Pair<String, String>?>(null) }
    var trackerFilter by remember { mutableStateOf("ALL") } // ALL, BUY_ZONE, WINNING, PENDING, STOPPED
    var viewingChartFor by remember { mutableStateOf<JSONObject?>(null) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var showSingleStockDialog by remember { mutableStateOf(false) }
    var viewingDeepAiFor by remember { mutableStateOf<Pair<String, JSONObject?>?>(null) }
    var inspectingSignal by remember { mutableStateOf<JSONObject?>(null) }
    var isRunningDeepAiFor by remember { mutableStateOf<String?>(null) }
    var kitePrefill by remember { mutableStateOf<KiteOrderPrefill?>(null) }
    var dismissedCriticalHashes by remember { mutableStateOf(setOf<String>()) }
    var readingArticle by remember { mutableStateOf<Pair<String, String>?>(null) }
    var alertingStock by remember { mutableStateOf<Pair<String, Double>?>(null) }

    val deepAiReviewsMap = statusJson?.optJSONObject("deep_ai_reviews")

    val portfolio = statusJson?.optJSONObject("portfolio")
    val realPortfolio = statusJson?.optJSONObject("real_portfolio")
    val realCapital = realPortfolio?.optDouble("capital", 1000000.0) ?: 1000000.0
    val swapSuggestions = statusJson?.optJSONArray("swap_suggestions") ?: JSONArray()
    val marketState = portfolio?.optString("market_state", "STRONG") ?: "STRONG"
    val runDate = portfolio?.optString("run_date", "") ?: ""

    val aiBrief = statusJson?.optJSONObject("ai_brief")
    val aiMarketBrief = aiBrief?.optString("market_brief", "")?.takeIf { it != "null" } ?: ""
    val aiPortfolioAdvice = aiBrief?.optString("portfolio_advice", "")?.takeIf { it != "null" } ?: ""
    val aiBriefDate = aiBrief?.optString("review_date", "")?.takeIf { it != "null" } ?: ""

    val allSignals = statusJson?.optJSONArray("signals") ?: JSONArray()
    val signalsList = remember(allSignals) {
        (0 until allSignals.length()).map { allSignals.getJSONObject(it) }
    }

    val actionableSignals = remember(signalsList) {
        signalsList.filter { s ->
            s.optBoolean("is_actionable", false)
        }
    }
    val allFavorites = statusJson?.optJSONArray("favorites") ?: JSONArray()
    val favoritesList = remember(allFavorites) {
        (0 until allFavorites.length()).map { allFavorites.getJSONObject(it) }
    }

    val shadowTrackerObj = statusJson?.optJSONObject("shadow_tracker")
    val shadowSummary = shadowTrackerObj?.optJSONObject("summary")
    val shadowItemsArr = shadowTrackerObj?.optJSONArray("items") ?: JSONArray()
    val shadowList = remember(shadowItemsArr) {
        (0 until shadowItemsArr.length()).map { shadowItemsArr.getJSONObject(it) }
    }

    val inBuyZoneCount = remember(shadowSummary) { shadowSummary?.optInt("in_buy_zone_count", 0) ?: 0 }
    val totalTracked = remember(shadowSummary) { shadowSummary?.optInt("total_tracked", 0) ?: shadowList.size }
    val pendingCount = remember(shadowSummary) { shadowSummary?.optInt("pending_count", 0) ?: 0 }
    val stoppedCount = remember(shadowSummary) { shadowSummary?.optInt("stopped_count", 0) ?: 0 }
    val winRate = remember(shadowSummary) { shadowSummary?.optDouble("win_rate", 0.0) ?: 0.0 }
    val avgReturn = remember(shadowSummary) { shadowSummary?.optDouble("avg_return", 0.0) ?: 0.0 }

    val filteredShadowList = remember(shadowList, trackerFilter) {
        when (trackerFilter) {
            "BUY_ZONE" -> shadowList.filter { it.optString("status") == "IN_BUY_ZONE" }
            "OPEN" -> shadowList.filter { it.optString("status") != "STOPPED_OUT" }
            "CLOSED" -> shadowList.filter { it.optString("status") == "STOPPED_OUT" }
            "WINNING" -> shadowList.filter { it.optDouble("current_pnl_pct", 0.0) > 0.0 && it.optString("status") != "PENDING" }
            "PENDING" -> shadowList.filter { it.optString("status") == "PENDING" }
            else -> shadowList
        }
    }

    var hidePlanInWatch by remember { mutableStateOf(true) }
    val rawList = when {
        mode == "actionable" && planSubTab == "FAV" -> favoritesList
        mode == "actionable" -> actionableSignals
        mode == "watchlist" && hidePlanInWatch -> signalsList.filter { !it.optBoolean("is_actionable", false) }
        else -> signalsList
    }

    fun openOrRunDeepAi(sym: String, cardDeepAi: JSONObject?) {
        val cached = cardDeepAi?.takeIf { it.optString("detailed_report").isNotBlank() }
            ?: deepAiReviewsMap?.optJSONObject(sym)?.takeIf { it.optString("detailed_report").isNotBlank() }
        val isStale = cached?.optBoolean("is_stale", false) == true || (cached?.optInt("review_age_days", -1) ?: -1) >= 5
        if (cached != null && !isStale) {
            viewingDeepAiFor = sym to cached
            return
        }
        isRunningDeepAiFor = sym
        bridge.deepAiAnalyzeStock(sym) { res ->
            isRunningDeepAiFor = null
            res.onSuccess { rev ->
                viewingDeepAiFor = sym to rev
            }.onFailure {
                if (cached != null) viewingDeepAiFor = sym to cached
            }
        }
    }

    val displayList = remember(rawList, selectedSort, hidePlanInWatch) {
        val gradeOrder = mapOf("A+" to 6, "A" to 5, "B" to 4, "C" to 3, "PASS" to 1)
        when (selectedSort) {
            "AI" -> rawList.sortedWith(
                compareByDescending<JSONObject> { gradeOrder[it.optString("ai_grade", "").uppercase()] ?: 0 }
                    .thenByDescending { it.optInt("ai_conviction", 0) }
                    .thenByDescending { it.optDouble("rank_score", 0.0) }
            )
            "VCP" -> rawList.sortedByDescending { it.optInt("vcp_score", 0) }
            "RS" -> rawList.sortedByDescending { it.optDouble("rs", 0.0) }
            "STOP" -> rawList.sortedBy { it.optDouble("stop_pct", 99.0) }
            else -> rawList.sortedByDescending { it.optDouble("rank_score", 0.0) }
        }
    }

    fun toggleFavoriteStock(signal: JSONObject) {
        val sym = signal.optString("symbol", "").trim().uppercase()
        if (sym.isBlank()) return
        val src = if (mode == "actionable") (if (planSubTab == "FAV") "FAVOURITES" else "PLAN") else "WATCH"
        scope.launch(Dispatchers.IO) {
            runCatching {
                val res = JSONObject(
                    Python.getInstance().getModule("app_entry")
                        .callAttr("toggle_favorite", dataDir.absolutePath, sym, src, signal.toString())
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

    fun saveNoteForStock(sym: String, noteText: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                Python.getInstance().getModule("app_entry")
                    .callAttr("save_stock_note", dataDir.absolutePath, sym, noteText)
                DriveSyncManager.pushIfEnabledAsync(context, "stock_note")
                withContext(Dispatchers.Main) {
                    editingNoteFor = null
                    onRefresh()
                }
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            if (mode == "actionable") {
                val selIdx = if (planSubTab == "FAV") 1 else 0
                TabRow(
                    selectedTabIndex = selIdx,
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary
                ) {
                    Tab(
                        selected = selIdx == 0,
                        onClick = { planSubTab = "PLAN" },
                        text = {
                            Text(
                                "Actionable Plan (${actionableSignals.size})",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    )
                    Tab(
                        selected = selIdx == 1,
                        onClick = { planSubTab = "FAV" },
                        text = {
                            Text(
                                "★ Favourites (${favoritesList.size})",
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
    ) { innerPad ->
        val critAlertsArr = statusJson?.optJSONArray("critical_news_alerts") ?: JSONArray()
        val favSymbolsSet = favoritesList.map { it.optString("symbol").uppercase() }.toSet()
        val watchSymbolsSet = displayList.map { it.optString("symbol").uppercase() }.toSet()
        val tabCritNews = (0 until critAlertsArr.length())
            .map { critAlertsArr.getJSONObject(it) }
            .filter { item ->
                val th = item.optString("title_hash", "")
                val sc = item.optString("scope", "HOLDING").uppercase()
                val symU = item.optString("symbol", "").uppercase()
                val matchesTab = when {
                    mode == "actionable" && planSubTab == "FAV" -> symU in favSymbolsSet
                    mode == "actionable" -> sc == "PLAN" || symU in watchSymbolsSet
                    else -> sc in listOf("WATCHLIST", "WATCH", "PLAN") || symU in watchSymbolsSet
                }
                matchesTab && th !in dismissedCriticalHashes
            }
        val hasStickySort = !(mode == "actionable" && planSubTab == "FAV")
        val stickyOffsetPx = with(LocalDensity.current) { 56.dp.roundToPx() }
        val preCardCount = 1 +
            (if (hasStickySort) 1 else 0) +
            (if (mode == "actionable" && aiMarketBrief.isNotBlank()) 1 else 0) +
            (if (mode == "actionable" && swapSuggestions.length() > 0) 1 else 0) +
            (if (tabCritNews.isNotEmpty()) 1 else 0)

        LaunchedEffect(targetScrollSymbol, planSubTab, displayList.size, preCardCount) {
            val tSym = targetScrollSymbol?.trim()
            if (!tSym.isNullOrBlank()) {
                if (mode == "actionable" && planSubTab == "FAV") {
                    val inFav = displayList.any { it.optString("symbol", "").equals(tSym, ignoreCase = true) }
                    if (!inFav) {
                        planSubTab = "ALL"
                        return@LaunchedEffect
                    }
                }
                if (displayList.isNotEmpty()) {
                    val idx = displayList.indexOfFirst {
                        it.optString("symbol", "").equals(tSym, ignoreCase = true)
                    }
                    if (idx >= 0) {
                        listState.animateScrollToItem(
                            index = preCardCount + idx,
                            scrollOffset = if (hasStickySort) -stickyOffsetPx else 0
                        )
                    }
                    onTargetScrollHandled()
                }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPad),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    // Compact Section Header + Date (scrolls with content)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = when {
                            mode == "actionable" && planSubTab == "FAV" -> "★ Favourites (${favoritesList.size})"
                            mode == "actionable" -> "Actionable Plan (${actionableSignals.size})"
                            else -> "Watchlist (${signalsList.size})"
                        },
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (runDate.isNotBlank()) {
                        val isScanStale = try {
                            java.time.temporal.ChronoUnit.DAYS.between(
                                java.time.LocalDate.parse(runDate.take(10)),
                                java.time.LocalDate.now()
                            ) > 1
                        } catch (_: Exception) { false }
                        Text(
                            text = "Last Run: $runDate",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isScanStale) Color(0xFFFF5252) else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = if (isScanStale) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }

                // Compact Single-Row Action & AI Bar
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    item {
                        OutlinedButton(
                            onClick = { showSingleStockDialog = true },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Stock", fontSize = 11.5.sp)
                        }
                    }
                    if (!(mode == "actionable" && planSubTab == "FAV")) {
                        item {
                            FilledTonalButton(
                                onClick = { bridge.runToday() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier
                                    .height(32.dp)
                                    .onGloballyPositioned { coords ->
                                        if (mode == "actionable") {
                                            onRegisterTourTarget("scan", coords.boundsInRoot())
                                        }
                                    }
                            ) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Scan", fontSize = 11.5.sp)
                            }
                        }
                        item {
                            OutlinedButton(
                                onClick = { bridge.aiReview() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier
                                    .height(32.dp)
                                    .onGloballyPositioned { coords ->
                                        if (mode == "actionable") {
                                            onRegisterTourTarget("gemini_ai", coords.boundsInRoot())
                                        }
                                    }
                            ) {
                                Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(13.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Gemini AI", fontSize = 11.5.sp)
                            }
                        }
                        item {
                            OutlinedButton(
                                onClick = { bridge.exportPromptAndShare() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier
                                    .height(32.dp)
                                    .onGloballyPositioned { coords ->
                                        if (mode == "actionable") {
                                            onRegisterTourTarget("claude_ai", coords.boundsInRoot())
                                        }
                                    }
                            ) {
                                Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(13.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Claude", fontSize = 11.5.sp)
                            }
                        }
                    }
                }
            }
        }

        // Sort chips stay pinned while scrolling; hidden in Favourites
        if (!(mode == "actionable" && planSubTab == "FAV")) {
            stickyHeader {
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxWidth()) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (mode == "watchlist") {
                            item {
                                FilterChip(
                                    selected = hidePlanInWatch,
                                    onClick = { hidePlanInWatch = !hidePlanInWatch },
                                    label = { Text("Hide Plan", fontSize = 12.sp) },
                                    leadingIcon = if (hidePlanInWatch) {
                                        { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(14.dp)) }
                                    } else null
                                )
                            }
                        }
                        item {
                            FilterChip(
                                selected = selectedSort == "RANK",
                                onClick = { selectedSort = "RANK" },
                                label = { Text("🔥 Top Ranked", fontSize = 12.sp) },
                                leadingIcon = if (selectedSort == "RANK") {
                                    { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(14.dp)) }
                                } else null
                            )
                        }
                        item {
                            FilterChip(
                                selected = selectedSort == "AI",
                                onClick = { selectedSort = "AI" },
                                label = { Text("✨ AI Grade", fontSize = 12.sp) }
                            )
                        }
                        item {
                            FilterChip(
                                selected = selectedSort == "VCP",
                                onClick = { selectedSort = "VCP" },
                                label = { Text("VCP (5 ➔ 1)", fontSize = 12.sp) }
                            )
                        }
                        item {
                            FilterChip(
                                selected = selectedSort == "RS",
                                onClick = { selectedSort = "RS" },
                                label = { Text("RS Rating (High ➔ Low)", fontSize = 12.sp) }
                            )
                        }
                        item {
                            FilterChip(
                                selected = selectedSort == "STOP",
                                onClick = { selectedSort = "STOP" },
                                label = { Text("Tightest Stop %", fontSize = 12.sp) }
                            )
                        }
                    }
                }
            }
        }

        if (displayList.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        when {
                            mode == "actionable" && planSubTab == "FAV" -> "No favourite stocks yet. Tap ★ on any stock card in Plan, Watch, Portfolio, or Search to save it here."
                            mode == "actionable" -> "No high-conviction actionable signals today. Check Watchlist or run Scan Now."
                            else -> "No scanned stocks available. Run today's scan first."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
                    if (mode == "actionable" && aiMarketBrief.isNotBlank()) {
                        item {
                            val isStaleBrief = aiBriefDate.isNotBlank() && runDate.isNotBlank() && aiBriefDate != runDate
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isDark) Color(0xFF141E2B) else Color(0xFFEAF2FD)
                                )
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        "✨ AI Earnings & Market Brief${if (aiBriefDate.isNotBlank()) " ($aiBriefDate${if (isStaleBrief) " · tap Gemini AI to refresh" else ""})" else ""}",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    val briefBullets = splitAiBullets(aiMarketBrief)
                                    val primaryClr = MaterialTheme.colorScheme.primary
                                    briefBullets.forEach { b ->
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
                    if (mode == "actionable" && swapSuggestions.length() > 0) {
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.25.dp, if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isDark) Color(0xFF282012) else Color(0xFFFFF8E1)
                                )
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        "⚖️ Capital Rotation Suggestion (${String.format("%.0f", realPortfolio?.optDouble("deployed_pct", 0.0) ?: 0.0)}% Deployed)",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFFFAB219)
                                    )
                                    for (idx in 0 until swapSuggestions.length()) {
                                        val sw = swapSuggestions.getJSONObject(idx)
                                        Text(
                                            sw.optString("reason", ""),
                                            style = MaterialTheme.typography.bodySmall,
                                            fontSize = 11.5.sp
                                        )
                                    }
                                }
                            }
                        }
                    }

                    val showNewsBanners = statusJson?.optJSONObject("notification_prefs")?.optBoolean("show_news_banners", true) ?: true
                    if (showNewsBanners && tabCritNews.isNotEmpty()) {
                        item {
                            GroupedNewsCard(
                                titlePrefix = if (mode == "watchlist") "🚨 Watchlist Critical Alerts (±5%)" else "🚨 Plan Critical Alerts (±5%)",
                                items = tabCritNews,
                                containerColor = MaterialTheme.colorScheme.surface,
                                titleColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828),
                                greenColor = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32),
                                redColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828),
                                showScopeBadge = true,
                                neutralTag = "• CRIT",
                                neutralColor = Color(0xFFFAB219),
                                onDismissItem = { th ->
                                    if (th.isNotBlank()) {
                                        dismissedCriticalHashes = dismissedCriticalHashes + th
                                        scope.launch(Dispatchers.IO) {
                                            runCatching {
                                                Python.getInstance().getModule("app_entry")
                                                    .callAttr("dismiss_critical_news", dataDir.absolutePath, th)
                                            }
                                            com.vcp.trading.sync.DriveSyncManager.pushIfEnabledAsync(context, "news_dismiss")
                                            withContext(Dispatchers.Main) { onRefresh() }
                                        }
                                    }
                                },
                                onOpenLink = { link ->
                                    if (link.startsWith("http")) readingArticle = "Critical News" to link
                                },
                                horizontalPadding = 0.dp
                            )
                        }
                    }
                    items(
                        items = displayList,
                        key = { "${mode}_${planSubTab}_${it.optString("symbol")}" }
                    ) { signal ->
                        val sym = signal.optString("symbol")
                        val isFirstCard = (mode == "actionable" && displayList.firstOrNull() === signal)
                        val cardDeepAi = signal.optJSONObject("deep_ai") ?: deepAiReviewsMap?.optJSONObject(sym)
                        val openKiteForSig: () -> Unit = {
                            val close = signal.optDouble("close", signal.optDouble("pivot", 0.0))
                            val stop = signal.optDouble("stop", 0.0)
                            val qty = signal.optInt("suggested_qty", 1)
                            val act = signal.optString("action", "BUY")
                            kitePrefill = KiteOrderPrefill(
                                symbol = sym,
                                transactionType = "BUY",
                                qty = qty,
                                price = if (act == "WAIT-TRIGGER") signal.optDouble("pivot", close) else close,
                                stopPrice = stop,
                                orderType = if (act == "WAIT-TRIGGER") "SL-M" else "LIMIT"
                            )
                        }
                        if (mode == "watchlist") {
                            CompactWatchlistCard(
                                signal = signal,
                                isDark = isDark,
                                deepAiReview = cardDeepAi,
                                onToggleFavorite = { toggleFavoriteStock(signal) },
                                onEditNote = { editingNoteFor = sym to signal.optString("user_note", "") },
                                onOpenHub = { inspectingSignal = signal }
                            )
                        } else {
                            CompactPlanCard(
                                signal = signal,
                                isDark = isDark,
                                deepAiReview = cardDeepAi,
                                isRunningDeepAi = (isRunningDeepAiFor == sym),
                                onDeepAiAnalyzeSingle = { openOrRunDeepAi(sym, cardDeepAi) },
                                onOpenKiteOrder = openKiteForSig,
                                onToggleFavorite = { toggleFavoriteStock(signal) },
                                onEditNote = { editingNoteFor = sym to signal.optString("user_note", "") },
                                onOpenHub = { inspectingSignal = signal }
                            )
                        }
                    }
        }
    }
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
                Button(onClick = { saveNoteForStock(noteSym, noteText) }) { Text("Save") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (existingNote.isNotBlank()) {
                        TextButton(onClick = { saveNoteForStock(noteSym, "") }) {
                            Text("Clear", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    TextButton(onClick = { editingNoteFor = null }) { Text("Cancel") }
                }
            }
        )
    }

    // In-App Interactive Chart Dialog
    viewingChartFor?.let { sig ->
        InteractiveChartDialog(
            symbol = sig.optString("symbol"),
            chartPath = sig.optString("chart_path", ""),
            pivot = sig.optDouble("pivot", 0.0),
            stop = sig.optDouble("stop", 0.0),
            ltp = sig.optDouble("close", 0.0),
            onDismiss = { viewingChartFor = null }
        )
    }

    alertingStock?.let { (aSym, aLtp) ->
        CreatePriceAlertDialog(
            initialSymbol = aSym,
            initialLtp = aLtp,
            onDismiss = { alertingStock = null },
            onSaved = {
                alertingStock = null
                onRefresh()
            }
        )
    }

    // Paste Claude / Manual AI Reply JSON Dialog
    // Single-Stock VCP + AI Analyzer Dialog
    if (showSingleStockDialog) {
        var querySym by remember { mutableStateOf("") }
        var isAnalyzing by remember { mutableStateOf(false) }
        var singleResult by remember { mutableStateOf<JSONObject?>(null) }
        var singleError by remember { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { showSingleStockDialog = false },
            title = { Text("Check Any NSE Stock", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = querySym,
                            onValueChange = { querySym = it.uppercase() },
                            label = { Text("Symbol (e.g. HAL, TRENT)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            enabled = !isAnalyzing && querySym.isNotBlank(),
                            onClick = {
                                isAnalyzing = true
                                singleError = null
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        val resStr = Python.getInstance().getModule("app_entry")
                                            .callAttr("analyze_single_stock", dataDir.absolutePath, querySym.trim())
                                            .toString()
                                        val resJson = JSONObject(resStr)
                                        withContext(Dispatchers.Main) {
                                            isAnalyzing = false
                                            if (resJson.optBoolean("success", false)) {
                                                singleResult = resJson.optJSONObject("stock")
                                            } else {
                                                singleError = resJson.optString("error", "Analysis failed")
                                            }
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            isAnalyzing = false
                                            singleError = e.message ?: "Error analyzing stock"
                                        }
                                    }
                                }
                            }
                        ) {
                            Text(if (isAnalyzing) "..." else "Run")
                        }
                    }

                    if (singleError != null) {
                        Text(singleError!!, color = Color(0xFFEB5757), style = MaterialTheme.typography.bodySmall)
                    }

                    singleResult?.let { st ->
                        val sSym = st.optString("symbol")
                        val sAct = st.optString("action")
                        val sClose = st.optDouble("close", 0.0)
                        val sPivot = st.optDouble("pivot", 0.0)
                        val sStop = st.optDouble("stop", 0.0)
                        val sStopPct = st.optDouble("stop_pct", 0.0)
                        val sRs = st.optDouble("rs", 0.0)
                        val sVcp = st.optInt("vcp_score", 0)
                        val sTt = st.optString("tt", "")
                        val sGrade = st.optString("ai_grade", "").let { if (it == "null") "" else it }
                        val sThesis = st.optString("ai_thesis", "").let { if (it == "null") "" else it }
                        val sWhy = st.optJSONArray("why_bullets") ?: JSONArray()

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    val idx = displayList.indexOfFirst {
                                        it.optString("symbol", "").equals(sSym, ignoreCase = true)
                                    }
                                    showSingleStockDialog = false
                                    if (idx >= 0) {
                                        scope.launch { listState.animateScrollToItem(idx) }
                                    }
                                },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("$sSym · $sAct", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                val isFavSearch = favoritesList.any { it.optString("symbol").equals(sSym, ignoreCase = true) }
                                Text(
                                    if (isFavSearch) "★" else "☆",
                                    fontSize = 18.sp,
                                    color = if (isFavSearch) Color(0xFFFAB219) else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .clickable {
                                            scope.launch(Dispatchers.IO) {
                                                com.chaquo.python.Python.getInstance().getModule("app_entry")
                                                    .callAttr("toggle_favorite", dataDir.absolutePath, sSym, "SINGLE_STOCK", st.toString())
                                                withContext(Dispatchers.Main) { onRefresh() }
                                            }
                                        }
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                                Text("VCP $sVcp/5 · RS ${sRs.toInt()} · TT $sTt", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        Text(
                            "Close ₹${fmtIn(sClose)} · Pivot ₹${fmtIn(sPivot)} · Stop ₹${fmtIn(sStop, 1)} ($sStopPct%)",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "1% Risk Size: ${st.optInt("suggested_qty")} sh (Alloc ₹${fmtIn(st.optDouble("suggested_alloc"), 0)})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        for (i in 0 until minOf(3, sWhy.length())) {
                            Text("• ${sWhy.getString(i)}", fontSize = 11.sp)
                        }
                        if (sGrade.isNotBlank()) {
                            Text("AI Grade: $sGrade — $sThesis", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF00C087))
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    viewingChartFor = st
                                    showSingleStockDialog = false
                                },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                            ) { Text("📊 Chart", fontSize = 11.sp) }
                            OutlinedButton(
                                onClick = {
                                    val targetSym = sSym
                                    val cached = st.optJSONObject("deep_ai") ?: deepAiReviewsMap?.optJSONObject(targetSym)
                                    showSingleStockDialog = false
                                    openOrRunDeepAi(targetSym, cached)
                                },
                                modifier = Modifier.weight(1.25f),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                            ) { Text("✨ Deep AI", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSingleStockDialog = false }) { Text("Close") }
            }
        )
    }

    viewingDeepAiFor?.let { (deepSym, initialRev) ->
        var currentRev by remember(deepSym) { mutableStateOf(initialRev) }
        var refreshingDeep by remember(deepSym) { mutableStateOf(false) }

        Dialog(
            onDismissRequest = { viewingDeepAiFor = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth(0.95f)
                    .fillMaxHeight(0.88f),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Sheet Header
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (isDark) Color(0xFF1A1F24) else Color(0xFFF1F3F5))
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "✨ Deep AI Research: $deepSym",
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp
                            )
                            val rDate = currentRev?.optString("review_date", "") ?: ""
                            val rAge = currentRev?.optInt("review_age_days", -1) ?: -1
                            if (rDate.isNotBlank()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "Report Date: $rDate",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (rAge >= 0) {
                                        val (ageLbl, ageCol) = when {
                                            rAge >= 5 -> "${rAge}d old • Stale" to Color(0xFFFF5252)
                                            rAge >= 3 -> "${rAge}d old • Aging" to Color(0xFFFAB219)
                                            rAge == 0 -> "Today" to Color(0xFF00C087)
                                            else -> "${rAge}d old" to Color(0xFF00C087)
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(4.dp),
                                            color = ageCol.copy(alpha = 0.16f)
                                        ) {
                                            Text(
                                                ageLbl,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = ageCol,
                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        IconButton(onClick = { viewingDeepAiFor = null }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Filled.Close, contentDescription = "Close")
                        }
                    }

                    // Body
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val rev = currentRev
                        if (rev == null) {
                            Text("No Deep AI report yet. Tap Refresh Deep AI below to generate one.")
                        } else {
                            val dGrade = rev.optString("grade", "")
                            val dVerdict = rev.optString("verdict", "")
                            val dTarget = rev.optDouble("target", 0.0)
                            val dDetailed = rev.optString("detailed_report", "")
                            val dSetup = rev.optString("setup_summary", "")
                            val dVol = rev.optString("volume_price_analysis", "")
                            val dEarn = rev.optString("earnings_financials", "")
                            val dNews = rev.optString("news_catalysts", "")
                            val dHold = rev.optString("hold_exit_plan", "")
                            val dRisk = rev.optString("failure_risk", "")

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (dGrade.isNotBlank()) {
                                    Badge(containerColor = MaterialTheme.colorScheme.primaryContainer) {
                                        Text(
                                            dGrade,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                if (dVerdict.isNotBlank()) {
                                    Badge(containerColor = Color(0xFF00C087).copy(alpha = 0.2f)) {
                                        Text(
                                            dVerdict,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32),
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                if (dTarget > 0) {
                                    Text(
                                        "Target ₹${fmtIn(dTarget, 0)}",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
                                    )
                                }
                            }

                            @Composable
                            fun DeepSection(title: String, body: String, tint: Color = Color.Unspecified) {
                                if (body.isBlank() || body == "null") return
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isDark) Color(0xFF1A1D21) else Color(0xFFF8F9FA)
                                ) {
                                    Column(modifier = Modifier.padding(12.dp)) {
                                        Text(
                                            title,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.5.sp,
                                            color = if (tint != Color.Unspecified) tint else MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            highlightAiText(body, isDark, MaterialTheme.colorScheme.primary),
                                            fontSize = 12.5.sp,
                                            lineHeight = 18.sp,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }

                            DeepSection("📋 Detailed Research Report", dDetailed)
                            DeepSection("📈 Setup & Structure", dSetup)
                            DeepSection("📊 3M Volume & Price Action", dVol)
                            DeepSection("💰 Earnings & Financials", dEarn)
                            DeepSection("📰 News & Catalysts", dNews)
                            DeepSection("🎯 Hold / Exit Execution Plan", dHold)
                            DeepSection("⚠️ Key Failure Risk", dRisk, if (isDark) Color(0xFFFAB219) else Color(0xFFE65100))
                        }
                    }

                    // Bottom Action Bar
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { bridge.exportDeepPromptAndShare(deepSym) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("Claude Prompt", fontSize = 12.sp)
                        }
                        Button(
                            enabled = !refreshingDeep,
                            onClick = {
                                refreshingDeep = true
                                bridge.deepAiAnalyzeStock(deepSym) { res ->
                                    refreshingDeep = false
                                    res.onSuccess { updated -> currentRev = updated }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            if (refreshingDeep) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Analyzing…", fontSize = 12.sp)
                            } else {
                                Text("↻ Re-run Deep AI", fontSize = 12.sp)
                            }
                        }
                        TextButton(onClick = { viewingDeepAiFor = null }) {
                            Text("Close", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }

    inspectingSignal?.let { rawSig ->
        val hubSym = rawSig.optString("symbol")
        val liveSig = (signalsList + favoritesList).firstOrNull { it.optString("symbol") == hubSym } ?: rawSig
        val liveDeepAi = liveSig.optJSONObject("deep_ai") ?: deepAiReviewsMap?.optJSONObject(hubSym)
        StockDecisionDialog(
            signal = liveSig,
            statusJson = statusJson,
            deepAiReview = liveDeepAi,
            isRunningDeepAi = (isRunningDeepAiFor == hubSym),
            onGenerateOrRefreshDeepAi = {
                isRunningDeepAiFor = hubSym
                bridge.deepAiAnalyzeStock(hubSym) {
                    isRunningDeepAiFor = null
                    onRefresh()
                }
            },
            onOpenLiveChart = { viewingChartFor = liveSig },
            onToggleFavorite = { toggleFavoriteStock(liveSig) },
            onEditNote = { editingNoteFor = hubSym to liveSig.optString("user_note", "") },
            onOpenKiteOrder = {
                val close = liveSig.optDouble("close", liveSig.optDouble("pivot", 0.0))
                val stop = liveSig.optDouble("stop", 0.0)
                val qty = liveSig.optInt("suggested_qty", 1)
                val act = liveSig.optString("action", "BUY")
                kitePrefill = KiteOrderPrefill(
                    symbol = hubSym,
                    transactionType = "BUY",
                    qty = if (qty > 0) qty else 1,
                    price = close,
                    stopPrice = stop,
                    orderType = if (act == "WAIT-TRIGGER") "SL-M" else "LIMIT"
                )
            },
            onRefreshParent = onRefresh,
            onDismiss = { inspectingSignal = null }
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

    readingArticle?.let { (artTitle, artUrl) ->
        InAppArticleDialog(
            title = artTitle,
            url = artUrl,
            onDismiss = { readingArticle = null }
        )
    }
}

@Composable
fun RankedSignalCard(
    signal: JSONObject,
    isDark: Boolean,
    realCapital: Double,
    deepAiReview: JSONObject? = null,
    isRunningDeepAi: Boolean = false,
    onOpenLiveChart: () -> Unit,
    onOpenTradingView: (String) -> Unit,
    onDeepAiAnalyzeSingle: () -> Unit,
    onOpenKiteOrder: () -> Unit = {},
    onRegisterTourTarget: (String, Rect) -> Unit = { _, _ -> },
    onToggleFavorite: () -> Unit = {},
    onEditNote: () -> Unit = {},
    onOpenHub: () -> Unit = {},
    onCreateAlert: () -> Unit = {}
) {
    val symbol = signal.optString("symbol", "")
    var showCautions by remember(symbol) { mutableStateOf(false) }
    val curSymbol by rememberUpdatedState(symbol)
    val curOnOpenLiveChart by rememberUpdatedState(onOpenLiveChart)
    val curOnOpenTradingView by rememberUpdatedState(onOpenTradingView)
    val curOnDeepAi by rememberUpdatedState(onDeepAiAnalyzeSingle)
    val curOnToggleFavorite by rememberUpdatedState(onToggleFavorite)
    val curOnOpenHub by rememberUpdatedState(onOpenHub)
    val isFavorite = signal.optBoolean("is_favorite", false)
    val userNote = signal.optString("user_note", "").trim()
    val action = signal.optString("action", "WATCH")
    val close = signal.optDouble("close", 0.0)
    val pivot = signal.optDouble("pivot", 0.0)
    val stop = signal.optDouble("stop", 0.0)
    val stopPct = signal.optDouble("stop_pct", 0.0)
    val rs = signal.optDouble("rs", 0.0)
    val vcpScore = signal.optInt("vcp_score", 0)
    val note = signal.optString("note", "")

    val actionableRank = if (signal.has("actionable_rank") && !signal.isNull("actionable_rank")) signal.optInt("actionable_rank", 0) else 0
    val rank = if (actionableRank > 0) actionableRank else signal.optInt("rank", 0)
    val isTopPick = signal.optBoolean("is_top_pick", false)
    val freshnessLabel = signal.optString("freshness_label", "")
    val suggestedQty = signal.optInt("suggested_qty", 0)
    val suggestedAlloc = signal.optDouble("suggested_alloc", 0.0)

    val contractions = signal.optString("contractions", "")
    val volDryup = signal.optDouble("vol_dryup", 0.0)

    val orderSpec = signal.optString("order_spec", "")
    val whyBullets = signal.optJSONArray("why_bullets") ?: JSONArray()
    val cautions = signal.optJSONArray("cautions") ?: JSONArray()
    val tagTxt = signal.optString("tag_txt", "")
    val chartPath = signal.optString("chart_path", "")

    val aiGrade = signal.optString("ai_grade", "").let { if (it == "null") "" else it }
    val aiVerdict = signal.optString("ai_verdict", "").let { if (it == "null") "" else it }
    val aiThesis = signal.optString("ai_thesis", "").let { if (it == "null") "" else it }
    val aiRisks = signal.optString("ai_risks", "").let { if (it == "null") "" else it }
    val aiCatalyst = signal.optString("ai_catalyst", "").let { if (it == "null") "" else it }
    val aiTarget = signal.optDouble("ai_target", 0.0).let { if (it.isNaN()) 0.0 else it }
    val aiConviction = signal.optInt("ai_conviction", 0)

    val actionColor = when {
        action.startsWith("BUY") -> if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
        action == "WAIT-TRIGGER" -> if (isDark) Color(0xFFFAB219) else Color(0xFFF57F17)
        action.startsWith("SELL") -> if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)
        else -> MaterialTheme.colorScheme.primary
    }

    val cardBorderColor = if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { curOnOpenHub() },
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.25.dp, cardBorderColor),
        colors = CardDefaults.cardColors(
            containerColor = if (isDark) Color(0xFF1B1E21) else Color(0xFFF8F9FA)
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            // Row 1: Rank Badge, Favorite Star, Full Symbol Name, Action Badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (rank > 0) {
                    Surface(
                        color = if (isTopPick) Color(0xFFE65100) else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(4.dp),
                        modifier = Modifier.padding(end = 6.dp)
                    ) {
                        Text(
                            text = if (isTopPick) "🔥#$rank" else "#$rank",
                            color = if (isTopPick) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                        )
                    }
                }

                Text(
                    text = if (isFavorite) "★" else "☆",
                    fontSize = 16.sp,
                    color = if (isFavorite) Color(0xFFFAB219) else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clickable { curOnToggleFavorite() }
                        .padding(end = 5.dp)
                )
                Text(
                    symbol,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.width(6.dp))
                val actionBadgeLabel = if (action == "WAIT-TRIGGER") "WAIT" else action
                Badge(
                    containerColor = actionColor.copy(alpha = 0.2f)
                ) {
                    Text(
                        actionBadgeLabel,
                        color = actionColor,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Row 2: Action Strip — Deep AI Report (+ age), In-App Chart, Live TV Chart
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val hasDeep = deepAiReview != null && deepAiReview.optString("detailed_report").isNotBlank()
                val deepGrade = deepAiReview?.optString("grade", "") ?: ""
                val deepAge = if (hasDeep) (deepAiReview.optInt("review_age_days", -1)) else -1
                val deepIsStale = hasDeep && (deepAiReview.optBoolean("is_stale", false) || deepAge >= 5)
                val deepIsAging = hasDeep && !deepIsStale && deepAge >= 3
                val deepBg = when {
                    !hasDeep -> Color(0xFFFAB219).copy(alpha = 0.16f)
                    deepIsStale -> Color(0xFFFF5252).copy(alpha = 0.16f)
                    deepIsAging -> Color(0xFFFAB219).copy(alpha = 0.16f)
                    else -> Color(0xFF00C087).copy(alpha = 0.16f)
                }
                val deepBorderCol = when {
                    !hasDeep -> Color(0xFFFAB219).copy(alpha = 0.55f)
                    deepIsStale -> Color(0xFFFF5252).copy(alpha = 0.55f)
                    deepIsAging -> Color(0xFFFAB219).copy(alpha = 0.55f)
                    else -> Color(0xFF00C087).copy(alpha = 0.5f)
                }
                val deepTxtCol = when {
                    !hasDeep -> if (isDark) Color(0xFFFAB219) else Color(0xFF8D5B00)
                    deepIsStale -> Color(0xFFFF5252)
                    deepIsAging -> if (isDark) Color(0xFFFAB219) else Color(0xFF8D5B00)
                    else -> if (isDark) Color(0xFF00C087) else Color(0xFF1B5E20)
                }
                val deepBtnTxt = if (hasDeep) {
                    val gPart = if (deepGrade.isNotBlank()) deepGrade else "✓"
                    val aPart = when {
                        deepAge >= 5 -> " • ${deepAge}d Stale"
                        deepAge >= 1 -> " • ${deepAge}d"
                        deepAge == 0 -> " • Today"
                        else -> ""
                    }
                    "✨AI Report ($gPart$aPart)"
                } else "✨AI Report"
                Surface(
                    onClick = { if (!isRunningDeepAi) curOnDeepAi() },
                    modifier = Modifier.onGloballyPositioned { onRegisterTourTarget("card_ai_report", it.boundsInRoot()) },
                    shape = RoundedCornerShape(8.dp),
                    color = deepBg,
                    border = BorderStroke(0.75.dp, deepBorderCol)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (isRunningDeepAi) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(10.dp),
                                strokeWidth = 1.5.dp,
                                color = Color(0xFFFAB219)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                "Analyzing…",
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                color = if (isDark) Color(0xFFFAB219) else Color(0xFF8D5B00)
                            )
                        } else {
                            Text(
                                deepBtnTxt,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                color = deepTxtCol
                            )
                        }
                    }
                }

                Surface(
                    onClick = { curOnOpenLiveChart() },
                    modifier = Modifier.onGloballyPositioned { onRegisterTourTarget("card_chart", it.boundsInRoot()) },
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Transparent,
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text(
                        "📊 Chart",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                Surface(
                    onClick = { curOnOpenTradingView(curSymbol) },
                    modifier = Modifier.onGloballyPositioned { onRegisterTourTarget("card_live_chart", it.boundsInRoot()) },
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Transparent,
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Filled.OpenInNew,
                            contentDescription = "Live Chart",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(11.dp)
                        )
                        Spacer(modifier = Modifier.width(3.dp))
                        Text(
                            "Live",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                Surface(
                    onClick = onCreateAlert,
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Transparent,
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text(
                        "🔔",
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                    )
                }

                val cardCtx = LocalContext.current
                val cardScope = rememberCoroutineScope()
                if (isKiteChartEnabled(cardCtx)) {
                    Surface(
                        onClick = { openKiteChart(cardCtx, cardScope, curSymbol) },
                        shape = RoundedCornerShape(8.dp),
                        color = Color.Transparent,
                        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Text(
                            "📈 Kite",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (freshnessLabel.isNotBlank() || tagTxt.isNotBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (freshnessLabel.isNotBlank()) {
                        Badge(
                            containerColor = when {
                                freshnessLabel.contains("PULLBACK") -> Color(0xFF1565C0)
                                freshnessLabel.contains("CARRYOVER") -> Color(0xFF6A1B9A)
                                else -> Color(0xFF00C087).copy(alpha = 0.2f)
                            }
                        ) {
                            Text(
                                freshnessLabel,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (freshnessLabel.contains("NEW")) (if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)) else Color.White
                            )
                        }
                    }
                    if (tagTxt.isNotBlank()) {
                        Text(
                            tagTxt,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (orderSpec.isNotBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    orderSpec,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            val firstTriggerDate = signal.optString("first_trigger_date", "").let { if (it == "null" || it.isBlank()) null else it }
            val yieldSinceTrigger = signal.optDouble("yield_since_trigger", 0.0)
            val yieldR = signal.optDouble("yield_r", 0.0)
            val trackerStatus = signal.optString("tracker_status", "")
            val isNoisePullback = signal.optBoolean("is_noise_pullback", false)

            if (firstTriggerDate != null && trackerStatus.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = if (isNoisePullback) (if (isDark) Color(0xFF00C087).copy(alpha = 0.15f) else Color(0xFFE8F5E9)) else (if (isDark) Color(0xFF1E2225) else Color(0xFFF1F3F5)),
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                if (isNoisePullback) "🟢 In Buy Zone (Noise Pullback)" else if (trackerStatus == "IN_BUY_ZONE") "🟢 In Buy Zone" else if (trackerStatus == "EXTENDED") "⚠️ Extended" else "⏱️ Breakout Pending",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isNoisePullback || trackerStatus == "IN_BUY_ZONE") (if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)) else if (trackerStatus == "EXTENDED") (if (isDark) Color(0xFFFAB219) else Color(0xFFF57F17)) else MaterialTheme.colorScheme.primary
                            )
                            Text(
                                "First Trigger: $firstTriggerDate @ ₹${fmtIn(pivot)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            val pnlCol = if (yieldSinceTrigger >= 0) (if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)) else (if (isDark) Color(0xFFEB5757) else Color(0xFFC62828))
                            Text(
                                "Yield: ${if (yieldSinceTrigger >= 0) "+" else ""}${String.format("%.2f", yieldSinceTrigger)}%",
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = pnlCol
                            )
                            Text(
                                "(${if (yieldR >= 0) "+" else ""}${String.format("%.2f", yieldR)}R)",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = pnlCol
                            )
                        }
                    }
                }
            } else {
                Spacer(modifier = Modifier.height(4.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = if (isDark) Color(0xFF1E2225) else Color(0xFFF1F3F5),
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "⏱️ Yet to trigger",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Since Buy: 0.00%",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Pricing & Setup Grid
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text("LTP / Close", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("₹${fmtIn(close)}", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
                Column {
                    Text("Pivot", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("₹${fmtIn(pivot)}", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("Stop Loss", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "₹${fmtIn(stop, 1)} (${String.format("%.1f", stopPct)}%)",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        color = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)
                    )
                }
            }

            // Optional Chart Thumbnail if generated
            if (chartPath.isNotBlank()) {
                val chartFile = remember(chartPath) { File(chartPath) }
                if (chartFile.exists()) {
                    val bitmap = remember(chartFile) { BitmapFactory.decodeFile(chartFile.absolutePath) }
                    if (bitmap != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Chart for $symbol",
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onOpenLiveChart() },
                            contentScale = ContentScale.Fit
                        )
                    }
                }
            }

            // Why This Setup: Full Minervini Bullet Points (Ref Webview)
            if (whyBullets.length() > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (i in 0 until whyBullets.length()) {
                        Row(verticalAlignment = Alignment.Top) {
                            Text("• ", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            Text(
                                whyBullets.getString(i),
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            // Cautions & Exit Plan Accordion
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showCautions = !showCautions }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    if (showCautions) "▼ Cautions & exit plan" else "▶ Cautions & exit plan",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (showCautions) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, top = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (cautions.length() > 0) {
                        for (i in 0 until cautions.length()) {
                            Row(verticalAlignment = Alignment.Top) {
                                Text("⚠ ", fontSize = 11.sp, color = Color(0xFFFAB219))
                                Text(cautions.getString(i), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.Top) {
                        Text("• ", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                        Text("Exit Plan: Stop loss hit = exit. At +10% move stop to Breakeven. At +20% sell 1/3. Trail rest on 21-EMA / 50-SMA.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Custom User Note Strip (tappable to edit)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .clickable(onClick = onEditNote),
                shape = RoundedCornerShape(6.dp),
                color = if (userNote.isNotBlank()) {
                    Color(0xFFFAB219).copy(alpha = if (isDark) 0.14f else 0.12f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                }
            ) {
                Text(
                    text = if (userNote.isNotBlank()) "📝 Note: $userNote" else "📝 Add personal note…",
                    fontSize = 11.sp,
                    color = if (userNote.isNotBlank()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                )
            }

            // 1% Risk Position Size Calculator Box
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(6.dp),
                color = if (isDark) Color(0xFF14202B) else Color(0xFFE8F4FD)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        val capLakhs = realCapital / 100000.0
                        val capLabel = if (capLakhs % 1.0 == 0.0) "${capLakhs.toInt()}L" else String.format("%.1fL", capLakhs)
                        Text(
                            "1% Risk Sizing (₹$capLabel Cap):",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            "Buy $suggestedQty shares @ ₹${fmtIn(close, 1)} (Alloc ₹${fmtIn(suggestedAlloc, 0)})",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = onOpenKiteOrder,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(28.dp)
                        ) {
                            Text("🚀 Kite", fontSize = 11.sp)
                        }
                    }
                }
            }

            // AI Review Section (if present)
            if (aiGrade.isNotBlank() || aiThesis.isNotBlank() || aiCatalyst.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "AI: ",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium
                        )
                        if (aiGrade.isNotBlank()) {
                            Badge(containerColor = MaterialTheme.colorScheme.primaryContainer) {
                                Text(aiGrade, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                        }
                        if (aiConviction > 0) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                "★$aiConviction/5",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFFAB219)
                            )
                        }
                        if (aiVerdict.isNotBlank()) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                aiVerdict,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    if (aiTarget > close && close > stop && stop > 0) {
                        val rr = (aiTarget - close) / (close - stop)
                        Text(
                            "Target ₹${fmtIn(aiTarget, 0)} (${String.format("%.1f", rr)}R)",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
                        )
                    }
                }
                if (aiCatalyst.isNotBlank()) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        "📰 $aiCatalyst",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (aiThesis.isNotBlank()) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        highlightAiText(aiThesis, isDark, MaterialTheme.colorScheme.primary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                if (aiRisks.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        highlightAiText("⚠ Risk: $aiRisks", isDark, MaterialTheme.colorScheme.primary),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactPlanCard(
    signal: JSONObject,
    isDark: Boolean,
    deepAiReview: JSONObject? = null,
    isRunningDeepAi: Boolean = false,
    onDeepAiAnalyzeSingle: () -> Unit,
    onOpenKiteOrder: () -> Unit,
    onToggleFavorite: () -> Unit,
    onEditNote: () -> Unit,
    onOpenHub: () -> Unit
) {
    val symbol = signal.optString("symbol", "")
    val isFavorite = signal.optBoolean("is_favorite", false)
    val userNote = signal.optString("user_note", "").trim()
    val action = signal.optString("action", "WATCH")
    val close = signal.optDouble("close", 0.0)
    val pivot = signal.optDouble("pivot", 0.0)
    val stop = signal.optDouble("stop", 0.0)
    val stopPct = signal.optDouble("stop_pct", 0.0)
    val rs = signal.optDouble("rs", 0.0)
    val vcpScore = signal.optInt("vcp_score", 0)
    val volRatio = signal.optDouble("vol_ratio", 0.0)
    val suggestedQty = signal.optInt("suggested_qty", 0)
    val suggestedAlloc = signal.optDouble("suggested_alloc", 0.0)
    val actionableRank = if (signal.has("actionable_rank") && !signal.isNull("actionable_rank")) signal.optInt("actionable_rank", 0) else 0
    val rank = if (actionableRank > 0) actionableRank else signal.optInt("rank", 0)
    val isTopPick = signal.optBoolean("is_top_pick", false)
    val trackerStatus = signal.optString("tracker_status", "")
    val earnDays = if (signal.has("earnings_trading_days") && !signal.isNull("earnings_trading_days")) signal.optInt("earnings_trading_days", 0) else 0
    val inAgentOpen = signal.optBoolean("in_agent_open", false)
    val inAgentWatch = signal.optBoolean("in_agent_watch", false)
    val inAgent = signal.optBoolean("in_agent", false)
    val inReal = signal.optBoolean("in_real", false)

    val deepGrade = deepAiReview?.optString("grade", "")?.takeIf { it.isNotBlank() && it != "null" }
        ?: signal.optString("ai_grade", "").takeIf { it.isNotBlank() && it != "null" }
    val deepAge = deepAiReview?.optInt("report_age_days", -1) ?: -1
    val deepTarget = deepAiReview?.optDouble("target", 0.0)?.takeIf { it > 0 }
        ?: signal.optDouble("ai_target", 0.0).takeIf { it > 0 }
    val deepThesis = deepAiReview?.optString("setup_summary", "")?.takeIf { it.isNotBlank() && it != "null" }
        ?: signal.optString("ai_thesis", "").takeIf { it.isNotBlank() && it != "null" }
        ?: ""
    val waitingFor = signal.optString("waiting_for", "").takeIf { it.isNotBlank() && it != "null" } ?: ""
    val pivotGapPct = if (signal.has("pivot_gap_pct") && !signal.isNull("pivot_gap_pct")) {
        signal.optDouble("pivot_gap_pct", 0.0)
    } else if (pivot > 0 && close > 0) {
        ((close - pivot) / pivot) * 100.0
    } else null
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val green = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
    val red = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)
    val amber = if (isDark) Color(0xFFFAB219) else Color(0xFFF57F17)
    val actionColor = when {
        action.startsWith("BUY") -> green
        action == "WAIT-TRIGGER" -> amber
        action.startsWith("SELL") -> red
        else -> MaterialTheme.colorScheme.primary
    }
    val cardBorder = if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpenHub() },
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.25.dp, cardBorder),
        colors = CardDefaults.cardColors(containerColor = if (isDark) Color(0xFF1B1E21) else Color(0xFFF8F9FA))
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // Row 1: Rank + Star + Symbol + Action | AI Badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.weight(1f)) {
                    if (rank > 0) {
                        Surface(
                            color = if (isTopPick) Color(0xFFE65100) else MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(4.dp)
                        ) {
                            Text(
                                if (isTopPick) "🔥#$rank" else "#$rank",
                                color = if (isTopPick) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                            )
                        }
                    }
                    Text(
                        if (isFavorite) "★" else "☆",
                        fontSize = 15.sp,
                        color = if (isFavorite) Color(0xFFFAB219) else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.clickable(onClick = onToggleFavorite)
                    )
                    Text(symbol, fontSize = 15.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    Surface(color = actionColor.copy(alpha = 0.16f), shape = RoundedCornerShape(4.dp)) {
                        Text(
                            action,
                            color = actionColor,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                    if (inAgentOpen) {
                        Surface(color = green.copy(alpha = 0.16f), shape = RoundedCornerShape(4.dp)) {
                            Text("🤖 Held", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = green, maxLines = 1, softWrap = false, modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp))
                        }
                    } else if (inAgentWatch || inAgent) {
                        Surface(color = Color(0xFF00BCD4).copy(alpha = 0.16f), shape = RoundedCornerShape(4.dp)) {
                            Text("🤖 Watch", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00BCD4), maxLines = 1, softWrap = false, modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp))
                        }
                    }
                    if (inReal) {
                        Surface(color = Color(0xFF7C4DFF).copy(alpha = 0.16f), shape = RoundedCornerShape(4.dp)) {
                            Text("💼", fontSize = 9.sp, modifier = Modifier.padding(horizontal = 3.dp, vertical = 1.dp))
                        }
                    }
                }
                Surface(
                    onClick = onDeepAiAnalyzeSingle,
                    shape = RoundedCornerShape(6.dp),
                    color = if (deepGrade != null) amber.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    border = BorderStroke(0.75.dp, if (deepGrade != null) amber.copy(alpha = 0.6f) else MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text(
                        when {
                            isRunningDeepAi -> "✨ …"
                            deepGrade != null && deepAge >= 0 -> "✨ $deepGrade · ${deepAge}d"
                            deepGrade != null -> "✨ $deepGrade"
                            else -> "✨ AI"
                        },
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (deepGrade != null) amber else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            // Row 2: Single price strip (no duplication)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column {
                    Text("LTP", fontSize = 9.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("₹${fmtIn(close, 1)}", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Pivot", fontSize = 9.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("₹${fmtIn(pivot, 1)}", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                        if (pivotGapPct != null) {
                            val gapCol = when {
                                pivotGapPct >= 0.0 -> green
                                pivotGapPct >= -2.0 -> amber
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Text(
                                "(${if (pivotGapPct >= 0) "+" else ""}${String.format("%.1f", pivotGapPct)}%)",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = gapCol,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("Stop Loss", fontSize = 9.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("₹${fmtIn(stop, 1)} (${String.format("%.1f", stopPct)}%)", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = red, maxLines = 1, softWrap = false)
                }
            }

            // Row 3: Concise setup tags
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (trackerStatus == "IN_BUY_ZONE") {
                    Text("● Buy Zone", fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = green, maxLines = 1, softWrap = false)
                }
                if (rs > 0) {
                    Text("RS ${rs.toInt()}", fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
                }
                if (vcpScore > 0) {
                    Text("VCP $vcpScore/5", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
                }
                if (volRatio > 0) {
                    Text("Vol ${String.format("%.1f", volRatio)}x", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
                }
                if (earnDays in 1..3) {
                    Text("⚠ Earn ${earnDays}d", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = amber, maxLines = 1, softWrap = false)
                }
            }

            // Option B: Target/Thesis + Waiting-For Decision Box
            val refEntry = if (action == "WAIT-TRIGGER" && pivot > 0) pivot else close
            val tgtUpsidePct = if (deepTarget != null && refEntry > 0) ((deepTarget - refEntry) / refEntry) * 100.0 else null
            val riskPerSh = if (refEntry > stop && stop > 0) (refEntry - stop) else 0.0
            val tgtR = if (deepTarget != null && riskPerSh > 0) (deepTarget - refEntry) / riskPerSh else null
            val targetLine = buildString {
                if (deepTarget != null) {
                    append("🎯 Tgt ₹${fmtIn(deepTarget, 0)}")
                    if (tgtUpsidePct != null) {
                        append(" (+${String.format("%.1f", tgtUpsidePct)}%")
                        if (tgtR != null && tgtR > 0) append(" · ${String.format("%.1f", tgtR)}R")
                        append(")")
                    }
                }
                if (deepThesis.isNotBlank()) {
                    if (isNotEmpty()) append(" · ") else append("💡 ")
                    append(deepThesis)
                }
            }
            if (targetLine.isNotBlank() || waitingFor.isNotBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = if (isDark) Color(0xFF142129) else Color(0xFFEFF6FF),
                    border = BorderStroke(0.75.dp, cardBorder.copy(alpha = 0.65f))
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        if (targetLine.isNotBlank()) {
                            Text(
                                targetLine,
                                fontSize = 10.5.sp,
                                color = if (deepTarget != null) green else MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                        }
                        if (waitingFor.isNotBlank()) {
                            val isReady = waitingFor.startsWith("Ready")
                            Text(
                                "${if (isReady) "✅" else "⏳"} $waitingFor",
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isReady) green else amber,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Row 4: Sizing + TV, Kite & Log buttons
            val sizingText = if (action == "WAIT-TRIGGER" && pivot > 0 && suggestedQty > 0) {
                "Buy-Stop $suggestedQty @ ₹${fmtIn(pivot, 1)} (₹${fmtIn(suggestedQty * pivot, 0)})"
            } else {
                "Buy $suggestedQty @ ₹${fmtIn(close, 1)} (₹${fmtIn(suggestedAlloc, 0)})"
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    sizingText,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 6.dp)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { com.vcp.trading.ui.openTradingViewExternal(ctx, symbol) },
                        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("TV", fontSize = 10.5.sp, maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = onOpenKiteOrder,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("🚀 Kite", fontSize = 10.5.sp, maxLines = 1, softWrap = false)
                    }
                }
            }

            if (userNote.isNotBlank()) {
                Text(
                    "📝 $userNote",
                    fontSize = 10.5.sp,
                    color = amber,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onEditNote)
                )
            }
        }
    }
}

@Composable
private fun CompactWatchlistCard(
    signal: JSONObject,
    isDark: Boolean,
    deepAiReview: JSONObject? = null,
    onToggleFavorite: () -> Unit,
    onEditNote: () -> Unit,
    onOpenHub: () -> Unit
) {
    val symbol = signal.optString("symbol", "")
    val isFavorite = signal.optBoolean("is_favorite", false)
    val userNote = signal.optString("user_note", "").trim()
    val action = signal.optString("action", "WATCH")
    val close = signal.optDouble("close", 0.0)
    val pivot = signal.optDouble("pivot", 0.0)
    val stop = signal.optDouble("stop", 0.0)
    val stopPct = signal.optDouble("stop_pct", 0.0)
    val volRatio = signal.optDouble("vol_ratio", 0.0)
    val rs = signal.optDouble("rs", 0.0)
    val vcpScore = signal.optInt("vcp_score", 0)
    val extPct = if (pivot > 0 && close > 0) ((close - pivot) / pivot * 100.0) else 0.0
    val inAgentOpen = signal.optBoolean("in_agent_open", false)
    val inAgentWatch = signal.optBoolean("in_agent_watch", false)
    val inAgent = signal.optBoolean("in_agent", false)
    val inReal = signal.optBoolean("in_real", false)
    val watchBlocker = when {
        extPct < -0.5 -> "Below Pivot ${String.format("%.1f", extPct)}%"
        extPct > 5.0 -> "Extended +${String.format("%.1f", extPct)}%"
        stopPct > 8.0 -> "SL ${String.format("%.1f", stopPct)}% > 8%"
        volRatio in 0.01..1.49 -> "Need Vol ${String.format("%.1f", volRatio)}x"
        else -> ""
    }
    val deepGrade = deepAiReview?.optString("grade", "")?.takeIf { it.isNotBlank() && it != "null" }
        ?: signal.optString("ai_grade", "").takeIf { it.isNotBlank() && it != "null" }
    val green = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
    val red = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)
    val amber = if (isDark) Color(0xFFFAB219) else Color(0xFFF57F17)
    val actionColor = when {
        action.startsWith("BUY") -> green
        action == "WAIT-TRIGGER" -> amber
        action.startsWith("SELL") -> red
        else -> MaterialTheme.colorScheme.primary
    }
    val cardBorder = if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpenHub() },
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.25.dp, cardBorder),
        colors = CardDefaults.cardColors(containerColor = if (isDark) Color(0xFF1B1E21) else Color(0xFFF8F9FA))
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.weight(1f)) {
                    Text(
                        if (isFavorite) "★" else "☆",
                        fontSize = 14.sp,
                        color = if (isFavorite) Color(0xFFFAB219) else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.clickable(onClick = onToggleFavorite)
                    )
                    Text(symbol, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    Surface(color = actionColor.copy(alpha = 0.16f), shape = RoundedCornerShape(4.dp)) {
                        Text(
                            action,
                            color = actionColor,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                    if (inAgentOpen) {
                        Text("🤖 Held", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = green, maxLines = 1, softWrap = false)
                    } else if (inAgentWatch || inAgent) {
                        Text("🤖 Watch", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00BCD4), maxLines = 1, softWrap = false)
                    }
                    if (inReal) {
                        Text("💼", fontSize = 10.sp)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (deepGrade != null) {
                        Text("AI $deepGrade", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = amber, maxLines = 1, softWrap = false)
                    }
                    if (rs > 0) {
                        Text("RS ${rs.toInt()}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
                    }
                    if (vcpScore > 0) {
                        Text("V$vcpScore", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = green, maxLines = 1, softWrap = false)
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "LTP ₹${fmtIn(close, 1)} · Pivot ₹${fmtIn(pivot, 1)} (${if (extPct >= 0) "+" else ""}${String.format("%.1f", extPct)}%)",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 6.dp)
                )
                Text(
                    "SL ₹${fmtIn(stop, 1)} (${String.format("%.1f", stopPct)}%)",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = red,
                    maxLines = 1,
                    softWrap = false
                )
            }
            if (watchBlocker.isNotBlank()) {
                Text(
                    "⏳ $watchBlocker",
                    fontSize = 10.sp,
                    color = amber,
                    maxLines = 1,
                    softWrap = false
                )
            }
            if (userNote.isNotBlank()) {
                Text(
                    "📝 $userNote",
                    fontSize = 10.5.sp,
                    color = amber,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onEditNote)
                )
            }
        }
    }
}
