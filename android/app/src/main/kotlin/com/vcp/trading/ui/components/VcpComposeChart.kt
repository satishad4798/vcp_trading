package com.vcp.trading.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chaquo.python.Python
import com.vcp.trading.ui.fmtIn
import com.vcp.trading.ui.theme.LocalIsDarkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class VcpCandle(
    val t: String,
    val o: Double,
    val h: Double,
    val l: Double,
    val c: Double,
    val v: Long,
    val volRatio: Double,
    val isSpike: Boolean
)

data class VcpContractionZone(
    val label: String,
    val startDate: String,
    val endDate: String,
    val hi: Double,
    val lo: Double,
    val depthPct: Double
)

data class VcpChartPayload(
    val success: Boolean,
    val symbol: String,
    val mode: String,
    val ltp: Double,
    val candles: List<VcpCandle>,
    val contractions: List<VcpContractionZone>,
    val error: String? = null
)

object VcpChartRepository {
    private val cache = object : LinkedHashMap<String, VcpChartPayload>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VcpChartPayload>?): Boolean = size > 90
    }
    private val lock = Any()
    private val fetchGate = Semaphore(4)

    fun peek(symbol: String, rangeKey: String): VcpChartPayload? = synchronized(lock) {
        cache["${symbol.uppercase()}|$rangeKey"]
    }

    suspend fun getOrFetch(dataDir: String, symbol: String, rangeKey: String): VcpChartPayload {
        val key = "${symbol.uppercase()}|$rangeKey"
        synchronized(lock) {
            cache[key]?.let { return it }
        }
        return fetchGate.withPermit {
            synchronized(lock) {
                cache[key]?.let { return@withPermit it }
            }
            withContext(Dispatchers.IO) {
                try {
                    val raw = Python.getInstance().getModule("app_entry")
                        .callAttr("get_stock_chart_data", dataDir, symbol, rangeKey)
                        .toString()
                    val parsed = parseChartPayload(symbol, raw)
                    if (parsed.success && parsed.candles.isNotEmpty()) {
                        synchronized(lock) { cache[key] = parsed }
                    }
                    parsed
                } catch (e: Exception) {
                    VcpChartPayload(
                        success = false,
                        symbol = symbol,
                        mode = rangeKey,
                        ltp = 0.0,
                        candles = emptyList(),
                        contractions = emptyList(),
                        error = e.message ?: "Chart load failed"
                    )
                }
            }
        }
    }

    private fun parseChartPayload(symbol: String, raw: String): VcpChartPayload {
        val root = JSONObject(raw)
        if (!root.optBoolean("success", false)) {
            return VcpChartPayload(
                success = false,
                symbol = symbol,
                mode = root.optString("mode", "6mo"),
                ltp = 0.0,
                candles = emptyList(),
                contractions = emptyList(),
                error = root.optString("error", "Unable to load chart")
            )
        }
        val cArr = root.optJSONArray("candles") ?: JSONArray()
        val rawCandles = ArrayList<VcpCandle>(cArr.length())
        for (i in 0 until cArr.length()) {
            val o = cArr.getJSONObject(i)
            rawCandles.add(
                VcpCandle(
                    t = o.optString("t"),
                    o = o.optDouble("o"),
                    h = o.optDouble("h"),
                    l = o.optDouble("l"),
                    c = o.optDouble("c"),
                    v = o.optLong("v"),
                    volRatio = o.optDouble("vol_ratio", 0.0),
                    isSpike = o.optBoolean("is_spike", false)
                )
            )
        }
        val zArr = root.optJSONArray("contractions") ?: JSONArray()
        val zones = ArrayList<VcpContractionZone>(zArr.length())
        for (i in 0 until zArr.length()) {
            val z = zArr.getJSONObject(i)
            zones.add(
                VcpContractionZone(
                    label = z.optString("label"),
                    startDate = z.optString("start_date"),
                    endDate = z.optString("end_date"),
                    hi = z.optDouble("hi"),
                    lo = z.optDouble("lo"),
                    depthPct = z.optDouble("depth_pct")
                )
            )
        }
        return VcpChartPayload(
            success = true,
            symbol = root.optString("symbol", symbol),
            mode = root.optString("mode", "vcp"),
            ltp = root.optDouble("ltp", rawCandles.lastOrNull()?.c ?: 0.0),
            candles = rawCandles,
            contractions = zones
        )
    }
}

