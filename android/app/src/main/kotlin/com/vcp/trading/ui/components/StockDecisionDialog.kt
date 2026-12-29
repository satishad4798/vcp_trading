package com.vcp.trading.ui.components

import android.graphics.BitmapFactory
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.ui.fmtIn
import com.vcp.trading.ui.highlightAiText
import com.vcp.trading.ui.screens.InAppArticleDialog
import com.vcp.trading.ui.screens.buildVcpCanvasHtml
import com.vcp.trading.ui.theme.LocalIsDarkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

@Composable
fun StockDecisionDialog(
    signal: JSONObject,
    statusJson: JSONObject?,
    deepAiReview: JSONObject?,
    isRunningDeepAi: Boolean,
    onGenerateOrRefreshDeepAi: () -> Unit,
    onOpenLiveChart: () -> Unit,
    onToggleFavorite: () -> Unit,
    onEditNote: () -> Unit,
    onOpenKiteOrder: () -> Unit,
    onRefreshParent: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val dataDir = remember { VcpApp.getDataDir(context) }
    val scope = rememberCoroutineScope()
    val isDark = LocalIsDarkTheme.current

    val symbol = signal.optString("symbol", "").uppercase()
    val companyName = signal.optString("company_name", "").trim()
    val isFavorite = signal.optBoolean("is_favorite", false)
    val userNote = signal.optString("user_note", "").trim()
    val action = signal.optString("action", "WATCH")
    val close = signal.optDouble("close", 0.0)
    val pivot = signal.optDouble("pivot", 0.0)
    val stop = signal.optDouble("stop", 0.0)
    val stopPct = signal.optDouble("stop_pct", 0.0)
    val rs = signal.optDouble("rs", 0.0)
    val vcpScore = signal.optInt("vcp_score", 0)
    val tt = signal.optString("tt", "")
    val volDryup = signal.optDouble("vol_dryup", 0.0)
    val contractions = signal.optString("contractions", "")
    val orderSpec = signal.optString("order_spec", "")
    val suggestedQty = signal.optInt("suggested_qty", 0)
    val suggestedAlloc = signal.optDouble("suggested_alloc", 0.0)
    val chartPath = signal.optString("chart_path", "")
    val whyBullets = signal.optJSONArray("why_bullets") ?: JSONArray()
    val cautions = signal.optJSONArray("cautions") ?: JSONArray()

    val aiGrade = signal.optString("ai_grade", "").let { if (it == "null") "" else it }
    val aiVerdict = signal.optString("ai_verdict", "").let { if (it == "null") "" else it }
    val aiThesis = signal.optString("ai_thesis", "").let { if (it == "null") "" else it }
    val aiRisks = signal.optString("ai_risks", "").let { if (it == "null") "" else it }
    val aiCatalyst = signal.optString("ai_catalyst", "").let { if (it == "null") "" else it }
    val aiTarget = signal.optDouble("ai_target", 0.0).let { if (it.isNaN()) 0.0 else it }
    val aiConviction = signal.optInt("ai_conviction", 0)

    val greenColor = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
    val redColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)
    val amberColor = if (isDark) Color(0xFFFAB219) else Color(0xFFE65100)
    val actionColor = when {
        action.startsWith("BUY") -> greenColor
        action == "WAIT-TRIGGER" -> amberColor
        action.startsWith("SELL") -> redColor
        else -> MaterialTheme.colorScheme.primary
    }

    var selectedTab by remember(symbol) { mutableIntStateOf(0) }
    var chartSubMode by remember(symbol) { mutableIntStateOf(0) } // 0=VCP 6M, 2=Dossier, 5=1Y, 6=All
    var showFullTv by remember(symbol) { mutableStateOf(false) }
    var vcpChartJson by remember(symbol) { mutableStateOf<String?>(null) }
    var vcpChartError by remember(symbol) { mutableStateOf<String?>(null) }
    var vcpChartLoading by remember(symbol) { mutableStateOf(true) }
    var vcpWebRef by remember(symbol) { mutableStateOf<WebView?>(null) }
    var freshNewsList by remember(symbol) { mutableStateOf<List<JSONObject>?>(null) }
    var isFetchingNews by remember(symbol) { mutableStateOf(false) }
    var readingArticle by remember { mutableStateOf<Pair<String, String>?>(null) }

    LaunchedEffect(symbol, chartSubMode) {
        if (chartSubMode !in listOf(0, 3, 4, 5, 6)) return@LaunchedEffect
        val rangeKey = when (chartSubMode) {
            3 -> "1d"
            4 -> "5d"
            5 -> "1y"
            6 -> "max"
            else -> "6mo"
        }
        vcpChartLoading = true
        vcpChartError = null
        val raw = withContext(Dispatchers.IO) {
            runCatching {
                Python.getInstance().getModule("app_entry")
                    .callAttr("get_stock_chart_data", dataDir.absolutePath, symbol, rangeKey)
                    .toString()
            }.getOrNull()
        }
        val parsed = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (parsed != null && parsed.optBoolean("success", false)) {
            vcpChartJson = raw
            vcpWebRef?.evaluateJavascript("if (window.renderVcpChart) window.renderVcpChart($raw);", null)
        } else {
            vcpChartJson = null
            vcpChartError = parsed?.optString("error", "Unable to load chart data") ?: "Unable to load chart data"
        }
        vcpChartLoading = false
    }

    LaunchedEffect(vcpChartJson, vcpWebRef, chartSubMode) {
        if (chartSubMode in listOf(0, 3, 4, 5, 6)) {
            vcpChartJson?.let { raw ->
                vcpWebRef?.evaluateJavascript("if (window.renderVcpChart) window.renderVcpChart($raw);", null)
            }
        }
    }

    val cachedKeyNews = remember(symbol, statusJson) {
        val arr = statusJson?.optJSONArray("all_news") ?: JSONArray()
        (0 until arr.length())
            .map { arr.getJSONObject(it) }
            .filter { n ->
                val s = n.optString("symbol", "").uppercase()
                val sent = n.optString("sentiment", "NEUTRAL").uppercase()
                val crit = n.optBoolean("is_critical", false)
                s == symbol && (crit || sent == "POSITIVE" || sent == "NEGATIVE")
            }
    }
    val keyNews = freshNewsList ?: cachedKeyNews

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
                // 1. Pinned Top Header
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(symbol, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                    Surface(color = actionColor.copy(alpha = 0.16f), shape = RoundedCornerShape(4.dp)) {
                                        Text(
                                            action,
                                            color = actionColor,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                    if (aiGrade.isNotBlank()) {
                                        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(4.dp)) {
                                            Text(
                                                aiGrade,
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                if (companyName.isNotBlank()) {
                                    Text(
                                        companyName,
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = onToggleFavorite, modifier = Modifier.size(34.dp)) {
                                    Icon(
                                        if (isFavorite) Icons.Filled.Star else Icons.Filled.StarBorder,
                                        contentDescription = "Favourite",
                                        tint = if (isFavorite) Color(0xFFFAB219) else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                                    Icon(Icons.Filled.Close, contentDescription = "Close")
                                }
                            }
                        }

                        // Above-the-fold Levels + VCP Scorecard
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text("LTP", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("₹${fmtIn(close)}", fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                            }
                            Column {
                                Text("Pivot", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                val distPct = if (pivot > 0 && close > 0) ((close / pivot) - 1.0) * 100.0 else 0.0
                                Text(
                                    "₹${fmtIn(pivot)} (${if (distPct >= 0) "+" else ""}${String.format("%.1f", distPct)}%)",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text("Stop Loss", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    "₹${fmtIn(stop, 1)} (-${String.format("%.1f", stopPct)}%)",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = redColor
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ScoreTile("VCP", "$vcpScore/5", Modifier.weight(1f))
                            ScoreTile("RS", "${rs.toInt()}", Modifier.weight(1f))
                            if (tt.isNotBlank()) ScoreTile("Trend", tt, Modifier.weight(1f))
                            if (volDryup > 0) ScoreTile("DryUp", "${String.format("%.2f", volDryup)}x", Modifier.weight(1f))
                            if (aiTarget > close && close > stop && stop > 0) {
                                val rr = (aiTarget - close) / (close - stop)
                                ScoreTile("AI R:R", "${String.format("%.1f", rr)}R", Modifier.weight(1f), greenColor)
                            }
                        }
                    }
                }

                // 2. 3-Tab Switcher
                TabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("📐 Overview", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = {
                            val hasDeep = deepAiReview != null && deepAiReview.optString("detailed_report").isNotBlank()
                            Text(
                                if (hasDeep) "✨ AI Report ✓" else "✨ AI Report",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    )
                    Tab(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        text = { Text("📰 Key News (${keyNews.size})", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
                    )
                }

                // 3. Scrollable Tab Content
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (selectedTab == 0) {
                        // Chart Section: Python VCP Chart OR Embedded TradingView Live Chart
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                val chartFile = remember(chartPath) { File(chartPath) }
                                val hasPng = chartPath.isNotBlank() && chartFile.exists()
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .weight(1f)
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        FilterChip(
                                            selected = chartSubMode == 0,
                                            onClick = { chartSubMode = 0 },
                                            label = { Text("📐 VCP", fontSize = 11.sp) }
                                        )
                                        FilterChip(
                                            selected = chartSubMode == 5,
                                            onClick = { chartSubMode = 5 },
                                            label = { Text("1Y", fontSize = 11.sp) }
                                        )
                                        FilterChip(
                                            selected = chartSubMode == 6,
                                            onClick = { chartSubMode = 6 },
                                            label = { Text("All", fontSize = 11.sp) }
                                        )
                                        if (hasPng) {
                                            FilterChip(
                                                selected = chartSubMode == 2,
                                                onClick = { chartSubMode = 2 },
                                                label = { Text("Dossier", fontSize = 11.sp) }
                                            )
                                        }
                                    }
                                    TextButton(
                                        onClick = onOpenLiveChart,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(26.dp)
                                    ) {
                                        Text("Full Screen ↗", fontSize = 11.sp)
                                    }
                                }

                                if (chartSubMode in listOf(0, 3, 4, 5, 6)) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(260.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (isDark) Color(0xFF0F1215) else Color(0xFFFFFFFF))
                                    ) {
                                        AndroidView(
                                            factory = { ctx ->
                                                WebView(ctx).apply {
                                                    settings.javaScriptEnabled = true
                                                    layoutParams = android.view.ViewGroup.LayoutParams(
                                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                                    )
                                                    settings.domStorageEnabled = true
                                                    isNestedScrollingEnabled = false
                                                    webViewClient = object : WebViewClient() {
                                                        override fun onPageFinished(view: WebView?, url: String?) {
                                                            vcpChartJson?.let { raw ->
                                                                view?.evaluateJavascript("if (window.renderVcpChart) window.renderVcpChart($raw);", null)
                                                            }
                                                        }
                                                    }
                                                    loadDataWithBaseURL(null, buildVcpCanvasHtml(isDark), "text/html", "UTF-8", null)
                                                    vcpWebRef = this
                                                }
                                            },
                                            update = { web ->
                                                vcpWebRef = web
                                                vcpChartJson?.let { raw ->
                                                    web.evaluateJavascript("if (window.renderVcpChart) window.renderVcpChart($raw);", null)
                                                }
                                            },
                                            modifier = Modifier.fillMaxSize()
                                        )
                                        if (vcpChartLoading) {
                                            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                                        } else if (vcpChartError != null) {
                                            Text(
                                                text = vcpChartError ?: "Chart unavailable",
                                                color = MaterialTheme.colorScheme.error,
                                                fontSize = 12.sp,
                                                modifier = Modifier.align(Alignment.Center).padding(16.dp)
                                            )
                                        }
                                    }
                                } else if (chartSubMode == 2 && hasPng) {
                                    val bitmap = remember(chartFile) { BitmapFactory.decodeFile(chartFile.absolutePath) }
                                    if (bitmap != null) {
                                        Image(
                                            bitmap = bitmap.asImageBitmap(),
                                            contentDescription = "Python VCP Chart for $symbol",
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(220.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable(onClick = onOpenLiveChart),
                                            contentScale = ContentScale.Fit
                                        )
                                    }
                                } else {
                                    val tvUrl = com.vcp.trading.ui.tradingViewChartUrl(symbol)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(260.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                    ) {
                                        AndroidView(
                                            factory = { ctx ->
                                                WebView(ctx).apply {
                                                    layoutParams = android.view.ViewGroup.LayoutParams(
                                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                                    )
                                                    com.vcp.trading.ui.configureTradingViewWebView(this)
                                                    webViewClient = WebViewClient()
                                                    tag = tvUrl
                                                    loadUrl(tvUrl)
                                                }
                                            },
                                            update = { web ->
                                                if (web.tag != tvUrl) {
                                                    web.tag = tvUrl
                                                    web.loadUrl(tvUrl)
                                                }
                                            },
                                            modifier = Modifier.fillMaxSize()
                                        )
                                        FilledTonalButton(
                                            onClick = { com.vcp.trading.ui.openTradingViewExternal(context, symbol) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .padding(6.dp)
                                                .height(26.dp)
                                        ) {
                                            Text("Open App ↗", fontSize = 10.sp)
                                        }
                                    }
                                }
                            }
                        }

                        // 1% Risk Sizing & Order Spec
                        if (aiGrade.isNotBlank() || aiThesis.isNotBlank() || aiRisks.isNotBlank()) {
                            Surface(
                                color = Color(0xFFFAB219).copy(alpha = if (isDark) 0.10f else 0.08f),
                                shape = RoundedCornerShape(8.dp),
                                border = androidx.compose.foundation.BorderStroke(0.75.dp, Color(0xFFFAB219).copy(alpha = 0.35f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "✨ AI Snapshot${if (aiGrade.isNotBlank()) " · Grade $aiGrade" else ""}",
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFFFAB219)
                                        )
                                        if (aiTarget > 0) {
                                            Text("Target ₹${fmtIn(aiTarget, 1)}", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = greenColor)
                                        }
                                    }
                                    if (aiThesis.isNotBlank()) {
                                        Text(aiThesis, fontSize = 11.5.sp, lineHeight = 16.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (aiRisks.isNotBlank()) {
                                        Text("⚠ $aiRisks", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }

                        if (suggestedQty > 0 || orderSpec.isNotBlank()) {
                            Surface(
                                color = if (isDark) Color(0xFF14202B) else Color(0xFFE8F4FD),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("📏 1% Risk Sizing & Order Plan", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                    if (suggestedQty > 0) {
                                        Text(
                                            "Buy $suggestedQty qty • Allocation ₹${fmtIn(suggestedAlloc, 0)}",
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                    if (orderSpec.isNotBlank()) {
                                        Text(orderSpec, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }

                        // Contractions & Setup Why
                        if (contractions.isNotBlank() || whyBullets.length() > 0) {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("🎯 VCP Setup Breakdown", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                    if (contractions.isNotBlank()) {
                                        Text("Contractions: $contractions", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    for (i in 0 until whyBullets.length()) {
                                        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text("•", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = greenColor)
                                            Text(
                                                highlightAiText(whyBullets.getString(i), isDark, MaterialTheme.colorScheme.primary),
                                                fontSize = 12.sp,
                                                lineHeight = 17.sp
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Cautions & Exit Plan
                        if (cautions.length() > 0) {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                colors = CardDefaults.cardColors(containerColor = amberColor.copy(alpha = 0.08f))
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("⚠️ Cautions & Risk Rules", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = amberColor)
                                    for (i in 0 until cautions.length()) {
                                        Text(
                                            "• ${cautions.getString(i)}",
                                            fontSize = 11.5.sp,
                                            lineHeight = 16.sp,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }

                        // Personal Note
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onEditNote),
                            shape = RoundedCornerShape(8.dp),
                            color = if (userNote.isNotBlank()) amberColor.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surface
                        ) {
                            Text(
                                if (userNote.isNotBlank()) "📝 Note: $userNote" else "📝 Tap to add personal note…",
                                fontSize = 12.sp,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    } else if (selectedTab == 1) {
                        // AI Report Tab
                        val hasDeep = deepAiReview != null && deepAiReview.optString("detailed_report").isNotBlank()
                        if (aiGrade.isNotBlank() || aiThesis.isNotBlank()) {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text("Quick Plan AI:", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                                        if (aiGrade.isNotBlank()) Text(aiGrade, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                        if (aiConviction > 0) Text("★$aiConviction/5", fontSize = 11.sp, color = Color(0xFFFAB219), fontWeight = FontWeight.Bold)
                                        if (aiVerdict.isNotBlank()) Text(aiVerdict, fontSize = 11.5.sp, color = greenColor, fontWeight = FontWeight.SemiBold)
                                    }
                                    if (aiCatalyst.isNotBlank()) {
                                        Text("📰 $aiCatalyst", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.primary)
                                    }
                                    if (aiThesis.isNotBlank()) {
                                        Text(highlightAiText(aiThesis, isDark, MaterialTheme.colorScheme.primary), fontSize = 12.sp, lineHeight = 17.sp)
                                    }
                                    if (aiRisks.isNotBlank()) {
                                        Text(highlightAiText("⚠ Risk: $aiRisks", isDark, MaterialTheme.colorScheme.primary), fontSize = 11.5.sp)
                                    }
                                }
                            }
                        }

                        if (hasDeep) {
                            val rev = deepAiReview!!
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("Deep AI Report (${rev.optString("review_date", "")})", fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                                    val revAge = rev.optInt("review_age_days", -1)
                                    if (revAge >= 0) {
                                        val ageLbl = when {
                                            revAge >= 5 -> "${revAge}d Stale"
                                            revAge >= 3 -> "${revAge}d old"
                                            revAge == 0 -> "Today"
                                            else -> "${revAge}d old"
                                        }
                                        val ageCol = when {
                                            revAge >= 5 -> redColor
                                            revAge >= 3 -> amberColor
                                            else -> greenColor
                                        }
                                        Surface(shape = RoundedCornerShape(4.dp), color = ageCol.copy(alpha = 0.16f)) {
                                            Text(ageLbl, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = ageCol, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                                        }
                                    }
                                    val dTarget = rev.optDouble("target", 0.0)
                                    if (dTarget > 0) {
                                        Text("Target ₹${fmtIn(dTarget, 0)}", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = greenColor)
                                    }
                                }
                                OutlinedButton(
                                    onClick = onGenerateOrRefreshDeepAi,
                                    enabled = !isRunningDeepAi,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text(if (isRunningDeepAi) "Running…" else "↻ Refresh", fontSize = 11.sp)
                                }
                            }

                            @Composable
                            fun Sec(t: String, body: String, tint: Color = MaterialTheme.colorScheme.primary) {
                                if (body.isBlank() || body == "null") return
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surface
                                ) {
                                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(t, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = tint)
                                        Text(highlightAiText(body, isDark, MaterialTheme.colorScheme.primary), fontSize = 12.sp, lineHeight = 18.sp)
                                    }
                                }
                            }
                            Sec("📋 Detailed Research Report", rev.optString("detailed_report", ""))
                            Sec("📈 Setup & Structure", rev.optString("setup_summary", ""))
                            Sec("📊 3M Volume & Price Action", rev.optString("volume_price_analysis", ""))
                            Sec("💰 Earnings & Financials", rev.optString("earnings_financials", ""))
                            Sec("📰 News & Catalysts", rev.optString("news_catalysts", ""))
                            Sec("🎯 Hold / Exit Execution Plan", rev.optString("hold_exit_plan", ""), greenColor)
                            Sec("⚠️ Key Failure Risk", rev.optString("failure_risk", ""), amberColor)
                        } else {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                            ) {
                                Column(
                                    modifier = Modifier.padding(18.dp).fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text("No Deep AI Research Report generated yet for $symbol.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Button(onClick = onGenerateOrRefreshDeepAi, enabled = !isRunningDeepAi) {
                                        if (isRunningDeepAi) {
                                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                                            Spacer(modifier = Modifier.width(8.dp))
                                        }
                                        Text(if (isRunningDeepAi) "Analyzing $symbol…" else "✨ Generate Deep AI Report")
                                    }
                                }
                            }
                        }
                    } else {
                        // Tab 2: Key News Only (POSITIVE / NEGATIVE / CRITICAL — no NEUTRAL noise)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Important News Only (Pos / Neg / Critical)",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(
                                onClick = {
                                    if (!isFetchingNews) {
                                        isFetchingNews = true
                                        scope.launch {
                                            val fetched = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    val raw = Python.getInstance().getModule("app_entry")
                                                        .callAttr("fetch_symbol_key_news", dataDir.absolutePath, symbol)
                                                        .toString()
                                                    val arr = JSONObject(raw).optJSONArray("news") ?: JSONArray()
                                                    (0 until arr.length()).map { arr.getJSONObject(it) }
                                                }.getOrNull()
                                            }
                                            if (fetched != null) freshNewsList = fetched
                                            isFetchingNews = false
                                            onRefreshParent()
                                        }
                                    }
                                },
                                enabled = !isFetchingNews,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                if (isFetchingNews) {
                                    CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(13.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Fetch News", fontSize = 11.sp)
                                }
                            }
                        }

                        if (keyNews.isEmpty()) {
                            Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    "No high-impact positive/negative news in the last 7 days.\nTap 'Fetch News' above to check live RSS feeds.",
                                    fontSize = 12.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )
                            }
                        } else {
                            keyNews.forEach { n ->
                                val rawT = n.optString("title", "")
                                val headline = rawT.substringBeforeLast(" - ").trim()
                                val src = n.optString("source", "").ifBlank { rawT.substringAfterLast(" - ", "").trim() }
                                val sum = n.optString("summary", "").trim()
                                val link = n.optString("link", "").trim()
                                val pubDate = n.optString("pub_date", "")
                                val sent = n.optString("sentiment", "NEUTRAL").uppercase()
                                val crit = n.optBoolean("is_critical", false)
                                val (tag, clr) = when {
                                    crit && sent == "NEGATIVE" -> "🚨 CRIT NEG" to redColor
                                    crit -> "🚨 CRITICAL" to amberColor
                                    sent == "NEGATIVE" -> "▼ NEGATIVE" to redColor
                                    else -> "▲ POSITIVE" to greenColor
                                }
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .let { m -> if (link.startsWith("http")) m.clickable { readingArticle = headline to link } else m },
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                                ) {
                                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Surface(color = clr.copy(alpha = 0.16f), shape = RoundedCornerShape(4.dp)) {
                                                Text(tag, color = clr, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp))
                                            }
                                            Text(pubDate, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Text(headline, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 18.sp)
                                        if (sum.isNotBlank()) {
                                            Text(sum, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4)
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(if (src.isNotBlank()) "Source: $src" else "", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            if (link.startsWith("http")) {
                                                TextButton(
                                                    onClick = { readingArticle = headline to link },
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                                    modifier = Modifier.height(26.dp)
                                                ) {
                                                    Text("Read in app →", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 4. Pinned Execution Footer
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 4.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { showFullTv = true },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            modifier = Modifier.weight(0.9f).height(36.dp)
                        ) {
                            Text("📈 Live", fontSize = 11.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { com.vcp.trading.ui.openTradingViewExternal(context, symbol) },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            modifier = Modifier.weight(0.9f).height(36.dp)
                        ) {
                            Text("TV ↗", fontSize = 11.sp, maxLines = 1)
                        }
                        Button(
                            onClick = onOpenKiteOrder,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1.1f).height(36.dp)
                        ) {
                            Text("🚀 Kite", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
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

    if (showFullTv) {
        val tvUrl = com.vcp.trading.ui.tradingViewChartUrl(symbol)
        Dialog(
            onDismissRequest = { showFullTv = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF0F1215))
            ) {
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = android.view.ViewGroup.LayoutParams(
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            com.vcp.trading.ui.configureTradingViewWebView(this)
                            webViewClient = WebViewClient()
                            tag = tvUrl
                            loadUrl(tvUrl)
                        }
                    },
                    update = { wv ->
                        if (wv.tag != tvUrl) {
                            wv.tag = tvUrl
                            wv.loadUrl(tvUrl)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                FilledTonalIconButton(
                    onClick = { showFullTv = false },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp)
                        .size(38.dp)
                ) {
                    Text("✕", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun ScoreTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = Color.Unspecified
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(label, fontSize = 9.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            Text(
                value,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                color = if (valueColor != Color.Unspecified) valueColor else MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
        }
    }
}
