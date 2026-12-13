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
import com.vcp.trading.bridge.VcpBridge
import com.vcp.trading.ui.fmtIn
import org.json.JSONArray
import org.json.JSONObject

@Composable
fun AgentScreen(
    bridge: VcpBridge,
    statusJson: JSONObject?,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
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

    var subTab by remember { mutableIntStateOf(0) } // 0=Positions, 1=Agent Watchlist, 2=Reflections & Closed
    var brainExpanded by remember { mutableStateOf(false) }
    var isRunning by remember { mutableStateOf(false) }
    var showPasteDialog by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var showResetConfirm by remember { mutableStateOf(false) }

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

    val green = Color(0xFF00C087)
    val red = Color(0xFFFF5252)
    val amber = Color(0xFFFAB219)
    val cyan = Color(0xFF38BDF8)

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. Virtual Agent Equity & Action Header
        item {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("🤖 Autonomous Swing Agent", fontSize = 11.5.sp, color = cyan, fontWeight = FontWeight.SemiBold)
                            Text("₹${fmtIn(equity)}", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            val pCol = if (totalPnl >= 0) green else red
                            val pSign = if (totalPnl >= 0) "+" else ""
                            Text("${pSign}₹${fmtIn(totalPnl)}", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = pCol)
                            Text("${pSign}${String.format("%.2f", totalPnlPct)}% • DD ${maxDd}%", fontSize = 11.sp, color = pCol)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("Booked (Realized)", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            val rCol = if (realizedPnl >= 0) green else red
                            Text("${if (realizedPnl >= 0) "+" else ""}₹${fmtIn(realizedPnl)}", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = rCol)
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Unrealized", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            val uCol = if (unrealizedPnl >= 0) green else red
                            Text("${if (unrealizedPnl >= 0) "+" else ""}₹${fmtIn(unrealizedPnl)}", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = uCol)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("Active / Closed", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${openPos.length()} / ${closedTrades.length()}", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "Invested: ₹${fmtIn(deployed)} • Cash: ₹${fmtIn(cash)} (${String.format("%.0f", 100.0 - deployedPct)}% free)",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Win: ${winRate}% • Avg: ${avgR}R • Reward: ${if (avgReward >= 0) "+" else ""}${String.format("%.1f", avgReward)}/10",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (lastSummary.isNotBlank()) {
                        Text(
                            "${if (lastDate.isNotBlank()) "[$lastDate] " else ""}$lastSummary",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                        )
                    }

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
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1.1f).height(34.dp)
                        ) {
                            Text(if (isRunning) "Running..." else "▶ Run Agent", fontSize = 11.5.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { bridge.copyAgentPrompt() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f).height(34.dp)
                        ) {
                            Text("📋 Prompt", fontSize = 11.5.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { showPasteDialog = true },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f).height(34.dp)
                        ) {
                            Text("📥 Paste", fontSize = 11.5.sp, maxLines = 1)
                        }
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

        // 3. Sub-Tabs: Positions | Agent Watch | Reflections
        item {
            TabRow(
                selectedTabIndex = subTab,
                modifier = Modifier.padding(horizontal = 14.dp)
            ) {
                Tab(selected = subTab == 0, onClick = { subTab = 0 }, text = { Text("Active (${openPos.length()})", fontSize = 12.sp) })
                Tab(selected = subTab == 1, onClick = { subTab = 1 }, text = { Text("Agent Watch (${watchlist.length()})", fontSize = 12.sp) })
                Tab(selected = subTab == 2, onClick = { subTab = 2 }, text = { Text("Loop Log (${reflections.length()})", fontSize = 12.sp) })
            }
        }

        // 4. Tab Content — Agent Stock Cards
        when (subTab) {
            0 -> {
                if (openPos.length() == 0) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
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
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(t.optString("symbol"), fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                        Badge(containerColor = green.copy(alpha = 0.2f)) {
                                            val trPct = t.optDouble("starter_tranche_pct", 5.0).toInt()
                                            Text(
                                                if (t.optInt("scaled_in", 0) > 0) "SCALED" else "STARTER ${trPct}%",
                                                color = green,
                                                fontSize = 10.sp,
                                                modifier = Modifier.padding(horizontal = 4.dp)
                                            )
                                        }
                                        Text("${t.optInt("holding_days")}d • v${t.optInt("config_version", 1)}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Text("${sign}₹${fmtIn(pnl)} (${sign}${pnlPct}% • ${sign}${curR}R)", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = pCol)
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
                                    Text("💡 Thesis: $thesis", fontSize = 11.5.sp)
                                }
                                val nextStep = t.optString("next_step", "")
                                if (nextStep.isNotBlank()) {
                                    Text("🎯 Next Step: $nextStep", fontSize = 11.5.sp, color = cyan, fontWeight = FontWeight.Medium)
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
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(w.optString("symbol"), fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                        Badge(containerColor = badgeCol.copy(alpha = 0.2f)) {
                                            Text(st, color = badgeCol, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 4.dp))
                                        }
                                    }
                                    Text("Conf ${w.optInt("confidence", 50)}% • LTP ₹${w.optDouble("ltp")}", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text(
                                    "Trigger ₹${w.optDouble("trigger_price")} • Planned SL ₹${w.optDouble("planned_stop")} • Target ₹${w.optDouble("planned_target")}",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                val reason = w.optString("reasoning", "")
                                if (reason.isNotBlank()) Text("💡 Thought: $reason", fontSize = 11.5.sp)
                                val next = w.optString("next_step", "")
                                if (next.isNotBlank()) Text("🎯 Plan: $next", fontSize = 11.5.sp, color = cyan)
                            }
                        }
                    }
                }
            }
            2 -> {
                if (reflections.length() == 0 && decisions.length() == 0 && closedTrades.length() == 0) {
                    item {
                        Text(
                            "No closed-trade reflections or agent decision logs yet.",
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
                    items(minOf(10, decisions.length())) { idx ->
                        val d = decisions.getJSONObject(idx)
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                            shape = RoundedCornerShape(10.dp),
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
                    bridge.applyAgentResponse(raw) { _, msg ->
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
}
