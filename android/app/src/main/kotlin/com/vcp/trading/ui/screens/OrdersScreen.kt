package com.vcp.trading.ui.screens

import com.vcp.trading.ui.fmtIn

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import com.vcp.trading.ui.theme.LocalIsDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vcp.trading.bridge.VcpBridge
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OrdersScreen(
    bridge: VcpBridge,
    statusJson: JSONObject?,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    var selectedTab by remember { mutableIntStateOf(0) }
    var historyFilter by remember { mutableStateOf("ALL") } // ALL, OPEN, CLOSED, BUY_ZONE
    var viewingChartFor by remember { mutableStateOf<JSONObject?>(null) }
    val isDark = LocalIsDarkTheme.current

    val execTradesArr = statusJson?.optJSONArray("executed_trades") ?: JSONArray()
    val realClosedTrades = remember(execTradesArr) {
        (0 until execTradesArr.length())
            .map { execTradesArr.getJSONObject(it) }
            .filter { it.optString("account", "MOCK") == "REAL" }
    }
    val agentBook = statusJson?.optJSONObject("agent_book")
    val agentSummary = agentBook?.optJSONObject("summary")
    val agentOpenArr = agentBook?.optJSONArray("open_positions") ?: JSONArray()
    val agentClosedArr = agentBook?.optJSONArray("closed_trades") ?: JSONArray()
    val agentOpenList = remember(agentOpenArr) { (0 until agentOpenArr.length()).map { agentOpenArr.getJSONObject(it) } }
    val agentClosedList = remember(agentClosedArr) { (0 until agentClosedArr.length()).map { agentClosedArr.getJSONObject(it) } }

    val greenColor = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
    val redColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)

    fun openTradingView(sym: String) {
        com.vcp.trading.ui.openTradingViewExternal(context, sym)
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0.dp),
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
                                "Real (${realClosedTrades.size})",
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
                                "Agent (${agentOpenList.size + agentClosedList.size})",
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
            if (selectedTab == 0) {
                if (realClosedTrades.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "No closed Real Trades yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    val totRealPnl = realClosedTrades.sumOf { it.optDouble("realized_pnl", 0.0) }
                    val realWins = realClosedTrades.count { it.optDouble("realized_pnl", 0.0) > 0 }
                    val realWinRate = (realWins.toDouble() / realClosedTrades.size) * 100.0
                    val rVals = realClosedTrades.mapNotNull { if (it.isNull("r_multiple")) null else it.optDouble("r_multiple") }
                    val avgR = if (rVals.isNotEmpty()) rVals.average() else 0.0
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column {
                                        Text("Realized P&L", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(
                                            "${if (totRealPnl >= 0) "+" else ""}₹${fmtIn(totRealPnl)}",
                                            fontWeight = FontWeight.Bold,
                                            color = if (totRealPnl >= 0) greenColor else redColor
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("Win Rate", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text("${String.format("%.0f", realWinRate)}% ($realWins/${realClosedTrades.size})", fontWeight = FontWeight.Bold)
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text("Avg R", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text("${if (avgR >= 0) "+" else ""}${String.format("%.2f", avgR)}R", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                        items(
                            items = realClosedTrades,
                            key = { "rc_${it.optInt("id", it.hashCode())}_${it.optString("symbol")}" }
                        ) { tr ->
                            val pnl = tr.optDouble("realized_pnl", 0.0)
                            val pnlColor = if (pnl >= 0) greenColor else redColor
                            val rMult = if (tr.isNull("r_multiple")) null else tr.optDouble("r_multiple")
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(tr.optString("symbol"), fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                        Text(
                                            "${if (pnl >= 0) "+" else ""}₹${fmtIn(pnl)}${if (rMult != null) " (${if (rMult >= 0) "+" else ""}${String.format("%.2f", rMult)}R)" else ""}",
                                            fontWeight = FontWeight.Bold,
                                            color = pnlColor
                                        )
                                    }
                                    Text(
                                        "Entry ₹${fmtIn(tr.optDouble("entry_price"))} → Exit ₹${fmtIn(tr.optDouble("avg_exit_price"))} • ${tr.optInt("holding_days", 0)}d",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        "${tr.optString("exit_date")} • ${tr.optString("exit_reason")}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                // Autonomous Agent Trades & Orders (Booked, Unrealized, Total, Active)
                val agTotal = agentSummary?.optDouble("total_pnl", 0.0) ?: 0.0
                val agBooked = agentSummary?.optDouble("realized_pnl", 0.0) ?: 0.0
                val agUnreal = agentSummary?.optDouble("unrealized_pnl", 0.0) ?: 0.0
                val agWinRate = agentSummary?.optDouble("win_rate", 0.0) ?: 0.0
                val agAvgR = agentSummary?.optDouble("avg_r", 0.0) ?: 0.0

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column {
                                        Text("Total P&L", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(
                                            "${if (agTotal >= 0) "+" else ""}₹${fmtIn(agTotal)}",
                                            fontWeight = FontWeight.Bold,
                                            color = if (agTotal >= 0) greenColor else redColor
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("Booked (Realized)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(
                                            "${if (agBooked >= 0) "+" else ""}₹${fmtIn(agBooked)}",
                                            fontWeight = FontWeight.Bold,
                                            color = if (agBooked >= 0) greenColor else redColor
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text("Unrealized", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(
                                            "${if (agUnreal >= 0) "+" else ""}₹${fmtIn(agUnreal)}",
                                            fontWeight = FontWeight.Bold,
                                            color = if (agUnreal >= 0) greenColor else redColor
                                        )
                                    }
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Active: ${agentOpenList.size} • Closed: ${agentClosedList.size}", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("Win: ${agWinRate}% • Avg: ${agAvgR}R", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }

                    if (agentOpenList.isEmpty() && agentClosedList.isEmpty()) {
                        item {
                            Text(
                                "No Agent trades executed yet. Run the Agent tab to evaluate & execute swing trades.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 12.dp)
                            )
                        }
                    } else {
                        items(
                            items = agentOpenList,
                            key = { "ag_o_${it.optInt("id", it.hashCode())}_${it.optString("symbol")}" }
                        ) { tr ->
                            val pnl = tr.optDouble("unrealized_pnl", 0.0)
                            val pCol = if (pnl >= 0) greenColor else redColor
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("${tr.optString("symbol")} • ACTIVE", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        Text("${if (pnl >= 0) "+" else ""}₹${fmtIn(pnl)} (${tr.optDouble("current_r", 0.0)}R)", fontWeight = FontWeight.Bold, color = pCol)
                                    }
                                    val agQty = tr.optInt("qty_open")
                                    val agInv = tr.optDouble("invested", agQty * tr.optDouble("entry_price"))
                                    Text(
                                        "Invested ₹${fmtIn(agInv)} • Qty $agQty • Entry ₹${fmtIn(tr.optDouble("entry_price"))} • LTP ₹${fmtIn(tr.optDouble("ltp"))} • SL ₹${fmtIn(tr.optDouble("current_stop"))}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        items(
                            items = agentClosedList,
                            key = { "ag_c_${it.optInt("id", it.hashCode())}_${it.optString("symbol")}" }
                        ) { tr ->
                            val pnl = tr.optDouble("realized_pnl", 0.0)
                            val pCol = if (pnl >= 0) greenColor else redColor
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("${tr.optString("symbol")} • CLOSED", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        Text("${if (pnl >= 0) "+" else ""}₹${fmtIn(pnl)} (${tr.optDouble("r_multiple", 0.0)}R)", fontWeight = FontWeight.Bold, color = pCol)
                                    }
                                    val attrTag = tr.optString("attribution_tag", "")
                                    val rew = tr.optDouble("reward_score", 0.0)
                                    val rewStr = if (tr.has("reward_score") && !tr.isNull("reward_score")) " • Rew ${if (rew >= 0) "+" else ""}${String.format("%.1f", rew)}/10" else ""
                                    Text(
                                        "Entry ₹${fmtIn(tr.optDouble("entry_price"))} → Exit ₹${fmtIn(tr.optDouble("avg_exit_price"))} • ${tr.optInt("holding_days", 0)}d • ${if (attrTag.isNotBlank()) attrTag else tr.optString("exit_reason")}$rewStr",
                                        style = MaterialTheme.typography.bodySmall,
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

    // In-App Interactive Chart Dialog
    viewingChartFor?.let { item ->
        InteractiveChartDialog(
            symbol = item.optString("symbol"),
            chartPath = item.optString("chart_path", ""),
            pivot = item.optDouble("pivot", item.optDouble("trigger", 0.0)),
            stop = item.optDouble("stop", 0.0),
            ltp = item.optDouble("current_price", item.optDouble("close", 0.0)),
            onDismiss = { viewingChartFor = null }
        )
    }
}

@Composable
fun OpenOrderItemCard(
    order: JSONObject,
    isDark: Boolean,
    onOpenLiveChart: () -> Unit,
    onOpenTradingView: () -> Unit
) {
    val symbol = order.optString("symbol", "")
    val kind = order.optString("kind", "BUY-STOP")
    val trigger = order.optDouble("trigger", 0.0)
    val stop = order.optDouble("stop", 0.0)
    val created = order.optString("created", "")
    val expires = order.optString("expires", "")
    val status = order.optString("status", "OPEN")

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isDark) Color(0xFF1B1E21) else Color(0xFFF8F9FA)
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        symbol,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    SuggestionChip(
                        onClick = {},
                        label = { Text(kind, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    IconButton(onClick = onOpenLiveChart, modifier = Modifier.size(24.dp)) {
                        Text("📊", fontSize = 13.sp)
                    }
                    IconButton(onClick = onOpenTradingView, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Filled.OpenInNew, contentDescription = "TradingView", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(15.dp))
                    }
                }
                Badge(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(status, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text("Trigger Price", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("₹${fmtIn(trigger)}", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("Stop Loss", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("₹${fmtIn(stop)}", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Created: $created", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Expires: $expires", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun LifecycleHistoryCard(
    item: JSONObject,
    isDark: Boolean,
    greenColor: Color,
    redColor: Color,
    onOpenLiveChart: () -> Unit,
    onOpenTradingView: () -> Unit
) {
    val symbol = item.optString("symbol", "")
    val status = item.optString("status", "OPEN")
    val isClosed = status == "STOPPED_OUT"
    val pnlPct = item.optDouble("current_pnl_pct", 0.0)
    val currentR = item.optDouble("current_r", 0.0)
    val pnlAmount = item.optDouble("pnl_amount", 0.0)
    val events = item.optJSONArray("lifecycle_events") ?: JSONArray()
    val isNoise = item.optBoolean("is_noise_pullback", false)

    val isProfit = pnlPct >= 0
    val pnlColor = if (isProfit) greenColor else redColor
    val prefix = if (isProfit) "+" else ""

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isDark) Color(0xFF1B1E21) else Color(0xFFF8F9FA)
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            // Header Row: SYMBOL : status : open/closed  % profit loss
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        symbol,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    IconButton(onClick = onOpenLiveChart, modifier = Modifier.size(24.dp)) {
                        Text("📊", fontSize = 13.sp)
                    }
                    IconButton(onClick = onOpenTradingView, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Filled.OpenInNew, contentDescription = "TradingView", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(15.dp))
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Badge(
                        containerColor = when {
                            isClosed -> Color(0xFFEB5757)
                            isNoise -> Color(0xFF1565C0)
                            status == "IN_BUY_ZONE" -> Color(0xFF00C087)
                            status == "EXTENDED" -> Color(0xFFFAB219)
                            else -> MaterialTheme.colorScheme.surfaceVariant
                        }
                    ) {
                        Text(
                            when {
                                isClosed -> "CLOSED"
                                isNoise -> "PULLBACK"
                                status == "IN_BUY_ZONE" -> "BUY ZONE"
                                status == "EXTENDED" -> "EXTENDED"
                                else -> status
                            },
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Text(
                    "$prefix${String.format("%.2f", pnlPct)}% ($prefix${String.format("%.2f", currentR)}R)",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = pnlColor
                )
            }

            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "P&L: $prefix₹${fmtIn(pnlAmount, 0)} (Standard ₹1 Lakh Size)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(8.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            Spacer(modifier = Modifier.height(8.dp))

            // Numbered Lifecycle Events List
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                (0 until events.length()).forEach { idx ->
                    val evtText = events.getString(idx)
                    val isSellOrExit = evtText.contains("EXIT") || evtText.contains("PARTIAL") || evtText.contains("STOPPED")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(
                            evtText,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 11.5.sp,
                            color = if (isSellOrExit) {
                                if (isProfit) greenColor else redColor
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            fontWeight = if (isSellOrExit) FontWeight.Medium else FontWeight.Normal
                        )
                    }
                }
            }
        }
    }
}