private fun downsampleForViewport(candles: List<VcpCandle>, maxBars: Int = 220): List<VcpCandle> {
    if (candles.size <= maxBars) return candles
    val step = ceil(candles.size.toDouble() / maxBars).toInt().coerceAtLeast(2)
    val out = ArrayList<VcpCandle>(candles.size / step + 1)
    var i = 0
    while (i < candles.size) {
        val end = min(candles.size, i + step)
        var hi = Double.NEGATIVE_INFINITY
        var lo = Double.POSITIVE_INFINITY
        var volSum = 0L
        var maxVr = 0.0
        var anySpike = false
        for (j in i until end) {
            val b = candles[j]
            if (b.h > hi) hi = b.h
            if (b.l < lo) lo = b.l
            volSum += b.v
            if (b.volRatio > maxVr) maxVr = b.volRatio
            if (b.isSpike) anySpike = true
        }
        val first = candles[i]
        val last = candles[end - 1]
        out.add(VcpCandle(last.t, first.o, hi, lo, last.c, volSum, maxVr, anySpike))
        i = end
    }
    return out
}

private fun findIdxByDate(candles: List<VcpCandle>, date: String, fallback: Int): Int {
    if (date.isBlank() || candles.isEmpty()) return fallback
    for (i in candles.indices) {
        if (candles[i].t >= date) return i
    }
    return candles.lastIndex
}

