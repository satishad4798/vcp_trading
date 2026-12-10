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

    val openOrders = statusJson?.optJSONArray("open_orders") ?: JSONArray()
    val execTradesArr = statusJson?.optJSONArray("executed_trades") ?: JSONArray()
    val realClosedTrades = remember(execTradesArr) {
        (0 until execTradesArr.length())
            .map { execTradesArr.getJSONObject(it) }
            .filter { it.optString("account", "MOCK") == "REAL" }
    }
    val shadowTrackerObj = statusJson?.optJSONObject("shadow_tracker")
    val shadowItemsArr = shadowTrackerObj?.optJSONArray("items") ?: JSONArray()
    val shadowList = remember(shadowItemsArr) {
        (0 until shadowItemsArr.length()).map { shadowItemsArr.getJSONObject(it) }
    }

    val greenColor = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
    val redColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)

    val filteredShadowList = remember(shadowList, historyFilter) {
        when (historyFilter) {
            "OPEN" -> shadowList.filter { it.optString("status") != "STOPPED_OUT" }
            "CLOSED" -> shadowList.filter { it.optString("status") == "STOPPED_OUT" }
            "BUY_ZONE" -> shadowList.filter { it.optString("status") == "IN_BUY_ZONE" }
            else -> shadowList
        }
    }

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
                                "Open (${openOrders.length()})",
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
                                "Real (${realClosedTrades.size})",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    )
                    Tab(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        text = {
                            Text(
                                "Shadow (${shadowList.size})",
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
                // Header / Refresh Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Active Buy-Stop (SL-M) Orders",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh", tint = MaterialTheme.colorScheme.primary)
                    }
                }

                // Open Buy-Stop Orders
                if (openOrders.length() == 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                "No open orders",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                "Buy-stop orders are placed automatically when actionable setups break out.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(
                            items = (0 until openOrders.length()).map { openOrders.getJSONObject(it) },
                            key = { "oo_${it.optString("order_id", it.optString("symbol"))}" }
                        ) { order ->
                            val sym = order.optString("symbol")
                            OpenOrderItemCard(
                                order = order,
                                isDark = isDark,
                                onOpenLiveChart = { viewingChartFor = order },
                                onOpenTradingView = { openTradingView(sym) }
                            )
                        }
                    }
                }
            } else if (selectedTab == 1) {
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
                // Strategy Lifecycle History (₹1 Lakh Sizing & Full Numbered Lifecycle)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Lifecycle Tracked (Standard ₹1L)",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh", tint = MaterialTheme.colorScheme.primary)
                    }
                }

                // Filter chips
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        FilterChip(
                            selected = historyFilter == "ALL",
                            onClick = { historyFilter = "ALL" },
                            label = { Text("All (${shadowList.size})", fontSize = 12.sp) }
                        )
                    }
                    item {
                        FilterChip(
                            selected = historyFilter == "OPEN",
                            onClick = { historyFilter = "OPEN" },
                            label = { Text("Open (${shadowList.count { it.optString("status") != "STOPPED_OUT" }})", fontSize = 12.sp) }
                        )
                    }
                    item {
                        FilterChip(
                            selected = historyFilter == "BUY_ZONE",
                            onClick = { historyFilter = "BUY_ZONE" },
                            label = { Text("In Buy Zone (${shadowList.count { it.optString("status") == "IN_BUY_ZONE" }})", fontSize = 12.sp) }
                        )
                    }
                    item {
                        FilterChip(
                            selected = historyFilter == "CLOSED",
                            onClick = { historyFilter = "CLOSED" },
                            label = { Text("Closed / Stopped (${shadowList.count { it.optString("status") == "STOPPED_OUT" }})", fontSize = 12.sp) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                if (filteredShadowList.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "No setups matching '$historyFilter'.",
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
                        items(
                            items = filteredShadowList,
                            key = { "sh_${it.optString("symbol")}_${it.optString("signal_date")}" }
                        ) { item ->
                            val sym = item.optString("symbol")
                            LifecycleHistoryCard(
                                item = item,
                                isDark = isDark,
                                greenColor = greenColor,
                                redColor = redColor,
                                onOpenLiveChart = { viewingChartFor = item },
                                onOpenTradingView = { openTradingView(sym) }
                            )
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
