package com.vcp.trading.ui.screens

import com.vcp.trading.ui.fmtIn

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import com.vcp.trading.ui.theme.LocalIsDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ScreenRotation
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InteractiveChartDialog(
    symbol: String,
    chartPath: String = "",
    pivot: Double = 0.0,
    stop: Double = 0.0,
    ltp: Double = 0.0,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val dataDir = remember { VcpApp.getDataDir(context) }
    val isDark = LocalIsDarkTheme.current

    // 0: VCP Contractions (6M Contractions + Volume Spikes), 4: TradingView Live, 1: Live 1D (5m), 2: Live 5D (15m), 3: Static Dossier PNG
    var selectedChartMode by remember(symbol) { mutableIntStateOf(0) }
    var chartJson by remember(symbol) { mutableStateOf<String?>(null) }
    var isLoading by remember(symbol) { mutableStateOf(true) }
    var loadError by remember(symbol) { mutableStateOf<String?>(null) }
    var webViewRef by remember(symbol) { mutableStateOf<WebView?>(null) }
    var forceLandscape by remember { mutableStateOf(true) }

    com.vcp.trading.ui.ChartOrientationEffect(forceLandscape)

    val hasDossier = remember(chartPath) {
        chartPath.isNotBlank() && File(chartPath).exists()
    }

    val rangeKey = when (selectedChartMode) {
        1 -> "1d"
        2 -> "5d"
        5 -> "1y"
        6 -> "max"
        else -> "6mo"
    }

    LaunchedEffect(symbol, selectedChartMode) {
        if (selectedChartMode == 3 || selectedChartMode == 4) {
            isLoading = false
            return@LaunchedEffect
        }
        isLoading = true
        loadError = null
        withContext(Dispatchers.IO) {
            try {
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                val raw = appEntry.callAttr("get_stock_chart_data", dataDir.absolutePath, symbol, rangeKey).toString()
                val parsed = org.json.JSONObject(raw)
                withContext(Dispatchers.Main) {
                    if (parsed.optBoolean("success", false)) {
                        chartJson = raw
                    } else {
                        loadError = parsed.optString("error", "Unable to load chart data")
                    }
                    isLoading = false
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    loadError = e.message ?: "Chart load failed"
                    isLoading = false
                }
            }
        }
    }

    LaunchedEffect(chartJson, webViewRef) {
        val raw = chartJson ?: return@LaunchedEffect
        val wv = webViewRef ?: return@LaunchedEffect
        wv.evaluateJavascript("if (window.renderVcpChart) window.renderVcpChart($raw);", null)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 28.dp),
            color = if (isDark) Color(0xFF101214) else MaterialTheme.colorScheme.background
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                symbol,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Badge(containerColor = MaterialTheme.colorScheme.primaryContainer) {
                                Text("NSE", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        if (pivot > 0.0 || ltp > 0.0) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                "LTP: ₹${fmtIn(ltp)} · Pivot: ₹${fmtIn(pivot)} · Stop: ₹${fmtIn(stop, 1)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { forceLandscape = !forceLandscape },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                Icons.Filled.ScreenRotation,
                                contentDescription = if (forceLandscape) "Portrait" else "Landscape",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        OutlinedButton(
                            onClick = {
                                com.vcp.trading.ui.openTradingViewExternal(context, symbol)
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("TradingView", fontSize = 12.sp)
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open TradingView", modifier = Modifier.size(14.dp))
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Filled.Close, contentDescription = "Close", tint = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                // Mode Selector Bar (VCP Contractions FIRST, then 1Y/All, TradingView, 1D/5D/Dossier)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = selectedChartMode == 0,
                        onClick = { selectedChartMode = 0 },
                        label = { Text("📐 VCP", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = selectedChartMode == 5,
                        onClick = { selectedChartMode = 5 },
                        label = { Text("1Y", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = selectedChartMode == 6,
                        onClick = { selectedChartMode = 6 },
                        label = { Text("All", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = selectedChartMode == 4,
                        onClick = { selectedChartMode = 4 },
                        label = { Text("📈 TV", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = selectedChartMode == 1,
                        onClick = { selectedChartMode = 1 },
                        label = { Text("⚡ 1D", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = selectedChartMode == 2,
                        onClick = { selectedChartMode = 2 },
                        label = { Text("5D", fontSize = 11.sp) }
                    )
                    if (hasDossier) {
                        FilterChip(
                            selected = selectedChartMode == 3,
                            onClick = { selectedChartMode = 3 },
                            label = { Text("Dossier", fontSize = 11.sp) }
                        )
                    }
                }

                // Chart Canvas Area
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(if (isDark) Color(0xFF0F1215) else Color(0xFFFFFFFF))
                ) {
                    if (selectedChartMode == 4) {
                        val tvUrl = com.vcp.trading.ui.tradingViewChartUrl(symbol)
                        AndroidView(
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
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
                    } else if (selectedChartMode == 3) {
                        val chartFile = remember(chartPath) { File(chartPath) }
                        val bitmap = remember(chartFile) {
                            if (chartFile.exists()) BitmapFactory.decodeFile(chartFile.absolutePath) else null
                        }
                        if (bitmap != null) {
                            Box(
                                modifier = Modifier.fillMaxSize().padding(8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = "VCP Minervini Chart for $symbol",
                                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)),
                                    contentScale = ContentScale.Fit
                                )
                            }
                        }
                    } else {
                        AndroidView(
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    isNestedScrollingEnabled = false
                                    webViewClient = object : WebViewClient() {
                                        override fun onPageFinished(view: WebView?, url: String?) {
                                            chartJson?.let { raw ->
                                                view?.evaluateJavascript("if (window.renderVcpChart) window.renderVcpChart($raw);", null)
                                            }
                                        }
                                    }
                                    loadDataWithBaseURL(null, buildVcpCanvasHtml(isDark), "text/html", "UTF-8", null)
                                    webViewRef = this
                                }
                            },
                            update = { web ->
                                webViewRef = web
                                chartJson?.let { raw ->
                                    web.evaluateJavascript("if (window.renderVcpChart) window.renderVcpChart($raw);", null)
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )

                        if (isLoading) {
                            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        } else if (loadError != null) {
                            Text(
                                text = loadError ?: "Error",
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.align(Alignment.Center).padding(24.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

fun buildVcpCanvasHtml(isDark: Boolean): String {
    val bg = if (isDark) "#0f1215" else "#ffffff"
    val fg = if (isDark) "#e6edf3" else "#111827"
    val muted = if (isDark) "#8b949e" else "#6b7280"
    val grid = if (isDark) "rgba(255,255,255,0.06)" else "rgba(0,0,0,0.06)"
    return """
<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
<style>
  * { box-sizing: border-box; }
  html, body { margin:0; padding:0; width:100%; height:100%; background:$bg; color:$fg; font-family:system-ui,-apple-system,sans-serif; overflow:hidden; }
  #hud { padding:6px 10px; font-size:11.5px; color:$muted; display:flex; justify-content:space-between; flex-wrap:wrap; gap:6px; border-bottom:1px solid $grid; }
  #hud b { color:$fg; }
  #wrap { position:relative; width:100%; height:calc(100% - 34px); }
  canvas { width:100%; height:100%; display:block; touch-action:none; }
</style>
</head>
<body>
<div id="hud"><span id="hud-left">Loading chart...</span><span id="hud-right"></span></div>
<div id="wrap"><canvas id="c"></canvas></div>
<script>
let LAST_DATA = null;
let ACTIVE_CANDLES = [];
let HOVER_IDX = -1;
let RETRY_COUNT = 0;

function downsampleCandles(raw) {
  if (!raw || raw.length <= 360) return raw || [];
  const step = Math.ceil(raw.length / 260);
  const out = [];
  for (let i = 0; i < raw.length; i += step) {
    const sl = raw.slice(i, i + step);
    let hi = -Infinity, lo = Infinity, vol = 0, maxVr = 0, spike = false;
    sl.forEach(c => {
      if (c.h > hi) hi = c.h;
      if (c.l < lo) lo = c.l;
      vol += (c.v || 0);
      if ((c.vol_ratio || 0) > maxVr) maxVr = c.vol_ratio;
      if (c.is_spike) spike = true;
    });
    const last = sl[sl.length - 1];
    out.push({ t: last.t, t0: sl[0].t, o: sl[0].o, h: hi, l: lo, c: last.c, v: vol, vol_ratio: maxVr, is_spike: spike });
  }
  return out;
}

function fmt(n) { return Number(n || 0).toLocaleString('en-IN', {minimumFractionDigits:2, maximumFractionDigits:2}); }

function draw(data, hoverIdx) {
  LAST_DATA = data;
  if (!data || !data.candles || !data.candles.length) {
    document.getElementById('hud-left').innerText = 'No candle data available for this range';
    return;
  }
  const canvas = document.getElementById('c');
  const wrap = document.getElementById('wrap');
  const dpr = window.devicePixelRatio || 1;
  const W = wrap.clientWidth, H = wrap.clientHeight;
  if (!W || !H) {
    if (RETRY_COUNT < 15) {
      RETRY_COUNT++;
      requestAnimationFrame(() => draw(LAST_DATA, HOVER_IDX));
    }
    return;
  }
  RETRY_COUNT = 0;
  canvas.width = W * dpr;
  canvas.height = H * dpr;
  const ctx = canvas.getContext('2d');
  ctx.scale(dpr, dpr);
  ctx.clearRect(0, 0, W, H);

  const candles = downsampleCandles(data.candles);
  ACTIVE_CANDLES = candles;
  const padL = 8, padR = 54, padT = 18, padB = 22;
  const plotW = W - padL - padR;
  const priceH = (H - padT - padB) * 0.72;
  const volTop = padT + priceH + 14;
  const volH = H - volTop - padB;

  let minP = Infinity, maxP = -Infinity, maxV = 1;
  candles.forEach(c => { if (c.l < minP) minP = c.l; if (c.h > maxP) maxP = c.h; if (c.v > maxV) maxV = c.v; });
  if (data.pivot > 0) maxP = Math.max(maxP, data.pivot * 1.01);
  if (data.stop > 0) minP = Math.min(minP, data.stop * 0.99);
  const pSpan = Math.max(1e-6, maxP - minP);
  minP -= pSpan * 0.05; maxP += pSpan * 0.08;
  const yOf = p => padT + (maxP - p) / (maxP - minP) * priceH;
  const stepX = plotW / candles.length;
  const xOf = i => padL + (i + 0.5) * stepX;

  // Grid & right price axis labels (NO moving averages)
  ctx.strokeStyle = '$grid'; ctx.lineWidth = 1;
  ctx.fillStyle = '$muted'; ctx.font = '10px system-ui'; ctx.textAlign = 'left';
  for (let k = 0; k <= 4; k++) {
    const p = minP + (maxP - minP) * (k / 4);
    const y = yOf(p);
    ctx.beginPath(); ctx.moveTo(padL, y); ctx.lineTo(W - padR, y); ctx.stroke();
    ctx.fillText(p.toFixed(0), W - padR + 4, y + 3);
  }

  // Highlighted VCP Contractions
  function findIdxByDate(dt, fallback) {
    if (!dt) return fallback;
    for (let j = 0; j < candles.length; j++) {
      if (candles[j].t >= dt) return j;
    }
    return candles.length - 1;
  }
  const cColors = ['rgba(94,161,255,0.14)', 'rgba(250,178,25,0.16)', 'rgba(0,192,135,0.18)', 'rgba(171,71,188,0.16)'];
  const cBorders = ['#5ea1ff', '#fab219', '#00c087', '#ce93d8'];
  (data.contractions || []).forEach((cw, ci) => {
    const i0 = findIdxByDate(cw.start_date, 0);
    const i1 = findIdxByDate(cw.end_date, candles.length - 1);
    const x0 = Math.max(padL, xOf(Math.min(i0, i1)) - stepX * 0.45);
    const x1 = Math.min(W - padR, xOf(Math.max(i0, i1)) + stepX * 0.45);
    const yTop = yOf(cw.hi), yBot = yOf(cw.lo);
    ctx.fillStyle = cColors[ci % cColors.length];
    ctx.fillRect(x0, yTop, Math.max(4, x1 - x0), Math.max(4, yBot - yTop));
    ctx.strokeStyle = cBorders[ci % cBorders.length];
    ctx.lineWidth = 1.2;
    ctx.strokeRect(x0, yTop, Math.max(4, x1 - x0), Math.max(4, yBot - yTop));
    ctx.fillStyle = cBorders[ci % cBorders.length];
    ctx.font = 'bold 10px system-ui';
    ctx.fillText(cw.label + ' -' + cw.depth_pct + '%', x0 + 3, Math.max(padT + 10, yTop - 3));
  });

  // Pivot & Stop dashed lines
  function drawLevel(val, col, label) {
    if (!val || val <= 0) return;
    const y = yOf(val);
    if (y < padT || y > padT + priceH) return;
    ctx.save();
    ctx.setLineDash([5, 4]);
    ctx.strokeStyle = col; ctx.lineWidth = 1.3;
    ctx.beginPath(); ctx.moveTo(padL, y); ctx.lineTo(W - padR, y); ctx.stroke();
    ctx.restore();
    ctx.fillStyle = col; ctx.fillRect(W - padR + 2, y - 8, 50, 15);
    ctx.fillStyle = '#fff'; ctx.font = 'bold 9.5px system-ui';
    ctx.fillText(label + ' ' + Math.round(val), W - padR + 4, y + 3);
  }
  drawLevel(data.pivot, '#00c087', 'P');
  drawLevel(data.stop, '#eb5757', 'S');

  // Candles & Volume Bars (highlight spikes >= 1.4x avg)
  const cwBar = Math.max(1.8, stepX * 0.68);
  candles.forEach((c, i) => {
    const x = xOf(i);
    const up = c.c >= c.o;
    const col = up ? '#00c087' : '#eb5757';
    ctx.strokeStyle = col; ctx.lineWidth = 1.1;
    ctx.beginPath(); ctx.moveTo(x, yOf(c.h)); ctx.lineTo(x, yOf(c.l)); ctx.stroke();
    const yO = yOf(c.o), yC = yOf(c.c);
    ctx.fillStyle = col;
    ctx.fillRect(x - cwBar / 2, Math.min(yO, yC), cwBar, Math.max(1.5, Math.abs(yC - yO)));

    // Volume bar
    const vh = (c.v / maxV) * volH;
    const vy = volTop + volH - vh;
    if (c.is_spike) {
      ctx.fillStyle = up ? '#00e676' : '#ff5252';
      ctx.fillRect(x - cwBar / 2, vy, cwBar, vh);
      // Small spike marker dot above spike bar
      ctx.fillStyle = '#fab219';
      ctx.beginPath(); ctx.arc(x, Math.max(volTop, vy - 3), 2, 0, Math.PI * 2); ctx.fill();
    } else {
      ctx.fillStyle = up ? 'rgba(0,192,135,0.28)' : 'rgba(235,87,87,0.28)';
      ctx.fillRect(x - cwBar / 2, vy, cwBar, vh);
    }
  });

  // Volume panel title
  ctx.fillStyle = '$muted'; ctx.font = '10px system-ui';
  ctx.fillText('Volume (⚡ orange dots = Spike ≥1.4× avg)', padL + 2, volTop - 3);

  // Date ticks
  const stepTick = Math.max(1, Math.floor(candles.length / 4));
  for (let i = 0; i < candles.length; i += stepTick) {
    ctx.fillStyle = '$muted'; ctx.font = '9.5px system-ui';
    ctx.fillText(candles[i].t.slice(5), Math.max(padL, xOf(i) - 14), H - 5);
  }

  // Hover Crosshair & HUD
  const idx = (hoverIdx >= 0 && hoverIdx < candles.length) ? hoverIdx : (candles.length - 1);
  const cur = candles[idx];
  if (hoverIdx >= 0) {
    const hx = xOf(idx), hy = yOf(cur.c);
    ctx.save(); ctx.setLineDash([3, 3]); ctx.strokeStyle = '$muted';
    ctx.beginPath(); ctx.moveTo(hx, padT); ctx.lineTo(hx, H - padB); ctx.stroke();
    ctx.beginPath(); ctx.moveTo(padL, hy); ctx.lineTo(W - padR, hy); ctx.stroke();
    ctx.restore();
  }
  const spikeTag = cur.is_spike ? ' ⚡SPIKE' : '';
  document.getElementById('hud-left').innerHTML =
    '<b>' + cur.t + '</b> · O ' + fmt(cur.o) + ' H ' + fmt(cur.h) + ' L ' + fmt(cur.l) + ' <b>C ' + fmt(cur.c) + '</b>';
  document.getElementById('hud-right').innerHTML =
    'Vol <b>' + (cur.vol_ratio ? cur.vol_ratio.toFixed(1) + 'x' : '-') + spikeTag + '</b>';
}

window.renderVcpChart = function(data) { RETRY_COUNT = 0; HOVER_IDX = -1; draw(data, -1); };
const wrapEl = document.getElementById('wrap');
if (typeof ResizeObserver !== 'undefined' && wrapEl) {
  new ResizeObserver(() => { if (LAST_DATA) draw(LAST_DATA, HOVER_IDX); }).observe(wrapEl);
}

const canvasEl = document.getElementById('c');
function handlePointer(clientX) {
  if (!ACTIVE_CANDLES || !ACTIVE_CANDLES.length) return;
  const rect = canvasEl.getBoundingClientRect();
  const rel = (clientX - rect.left - 8) / Math.max(1, rect.width - 62);
  const idx = Math.max(0, Math.min(ACTIVE_CANDLES.length - 1, Math.floor(rel * ACTIVE_CANDLES.length)));
  HOVER_IDX = idx;
  draw(LAST_DATA, idx);
}
canvasEl.addEventListener('pointerdown', e => handlePointer(e.clientX));
canvasEl.addEventListener('pointermove', e => { if (e.buttons || e.pointerType === 'mouse') handlePointer(e.clientX); });
window.addEventListener('resize', () => { if (LAST_DATA) draw(LAST_DATA, HOVER_IDX); });
</script>
</body>
</html>
""".trimIndent()
}
