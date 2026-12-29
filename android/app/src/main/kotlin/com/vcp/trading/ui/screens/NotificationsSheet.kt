package com.vcp.trading.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import com.vcp.trading.ui.theme.LocalIsDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationsSheet(
    onDismiss: () -> Unit,
    onNotificationUpdated: () -> Unit,
    onOpenTab: ((Int) -> Unit)? = null,
    priceAlertHistory: org.json.JSONArray = org.json.JSONArray(),
    onNavigateToSymbol: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    val dataDir = remember { VcpApp.getDataDir(context) }
    val scope = rememberCoroutineScope()
    val isDark = LocalIsDarkTheme.current

    var notificationsJson by remember { mutableStateOf<JSONObject?>(null) }
    var loading by remember { mutableStateOf(true) }
    var selectedFilter by remember { mutableStateOf("UNREAD") } // UNREAD, ALL, NEGATIVE, REAL_AI, POSITIVE
    var readingNotif by remember { mutableStateOf<JSONObject?>(null) }
    var readingArticle by remember { mutableStateOf<Pair<String, String>?>(null) }
    var dismissedCriticalHashes by remember { mutableStateOf(setOf<String>()) }

    fun loadNotifications() {
        scope.launch(Dispatchers.IO) {
            try {
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                val res = appEntry.callAttr("get_notifications", dataDir.absolutePath).toString()
                withContext(Dispatchers.Main) {
                    notificationsJson = JSONObject(res)
                    loading = false
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) { loading = false }
            }
        }
    }

    fun markRead(id: Int) {
        scope.launch(Dispatchers.IO) {
            try {
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                appEntry.callAttr("mark_notification_read", dataDir.absolutePath, id)
                DriveSyncManager.pushIfEnabledAsync(context, "notif_read")
                withContext(Dispatchers.Main) {
                    loadNotifications()
                    onNotificationUpdated()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun markAllRead() {
        scope.launch(Dispatchers.IO) {
            try {
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                appEntry.callAttr("mark_all_notifications_read", dataDir.absolutePath)
                DriveSyncManager.pushIfEnabledAsync(context, "notif_read_all")
                withContext(Dispatchers.Main) {
                    loadNotifications()
                    onNotificationUpdated()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    LaunchedEffect(Unit) {
        loadNotifications()
    }

    val unreadCount = notificationsJson?.optInt("unread_count", 0) ?: 0
    val grouped = notificationsJson?.optJSONObject("grouped")
    val critArr = notificationsJson?.optJSONArray("critical_news")
    val criticalItems = remember(critArr, dismissedCriticalHashes) {
        if (critArr == null) emptyList()
        else (0 until critArr.length())
            .map { critArr.getJSONObject(it) }
            .filter { it.optString("title_hash", "") !in dismissedCriticalHashes }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Notifications", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            if (unreadCount > 0) {
                                Spacer(modifier = Modifier.width(8.dp))
                                Badge(containerColor = MaterialTheme.colorScheme.primary) {
                                    Text("$unreadCount new", color = MaterialTheme.colorScheme.onPrimary, fontSize = 11.sp)
                                }
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        if (unreadCount > 0) {
                            TextButton(onClick = { markAllRead() }) {
                                Text("Mark all read", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 16.dp)
            ) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(
                        listOf(
                            "UNREAD" to "🔴 Unread",
                            "ALL" to "All",
                            "ALERTS" to "🔔 Alert History (${priceAlertHistory.length()})",
                            "NEGATIVE" to "🚨 Negative",
                            "REAL_AI" to "🤖 AI Review",
                            "POSITIVE" to "📈 Picks & Up"
                        ).size
                    ) { idx ->
                        val (key, label) = listOf(
                            "UNREAD" to "🔴 Unread",
                            "ALL" to "All",
                            "ALERTS" to "🔔 Alert History (${priceAlertHistory.length()})",
                            "NEGATIVE" to "🚨 Negative",
                            "REAL_AI" to "🤖 AI Review",
                            "POSITIVE" to "📈 Picks & Up"
                        )[idx]
                        FilterChip(
                            selected = selectedFilter == key,
                            onClick = { selectedFilter = key },
                            label = { Text(label, fontSize = 12.sp, maxLines = 1, softWrap = false) }
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                if (selectedFilter == "ALERTS") {
                    if (priceAlertHistory.length() == 0) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("No triggered price alerts yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(priceAlertHistory.length()) { idx ->
                                val h = priceAlertHistory.getJSONObject(idx)
                                val sym = h.optString("symbol", "")
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (sym.isNotBlank() && onNavigateToSymbol != null) {
                                                onDismiss()
                                                onNavigateToSymbol(sym)
                                            }
                                        },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                                ) {
                                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text("🔔 $sym — ${h.optString("alert_name", "")}", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
                                            Text(h.optString("triggered_at", ""), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Text(h.optString("message", ""), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface)
                                        if (sym.isNotBlank() && onNavigateToSymbol != null) {
                                            Text("Tap to open $sym card →", fontSize = 10.5.sp, color = Color(0xFF38BDF8))
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (loading) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(36.dp))
                    }
                } else if (grouped == null || grouped.length() == 0) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No notifications yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    val dateKeys = remember(grouped) {
                        val list = mutableListOf<String>()
                        val it = grouped.keys()
                        while (it.hasNext()) {
                            list.add(it.next())
                        }
                        list.sortedDescending()
                    }
                    val (unreadItems, readByDate) = remember(grouped, dateKeys, selectedFilter) {
                        val unreadList = mutableListOf<JSONObject>()
                        val readListByDate = mutableListOf<Pair<String, List<JSONObject>>>()
                        for (dk in dateKeys) {
                            val rawItems = grouped.optJSONArray(dk) ?: continue
                            val filtered = (0 until rawItems.length()).map { rawItems.getJSONObject(it) }.filter { n ->
                                val cat = n.optString("category", "")
                                val t = n.optString("title", "")
                                val isNeg = cat in listOf("SELL", "LOSS_MOVE", "NEG_NEWS") ||
                                    (cat == "PRICE_MOVE" && t.contains("down", ignoreCase = true)) ||
                                    t.startsWith("🚨")
                                when (selectedFilter) {
                                    "UNREAD" -> n.optInt("is_read", 0) == 0
                                    "NEGATIVE" -> isNeg
                                    "REAL_AI" -> cat == "REAL_AI"
                                    "POSITIVE" -> !isNeg && cat != "REAL_AI"
                                    else -> true
                                }
                            }
                            val unreadForDate = filtered.filter { it.optInt("is_read", 0) == 0 }
                            val readForDate = filtered.filter { it.optInt("is_read", 0) == 1 }
                            unreadList.addAll(unreadForDate)
                            if (readForDate.isNotEmpty()) {
                                readListByDate.add(dk to readForDate)
                            }
                        }
                        unreadList.toList() to readListByDate.toList()
                    }

                    if (unreadItems.isEmpty() && readByDate.isEmpty() && criticalItems.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    if (selectedFilter == "UNREAD") "All caught up! No unread notifications."
                                    else "No notifications in this filter.",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (selectedFilter == "UNREAD") {
                                    OutlinedButton(onClick = { selectedFilter = "ALL" }) {
                                        Text("Show All History")
                                    }
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (criticalItems.isNotEmpty()) {
                                item(key = "sticky_critical_notifs") {
                                    GroupedNewsCard(
                                        titlePrefix = "🚨 Critical News Alerts (±5%)",
                                        items = criticalItems,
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
                                                    DriveSyncManager.pushIfEnabledAsync(context, "news_dismiss")
                                                    withContext(Dispatchers.Main) {
                                                        loadNotifications()
                                                        onNotificationUpdated()
                                                    }
                                                }
                                            }
                                        },
                                        onOpenLink = { link ->
                                            if (link.startsWith("http")) readingArticle = "Critical News" to link
                                        }
                                    )
                                }
                            }
                            if (unreadItems.isNotEmpty()) {
                                item {
                                    Surface(
                                        color = Color(0xFFEB5757).copy(alpha = 0.16f),
                                        shape = RoundedCornerShape(6.dp),
                                        modifier = Modifier.padding(vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = "🔴 Unread (${unreadItems.size})",
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isDark) Color(0xFFFF7B7B) else Color(0xFFC62828),
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                                for (notif in unreadItems) {
                                    val nId = notif.optInt("id", 0)
                                    item(key = "u_${notif.optInt("id", notif.hashCode())}") {
                                        NotificationItemCard(
                                            notif = notif,
                                            isDark = isDark,
                                            onDismiss = if (nId > 0) { { markRead(nId) } } else null,
                                            onClick = {
                                                readingNotif = notif
                                                if (notif.optInt("is_read", 0) == 0 && nId > 0) {
                                                    markRead(nId)
                                                }
                                            }
                                        )
                                    }
                                }
                            }

                            for ((dateKey, readItems) in readByDate) {
                                item {
                                    Surface(
                                        color = if (isDark) Color(0xFF1E2225) else Color(0xFFE9ECEF),
                                        shape = RoundedCornerShape(6.dp),
                                        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
                                    ) {
                                        Text(
                                            text = dateKey,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                                for (notif in readItems) {
                                    item(key = "r_${notif.optInt("id", notif.hashCode())}") {
                                        NotificationItemCard(
                                            notif = notif,
                                            isDark = isDark,
                                            onClick = { readingNotif = notif }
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

    readingNotif?.let { n ->
        val cat = n.optString("category", "SYSTEM")
        val notifSym = n.optString("symbol", "").trim()
        val targetTab = when (cat) {
            "SELL", "LOSS_MOVE", "GAIN_MOVE", "NEG_NEWS", "REAL_AI", "STOP_MOVE", "BREAKEVEN", "PARTIAL_SELL", "PRICE_MOVE" -> 1
            "BUY", "TOP_PICKS" -> 0
            else -> null
        }
        NotificationReaderDialog(
            title = n.optString("title", "Notification"),
            body = n.optString("body", ""),
            category = cat,
            symbol = notifSym,
            createdAt = n.optString("created_at", ""),
            isDark = isDark,
            onOpenTargetTab = when {
                notifSym.isNotBlank() && onNavigateToSymbol != null -> {
                    {
                        readingNotif = null
                        onDismiss()
                        onNavigateToSymbol(notifSym)
                    }
                }
                onOpenTab != null && targetTab != null -> {
                    {
                        val t = targetTab
                        readingNotif = null
                        onDismiss()
                        onOpenTab(t)
                    }
                }
                else -> null
            },
            targetTabLabel = if (notifSym.isNotBlank() && onNavigateToSymbol != null) "Go to $notifSym Card" else if (targetTab == 1) "Go to Real Trades" else "Go to Plan",
            onDismiss = { readingNotif = null }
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
fun NotificationItemCard(
    notif: JSONObject,
    isDark: Boolean,
    onDismiss: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val id = notif.optInt("id", 0)
    val title = notif.optString("title", "")
    val body = notif.optString("body", "")
    val category = notif.optString("category", "SYSTEM")
    val symbol = notif.optString("symbol", "")
    val isRead = notif.optInt("is_read", 0) == 1
    val createdAt = notif.optString("created_at", "")

    val context = LocalContext.current
    val urlMatch = remember(body) {
        Regex("https?://\\S+").find(body)?.value
    }
    val displayBody = remember(body, urlMatch) {
        val cleaned = if (urlMatch != null) body.replace(urlMatch, "").trim() else body
        cleaned.ifBlank { title }
    }
    val categoryColor = when (category) {
        "BUY", "GAIN_MOVE" -> if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
        "SELL", "LOSS_MOVE", "NEG_NEWS" -> if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)
        "REAL_AI" -> MaterialTheme.colorScheme.primary
        "STOP_MOVE", "BREAKEVEN" -> MaterialTheme.colorScheme.primary
        "PARTIAL_SELL" -> Color(0xFFFAB219)
        else -> MaterialTheme.colorScheme.secondary
    }

    val icon = when (category) {
        "BUY", "GAIN_MOVE" -> Icons.Filled.TrendingUp
        "SELL", "LOSS_MOVE", "NEG_NEWS" -> Icons.Filled.Warning
        "REAL_AI" -> Icons.Filled.AutoAwesome
        "STOP_MOVE", "BREAKEVEN" -> Icons.Filled.Security
        "PARTIAL_SELL" -> Icons.Filled.MonetizationOn
        else -> Icons.Filled.Notifications
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (!isRead) {
                if (isDark) Color(0xFF1E2830) else Color(0xFFE3F2FD)
            } else {
                if (isDark) Color(0xFF1B1E21) else Color(0xFFF8F9FA)
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            // Category Icon with Circle Background
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(categoryColor.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = categoryColor,
                    modifier = Modifier.size(18.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        title,
                        fontWeight = if (!isRead) FontWeight.Bold else FontWeight.SemiBold,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!isRead) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                        }
                        if (onDismiss != null) {
                            IconButton(onClick = onDismiss, modifier = Modifier.size(22.dp)) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = "Dismiss notification",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (createdAt.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        createdAt,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
                val isSingleStock = symbol.isNotBlank() &&
                    symbol != "null" &&
                    symbol.uppercase() !in setOf("SYSTEM", "SYNC", "MACRO", "ALL") &&
                    symbol.trim().matches(Regex("^[A-Za-z0-9._&-]{1,20}$")) &&
                    !title.contains("Synced", ignoreCase = true)
                if (isSingleStock) {
                    val nCtx = LocalContext.current
                    val nScope = rememberCoroutineScope()
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(
                            onClick = { com.vcp.trading.ui.openTradingViewExternal(nCtx, symbol) },
                            shape = RoundedCornerShape(6.dp),
                            color = Color.Transparent,
                            border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text("TV Chart", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp))
                        }
                        if (com.vcp.trading.ui.isKiteChartEnabled(nCtx)) {
                            Surface(
                                onClick = { com.vcp.trading.ui.openKiteChart(nCtx, nScope, symbol) },
                                shape = RoundedCornerShape(6.dp),
                                color = Color.Transparent,
                                border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
                            ) {
                                Text("📈 Kite", fontSize = 10.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun NotificationReaderDialog(
    title: String,
    body: String,
    category: String,
    symbol: String,
    createdAt: String,
    isDark: Boolean,
    onOpenTargetTab: (() -> Unit)? = null,
    targetTabLabel: String = "Open Tab",
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val urlMatch = remember(body) {
        Regex("https?://\\S+").find(body)?.value
    }
    val displayBody = remember(body, urlMatch) {
        val cleaned = if (urlMatch != null) body.replace(urlMatch, "").trim() else body
        cleaned.ifBlank { title }
    }
    val categoryColor = when (category) {
        "BUY", "GAIN_MOVE" -> if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
        "SELL", "LOSS_MOVE", "NEG_NEWS" -> if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)
        "REAL_AI" -> MaterialTheme.colorScheme.primary
        "STOP_MOVE", "BREAKEVEN" -> MaterialTheme.colorScheme.primary
        "PARTIAL_SELL" -> Color(0xFFFAB219)
        else -> MaterialTheme.colorScheme.secondary
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.93f)
                .heightIn(max = 620.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (isDark) Color(0xFF1A1F24) else Color(0xFFF1F3F5))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (category.isNotBlank()) {
                            Badge(containerColor = categoryColor.copy(alpha = 0.2f)) {
                                Text(
                                    category,
                                    color = categoryColor,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        val isSingleStock = symbol.isNotBlank() &&
                    symbol != "null" &&
                    symbol.uppercase() !in setOf("SYSTEM", "SYNC", "MACRO", "ALL") &&
                    symbol.trim().matches(Regex("^[A-Za-z0-9._&-]{1,20}$")) &&
                    !title.contains("Synced", ignoreCase = true)
                if (isSingleStock) {
                            Badge(containerColor = MaterialTheme.colorScheme.primaryContainer) {
                                Text(
                                    symbol,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Close")
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = title,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 22.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (createdAt.isNotBlank()) {
                        Text(
                            text = createdAt,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    Text(
                        text = displayBody,
                        fontSize = 14.5.sp,
                        lineHeight = 21.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (urlMatch != null) {
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(urlMatch)))
                                }
                            }
                        ) {
                            Text("Open Article", fontSize = 12.5.sp)
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    if (onOpenTargetTab != null) {
                        OutlinedButton(onClick = onOpenTargetTab) {
                            Text(targetTabLabel, fontSize = 12.5.sp)
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Button(onClick = onDismiss) {
                        Text("Close", fontSize = 12.5.sp)
                    }
                }
            }
        }
    }
}
