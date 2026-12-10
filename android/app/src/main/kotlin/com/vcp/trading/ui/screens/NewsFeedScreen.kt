package com.vcp.trading.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.vcp.trading.ui.theme.LocalIsDarkTheme
import org.json.JSONArray
import org.json.JSONObject

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InAppArticleDialog(
    title: String,
    url: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var progress by remember { mutableIntStateOf(10) }
    var pageTitle by remember(title) { mutableStateOf(title.ifBlank { "Article" }) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        BackHandler { onDismiss() }
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                        Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
                            Text(
                                pageTitle,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                url,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        }) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open externally")
                        }
                    }
                }
                if (progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth().height(2.dp)
                    )
                }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }

                                override fun onReceivedTitle(view: WebView?, t: String?) {
                                    if (!t.isNullOrBlank()) pageTitle = t
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val next = request?.url?.toString() ?: return false
                                    return !(next.startsWith("http://") || next.startsWith("https://"))
                                }
                            }
                            loadUrl(url)
                        }
                    }
                )
            }
        }
    }
}

@Composable
fun NewsFeedScreen(
    statusJson: JSONObject?,
    onDismiss: () -> Unit
) {
    val isDark = LocalIsDarkTheme.current
    val greenColor = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
    val redColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)
    val amberColor = if (isDark) Color(0xFFFAB219) else Color(0xFFE65100)

    val rawArr = statusJson?.optJSONArray("all_news") ?: JSONArray()
    val allItems = remember(statusJson) {
        (0 until rawArr.length()).map { rawArr.getJSONObject(it) }
    }

    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by remember { mutableStateOf("ALL") }
    var readingArticle by remember { mutableStateOf<Pair<String, String>?>(null) }

    val filtered = remember(allItems, searchQuery, selectedFilter) {
        val q = searchQuery.trim().lowercase()
        allItems.filter { it ->
            val sym = it.optString("symbol", "").lowercase()
            val title = it.optString("title", "").lowercase()
            val summary = it.optString("summary", "").lowercase()
            val sent = it.optString("sentiment", "NEUTRAL").uppercase()
            val isCrit = it.optBoolean("is_critical", false)
            val scope = it.optString("scope", "HOLDING").uppercase()

            val matchSearch = q.isBlank() || sym.contains(q) || title.contains(q) || summary.contains(q)
            val matchFilter = when (selectedFilter) {
                "HIGH_IMPACT" -> isCrit || sent == "POSITIVE" || sent == "NEGATIVE"
                "POSITIVE" -> sent == "POSITIVE"
                "NEGATIVE" -> sent == "NEGATIVE"
                "NORMAL" -> !isCrit && sent == "NEUTRAL"
                "HOLDING" -> scope == "HOLDING"
                else -> true
            }
            matchSearch && matchFilter
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        BackHandler { onDismiss() }
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                            }
                            Text("📰 Stock News (7d)", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Surface(
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(
                                    "${allItems.size}",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Filled.Close, contentDescription = "Close")
                        }
                    }
                }

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search symbol or keyword...", fontSize = 13.sp) },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = {
                        if (searchQuery.isNotBlank()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Filled.Close, contentDescription = "Clear", modifier = Modifier.size(16.dp))
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                )

                val highCnt = allItems.count { it.optBoolean("is_critical", false) || it.optString("sentiment", "NEUTRAL").uppercase() in listOf("POSITIVE", "NEGATIVE") }
                val posCnt = allItems.count { it.optString("sentiment", "NEUTRAL").uppercase() == "POSITIVE" }
                val negCnt = allItems.count { it.optString("sentiment", "NEUTRAL").uppercase() == "NEGATIVE" }
                val normCnt = allItems.count { !it.optBoolean("is_critical", false) && it.optString("sentiment", "NEUTRAL").uppercase() == "NEUTRAL" }
                val holdCnt = allItems.count { it.optString("scope", "HOLDING").uppercase() == "HOLDING" }

                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val chips = listOf(
                        "ALL" to "All (${allItems.size})",
                        "HIGH_IMPACT" to "🔥 High Impact ($highCnt)",
                        "POSITIVE" to "▲ Positive ($posCnt)",
                        "NEGATIVE" to "▼ Negative ($negCnt)",
                        "NORMAL" to "• Normal ($normCnt)",
                        "HOLDING" to "Holdings ($holdCnt)"
                    )
                    items(chips) { (key, label) ->
                        FilterChip(
                            selected = selectedFilter == key,
                            onClick = { selectedFilter = key },
                            label = { Text(label, fontSize = 11.5.sp) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                if (filtered.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (allItems.isEmpty()) "No stock news collected in the last 7 days yet."
                            else "No news matches your current filter.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(filtered, key = { it.optString("title_hash", it.optString("title")) }) { item ->
                            val sym = item.optString("symbol", "")
                            val rawTitle = item.optString("title", "")
                            val headline = rawTitle.substringBeforeLast(" - ").trim()
                            val src = item.optString("source", "").ifBlank { rawTitle.substringAfterLast(" - ", "").trim() }
                            val pubDate = item.optString("pub_date", "")
                            val summary = item.optString("summary", "").trim()
                            val link = item.optString("link", "").trim()
                            val sent = item.optString("sentiment", "NEUTRAL").uppercase()
                            val isCrit = item.optBoolean("is_critical", false)
                            val scope = item.optString("scope", "HOLDING").uppercase()

                            val (badgeText, badgeColor) = when {
                                isCrit && sent == "NEGATIVE" -> "🚨 CRIT NEG" to redColor
                                isCrit -> "🚨 CRITICAL" to amberColor
                                sent == "NEGATIVE" -> "▼ NEGATIVE" to redColor
                                sent == "POSITIVE" -> "▲ POSITIVE" to greenColor
                                else -> "• NORMAL" to MaterialTheme.colorScheme.onSurfaceVariant
                            }

                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .let { m -> if (link.startsWith("http")) m.clickable { readingArticle = headline to link } else m },
                                shape = RoundedCornerShape(10.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(sym, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                            Surface(color = badgeColor.copy(alpha = 0.16f), shape = RoundedCornerShape(4.dp)) {
                                                Text(
                                                    badgeText,
                                                    color = badgeColor,
                                                    fontSize = 9.5.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                                )
                                            }
                                            if (scope != "HOLDING") {
                                                Surface(
                                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                                    shape = RoundedCornerShape(4.dp)
                                                ) {
                                                    Text(
                                                        scope,
                                                        fontSize = 9.5.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            pubDate,
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }

                                    Text(
                                        headline,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        lineHeight = 18.sp,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )

                                    if (summary.isNotBlank()) {
                                        Text(
                                            summary,
                                            fontSize = 12.sp,
                                            lineHeight = 16.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 4,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            if (src.isNotBlank()) "Source: $src" else "",
                                            fontSize = 10.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        if (link.startsWith("http")) {
                                            TextButton(
                                                onClick = { readingArticle = headline to link },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                                modifier = Modifier.height(26.dp)
                                            ) {
                                                Text("Read in app →", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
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

    readingArticle?.let { (artTitle, artUrl) ->
        InAppArticleDialog(
            title = artTitle,
            url = artUrl,
            onDismiss = { readingArticle = null }
        )
    }
}
