package com.vcp.trading.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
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
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.sync.DriveSyncManager
import com.vcp.trading.ui.fmtIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private data class SearchMatch(
    val symbol: String,
    val bucket: String,
    val badgeColor: Color,
    val summary: String,
    val targetTab: Int
)

private fun findStockMatches(statusJson: JSONObject?, query: String): List<SearchMatch> {
    if (statusJson == null) return emptyList()
    val q = query.trim().uppercase()
    if (q.isEmpty()) return emptyList()

    val matches = mutableListOf<SearchMatch>()

    val real = statusJson.optJSONArray("real_holdings")
    if (real != null) {
        for (i in 0 until real.length()) {
            val o = real.optJSONObject(i) ?: continue
            val sym = o.optString("symbol").uppercase()
            if (sym.contains(q)) {
                val qty = o.optInt("qty_open", 0)
                val ltp = o.optDouble("ltp", o.optDouble("current_price", 0.0))
                val pnl = o.optDouble("pnl_pct", 0.0)
                matches.add(
                    SearchMatch(
                        symbol = sym,
                        bucket = "REAL",
                        badgeColor = Color(0xFF00C087),
                        summary = "$qty sh • LTP ₹${fmtIn(ltp)} • ${String.format("%+.1f", pnl)}%",
                        targetTab = 1
                    )
                )
            }
        }
    }

    val signals = statusJson.optJSONArray("signals")
    if (signals != null) {
        for (i in 0 until signals.length()) {
            val o = signals.optJSONObject(i) ?: continue
            val sym = o.optString("symbol").uppercase()
            if (sym.contains(q)) {
                val isAct = o.optBoolean("is_actionable", false)
                val action = o.optString("action", "WATCH")
                val close = o.optDouble("close", 0.0)
                val pivot = o.optDouble("pivot", 0.0)
                matches.add(
                    SearchMatch(
                        symbol = sym,
                        bucket = if (isAct) "PLAN" else "WATCHLIST",
                        badgeColor = if (isAct) Color(0xFF3B82F6) else Color(0xFFF59E0B),
                        summary = "$action • ₹${fmtIn(close)} • Pivot ₹${fmtIn(pivot)}",
                        targetTab = if (isAct) 0 else 3
                    )
                )
            }
        }
    }

    val shadowItems = statusJson.optJSONObject("shadow_tracker")?.optJSONArray("items")
    if (shadowItems != null) {
        for (i in 0 until shadowItems.length()) {
            val o = shadowItems.optJSONObject(i) ?: continue
            val sym = o.optString("symbol").uppercase()
            if (sym.contains(q)) {
                val st = o.optString("status", "OPEN")
                val cp = o.optDouble("current_price", 0.0)
                val pnlPct = o.optDouble("current_pnl_pct", 0.0)
                matches.add(
                    SearchMatch(
                        symbol = sym,
                        bucket = "SHADOW ($st)",
                        badgeColor = Color(0xFF8B5CF6),
                        summary = "LTP ₹${fmtIn(cp)} • ${String.format("%+.1f", pnlPct)}%",
                        targetTab = 2
                    )
                )
            }
        }
    }

    val orders = statusJson.optJSONArray("open_orders")
    if (orders != null) {
        for (i in 0 until orders.length()) {
            val o = orders.optJSONObject(i) ?: continue
            val sym = o.optString("symbol").uppercase()
            if (sym.contains(q)) {
                val trig = o.optDouble("trigger_price", 0.0)
                matches.add(
                    SearchMatch(
                        symbol = sym,
                        bucket = "OPEN ORDER",
                        badgeColor = Color(0xFF06B6D4),
                        summary = "Trigger ₹${fmtIn(trig)}",
                        targetTab = 4
                    )
                )
            }
        }
    }

    val favs = statusJson.optJSONArray("favorites")
    if (favs != null) {
        for (i in 0 until favs.length()) {
            val o = favs.optJSONObject(i) ?: continue
            val sym = o.optString("symbol").uppercase()
            if (sym.contains(q)) {
                val cp = o.optDouble("close", 0.0)
                val unote = o.optString("user_note", "").trim()
                matches.add(
                    SearchMatch(
                        symbol = sym,
                        bucket = "★ FAVOURITE",
                        badgeColor = Color(0xFFFAB219),
                        summary = "₹${fmtIn(cp)}" + if (unote.isNotBlank()) " • 📝 $unote" else "",
                        targetTab = 0
                    )
                )
            }
        }
    }

    val adHoc = statusJson.optJSONArray("ad_hoc_checks")
    if (adHoc != null) {
        for (i in 0 until adHoc.length()) {
            val o = adHoc.optJSONObject(i) ?: continue
            val sym = o.optString("symbol").uppercase()
            if (sym.contains(q)) {
                val act = o.optString("action", "CHECK")
                val cp = o.optDouble("close", o.optDouble("current_price", 0.0))
                matches.add(
                    SearchMatch(
                        symbol = sym,
                        bucket = "WATCH CHECK",
                        badgeColor = Color(0xFF64748B),
                        summary = "$act • ₹${fmtIn(cp)}",
                        targetTab = 3
                    )
                )
            }
        }
    }

    return matches
}

