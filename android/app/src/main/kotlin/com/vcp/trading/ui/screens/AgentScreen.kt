package com.vcp.trading.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.widget.Toast
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.bridge.VcpBridge
import com.vcp.trading.sync.DriveSyncManager
import com.vcp.trading.ui.fmtIn
import com.vcp.trading.ui.isKiteChartEnabled
import com.vcp.trading.ui.openKiteChart
import com.vcp.trading.ui.openTradingViewExternal
import com.vcp.trading.ui.theme.LocalIsDarkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@Composable
fun AgentScreen(
    bridge: VcpBridge,
    statusJson: JSONObject?,
    onRefresh: () -> Unit,
    targetScrollSymbol: String? = null,
    onTargetScrollHandled: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isDark = LocalIsDarkTheme.current
    val cardBorderColor = if (isDark) Color(0xFF3E4C63) else Color(0xFFCBD5E1)
    val agentBook = statusJson?.optJSONObject("agent_book")
    val summary = agentBook?.optJSONObject("summary")
    val cfg = agentBook?.optJSONObject("config")
    val cfgHist = agentBook?.optJSONArray("config_history") ?: JSONArray()
    val edgeBuckets = agentBook?.optJSONArray("edge_buckets") ?: JSONArray()
    val sectorCooldowns = agentBook?.optJSONArray("sector_cooldowns") ?: JSONArray()
    val openPos = agentBook?.optJSONArray("open_positions") ?: JSONArray()
    val watchlist = agentBook?.optJSONArray("watchlist") ?: JSONArray()
    val closedTrades = agentBook?.optJSONArray("closed_trades") ?: JSONArray()
    val reflections = agentBook?.optJSONArray("reflections") ?: JSONArray()
    val decisions = agentBook?.optJSONArray("recent_decisions") ?: JSONArray()
    val critNews = agentBook?.optJSONArray("critical_news_alerts") ?: JSONArray()
    val actionItems = agentBook?.optJSONArray("action_items") ?: JSONArray()
    val pendingLessons = agentBook?.optJSONArray("pending_lessons") ?: JSONArray()
    val favoritesArr = statusJson?.optJSONArray("favorites") ?: JSONArray()
    val favSymbolsSet = remember(favoritesArr) {
        (0 until favoritesArr.length())
            .mapNotNull { favoritesArr.optJSONObject(it)?.optString("symbol", "")?.uppercase()?.takeIf { s -> s.isNotBlank() } }
            .toSet()
    }
    fun toggleAgentFavorite(sym: String, snap: JSONObject) {
        val cleanSym = sym.trim().uppercase()
        if (cleanSym.isBlank()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val res = JSONObject(
                    Python.getInstance().getModule("app_entry")
                        .callAttr("toggle_favorite", VcpApp.getDataDir(context).absolutePath, cleanSym, "AGENT", snap.toString())
                        .toString()
                )
                if (res.optBoolean("success", false)) {
                    DriveSyncManager.pushIfEnabledAsync(context, "toggle_favorite")
                    withContext(Dispatchers.Main) {
                        val added = res.optBoolean("is_favorite", false)
                        Toast.makeText(
                            context,
                            if (added) "Added $cleanSym to ★ Favourites" else "Removed $cleanSym from ★",
                            Toast.LENGTH_SHORT
                        ).show()
                        onRefresh()
                    }
                }
            }
        }
    }

    var subTab by remember { mutableIntStateOf(0) } // 0=Positions, 1=Agent Watchlist, 2=Reflections & Closed
    var brainExpanded by remember { mutableStateOf(false) }
    var isRunning by remember { mutableStateOf(false) }
    var showPasteDialog by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var isApplyingPaste by remember { mutableStateOf(false) }
    var pasteStatus by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var showResetConfirm by remember { mutableStateOf(false) }
    var alertingStock by remember { mutableStateOf<Pair<String, Double>?>(null) }
    var inspectingAgentItem by remember { mutableStateOf<JSONObject?>(null) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(targetScrollSymbol, subTab, openPos.length(), watchlist.length()) {
        val tSym = targetScrollSymbol?.trim()
        if (!tSym.isNullOrBlank()) {
            val openIdx = (0 until openPos.length()).firstOrNull {
                openPos.getJSONObject(it).optString("symbol", "").equals(tSym, ignoreCase = true)
            }
            val watchIdx = (0 until watchlist.length()).firstOrNull {
                watchlist.getJSONObject(it).optString("symbol", "").equals(tSym, ignoreCase = true)
            }
            val headerOffset = 3 +
                (if (pendingLessons.length() > 0) 1 else 0) +
                (if (critNews.length() > 0) 1 else 0) +
                (if (actionItems.length() > 0) 1 else 0)
            if (openIdx != null) {
                if (subTab != 0) {
                    subTab = 0
                    return@LaunchedEffect
                }
                listState.animateScrollToItem(headerOffset + openIdx)
            } else if (watchIdx != null) {
                if (subTab != 1) {
                    subTab = 1
                    return@LaunchedEffect
                }
                listState.animateScrollToItem(headerOffset + watchIdx)
            }
            onTargetScrollHandled()
        }
    }

    val equity = summary?.optDouble("equity", 1000000.0) ?: 1000000.0
    val cash = summary?.optDouble("cash", 1000000.0) ?: 1000000.0
    val deployed = summary?.optDouble("deployed", 0.0) ?: 0.0
    val deployedPct = summary?.optDouble("deployed_pct", 0.0) ?: 0.0
    val totalPnl = summary?.optDouble("total_pnl", 0.0) ?: 0.0
    val totalPnlPct = summary?.optDouble("total_pnl_pct", 0.0) ?: 0.0
    val realizedPnl = summary?.optDouble("realized_pnl", 0.0) ?: 0.0
    val unrealizedPnl = summary?.optDouble("unrealized_pnl", 0.0) ?: 0.0
    val winRate = summary?.optDouble("win_rate", 0.0) ?: 0.0
    val avgR = summary?.optDouble("avg_r", 0.0) ?: 0.0
    val avgReward = summary?.optDouble("avg_reward", 0.0) ?: 0.0
    val maxDd = summary?.optDouble("max_drawdown_pct", 0.0) ?: 0.0
    val lastSummary = summary?.optString("last_cycle_summary", "") ?: ""
    val lastDate = summary?.optString("last_cycle_date", "") ?: ""
    val isAgentStale = try {
        lastDate.isBlank() || java.time.temporal.ChronoUnit.DAYS.between(
            java.time.LocalDate.parse(lastDate.take(10)),
            java.time.LocalDate.now()
        ) > 1
    } catch (_: Exception) { true }

    val green = Color(0xFF00C087)
    val red = Color(0xFFFF5252)
    val amber = Color(0xFFFAB219)
    val cyan = Color(0xFF38BDF8)

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. Virtual Agent Equity & Action Header
        item {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.25.dp, cardBorderColor),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                "🤖 Agent · ${if (lastDate.isNotBlank()) lastDate else "Never"}",
                                fontSize = 10.5.sp,
                                color = if (isAgentStale) red else cyan,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text("₹${fmtIn(equity, 0)}", fontSize = 19.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            val pCol = if (totalPnl >= 0) green else red
                            val pSign = if (totalPnl >= 0) "+" else ""
                            Text("${pSign}₹${fmtIn(totalPnl, 0)} (${pSign}${String.format("%.2f", totalPnlPct)}%)", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = pCol, maxLines = 1, softWrap = false)
                            Text("DD ${maxDd}% · ${openPos.length()} Open / ${closedTrades.length()} Closed", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "Inv ₹${fmtIn(deployed, 0)} · Cash ₹${fmtIn(cash, 0)} (${String.format("%.0f", 100.0 - deployedPct)}%)",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                        val rCol = if (realizedPnl >= 0) green else red
                        Text(
                            "Booked ${if (realizedPnl >= 0) "+" else ""}₹${fmtIn(realizedPnl, 0)}",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = rCol,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    Text(
                        "Unreal ${if (unrealizedPnl >= 0) "+" else ""}₹${fmtIn(unrealizedPnl, 0)} · Win ${winRate}% · ${avgR}R · Reward ${if (avgReward >= 0) "+" else ""}${String.format("%.1f", avgReward)}/10",
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Button(
                            enabled = !isRunning,
                            onClick = {
                                isRunning = true
                                bridge.runAgentDaily { ok, msg ->
                                    isRunning = false
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.weight(1.05f).height(31.dp)
                        ) {
                            Text(if (isRunning) "Running..." else "▶ Run", fontSize = 11.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { bridge.copyAgentPrompt() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.weight(1f).height(31.dp)
                        ) {
                            Text("📋 Prompt", fontSize = 11.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            enabled = !isApplyingPaste,
                            onClick = { showPasteDialog = true },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.weight(1f).height(31.dp)
                        ) {
                            Text(if (isApplyingPaste) "Applying..." else "📥 Paste", fontSize = 11.sp, maxLines = 1)
                        }
                    }
                    if (isApplyingPaste) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(3.dp))
                        Text(
                            "⏳ Applying pasted prompt response…",
                            fontSize = 11.sp,
                            color = cyan
                        )
                    } else if (pasteStatus != null) {
                        val (isErr, statusTxt) = pasteStatus!!
                        Text(
                            statusTxt,
                            fontSize = 11.sp,
                            color = if (isErr) red else green
                        )
                    }
                }
            }
        }

        // 2. Agent Brain & Bounded Feedback Configuration Card
        item {
            val cfgVer = cfg?.optInt("version", 1) ?: 1
            val stopPct = cfg?.optDouble("stop_pct", 5.0) ?: 5.0
            val maxAtr = cfg?.optDouble("max_atr_pct", 4.5) ?: 4.5
            val minVcp = cfg?.optInt("min_vcp", 3) ?: 3
            val minRs = cfg?.optDouble("min_rs", 70.0) ?: 70.0
            val targetR = cfg?.optDouble("target_r", 2.5) ?: 2.5
            val scaleR = cfg?.optDouble("scale_in_trigger_r", 1.0) ?: 1.0
            val partialR = cfg?.optDouble("partial_profit_r", 2.0) ?: 2.0
            val maxAllocPct = cfg?.optDouble("max_alloc_pct", 10.0) ?: 10.0
            val rules = cfg?.optJSONArray("learned_rules") ?: JSONArray()

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp)
                    .clickable { brainExpanded = !brainExpanded },
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.25.dp, cardBorderColor),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "${if (brainExpanded) "▼" else "▶"} 🧠 Agent Brain v$cfgVer (${rules.length()} Rules)",
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = cyan
                        )
                        Text(
                            "SL ≤${stopPct}% • ATR ≤${maxAtr}% • ${targetR}R",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (brainExpanded) {
                        Text(
                            "Risk: 1.5%/trade • Max Alloc: ${maxAllocPct.toInt()}% (₹1L cap) • VCP ≥${minVcp}/5 • RS ≥${minRs.toInt()} • Scale +${scaleR}R • Partial +${partialR}R",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (rules.length() > 0) {
                            Text("Injected Feedback Rules:", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = amber)
                            for (i in 0 until rules.length()) {
                                Text("• ${rules.optString(i)}", fontSize = 11.5.sp)
                            }
                        }
                        if (edgeBuckets.length() > 0) {
                            Text("Setup Edge Scoreboard (Reward Engine):", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = green)
                            for (i in 0 until minOf(5, edgeBuckets.length())) {
                                val b = edgeBuckets.getJSONObject(i)
                                val bCnt = maxOf(1, b.optInt("trades_count", 1))
                                val bWin = (b.optInt("win_count", 0) * 100) / bCnt
                                val bRew = b.optDouble("avg_reward", 0.0)
                                Text(
                                    "• ${b.optString("bucket_key")}: ${b.optInt("trades_count")} trades, ${bWin}% win, Avg ${b.optDouble("avg_r")}R, Rew ${if (bRew >= 0) "+" else ""}${String.format("%.1f", bRew)}/10",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (sectorCooldowns.length() > 0) {
                            Text("Active Sector Cooldowns:", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = red)
                            for (i in 0 until sectorCooldowns.length()) {
                                val sc = sectorCooldowns.getJSONObject(i)
                                Text(
                                    "• ${sc.optString("sector")} until ${sc.optString("cooldown_until")}",
                                    fontSize = 11.sp,
                                    color = red
                                )
                            }
                        }
                        if (cfgHist.length() > 0) {
                            Text("Recent Parameter Tuning:", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = cyan)
                            for (i in 0 until minOf(4, cfgHist.length())) {
                                val h = cfgHist.getJSONObject(i)
                                Text(
                                    "v${h.optInt("version")}: SL ${h.optDouble("stop_pct")}% | ATR ${h.optDouble("max_atr_pct")}% | ${h.optString("update_reason")}",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { showResetConfirm = true }) {
                                Text("Reset Baseline", color = red, fontSize = 11.5.sp)
                            }
                        }
                    }
                }
            }
        }

        // 2b. Agent News Analysis, Action Items & Pending Lessons
        if (pendingLessons.length() > 0) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.25.dp, cardBorderColor),
                    colors = CardDefaults.cardColors(containerColor = amber.copy(alpha = 0.09f))
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("🧠 Pending Lessons (${pendingLessons.length()})", fontWeight = FontWeight.Bold, fontSize = 12.5.sp, color = amber)
                        for (i in 0 until minOf(5, pendingLessons.length())) {
                            val pl = pendingLessons.getJSONObject(i)
                            val lid = pl.optInt("id", 0)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    "• [${pl.optString("symbol")}] ${pl.optString("lesson")}",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(
                                        onClick = {
                                            com.chaquo.python.Python.getInstance().getModule("app_entry")
                                                .callAttr("review_agent_lesson", com.vcp.trading.VcpApp.getDataDir(context).absolutePath, lid, true)
                                            onRefresh()
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) { Text("✓ Approve", color = green, fontSize = 11.sp) }
                                    TextButton(
                                        onClick = {
                                            com.chaquo.python.Python.getInstance().getModule("app_entry")
                                                .callAttr("review_agent_lesson", com.vcp.trading.VcpApp.getDataDir(context).absolutePath, lid, false)
                                            onRefresh()
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) { Text("✕ Reject", color = red, fontSize = 11.sp) }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (critNews.length() > 0) {
            item {
                var critNewsExpanded by remember { mutableStateOf(false) }
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp)
                        .clickable { critNewsExpanded = !critNewsExpanded },
                    shape = RoundedCornerShape(10.dp),
                    border = androidx.compose.foundation.BorderStroke(1.25.dp, cardBorderColor),
                    colors = CardDefaults.cardColors(containerColor = red.copy(alpha = 0.08f))
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = if (critNewsExpanded) 10.dp else 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "${if (critNewsExpanded) "▾" else "▸"} 🚨 Agent News Alerts (${critNews.length()})",
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            color = red
                        )
                        if (critNewsExpanded) {
                            for (i in 0 until minOf(5, critNews.length())) {
                                if (i > 0) {
                                    HorizontalDivider(color = cardBorderColor.copy(alpha = 0.45f), thickness = 0.5.dp, modifier = Modifier.padding(vertical = 2.dp))
                                }
                                val n = critNews.getJSONObject(i)
                                Text(
                                    "• ${n.optString("symbol")} [${n.optString("scope")}]: ${n.optString("title")}",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        }
        val openSyms = (0 until openPos.length()).map { openPos.getJSONObject(it).optString("symbol").uppercase() }.toSet()
        val dedupedActionItems = (0 until actionItems.length())
            .map { actionItems.getJSONObject(it) }
            .filterNot { a -> a.optString("action").uppercase() == "BUY" && a.optString("symbol").uppercase() in openSyms }
        if (dedupedActionItems.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.25.dp, cardBorderColor),
                    colors = CardDefaults.cardColors(containerColor = cyan.copy(alpha = 0.08f))
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("📋 Agent Action Items (${dedupedActionItems.size})", fontWeight = FontWeight.Bold, fontSize = 12.5.sp, color = cyan)
                        for (a in dedupedActionItems.take(6)) {
                            Text(
                                "• ${a.optString("symbol")} → ${a.optString("action")}: ${a.optString("next_step").ifBlank { a.optString("reasoning") }}",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }

        // 3. Sub-Tabs: Positions | Agent Watch | Reflections
        item {
            TabRow(
                selectedTabIndex = subTab,
                modifier = Modifier.padding(horizontal = 14.dp)
            ) {
                Tab(selected = subTab == 0, onClick = { subTab = 0 }, text = { Text("Active (${openPos.length()})", fontSize = 11.sp, maxLines = 1) })
                Tab(selected = subTab == 1, onClick = { subTab = 1 }, text = { Text("Watch (${watchlist.length()})", fontSize = 11.sp, maxLines = 1) })
                Tab(selected = subTab == 2, onClick = { subTab = 2 }, text = { Text("Run Report", fontSize = 11.sp, maxLines = 1) })
                Tab(selected = subTab == 3, onClick = { subTab = 3 }, text = { Text("Loop Log (${reflections.length()})", fontSize = 11.sp, maxLines = 1) })
            }
        }

        // 4. Tab Content — Agent Stock Cards
        when (subTab) {
            0 -> {
                if (openPos.length() == 0) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, cardBorderColor),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f))
                        ) {
                            Text(
                                "Agent is holding 100% cash (₹${fmtIn(cash)}). Cash is a position when setups don't clear tuned thresholds.",
                                modifier = Modifier.padding(14.dp),
                                fontSize = 12.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    items(openPos.length()) { idx ->
                        val t = openPos.getJSONObject(idx)
                        val pnl = t.optDouble("unrealized_pnl", 0.0)
                        val pnlPct = t.optDouble("pnl_pct", 0.0)
                        val curR = t.optDouble("current_r", 0.0)
                        val pCol = if (pnl >= 0) green else red
                        val sign = if (pnl >= 0) "+" else ""
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp)
                                .clickable { inspectingAgentItem = JSONObject(t.toString()).put("_kind", "HOLD") },
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, cardBorderColor),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                                        val holdSym = t.optString("symbol", "")
                                        val isHoldFav = holdSym.uppercase() in favSymbolsSet
                                        Text(
                                            text = if (isHoldFav) "★" else "☆",
                                            fontSize = 15.sp,
                                            color = if (isHoldFav) Color(0xFFFAB219) else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.clickable {
                                                toggleAgentFavorite(
                                                    holdSym,
                                                    JSONObject()
                                                        .put("symbol", holdSym)
                                                        .put("close", t.optDouble("ltp", 0.0))
                                                        .put("pivot", t.optDouble("entry_price", 0.0))
                                                        .put("stop", t.optDouble("current_stop", 0.0))
                                                        .put("action", "AGENT_HOLD")
                                                )
                                            }
                                        )
                                        Text(holdSym, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, softWrap = false)
                                        Badge(containerColor = green.copy(alpha = 0.2f)) {
                                            val trPct = t.optDouble("starter_tranche_pct", 5.0).toInt()
                                            Text(
                                                if (t.optInt("scaled_in", 0) > 0) "SCALED" else "STARTER ${trPct}%",
                                                color = green,
                                                fontSize = 10.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 4.dp)
                                            )
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            "🔔",
                                            fontSize = 12.sp,
                                            modifier = Modifier
                                                .clickable { alertingStock = t.optString("symbol", "") to t.optDouble("ltp", 0.0) }
                                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                        )
                                        Surface(
                                            onClick = { openTradingViewExternal(context, t.optString("symbol", "")) },
                                            shape = RoundedCornerShape(6.dp),
                                            color = Color.Transparent,
                                            border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                                        ) {
                                            Text(
                                                "TV",
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                        if (isKiteChartEnabled(context)) {
                                            Surface(
                                                onClick = { openKiteChart(context, scope, t.optString("symbol", "")) },
                                                shape = RoundedCornerShape(6.dp),
                                                color = Color.Transparent,
                                                border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                                            ) {
                                                Text(
                                                    "📈 Kite",
                                                    fontSize = 9.5.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    val srcBadge = if (t.optString("decision_source", "GEMINI_AI") == "CLAUDE_OVERRIDE") "📋 Claude" else "🤖 Gemini"
                                    Text(
                                        "${t.optInt("holding_days")}d • v${t.optInt("config_version", 1)} • $srcBadge",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    Text(
                                        "${sign}₹${fmtIn(pnl)} (${sign}${pnlPct}% • ${sign}${curR}R)",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = pCol,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                                val qtyOpen = t.optInt("qty_open")
                                val invested = t.optDouble("invested", qtyOpen * t.optDouble("entry_price"))
                                val curVal = t.optDouble("current_value", qtyOpen * t.optDouble("ltp"))
                                Text(
                                    "Invested ₹${fmtIn(invested)} (Val ₹${fmtIn(curVal)}) • Qty $qtyOpen",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    "Entry ₹${t.optDouble("entry_price")} • LTP ₹${t.optDouble("ltp")} • SL ₹${t.optDouble("current_stop")} • Target ₹${t.optDouble("target_price")}",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                val thesis = t.optString("entry_reasoning", "")
                                if (thesis.isNotBlank()) {
                                    Text("💡 $thesis", fontSize = 11.sp, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                }
                                val nextStep = t.optString("next_step", "")
                                if (nextStep.isNotBlank()) {
                                    Text("🎯 $nextStep", fontSize = 11.sp, color = cyan, fontWeight = FontWeight.Medium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
            1 -> {
                if (watchlist.length() == 0) {
                    item {
                        Text(
                            "Agent Watchlist is empty. Tap ▶ Run Agent to scan and stalk candidates.",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    items(watchlist.length()) { idx ->
                        val w = watchlist.getJSONObject(idx)
                        val st = w.optString("status", "WATCHING")
                        val badgeCol = if (st == "READY") amber else cyan
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp)
                                .clickable { inspectingAgentItem = JSONObject(w.toString()).put("_kind", "WATCH") },
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.25.dp, cardBorderColor),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                                        val wSym = w.optString("symbol", "")
                                        val isWFav = wSym.uppercase() in favSymbolsSet
                                        Text(
                                            text = if (isWFav) "★" else "☆",
                                            fontSize = 15.sp,
                                            color = if (isWFav) Color(0xFFFAB219) else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.clickable {
                                                toggleAgentFavorite(
                                                    wSym,
                                                    JSONObject()
                                                        .put("symbol", wSym)
                                                        .put("close", w.optDouble("ltp", 0.0))
                                                        .put("pivot", w.optDouble("trigger_price", 0.0))
                                                        .put("stop", w.optDouble("planned_stop", 0.0))
                                                        .put("action", st)
                                                )
                                            }
                                        )
                                        Text(wSym, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, softWrap = false)
                                        Badge(containerColor = badgeCol.copy(alpha = 0.2f)) {
                                            Text(st, color = badgeCol, fontSize = 10.sp, maxLines = 1, softWrap = false, modifier = Modifier.padding(horizontal = 4.dp))
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            "🔔",
                                            fontSize = 12.sp,
                                            modifier = Modifier
                                                .clickable { alertingStock = w.optString("symbol", "") to w.optDouble("ltp", 0.0) }
                                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                        )
                                        Surface(
                                            onClick = { openTradingViewExternal(context, w.optString("symbol", "")) },
                                            shape = RoundedCornerShape(6.dp),
                                            color = Color.Transparent,
                                            border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                                        ) {
                                            Text(
                                                "TV",
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                        if (isKiteChartEnabled(context)) {
                                            Surface(
                                                onClick = { openKiteChart(context, scope, w.optString("symbol", "")) },
                                                shape = RoundedCornerShape(6.dp),
                                                color = Color.Transparent,
                                                border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                                            ) {
                                                Text(
                                                    "📈 Kite",
                                                    fontSize = 9.5.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                                Text(
                                    "Conf ${w.optInt("confidence", 50)}% • LTP ₹${w.optDouble("ltp")}",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    "Trigger ₹${w.optDouble("trigger_price")} • Planned SL ₹${w.optDouble("planned_stop")} • Target ₹${w.optDouble("planned_target")}",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                val reason = w.optString("reasoning", "")
                                if (reason.isNotBlank()) Text("💡 $reason", fontSize = 11.sp, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                val next = w.optString("next_step", "")
                                if (next.isNotBlank()) Text("🎯 $next", fontSize = 11.sp, color = cyan, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            2 -> {
                val readyCnt = (0 until watchlist.length()).count { watchlist.getJSONObject(it).optString("status") == "READY" }
                val watchingCnt = watchlist.length() - readyCnt
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.25.dp, cardBorderColor),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("📊 Latest Run Report", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                                Text(if (lastDate.isNotBlank()) lastDate else "Not run yet", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            val summaryParts = if (lastSummary.isNotBlank()) {
                                lastSummary.split(" | ").map { it.trim() }.filter { it.isNotBlank() }
                            } else emptyList()
                            if (summaryParts.isEmpty()) {
                                Text(
                                    "No run summary recorded yet. Tap ▶ Run Agent or 📥 Paste.",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            } else {
                                summaryParts.forEachIndexed { pIdx, part ->
                                    if (pIdx > 0) {
                                        HorizontalDivider(color = cardBorderColor.copy(alpha = 0.35f), thickness = 0.5.dp)
                                    }
                                    Text(
                                        part,
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                            Text(
                                "Active: ${openPos.length()} • Ready: $readyCnt • Watching: $watchingCnt • Cash: ₹${fmtIn(cash)}",
                                fontSize = 11.sp,
                                color = cyan
                            )
                        }
                    }
                }
                if (decisions.length() == 0) {
                    item {
                        Text(
                            "No per-symbol trade actions in recent run (0 buys / 0 exits).",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    items(minOf(20, decisions.length())) { idx ->
                        val d = decisions.getJSONObject(idx)
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                            shape = RoundedCornerShape(10.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, cardBorderColor),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.22f))
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("[${d.optString("cycle_date")}] ${d.optString("symbol")} — ${d.optString("action")}", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                    Text("v${d.optInt("config_version", 1)}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text(d.optString("reasoning", ""), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            3 -> {
                if (reflections.length() == 0) {
                    item {
                        Text(
                            "No closed-trade forensic reflections yet. Lessons appear here after an Agent trade closes.",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    items(reflections.length()) { idx ->
                        val r = reflections.getJSONObject(idx)
                        val verdict = r.optString("verdict", "NEUTRAL")
                        val vCol = when (verdict) {
                            "WIN_REWARD" -> green
                            "LOSS_PENALTY" -> red
                            else -> amber
                        }
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, cardBorderColor),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                val attrTag = r.optString("attribution_tag", "")
                                val rew = r.optDouble("reward_score", 0.0)
                                val foren = r.optString("forensic_summary", "")
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("${r.optString("symbol")} • ${if (attrTag.isNotBlank()) attrTag else verdict}", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = vCol)
                                    Text("Rew ${if (rew >= 0) "+" else ""}${String.format("%.1f", rew)}/10 • ₹${fmtIn(r.optDouble("realized_pnl"))} (${r.optDouble("r_multiple")}R)", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = vCol)
                                }
                                Text(
                                    "MFE +${r.optDouble("mfe_pct")}% • MAE ${r.optDouble("mae_pct")}% • Config v${r.optInt("config_version_before")}→v${r.optInt("config_version_after")}",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (foren.isNotBlank()) {
                                    Text("🔎 $foren", fontSize = 11.sp, color = cyan)
                                }
                                Text("🔄 Lesson: ${r.optString("lesson")}", fontSize = 11.5.sp)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPasteDialog) {
        AlertDialog(
            onDismissRequest = { showPasteDialog = false },
            title = { Text("Paste Agent JSON Response", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Paste the JSON returned by Claude Code / external LLM:", fontSize = 12.sp)
                    OutlinedTextField(
                        value = pasteText,
                        onValueChange = { pasteText = it },
                        modifier = Modifier.fillMaxWidth().height(180.dp),
                        placeholder = { Text("{\"manage_open\":[], \"buy_orders\":[], \"watchlist_updates\":[]}") }
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val raw = pasteText
                    showPasteDialog = false
                    pasteText = ""
                    isApplyingPaste = true
                    pasteStatus = null
                    bridge.applyAgentResponse(raw) { ok, msg ->
                        isApplyingPaste = false
                        val stamp = java.time.LocalTime.now().toString().take(5)
                        pasteStatus = (!ok) to "${if (ok) "✓" else "❌"} [$stamp] $msg"
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                }) { Text("Apply Decisions") }
            },
            dismissButton = {
                TextButton(onClick = { showPasteDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text("Reset Agent Book?", fontWeight = FontWeight.Bold) },
            text = { Text("Resets virtual Agent capital to ₹10,00,000, clears open/closed agent trades & watchlist, and resets config to baseline (10% / ₹1L max alloc).") },
            confirmButton = {
                Button(onClick = {
                    showResetConfirm = false
                    bridge.resetAgentBook { _, msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                }) { Text("Reset") }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) { Text("Cancel") }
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

    inspectingAgentItem?.let { aItem ->
        val aSym = aItem.optString("symbol", "")
        val isHoldItem = aItem.optString("_kind") == "HOLD"
        val dataDirPath = remember { com.vcp.trading.VcpApp.getDataDir(context).absolutePath }
        var chartPayload by remember(aSym) { mutableStateOf(com.vcp.trading.ui.components.VcpChartRepository.peek(aSym, "6mo")) }
        var chartLoading by remember(aSym) { mutableStateOf(chartPayload == null) }
        LaunchedEffect(aSym) {
            if (aSym.isNotBlank()) {
                if (chartPayload == null) chartLoading = true
                chartPayload = com.vcp.trading.ui.components.VcpChartRepository.getOrFetch(dataDirPath, aSym, "6mo")
                chartLoading = false
            }
        }
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { inspectingAgentItem = null },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(0.95f).fillMaxHeight(0.86f),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("🤖 $aSym (${if (isHoldItem) "Agent Position" else aItem.optString("status", "WATCH")})", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        TextButton(onClick = { inspectingAgentItem = null }) { Text("Close") }
                    }
                    com.vcp.trading.ui.components.VcpComposeChart(
                        payload = chartPayload,
                        isLoading = chartLoading,
                        modifier = Modifier.fillMaxWidth().height(230.dp),
                        buyPrice = if (isHoldItem) aItem.optDouble("entry_price", 0.0) else 0.0,
                        compact = false,
                        showHud = true,
                        hudSymbol = aSym
                    )
                    Text(
                        if (isHoldItem) {
                            "Entry ₹${aItem.optDouble("entry_price")} • LTP ₹${aItem.optDouble("ltp")} • SL ₹${aItem.optDouble("current_stop")} • Target ₹${aItem.optDouble("target_price")}"
                        } else {
                            "LTP ₹${aItem.optDouble("ltp")} • Trigger ₹${aItem.optDouble("trigger_price")} • SL ₹${aItem.optDouble("planned_stop")} • Target ₹${aItem.optDouble("planned_target")}"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val fullThesis = if (isHoldItem) aItem.optString("entry_reasoning", "") else aItem.optString("reasoning", "")
                    if (fullThesis.isNotBlank()) {
                        Text("💡 $fullThesis", fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    val fullNext = aItem.optString("next_step", "")
                    if (fullNext.isNotBlank()) {
                        Text("🎯 $fullNext", fontSize = 12.sp, color = cyan, fontWeight = FontWeight.Medium)
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = { openTradingViewExternal(context, aSym) }, modifier = Modifier.weight(1f)) { Text("TV ↗", fontSize = 12.sp) }
                        OutlinedButton(onClick = { alertingStock = aSym to aItem.optDouble("ltp", 0.0) }, modifier = Modifier.weight(1f)) { Text("🔔 Alert", fontSize = 12.sp) }
                        if (isKiteChartEnabled(context)) {
                            OutlinedButton(onClick = { openKiteChart(context, scope, aSym) }, modifier = Modifier.weight(1f)) { Text("📈 Kite", fontSize = 12.sp) }
                        }
                    }
                }
            }
        }
    }
}
