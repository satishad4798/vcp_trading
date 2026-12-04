package com.vcp.trading.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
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
    val isDark = isSystemInDarkTheme()

    val openOrders = statusJson?.optJSONArray("open_orders") ?: JSONArray()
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
        val url = "https://in.tradingview.com/chart/?symbol=NSE:$sym"
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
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
                                "Open Orders (${openOrders.length()})",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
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
                                "Strategy History (${shadowList.size})",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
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
                        items((0 until openOrders.length()).map { openOrders.getJSONObject(it) }) { order ->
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
                            onClick = { historyFilter == "OPEN" },
                            label = { Text("Open (${shadowList.count { it.optString("status") != "STOPPED_OUT" }})", fontSize = 12.sp) }
                        )
                    }
                    item {
                        FilterChip(
                            selected = historyFilter == "BUY_ZONE",
                            onClick = { historyFilter == "BUY_ZONE" },
                            label = { Text("In Buy Zone (${shadowList.count { it.optString("status") == "IN_BUY_ZONE" }})", fontSize = 12.sp) }
                        )
                    }
                    item {
                        FilterChip(
                            selected = historyFilter == "CLOSED",
                            onClick = { historyFilter == "CLOSED" },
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
                        items(filteredShadowList) { item ->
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
                    Text("₹${String.format("%,.2f", trigger)}", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("Stop Loss", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("₹${String.format("%,.2f", stop)}", fontWeight = FontWeight.Bold, fontSize = 15.sp)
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
                "P&L: $prefix₹${String.format("%,.0f", pnlAmount)} (Standard ₹1 Lakh Size)",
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
