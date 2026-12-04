package com.vcp.trading.ui.screens

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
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
import com.vcp.trading.sync.DriveSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TradePlanScreen(
    bridge: VcpBridge,
    statusJson: JSONObject?,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    val dataDir = remember { VcpApp.getDataDir(context) }
    val scope = rememberCoroutineScope()
    val isDark = isSystemInDarkTheme()

    var selectedTab by remember { mutableIntStateOf(0) }
    var selectedSort by remember { mutableStateOf("RANK") } // RANK, VCP, RS, STOP
    var trackerFilter by remember { mutableStateOf("ALL") } // ALL, BUY_ZONE, WINNING, PENDING, STOPPED
    var loggingTrade by remember { mutableStateOf<JSONObject?>(null) }
    var viewingChartFor by remember { mutableStateOf<JSONObject?>(null) }
    var showSingleStockDialog by remember { mutableStateOf(false) }
    var showPasteAiDialog by remember { mutableStateOf(false) }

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

    val rawList = if (selectedTab == 0) actionableSignals else signalsList

    val displayList = remember(rawList, selectedSort) {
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

    fun logToRealTrades(signal: JSONObject, qty: Int, price: Double, stop: Double) {
        scope.launch(Dispatchers.IO) {
            try {
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                val sym = signal.optString("symbol")
                val setupStr = signal.toString()
                appEntry.callAttr("add_real_trade", dataDir.absolutePath, sym, runDate, price, qty, stop, setupStr)
                DriveSyncManager.pushIfEnabledAsync(context, "log_real_trade")
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Logged $sym ($qty shares) to Real Trades!", Toast.LENGTH_LONG).show()
                    loggingTrade = null
                    onRefresh()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Failed to log trade: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    Scaffold(
        topBar = {
            Column {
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
                                "Actionable Plan (${actionableSignals.size})",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.5.sp,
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
                                "Watchlist (${signalsList.size})",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.5.sp,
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
            // Action & AI Bar
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                shape = RoundedCornerShape(10.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isDark) Color(0xFF1E2225) else Color(0xFFF1F3F5)
                )
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                "Date: $runDate",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Regime: ", style = MaterialTheme.typography.bodySmall)
                                Text(
                                    marketState,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (marketState == "STRONG") Color(0xFF00C087) else Color(0xFFFAB219)
                                )
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { showSingleStockDialog = true },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Stock", fontSize = 12.sp)
                            }
                            FilledTonalButton(
                                onClick = { bridge.runToday() },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Scan Now", fontSize = 12.sp)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                    Spacer(modifier = Modifier.height(6.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("AI (Shortlist):", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = { bridge.aiReview() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(13.dp))
                                Spacer(modifier = Modifier.width(3.dp))
                                Text("Gemini", fontSize = 11.sp)
                            }

                            OutlinedButton(
                                onClick = { bridge.exportPromptAndShare() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(13.dp))
                                Spacer(modifier = Modifier.width(3.dp))
                                Text("Claude", fontSize = 11.sp)
                            }

                            OutlinedButton(
                                onClick = { showPasteAiDialog = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text("Paste", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }

            // Smart Sorting Filter Chips (Strongest to Weakest)
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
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

            // Signals List
            if (displayList.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (selectedTab == 0) "No high-conviction actionable signals today. Check Watchlist or run Scan Now."
                        else "No scanned stocks available. Run today's scan first.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (selectedTab == 0 && (aiMarketBrief.isNotBlank() || aiPortfolioAdvice.isNotBlank())) {
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isDark) Color(0xFF141E2B) else Color(0xFFEAF2FD)
                                )
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        "✨ AI Earnings & Market Brief${if (aiBriefDate.isNotBlank()) " ($aiBriefDate)" else ""}",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    if (aiMarketBrief.isNotBlank()) {
                                        Text(
                                            aiMarketBrief,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                    if (aiPortfolioAdvice.isNotBlank()) {
                                        Text(
                                            "💼 Holdings Advice: $aiPortfolioAdvice",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            color = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (selectedTab == 0 && swapSuggestions.length() > 0) {
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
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
                    items(displayList) { signal ->
                        val sym = signal.optString("symbol")
                        RankedSignalCard(
                            signal = signal,
                            isDark = isDark,
                            realCapital = realCapital,
                            onOpenLiveChart = { viewingChartFor = signal },
                            onOpenTradingView = { s ->
                                val url = "https://in.tradingview.com/chart/?symbol=NSE:$s"
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            },
                            onAiAnalyzeSingle = {
                                bridge.aiReview(sym)
                            },
                            onLogRealTrade = {
                                loggingTrade = signal
                            }
                        )
                    }
                }
            }
        }
    }

    // Quick Dialog to Log Real Trade
    loggingTrade?.let { sig ->
        val sym = sig.optString("symbol")
        val defaultPrice = sig.optDouble("current_price", sig.optDouble("close", sig.optDouble("pivot", 0.0)))
        val defaultStop = sig.optDouble("stop", 0.0)
        val defaultQty = sig.optInt("suggested_qty", maxOf(1, (5000.0 / maxOf(1.0, defaultPrice - defaultStop)).toInt()))

        var qtyText by remember { mutableStateOf(defaultQty.toString()) }
        var priceText by remember { mutableStateOf(String.format("%.2f", defaultPrice)) }
        var stopText by remember { mutableStateOf(String.format("%.2f", defaultStop)) }

        AlertDialog(
            onDismissRequest = { loggingTrade = null },
            title = { Text("Log Real Trade: $sym", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Did you buy $sym with your broker? Enter fill details to track hold/exit advice daily:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = qtyText,
                        onValueChange = { qtyText = it },
                        label = { Text("Quantity") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = priceText,
                        onValueChange = { priceText = it },
                        label = { Text("Buy Price (₹)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = stopText,
                        onValueChange = { stopText = it },
                        label = { Text("Stop Loss (₹)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val q = qtyText.toIntOrNull() ?: 1
                    val p = priceText.toDoubleOrNull() ?: defaultPrice
                    val s = stopText.toDoubleOrNull() ?: defaultStop
                    logToRealTrades(sig, q, p, s)
                }) {
                    Text("Save to Real Book")
                }
            },
            dismissButton = {
                TextButton(onClick = { loggingTrade = null }) {
                    Text("Cancel")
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

    // Paste Claude / Manual AI Reply JSON Dialog
    if (showPasteAiDialog) {
        var pasteText by remember { mutableStateOf("") }
        var savingAi by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showPasteAiDialog = false },
            title = { Text("Paste AI Review Reply", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Paste the full response (containing the ```json [...] ``` block) from Claude or Gemini:",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = pasteText,
                        onValueChange = { pasteText = it },
                        label = { Text("AI Response / JSON") },
                        minLines = 4,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = !savingAi && pasteText.isNotBlank(),
                    onClick = {
                        savingAi = true
                        bridge.recordManualAiReview(pasteText) { ok, msg ->
                            savingAi = false
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            if (ok) showPasteAiDialog = false
                        }
                    }
                ) {
                    Text(if (savingAi) "Saving..." else "Save Grades")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPasteAiDialog = false }) { Text("Cancel") }
            }
        )
    }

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
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("$sSym · $sAct", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text("VCP $sVcp/5 · RS ${sRs.toInt()} · TT $sTt", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                        }
                        Text(
                            "Close ₹${String.format("%,.2f", sClose)} · Pivot ₹${String.format("%,.2f", sPivot)} · Stop ₹${String.format("%,.1f", sStop)} ($sStopPct%)",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "1% Risk Size: ${st.optInt("suggested_qty")} sh (Alloc ₹${String.format("%,.0f", st.optDouble("suggested_alloc"))})",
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
                                onClick = { viewingChartFor = st },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                            ) { Text("📊 Chart", fontSize = 11.sp) }
                            OutlinedButton(
                                onClick = {
                                    bridge.aiReview(sSym) {
                                        scope.launch(Dispatchers.IO) {
                                            val rStr = Python.getInstance().getModule("app_entry")
                                                .callAttr("analyze_single_stock", dataDir.absolutePath, sSym).toString()
                                            val rJson = JSONObject(rStr)
                                            withContext(Dispatchers.Main) {
                                                if (rJson.optBoolean("success", false)) {
                                                    singleResult = rJson.optJSONObject("stock")
                                                }
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                            ) { Text("✨ AI", fontSize = 11.sp) }
                            OutlinedButton(
                                onClick = {
                                    loggingTrade = st
                                    showSingleStockDialog = false
                                },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                            ) { Text("Log Real", fontSize = 11.sp) }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSingleStockDialog = false }) { Text("Close") }
            }
        )
    }
}

@Composable
fun RankedSignalCard(
    signal: JSONObject,
    isDark: Boolean,
    realCapital: Double,
    onOpenLiveChart: () -> Unit,
    onOpenTradingView: (String) -> Unit,
    onAiAnalyzeSingle: () -> Unit,
    onLogRealTrade: () -> Unit
) {
    var showCautions by remember { mutableStateOf(false) }

    val symbol = signal.optString("symbol", "")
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

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isDark) Color(0xFF1B1E21) else Color(0xFFF8F9FA)
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            // Header: Rank Badge, Symbol, Action Badge, TradingView icon
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (rank > 0) {
                        Surface(
                            color = if (isTopPick) Color(0xFFE65100) else MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(4.dp),
                            modifier = Modifier.padding(end = 6.dp)
                        ) {
                            Text(
                                text = if (isTopPick) "🔥 #$rank" else "#$rank",
                                color = if (isTopPick) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }

                    Text(
                        symbol,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Badge(
                        containerColor = actionColor.copy(alpha = 0.2f)
                    ) {
                        Text(
                            action,
                            color = actionColor,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onAiAnalyzeSingle,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Filled.AutoAwesome,
                            contentDescription = "AI Analyze Stock",
                            tint = Color(0xFFFAB219),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    IconButton(
                        onClick = onOpenLiveChart,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Text("📊", fontSize = 14.sp)
                    }
                    IconButton(
                        onClick = { onOpenTradingView(symbol) },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Filled.OpenInNew,
                            contentDescription = "TradingView",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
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
                                "First Trigger: $firstTriggerDate @ ₹${String.format("%,.2f", pivot)}",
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
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Pricing & Setup Grid
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text("LTP / Close", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("₹${String.format("%,.2f", close)}", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
                Column {
                    Text("Pivot", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("₹${String.format("%,.2f", pivot)}", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("Stop Loss", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "₹${String.format("%,.1f", stop)} (${String.format("%.1f", stopPct)}%)",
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
                            "Buy $suggestedQty shares @ ₹${String.format("%,.1f", close)} (Alloc ₹${String.format("%,.0f", suggestedAlloc)})",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    OutlinedButton(
                        onClick = onLogRealTrade,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Icon(Icons.Filled.BookmarkAdd, contentDescription = null, modifier = Modifier.size(12.dp))
                        Spacer(modifier = Modifier.width(3.dp))
                        Text("Log Real", fontSize = 11.sp)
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
                            "Target ₹${String.format("%,.0f", aiTarget)} (${String.format("%.1f", rr)}R)",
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
                        aiThesis,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (aiRisks.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        "⚠ Risk: $aiRisks",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isDark) Color(0xFFFAB219) else Color(0xFFE65100)
                    )
                }
            }
        }
    }
}
