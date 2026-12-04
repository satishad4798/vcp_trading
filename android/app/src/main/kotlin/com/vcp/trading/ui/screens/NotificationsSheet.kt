package com.vcp.trading.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationsSheet(
    onDismiss: () -> Unit,
    onNotificationUpdated: () -> Unit
) {
    val context = LocalContext.current
    val dataDir = remember { VcpApp.getDataDir(context) }
    val scope = rememberCoroutineScope()
    val isDark = isSystemInDarkTheme()

    var notificationsJson by remember { mutableStateOf<JSONObject?>(null) }
    var loading by remember { mutableStateOf(true) }
    var selectedFilter by remember { mutableStateOf("ALL") } // ALL, NEGATIVE, REAL_AI, POSITIVE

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

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .padding(horizontal = 16.dp)
        ) {
            // Header Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Notification Logs",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    if (unreadCount > 0) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Badge(containerColor = MaterialTheme.colorScheme.primary) {
                            Text("$unreadCount new", color = MaterialTheme.colorScheme.onPrimary, fontSize = 11.sp)
                        }
                    }
                }

                if (unreadCount > 0) {
                    TextButton(onClick = { markAllRead() }) {
                        Text("Mark all read", fontSize = 12.sp)
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    "ALL" to "All",
                    "NEGATIVE" to "🚨 Negative",
                    "REAL_AI" to "🤖 AI Review",
                    "POSITIVE" to "📈 Picks & Up"
                ).forEach { (key, label) ->
                    FilterChip(
                        selected = selectedFilter == key,
                        onClick = { selectedFilter = key },
                        label = { Text(label, fontSize = 11.sp, maxLines = 1) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            if (loading) {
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

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    for (dateKey in dateKeys) {
                        val rawItems = grouped.optJSONArray(dateKey) ?: continue
                        val filteredItems = (0 until rawItems.length()).map { rawItems.getJSONObject(it) }.filter { n ->
                            val cat = n.optString("category", "")
                            val t = n.optString("title", "")
                            val isNeg = cat in listOf("SELL", "LOSS_MOVE", "NEG_NEWS") ||
                                (cat == "PRICE_MOVE" && t.contains("down", ignoreCase = true)) ||
                                t.startsWith("🚨")
                            when (selectedFilter) {
                                "NEGATIVE" -> isNeg
                                "REAL_AI" -> cat == "REAL_AI"
                                "POSITIVE" -> !isNeg && cat != "REAL_AI"
                                else -> true
                            }
                        }
                        if (filteredItems.isNotEmpty()) {
                            item {
                                // Date Header
                                Surface(
                                    color = if (isDark) Color(0xFF1E2225) else Color(0xFFE9ECEF),
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier.padding(vertical = 4.dp)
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

                            for (notif in filteredItems) {
                                item {
                                    NotificationItemCard(
                                        notif = notif,
                                        isDark = isDark,
                                        onClick = {
                                            val notifId = notif.optInt("id", 0)
                                            if (notif.optInt("is_read", 0) == 0 && notifId > 0) {
                                                markRead(notifId)
                                            }
                                        }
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

@Composable
fun NotificationItemCard(
    notif: JSONObject,
    isDark: Boolean,
    onClick: () -> Unit
) {
    val id = notif.optInt("id", 0)
    val title = notif.optString("title", "")
    val body = notif.optString("body", "")
    val category = notif.optString("category", "SYSTEM")
    val symbol = notif.optString("symbol", "")
    val isRead = notif.optInt("is_read", 0) == 1
    val createdAt = notif.optString("created_at", "")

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
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (!isRead) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                        )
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
            }
        }
    }
}