@Composable
fun StockSearchDialog(
    statusJson: JSONObject?,
    onSelectTab: (Int) -> Unit,
    onDismiss: () -> Unit,
    onNavigateToMatch: (Int, String) -> Unit = { tab, _ -> onSelectTab(tab) },
    onRefresh: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val favArr = statusJson?.optJSONArray("favorites") ?: JSONArray()
    val initialFavs = remember(favArr) {
        (0 until favArr.length()).map { favArr.getJSONObject(it).optString("symbol").uppercase() }.toSet()
    }
    var localFavOverrides by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var query by remember { mutableStateOf("") }
    val results = remember(statusJson, query) { findStockMatches(statusJson, query) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.75f),
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 6.dp
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Search Stock", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "Close Search")
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search symbol (e.g. TCS)...", fontSize = 13.sp, maxLines = 1, softWrap = false) },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Filled.Close, contentDescription = "Clear")
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(10.dp))

                when {
                    query.trim().isEmpty() -> {
                        Text(
                            "Type a symbol to check if it is in Real Holdings, Actionable Plan, Watchlist, Shadow Book, or Open Orders.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    results.isEmpty() -> {
                        Text(
                            "\"${query.trim().uppercase()}\" is not in Watchlist, Shadow Book, Plan, or Real Holdings.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    else -> {
                        Text(
                            "${results.size} match(es) — tap to jump to stock card",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(results) { item ->
                                val isFav = localFavOverrides[item.symbol] ?: (item.symbol in initialFavs)
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            onNavigateToMatch(item.targetTab, item.symbol)
                                            onDismiss()
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(item.symbol, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                            Text(
                                                item.summary,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(
                                                if (isFav) "★" else "☆",
                                                fontSize = 19.sp,
                                                color = if (isFav) Color(0xFFFAB219) else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier
                                                    .clickable {
                                                        val nextFav = !isFav
                                                        localFavOverrides = localFavOverrides + (item.symbol to nextFav)
                                                        scope.launch(Dispatchers.IO) {
                                                            Python.getInstance().getModule("app_entry")
                                                                .callAttr("toggle_favorite", VcpApp.getDataDir(context).absolutePath, item.symbol, item.bucket, "{}")
                                                            DriveSyncManager.pushIfEnabledAsync(context, "favorite_toggle")
                                                            withContext(Dispatchers.Main) { onRefresh() }
                                                        }
                                                    }
                                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                            Surface(
                                                color = item.badgeColor.copy(alpha = 0.16f),
                                                shape = RoundedCornerShape(6.dp)
                                            ) {
                                                Text(
                                                    item.bucket,
                                                    color = item.badgeColor,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 11.sp,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                )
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
