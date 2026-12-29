package com.vcp.trading.ui.screens

import android.content.Context
import android.content.res.Configuration
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.sync.DriveSyncManager
import com.vcp.trading.ui.ChartOrientationEffect
import com.vcp.trading.ui.components.VcpChartRepository
import com.vcp.trading.ui.components.VcpComposeChart
import com.vcp.trading.ui.fmtIn
import com.vcp.trading.ui.openTradingViewExternal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ChartStockItem(
    val symbol: String,
    val action: String,
    val close: Double,
    val pivot: Double,
    val stop: Double,
    val vcpScore: Int,
    val rs: Double,
    val buyPrice: Double,
    val pnlAmount: Double?,
    val pnlPct: Double?,
    val isFavorite: Boolean,
    val rank: Int
)

fun buildChartSourceList(statusJson: JSONObject?, sourceKey: String): List<ChartStockItem> {
    if (statusJson == null) return emptyList()
    if (sourceKey == "AGENT") {
        val ab = statusJson.optJSONObject("agent_book") ?: return emptyList()
        val favSet = (0 until (statusJson.optJSONArray("favorites")?.length() ?: 0))
            .mapNotNull { statusJson.optJSONArray("favorites")?.optJSONObject(it)?.optString("symbol")?.uppercase() }
            .toSet()
        val seen = HashSet<String>()
        val list = ArrayList<ChartStockItem>()
        val openArr = ab.optJSONArray("open_positions") ?: JSONArray()
        for (i in 0 until openArr.length()) {
            val t = openArr.optJSONObject(i) ?: continue
            val sym = t.optString("symbol", "").uppercase()
            if (sym.isBlank() || !seen.add(sym)) continue
            list.add(
                ChartStockItem(
                    symbol = sym,
                    action = if (t.optInt("scaled_in", 0) > 0) "SCALED" else "AGENT_HOLD",
                    close = t.optDouble("ltp", 0.0),
                    pivot = t.optDouble("entry_price", 0.0),
                    stop = t.optDouble("current_stop", 0.0),
                    vcpScore = 0,
                    rs = 0.0,
                    buyPrice = t.optDouble("entry_price", 0.0),
                    pnlAmount = if (t.has("unrealized_pnl") && !t.isNull("unrealized_pnl")) t.optDouble("unrealized_pnl") else null,
                    pnlPct = if (t.has("pnl_pct") && !t.isNull("pnl_pct")) t.optDouble("pnl_pct") else null,
                    isFavorite = sym in favSet,
                    rank = list.size + 1
                )
            )
        }
        val watchArr = ab.optJSONArray("watchlist") ?: JSONArray()
        for (i in 0 until watchArr.length()) {
            val w = watchArr.optJSONObject(i) ?: continue
            val sym = w.optString("symbol", "").uppercase()
            if (sym.isBlank() || !seen.add(sym)) continue
            list.add(
                ChartStockItem(
                    symbol = sym,
                    action = w.optString("status", "WATCHING"),
                    close = w.optDouble("ltp", 0.0),
                    pivot = w.optDouble("trigger_price", 0.0),
                    stop = w.optDouble("planned_stop", 0.0),
                    vcpScore = 0,
                    rs = 0.0,
                    buyPrice = 0.0,
                    pnlAmount = null,
                    pnlPct = null,
                    isFavorite = sym in favSet,
                    rank = list.size + 1
                )
            )
        }
        return list
    }
    if (sourceKey == "PORTFOLIO") {
        val arr = statusJson.optJSONArray("real_holdings") ?: JSONArray()
        return (0 until arr.length()).mapIndexed { i, _ ->
            val h = arr.getJSONObject(i)
            val ar = h.optJSONObject("ai_review")
            val effAct = ar?.optString("action")?.takeIf { it.isNotBlank() && it != "null" } ?: "HOLDING"
            ChartStockItem(
                symbol = h.optString("symbol"),
                action = effAct,
                close = h.optDouble("ltp", 0.0),
                pivot = h.optDouble("avg", 0.0),
                stop = h.optDouble("stop", 0.0),
                vcpScore = h.optInt("vcp_score", 0),
                rs = h.optDouble("rs", 0.0),
                buyPrice = h.optDouble("avg", 0.0),
                pnlAmount = if (h.has("pnl") && !h.isNull("pnl")) h.optDouble("pnl") else null,
                pnlPct = if (h.has("pnl_pct") && !h.isNull("pnl_pct")) h.optDouble("pnl_pct") else null,
                isFavorite = h.optBoolean("is_favorite", false),
                rank = i + 1
            )
        }
    }
    val rawArr = if (sourceKey == "FAV") {
        statusJson.optJSONArray("favorites") ?: JSONArray()
    } else {
        statusJson.optJSONArray("signals") ?: JSONArray()
    }
    val list = ArrayList<ChartStockItem>(rawArr.length())
    for (i in 0 until rawArr.length()) {
        val s = rawArr.getJSONObject(i)
        if (sourceKey == "ACTIONABLE" && !s.optBoolean("is_actionable", false)) continue
        list.add(
            ChartStockItem(
                symbol = s.optString("symbol"),
                action = s.optString("action", "WATCH"),
                close = s.optDouble("close", 0.0),
                pivot = s.optDouble("pivot", 0.0),
                stop = s.optDouble("stop", 0.0),
                vcpScore = s.optInt("vcp_score", 0),
                rs = s.optDouble("rs", 0.0),
                buyPrice = 0.0,
                pnlAmount = null,
                pnlPct = null,
                isFavorite = s.optBoolean("is_favorite", false),
                rank = s.optInt("actionable_rank", 0).takeIf { it > 0 } ?: (list.size + 1)
            )
        )
    }
    return list
}