@Composable
fun VcpComposeChart(
    payload: VcpChartPayload?,
    isLoading: Boolean,
    modifier: Modifier = Modifier,
    buyPrice: Double = 0.0,
    pnlAmount: Double? = null,
    pnlPct: Double? = null,
    privacyMode: Boolean = false,
    compact: Boolean = false,
    enableHorizontalScrub: Boolean = true,
    showHud: Boolean = true,
    hudSymbol: String = ""
) {
    val isDark = LocalIsDarkTheme.current
    val bgColor = if (isDark) Color(0xFF0F1215) else Color(0xFFFFFFFF)
    val gridColor = if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.06f)
    val mutedColor = if (isDark) Color(0xFF98A2B3) else Color(0xFF6B7280)
    val greenColor = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)
    val redColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)
    val boughtBlue = Color(0xFF5EA1FF)
    val amberColor = Color(0xFFFAB219)

    val displayCandles = remember(payload, compact) {
        payload?.candles?.let { downsampleForViewport(it, if (compact) 120 else 220) } ?: emptyList()
    }
    var hoverIdx by remember(payload) { mutableIntStateOf(-1) }
    var canvasPx by remember { mutableStateOf(IntSize.Zero) }

    Column(modifier = modifier.background(bgColor)) {
        if (showHud && displayCandles.isNotEmpty()) {
            val active = displayCandles.getOrElse(hoverIdx) { displayCandles.last() }
            val barPct = if (active.o > 0) ((active.c - active.o) / active.o) * 100.0 else 0.0
            val barColor = if (barPct >= 0) greenColor else redColor
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (isDark) Color(0xFF14181D) else Color(0xFFF6F8FA))
                    .padding(horizontal = if (compact) 6.dp else 10.dp, vertical = 3.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (hudSymbol.isNotBlank()) {
                        "$hudSymbol · O ${fmtIn(active.o)} H ${fmtIn(active.h)} L ${fmtIn(active.l)} C ${fmtIn(active.c)} (${if (barPct >= 0) "+" else ""}${String.format("%.1f", barPct)}%)"
                    } else if (compact) {
                        "${active.t} · ₹${fmtIn(active.c)}"
                    } else {
                        "${active.t} · O ${fmtIn(active.o)} H ${fmtIn(active.h)} L ${fmtIn(active.l)} C ${fmtIn(active.c)} (${if (barPct >= 0) "+" else ""}${String.format("%.1f", barPct)}%)"
                    },
                    fontSize = if (compact) 9.5.sp else 11.sp,
                    color = barColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                val spikeTag = if (active.isSpike) " ⚡" else ""
                Text(
                    text = if (active.volRatio > 0) "V ${String.format("%.1f", active.volRatio)}x$spikeTag" else "",
                    fontSize = if (compact) 9.5.sp else 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (active.isSpike) amberColor else mutedColor,
                    maxLines = 1
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .onSizeChanged { canvasPx = it }
                .let { base ->
                    if (!enableHorizontalScrub || displayCandles.isEmpty()) base
                    else base
                        .pointerInput(displayCandles) {
                            detectTapGestures { pos ->
                                val plotW = max(1f, size.width - 14f)
                                val rel = ((pos.x - 6f) / plotW).coerceIn(0f, 1f)
                                hoverIdx = (rel * displayCandles.size).toInt().coerceIn(0, displayCandles.lastIndex)
                            }
                        }
                        .pointerInput(displayCandles) {
                            detectHorizontalDragGestures(
                                onDragEnd = {},
                                onHorizontalDrag = { change, _ ->
                                    change.consume()
                                    val plotW = max(1f, size.width - 14f)
                                    val rel = ((change.position.x - 6f) / plotW).coerceIn(0f, 1f)
                                    hoverIdx = (rel * displayCandles.size).toInt().coerceIn(0, displayCandles.lastIndex)
                                }
                            )
                        }
                }
        ) {
            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center).size(26.dp), strokeWidth = 2.5.dp)
            } else if (payload == null || !payload.success || displayCandles.isEmpty()) {
                Text(
                    text = payload?.error ?: "Unable to load chart",
                    color = redColor,
                    fontSize = 11.5.sp,
                    modifier = Modifier.align(Alignment.Center).padding(12.dp)
                )
            } else {
                var minP = Double.POSITIVE_INFINITY
                var maxP = Double.NEGATIVE_INFINITY
                var maxV = 1L
                for (c in displayCandles) {
                    if (c.l < minP) minP = c.l
                    if (c.h > maxP) maxP = c.h
                    if (c.v > maxV) maxV = c.v
                }
                val rawSpan = max(1e-6, maxP - minP)
                val pMin = minP - rawSpan * 0.05
                val pMax = maxP + rawSpan * 0.08
                val density = LocalDensity.current

                val padL = with(density) { 4.dp.toPx() }
                val padR = with(density) { if (compact) 40.dp.toPx() else 52.dp.toPx() }
                val padT = with(density) { 10.dp.toPx() }
                val padB = with(density) { 8.dp.toPx() }

                val wPx = canvasPx.width.toFloat()
                val hPx = canvasPx.height.toFloat()
                val priceH = max(1f, (hPx - padT - padB) * 0.72f)
                val volTop = padT + priceH + with(density) { 8.dp.toPx() }
                val volH = max(1f, hPx - volTop - padB)

                fun yOfPrice(p: Double): Float = (padT + ((pMax - p) / (pMax - pMin)) * priceH).toFloat()

                val lastClose = displayCandles.last().c

                Canvas(modifier = Modifier.fillMaxSize()) {
                    val plotW = max(1f, size.width - padL - padR)
                    val stepX = plotW / displayCandles.size
                    val barW = max(1.6f, stepX * 0.68f)

                    // Grid lines
                    for (k in 0..3) {
                        val p = pMin + (pMax - pMin) * (k / 3.0)
                        val y = yOfPrice(p)
                        drawLine(gridColor, Offset(padL, y), Offset(size.width - padR, y), strokeWidth = 1f)
                    }

                    // VCP Contraction zones (no Pivot/Stop lines)
                    val cFills = listOf(
                        Color(0xFF5EA1FF).copy(alpha = 0.12f),
                        Color(0xFFFAB219).copy(alpha = 0.14f),
                        Color(0xFF00C087).copy(alpha = 0.16f),
                        Color(0xFFCE93D8).copy(alpha = 0.14f)
                    )
                    val cBorders = listOf(Color(0xFF5EA1FF), Color(0xFFFAB219), Color(0xFF00C087), Color(0xFFCE93D8))
                    payload.contractions.forEachIndexed { ci, cw ->
                        val i0 = findIdxByDate(displayCandles, cw.startDate, 0)
                        val i1 = findIdxByDate(displayCandles, cw.endDate, displayCandles.lastIndex)
                        val x0 = max(padL, padL + (min(i0, i1) + 0.1f) * stepX)
                        val x1 = min(size.width - padR, padL + (max(i0, i1) + 0.9f) * stepX)
                        val yTop = yOfPrice(cw.hi)
                        val yBot = yOfPrice(cw.lo)
                        val rSize = Size(max(3f, x1 - x0), max(3f, yBot - yTop))
                        drawRect(cFills[ci % cFills.size], Offset(x0, yTop), rSize)
                        drawRect(cBorders[ci % cBorders.size], Offset(x0, yTop), rSize, style = Stroke(width = 1.2f))
                    }

                    // Candlesticks + separated Volume bars
                    displayCandles.forEachIndexed { idx, c ->
                        val cx = padL + (idx + 0.5f) * stepX
                        val isUp = c.c >= c.o
                        val cCol = if (isUp) greenColor else redColor
                        drawLine(cCol, Offset(cx, yOfPrice(c.h)), Offset(cx, yOfPrice(c.l)), strokeWidth = if (compact) 1f else 1.3f)
                        val yO = yOfPrice(c.o)
                        val yC = yOfPrice(c.c)
                        drawRect(
                            color = cCol,
                            topLeft = Offset(cx - barW / 2f, min(yO, yC)),
                            size = Size(barW, max(1.5f, abs(yC - yO)))
                        )

                        val vh = (c.v.toFloat() / maxV.toFloat()) * volH
                        val vy = volTop + volH - vh
                        val vCol = if (c.isSpike) {
                            if (isUp) Color(0xFF00E676) else Color(0xFFFF5252)
                        } else {
                            cCol.copy(alpha = 0.30f)
                        }
                        drawRect(vCol, Offset(cx - barW / 2f, vy), Size(barW, vh))
                        if (c.isSpike && !compact) {
                            drawCircle(amberColor, radius = 2.2f, center = Offset(cx, max(volTop, vy - 3f)))
                        }
                    }

                    // Very subtle light-green Current Price line
                    val curY = yOfPrice(lastClose).coerceIn(padT, padT + priceH)
                    drawLine(
                        color = Color(0xFF00C087).copy(alpha = 0.28f),
                        start = Offset(padL, curY),
                        end = Offset(size.width - padR, curY),
                        strokeWidth = 1.2f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)
                    )

                    // Optional Portfolio Bought horizontal dashed line
                    if (buyPrice > 0.0 && buyPrice in pMin..pMax) {
                        val buyY = yOfPrice(buyPrice)
                        drawLine(
                            color = boughtBlue,
                            start = Offset(padL, buyY),
                            end = Offset(size.width - padR, buyY),
                            strokeWidth = 1.5f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 6f), 0f)
                        )
                    }

                    // Crosshair on scrub
                    if (hoverIdx in displayCandles.indices) {
                        val hc = displayCandles[hoverIdx]
                        val hx = padL + (hoverIdx + 0.5f) * stepX
                        val hy = yOfPrice(hc.c)
                        val dash = PathEffect.dashPathEffect(floatArrayOf(5f, 5f), 0f)
                        drawLine(mutedColor.copy(alpha = 0.7f), Offset(hx, padT), Offset(hx, size.height - padB), strokeWidth = 1f, pathEffect = dash)
                        drawLine(mutedColor.copy(alpha = 0.7f), Offset(padL, hy), Offset(size.width - padR, hy), strokeWidth = 1f, pathEffect = dash)
                    }
                }

                // Right-axis price ticks + Current Price pill
                if (hPx > 0f && wPx > 0f) {
                    val curY = yOfPrice(lastClose).coerceIn(padT, padT + priceH)
                    val topPriceY = yOfPrice(pMax - (pMax - pMin) * 0.08)
                    val botPriceY = yOfPrice(pMin + (pMax - pMin) * 0.05)
                    val minAxisGapPx = with(density) { 16.dp.toPx() }

                    if (abs(topPriceY - curY) >= minAxisGapPx) {
                        Text(
                            text = String.format("%.0f", pMax - (pMax - pMin) * 0.08),
                            fontSize = if (compact) 8.5.sp else 9.5.sp,
                            color = mutedColor,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(end = 3.dp)
                                .offset { IntOffset(0, max(2, topPriceY.roundToInt() - 6)) }
                        )
                    }
                    if (abs(botPriceY - curY) >= minAxisGapPx && abs(botPriceY - topPriceY) >= minAxisGapPx) {
                        Text(
                            text = String.format("%.0f", pMin + (pMax - pMin) * 0.05),
                            fontSize = if (compact) 8.5.sp else 9.5.sp,
                            color = mutedColor,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(end = 3.dp)
                                .offset { IntOffset(0, max(2, botPriceY.roundToInt() - 6)) }
                        )
                    }

                    Surface(
                        color = Color(0xFF00C087).copy(alpha = 0.22f),
                        shape = RoundedCornerShape(3.dp),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(end = 2.dp)
                            .offset { IntOffset(0, max(2, curY.roundToInt() - 10)) }
                    ) {
                        Text(
                            text = String.format("%.1f", lastClose),
                            fontSize = if (compact) 8.5.sp else 9.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = greenColor,
                            modifier = Modifier.padding(horizontal = 3.dp, vertical = 1.dp)
                        )
                    }

                    // Portfolio: Left-edge "Bought" pill + vertical P&L connector line between Bought & Current
                    if (buyPrice > 0.0) {
                        val rawBuyY = yOfPrice(buyPrice)
                        val minY = padT + 10f
                        val maxY = max(minY + 12f, padT + priceH - 12f)
                        val clampedBuy = rawBuyY.coerceIn(minY, maxY)
                        val clampedCur = curY.coerceIn(minY, maxY)
                        val arrow = if (rawBuyY < minY) "↑ " else if (rawBuyY > maxY) "↓ " else ""

                        val pct = pnlPct ?: if (lastClose > 0) ((lastClose - buyPrice) / buyPrice) * 100.0 else 0.0
                        val hasAmt = pnlAmount != null
                        val isProfit = if (hasAmt) (pnlAmount!! >= 0.0) else (pct >= 0.0)
                        val spanCol = if (isProfit) greenColor else redColor
                        val amtStr = if (hasAmt) {
                            if (privacyMode) "₹•••••"
                            else "${if (pnlAmount!! >= 0) "+" else "-"}₹${fmtIn(abs(pnlAmount), 0)}"
                        } else ""
                        val pnlLabel = if (amtStr.isNotEmpty()) {
                            "${if (pct >= 0) "+" else ""}${String.format("%.2f", pct)}% · $amtStr"
                        } else {
                            "${if (pct >= 0) "+" else ""}${String.format("%.2f", pct)}%"
                        }

                        // Vertical capped line
                        val yTop = min(clampedBuy, clampedCur)
                        val yBot = max(clampedBuy, clampedCur)
                        val spanPx = yBot - yTop
                        val spanOffsetX = with(density) { (if (compact) 84.dp else 110.dp).toPx() }
                        if (spanPx >= 8f) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 4f), 0f)
                                drawLine(spanCol, Offset(spanOffsetX, yTop), Offset(spanOffsetX, yBot), strokeWidth = 2.2f, pathEffect = dash)
                                drawLine(spanCol, Offset(spanOffsetX - 6f, yTop), Offset(spanOffsetX + 6f, yTop), strokeWidth = 2f)
                                drawLine(spanCol, Offset(spanOffsetX - 6f, yBot), Offset(spanOffsetX + 6f, yBot), strokeWidth = 2f)
                            }
                        }

                        // Left-side Bought label
                        Surface(
                            color = boughtBlue.copy(alpha = 0.90f),
                            shape = RoundedCornerShape(4.dp),
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(start = 6.dp)
                                .offset { IntOffset(0, max(2, clampedBuy.roundToInt() - 12)) }
                        ) {
                            Text(
                                text = "${arrow}Bought ₹${fmtIn(buyPrice, if (compact) 0 else 2)}",
                                fontSize = if (compact) 8.5.sp else 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }

                        // Top-left P&L pill (clear of candlesticks)
                        Surface(
                            color = bgColor.copy(alpha = 0.92f),
                            shape = RoundedCornerShape(5.dp),
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(start = 6.dp, top = 4.dp)
                                .border(0.75.dp, spanCol, RoundedCornerShape(5.dp))
                        ) {
                            Text(
                                text = pnlLabel,
                                fontSize = if (compact) 8.5.sp else 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = spanCol,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