@Composable
fun ChartsHubDialog(
    statusJson: JSONObject?,
    initialSource: String = "PORTFOLIO",
    startInFocus: Boolean = false,
    onRefreshParent: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val dataDir = remember { VcpApp.getDataDir(context) }
    val scope = rememberCoroutineScope()
    val privacyMode = remember {
        context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE).getBoolean("portfolio_privacy_mode", false)
    }

    var sourceKey by remember { mutableStateOf(initialSource) } // PORTFOLIO | ACTIONABLE | WATCHLIST | FAV
    var layoutMode by remember { mutableIntStateOf(if (startInFocus) 1 else 0) } // 0=1-Row (default, Portrait), 1=Focus Carousel (90° Landscape)
    var rangeKey by remember { mutableStateOf("6mo") } // 6mo | 1y | max | 1d | 5d
    var focusStartIndex by remember { mutableIntStateOf(0) }

    val portfolioList = remember(statusJson) { buildChartSourceList(statusJson, "PORTFOLIO") }
    val agentList = remember(statusJson) { buildChartSourceList(statusJson, "AGENT") }
    val actionableList = remember(statusJson) { buildChartSourceList(statusJson, "ACTIONABLE") }
    val watchlistList = remember(statusJson) { buildChartSourceList(statusJson, "WATCHLIST") }
    val favList = remember(statusJson) { buildChartSourceList(statusJson, "FAV") }

    val currentItems = when (sourceKey) {
        "AGENT" -> agentList
        "ACTIONABLE" -> actionableList
        "WATCHLIST" -> watchlistList
        "FAV" -> favList
        else -> portfolioList
    }

    fun toggleFav(item: ChartStockItem) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val snap = JSONObject()
                    .put("symbol", item.symbol)
                    .put("close", item.close)
                    .put("pivot", item.pivot)
                    .put("stop", item.stop)
                    .put("rs", item.rs)
                    .put("vcp_score", item.vcpScore)
                    .put("action", item.action)
                val res = JSONObject(
                    Python.getInstance().getModule("app_entry")
                        .callAttr("toggle_favorite", dataDir.absolutePath, item.symbol, "CHARTS_HUB", snap.toString())
                        .toString()
                )
                if (res.optBoolean("success", false)) {
                    DriveSyncManager.pushIfEnabledAsync(context, "toggle_favorite")
                    withContext(Dispatchers.Main) {
                        val added = res.optBoolean("is_favorite", false)
                        Toast.makeText(
                            context,
                            if (added) "Added ${item.symbol} to ★ Favourites" else "Removed ${item.symbol} from ★",
                            Toast.LENGTH_SHORT
                        ).show()
                        onRefreshParent()
                    }
                }
            }
        }
    }

    Dialog(
        onDismissRequest = {
            if (layoutMode == 1 && !startInFocus) layoutMode = 0 else onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        BackHandler {
            if (layoutMode == 1 && !startInFocus) layoutMode = 0 else onDismiss()
        }
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            if (layoutMode == 1) {
                // FULL-SCREEN FOCUS CAROUSEL (HorizontalPager swipe left/right)
                FocusChartCarousel(
                    items = currentItems,
                    initialPage = focusStartIndex.coerceIn(0, maxOf(0, currentItems.lastIndex)),
                    sourceKey = sourceKey,
                    rangeKey = rangeKey,
                    forceLandscape = true,
                    isLandscape = false,
                    privacyMode = privacyMode,
                    dataDirPath = dataDir.absolutePath,
                    portfolioCount = portfolioList.size,
                    agentCount = agentList.size,
                    actionableCount = actionableList.size,
                    watchlistCount = watchlistList.size,
                    favCount = favList.size,
                    onSourceChange = { sourceKey = it; focusStartIndex = 0 },
                    onRangeChange = { rangeKey = it },
                    onToggleOrientation = {},
                    onToggleFav = { toggleFav(it) },
                    onExitToWall = { layoutMode = 0 },
                    onClose = onDismiss
                )
            } else {
                // SCROLLABLE 1-PER-ROW WALL (default, no 2x2 on mobile)
                Column(modifier = Modifier.fillMaxSize()) {
                    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                                    }
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("📊 Charts", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    FilterChip(
                                        selected = true,
                                        onClick = { layoutMode = 0 },
                                        leadingIcon = { Icon(Icons.Filled.ViewAgenda, contentDescription = null, modifier = Modifier.size(14.dp)) },
                                        label = { Text("1-Row", fontSize = 11.sp) }
                                    )
                                    FilledTonalButton(
                                        onClick = { focusStartIndex = 0; layoutMode = 1 },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) {
                                        Icon(Icons.Filled.Fullscreen, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(modifier = Modifier.width(3.dp))
                                        Text("Focus", fontSize = 11.sp)
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilterChip(selected = sourceKey == "PORTFOLIO", onClick = { sourceKey = "PORTFOLIO" }, label = { Text("Portfolio (${portfolioList.size})", fontSize = 11.sp) })
                                FilterChip(selected = sourceKey == "AGENT", onClick = { sourceKey = "AGENT" }, label = { Text("Agent (${agentList.size})", fontSize = 11.sp) })
                                FilterChip(selected = sourceKey == "ACTIONABLE", onClick = { sourceKey = "ACTIONABLE" }, label = { Text("Plan (${actionableList.size})", fontSize = 11.sp) })
                                FilterChip(selected = sourceKey == "WATCHLIST", onClick = { sourceKey = "WATCHLIST" }, label = { Text("Watch (${watchlistList.size})", fontSize = 11.sp) })
                                FilterChip(selected = sourceKey == "FAV", onClick = { sourceKey = "FAV" }, label = { Text("★ (${favList.size})", fontSize = 11.sp) })
                                Spacer(modifier = Modifier.width(4.dp))
                                FilterChip(selected = rangeKey == "6mo", onClick = { rangeKey = "6mo" }, label = { Text("6M", fontSize = 11.sp) })
                                FilterChip(selected = rangeKey == "1y", onClick = { rangeKey = "1y" }, label = { Text("1Y", fontSize = 11.sp) })
                                FilterChip(selected = rangeKey == "max", onClick = { rangeKey = "max" }, label = { Text("All", fontSize = 11.sp) })
                            }
                        }
                    }

                    if (currentItems.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                            Text("No stocks in $sourceKey.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        val rowHeight = 265.dp
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            itemsIndexed(currentItems, key = { _, it -> "w1_${sourceKey}_${it.symbol}" }) { idx, item ->
                                ChartWallCard(
                                    item = item,
                                    rangeKey = rangeKey,
                                    dataDirPath = dataDir.absolutePath,
                                    privacyMode = privacyMode,
                                    landscapeChart = false,
                                    chartHeight = rowHeight,
                                    onOpenFocus = { focusStartIndex = idx; layoutMode = 1 },
                                    onOpenTv = { openTradingViewExternal(context, item.symbol) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChartWallCard(
    item: ChartStockItem,
    rangeKey: String,
    dataDirPath: String,
    privacyMode: Boolean,
    landscapeChart: Boolean,
    chartHeight: androidx.compose.ui.unit.Dp,
    onOpenFocus: () -> Unit,
    onOpenTv: () -> Unit
) {
    var payload by remember(item.symbol, rangeKey) { mutableStateOf(VcpChartRepository.peek(item.symbol, rangeKey)) }
    var isLoading by remember(item.symbol, rangeKey) { mutableStateOf(payload == null) }

    LaunchedEffect(item.symbol, rangeKey) {
        if (payload == null) isLoading = true
        payload = VcpChartRepository.getOrFetch(dataDirPath, item.symbol, rangeKey)
        isLoading = false
    }

    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenFocus),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (item.isFavorite) {
                        Text("★", fontSize = 12.sp, color = Color(0xFFFAB219))
                    }
                    Text(
                        item.symbol,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (item.buyPrice > 0.0) {
                        Text(
                            "Bought ₹${fmtIn(item.buyPrice, 0)}",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    } else if (item.vcpScore > 0) {
                        Text(
                            "VCP ${item.vcpScore}/5 · RS ${item.rs.toInt()}",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    IconButton(onClick = onOpenFocus, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Fullscreen, contentDescription = "Focus", modifier = Modifier.size(17.dp))
                    }
                    IconButton(onClick = onOpenTv, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "TradingView", modifier = Modifier.size(15.dp))
                    }
                }
            }
            RotatedChartContainer(
                landscapeChart = landscapeChart,
                modifier = Modifier.fillMaxWidth().height(chartHeight)
            ) { chartModifier ->
                VcpComposeChart(
                    payload = payload,
                    isLoading = isLoading,
                    modifier = chartModifier,
                    buyPrice = item.buyPrice,
                    pnlAmount = item.pnlAmount,
                    pnlPct = item.pnlPct,
                    privacyMode = privacyMode,
                    compact = false,
                    enableHorizontalScrub = !landscapeChart,
                    showHud = true
                )
            }
        }
    }
}

@Composable
private fun FocusChartCarousel(
    items: List<ChartStockItem>,
    initialPage: Int,
    sourceKey: String,
    rangeKey: String,
    forceLandscape: Boolean,
    isLandscape: Boolean,
    privacyMode: Boolean,
    dataDirPath: String,
    portfolioCount: Int,
    agentCount: Int,
    actionableCount: Int,
    watchlistCount: Int,
    favCount: Int,
    onSourceChange: (String) -> Unit,
    onRangeChange: (String) -> Unit,
    onToggleOrientation: () -> Unit,
    onToggleFav: (ChartStockItem) -> Unit,
    onExitToWall: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var useTradingView by remember { mutableStateOf(true) }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { maxOf(1, items.size) })

    LaunchedEffect(sourceKey, initialPage) {
        if (items.isNotEmpty() && pagerState.currentPage != initialPage.coerceIn(0, items.lastIndex)) {
            pagerState.scrollToPage(initialPage.coerceIn(0, items.lastIndex))
        }
    }

    val curItem = items.getOrNull(pagerState.currentPage)

    LaunchedEffect(pagerState.currentPage, sourceKey, rangeKey, items.size) {
        if (items.size > 1) {
            val nextIdx = (pagerState.currentPage + 1) % items.size
            val prevIdx = (pagerState.currentPage - 1 + items.size) % items.size
            launch { VcpChartRepository.getOrFetch(dataDirPath, items[nextIdx].symbol, rangeKey) }
            launch { VcpChartRepository.getOrFetch(dataDirPath, items[prevIdx].symbol, rangeKey) }
        }
    }

    val pagerBlock: @Composable (Modifier) -> Unit = { pagerMod ->
        Column(modifier = pagerMod) {
            if (!useTradingView) {
                Text(
                    "Swipe ← / → or tap arrows · ${curItem?.symbol ?: ""}",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)
                )
            }
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !useTradingView,
                modifier = Modifier.fillMaxWidth().weight(1f),
                beyondViewportPageCount = 1,
                key = { "${sourceKey}_${items[it].symbol}" }
            ) { page ->
                val item = items[page]
                var payload by remember(item.symbol, rangeKey) { mutableStateOf(VcpChartRepository.peek(item.symbol, rangeKey)) }
                var isLoading by remember(item.symbol, rangeKey) { mutableStateOf(payload == null) }

                LaunchedEffect(item.symbol, rangeKey) {
                    if (payload == null) isLoading = true
                    payload = VcpChartRepository.getOrFetch(dataDirPath, item.symbol, rangeKey)
                    isLoading = false
                }

                RotatedChartContainer(
                    landscapeChart = forceLandscape && !useTradingView,
                    modifier = Modifier.fillMaxSize()
                ) { chartModifier ->
                    if (useTradingView) {
                        val tvUrl = com.vcp.trading.ui.tradingViewChartUrl(item.symbol)
                        androidx.compose.ui.viewinterop.AndroidView(
                            factory = { ctx ->
                                android.webkit.WebView(ctx).apply {
                                    layoutParams = android.view.ViewGroup.LayoutParams(
                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    com.vcp.trading.ui.configureTradingViewWebView(this)
                                    webViewClient = android.webkit.WebViewClient()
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
                            modifier = chartModifier
                        )
                    } else {
                        VcpComposeChart(
                            payload = payload,
                            isLoading = isLoading,
                            modifier = chartModifier,
                            buyPrice = item.buyPrice,
                            pnlAmount = item.pnlAmount,
                            pnlPct = item.pnlPct,
                            privacyMode = privacyMode,
                            compact = false,
                            enableHorizontalScrub = false,
                            showHud = true,
                            hudSymbol = item.symbol
                        )
                    }
                }
            }
        }
    }

    val cfg = androidx.compose.ui.platform.LocalConfiguration.current
    val isWideLandscape = cfg.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE || cfg.screenWidthDp > cfg.screenHeightDp
    if (isWideLandscape) {
        Row(modifier = Modifier.fillMaxSize()) {
            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp, modifier = Modifier.width(56.dp).fillMaxHeight()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(vertical = 6.dp, horizontal = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    IconButton(onClick = onExitToWall, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(18.dp))
                    }
                    Column(
                        modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(selected = useTradingView, onClick = { useTradingView = true }, label = { Text("TV", fontSize = 10.sp) })
                        FilterChip(selected = !useTradingView, onClick = { useTradingView = false }, label = { Text("VCP", fontSize = 10.sp) })
                        FilterChip(selected = sourceKey == "PORTFOLIO", onClick = { onSourceChange("PORTFOLIO") }, label = { Text("Port", fontSize = 10.sp) })
                        FilterChip(selected = sourceKey == "AGENT", onClick = { onSourceChange("AGENT") }, label = { Text("Agent ($agentCount)", fontSize = 10.sp) })
                        FilterChip(selected = sourceKey == "ACTIONABLE", onClick = { onSourceChange("ACTIONABLE") }, label = { Text("Plan", fontSize = 10.sp) })
                        FilterChip(selected = sourceKey == "WATCHLIST", onClick = { onSourceChange("WATCHLIST") }, label = { Text("Watch", fontSize = 10.sp) })
                        FilterChip(selected = sourceKey == "FAV", onClick = { onSourceChange("FAV") }, label = { Text("★", fontSize = 10.sp) })
                    }
                    if (items.size > 1) {
                        IconButton(onClick = { scope.launch { pagerState.animateScrollToPage((pagerState.currentPage - 1 + items.size) % items.size) } }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Prev")
                        }
                        IconButton(onClick = { scope.launch { pagerState.animateScrollToPage((pagerState.currentPage + 1) % items.size) } }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next")
                        }
                    }
                    IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Close", modifier = Modifier.size(17.dp))
                    }
                }
            }
            pagerBlock(Modifier.weight(1f).fillMaxHeight())
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onExitToWall, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to List", modifier = Modifier.size(17.dp))
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                if (curItem != null) {
                    Text(
                        "${pagerState.currentPage + 1}/${items.size}",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(onClick = { onToggleFav(curItem) }, modifier = Modifier.size(26.dp)) {
                        Icon(
                            if (curItem.isFavorite) Icons.Filled.Star else Icons.Filled.StarBorder,
                            contentDescription = "Favourite",
                            tint = if (curItem.isFavorite) Color(0xFFFAB219) else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                FilterChip(selected = sourceKey == "PORTFOLIO", onClick = { onSourceChange("PORTFOLIO") }, label = { Text("Port ($portfolioCount)", fontSize = 10.5.sp) })
                FilterChip(selected = sourceKey == "ACTIONABLE", onClick = { onSourceChange("ACTIONABLE") }, label = { Text("Plan ($actionableCount)", fontSize = 10.5.sp) })
                FilterChip(selected = sourceKey == "WATCHLIST", onClick = { onSourceChange("WATCHLIST") }, label = { Text("Watch ($watchlistCount)", fontSize = 10.5.sp) })
                FilterChip(selected = sourceKey == "FAV", onClick = { onSourceChange("FAV") }, label = { Text("★ ($favCount)", fontSize = 10.5.sp) })
                FilterChip(selected = useTradingView, onClick = { useTradingView = true }, label = { Text("📈 TradingView", fontSize = 10.5.sp) })
                FilterChip(selected = !useTradingView, onClick = { useTradingView = false }, label = { Text("📐 VCP Chart", fontSize = 10.5.sp) })
                FilterChip(selected = !useTradingView && rangeKey == "6mo", onClick = { useTradingView = false; onRangeChange("6mo") }, label = { Text("6M", fontSize = 10.5.sp) })
                FilterChip(selected = rangeKey == "1y", onClick = { onRangeChange("1y") }, label = { Text("1Y", fontSize = 10.5.sp) })
                FilterChip(selected = !useTradingView && rangeKey == "max", onClick = { useTradingView = false; onRangeChange("max") }, label = { Text("All", fontSize = 10.5.sp) })
                }
                if (items.size > 1) {
                    IconButton(
                        onClick = {
                            scope.launch { pagerState.animateScrollToPage((pagerState.currentPage - 1 + items.size) % items.size) }
                        },
                        modifier = Modifier.size(28.dp)
                    ) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Prev") }
                    IconButton(
                        onClick = {
                            scope.launch { pagerState.animateScrollToPage((pagerState.currentPage + 1) % items.size) }
                        },
                        modifier = Modifier.size(28.dp)
                    ) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next") }
                }
                curItem?.let { ci ->
                    IconButton(
                        onClick = { openTradingViewExternal(context, ci.symbol) },
                        modifier = Modifier.size(28.dp)
                    ) { Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "TradingView", modifier = Modifier.size(16.dp)) }
                }
                IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Filled.Close, contentDescription = "Close", modifier = Modifier.size(17.dp))
                }
            }
        }

        if (items.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text("No stocks in $sourceKey.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !useTradingView,
                modifier = Modifier.fillMaxWidth().weight(1f),
                beyondViewportPageCount = 1,
                key = { "${sourceKey}_${items[it].symbol}" }
            ) { page ->
                val item = items[page]
                var payload by remember(item.symbol, rangeKey) { mutableStateOf(VcpChartRepository.peek(item.symbol, rangeKey)) }
                var isLoading by remember(item.symbol, rangeKey) { mutableStateOf(payload == null) }

                LaunchedEffect(item.symbol, rangeKey) {
                    if (payload == null) isLoading = true
                    payload = VcpChartRepository.getOrFetch(dataDirPath, item.symbol, rangeKey)
                    isLoading = false
                }

                RotatedChartContainer(
                    landscapeChart = forceLandscape && !useTradingView,
                    modifier = Modifier.fillMaxSize()
                ) { chartModifier ->
                    if (useTradingView) {
                        val tvUrl = com.vcp.trading.ui.tradingViewChartUrl(item.symbol)
                        androidx.compose.ui.viewinterop.AndroidView(
                            factory = { ctx ->
                                android.webkit.WebView(ctx).apply {
                                    layoutParams = android.view.ViewGroup.LayoutParams(
                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    com.vcp.trading.ui.configureTradingViewWebView(this)
                                    webViewClient = android.webkit.WebViewClient()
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
                            modifier = chartModifier
                        )
                    } else {
                        VcpComposeChart(
                            payload = payload,
                            isLoading = isLoading,
                            modifier = chartModifier,
                            buyPrice = item.buyPrice,
                            pnlAmount = item.pnlAmount,
                            pnlPct = item.pnlPct,
                            privacyMode = privacyMode,
                            compact = false,
                            enableHorizontalScrub = false,
                            showHud = true,
                            hudSymbol = item.symbol
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RotatedChartContainer(
    landscapeChart: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit
) {
    if (!landscapeChart) {
        Box(modifier = modifier) {
            content(Modifier.fillMaxSize())
        }
        return
    }
    BoxWithConstraints(modifier = modifier, contentAlignment = Alignment.Center) {
        content(
            Modifier
                .requiredSize(width = maxHeight, height = maxWidth)
                .graphicsLayer { rotationZ = 90f }
        )
    }
}
