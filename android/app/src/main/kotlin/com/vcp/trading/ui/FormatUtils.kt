package com.vcp.trading.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun fmtIn(value: Double, decimals: Int = 2): String {
    val safe = if (value.isNaN() || value.isInfinite()) 0.0 else value
    val neg = safe < 0.0
    val formatted = String.format(Locale.US, "%.${decimals}f", abs(safe))
    val parts = formatted.split(".")
    val intPart = parts[0]
    val grouped = if (intPart.length <= 3) {
        intPart
    } else {
        val last3 = intPart.takeLast(3)
        val rest = intPart.dropLast(3).reversed().chunked(2).joinToString(",").reversed()
        "$rest,$last3"
    }
    val prefix = if (neg && grouped != "0" || (neg && parts.getOrNull(1)?.any { it != '0' } == true)) "-" else ""
    return if (parts.size == 2) "$prefix$grouped.${parts[1]}" else "$prefix$grouped"
}

fun fmtCurrencyOrMasked(
    value: Double,
    decimals: Int = 2,
    prefix: String = "",
    privacyMode: Boolean = false
): String = if (privacyMode) "₹•••••" else "$prefix₹${fmtIn(value, decimals)}"

fun splitAiBullets(text: String): List<String> {
    val normalized = text.replace("\\n", "\n").trim()
    if (normalized.isBlank()) return emptyList()
    val lines = normalized.lines().map { it.trim() }.filter { it.isNotBlank() }
    val raw = if (lines.size == 1) {
        lines[0].split(Regex("(?<!\\bRs\\.)(?<=[.!?;])\\s+(?=[A-Z₹])"))
    } else lines
    return raw.map { it.replace(Regex("^\\s*(?:[-•*]|\\d+[.)])\\s+"), "").trim() }.filter { it.isNotBlank() }
}

private val AI_RED_REGEX = Regex(
    "(?i)\\b(?:EXIT(?:\\s+NOW)?|SELL(?:\\s+NOW)?|STOP\\s+HIT|BREACH(?:ED|ES)?|AVOID|KEY\\s+RISK|FAILURE\\s+RISK|CUT\\s+LOSS|SL\\s+HIT)\\b|-\\d+(?:\\.\\d+)?%"
)
private val AI_AMBER_REGEX = Regex(
    "(?i)\\b(?:RAISE\\s+(?:SL|STOP)|MOVE\\s+(?:SL|STOP)|TRAIL(?:ING)?(?:\\s+STOP|\\s+GTT)?|BOOK\\s+PARTIAL|PARTIAL\\s+TRIM|TRIM\\s+\\d+%|CAUTION|WATCH)\\b"
)
private val AI_GREEN_REGEX = Regex(
    "(?i)\\b(?:HOLD|ADD\\s+MORE|PYRAMID|BOOK\\s+PROFIT|BREAKOUT|ACCUMULATION|TARGET(?:\\s+HIT)?|BUY)\\b|\\+\\d+(?:\\.\\d+)?%"
)
private val AI_PRIMARY_REGEX = Regex(
    "₹\\s?[\\d,]+(?:\\.\\d+)?[kKlLcC]?|\\b\\d+-(?:EMA|SMA)\\b"
)
private val AI_LEAD_LABEL_REGEX = Regex("^([A-Z0-9&.-]{2,15}|[A-Za-z /&-]{3,24})(?=:)")

fun highlightAiText(
    text: String,
    isDark: Boolean,
    primaryColor: Color = if (isDark) Color(0xFF5EA1FF) else Color(0xFF1565C0)
): AnnotatedString {
    val boldRanges = mutableListOf<Pair<Int, Int>>()
    val clean = StringBuilder()
    var i = 0
    while (i < text.length) {
        if (i + 1 < text.length && text[i] == '*' && text[i + 1] == '*') {
            val end = text.indexOf("**", i + 2)
            if (end > i + 2) {
                val startIdx = clean.length
                clean.append(text.substring(i + 2, end))
                boldRanges.add(startIdx to clean.length)
                i = end + 2
                continue
            }
        }
        clean.append(text[i])
        i++
    }
    val str = clean.toString()
    val redColor = if (isDark) Color(0xFFEB5757) else Color(0xFFC62828)
    val amberColor = if (isDark) Color(0xFFFAB219) else Color(0xFFE65100)
    val greenColor = if (isDark) Color(0xFF00C087) else Color(0xFF2E7D32)

    return buildAnnotatedString {
        append(str)
        for ((s, e) in boldRanges) {
            if (s < e) addStyle(SpanStyle(fontWeight = FontWeight.Bold), s, e)
        }
        for (lineMatch in Regex("[^\\n]+").findAll(str)) {
            val lineOff = lineMatch.range.first
            AI_LEAD_LABEL_REGEX.find(lineMatch.value)?.let { lm ->
                addStyle(
                    SpanStyle(fontWeight = FontWeight.Bold, color = primaryColor),
                    lineOff + lm.range.first,
                    lineOff + lm.range.last + 1
                )
            }
        }
        fun applyColorRegex(rx: Regex, color: Color) {
            for (m in rx.findAll(str)) {
                addStyle(
                    SpanStyle(fontWeight = FontWeight.Bold, color = color),
                    m.range.first,
                    m.range.last + 1
                )
            }
        }
        applyColorRegex(AI_PRIMARY_REGEX, primaryColor)
        applyColorRegex(AI_GREEN_REGEX, greenColor)
        applyColorRegex(AI_AMBER_REGEX, amberColor)
        applyColorRegex(AI_RED_REGEX, redColor)
    }
}

fun normalizeTradingViewSymbol(symbol: String): String =
    symbol.trim().uppercase().replace("&", "_").replace("-", "_")

fun tradingViewChartUrl(symbol: String): String {
    val tvSym = normalizeTradingViewSymbol(symbol)
    return "https://in.tradingview.com/chart/?symbol=NSE%3A${Uri.encode(tvSym)}"
}

fun openTradingViewExternal(context: Context, symbol: String) {
    val tvSym = normalizeTradingViewSymbol(symbol)
    if (tvSym.isBlank()) return
    val intent = Intent(
        Intent.ACTION_VIEW,
        Uri.parse(tradingViewChartUrl(tvSym))
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
    context.startActivity(intent)
}

@SuppressLint("SetJavaScriptEnabled")
fun configureTradingViewWebView(web: WebView) {
    web.settings.javaScriptEnabled = true
    web.settings.domStorageEnabled = true
    web.settings.loadWithOverviewMode = true
    web.settings.useWideViewPort = true
    web.settings.setSupportZoom(true)
    web.settings.builtInZoomControls = true
    web.settings.displayZoomControls = false
    web.settings.javaScriptCanOpenWindowsAutomatically = false
    web.settings.setSupportMultipleWindows(false)
    web.settings.userAgentString =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    runCatching {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
    }
}

tailrec fun Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

@androidx.compose.runtime.Composable
fun ChartOrientationEffect(forceLandscape: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.DisposableEffect(forceLandscape) {
        val activity = context.findActivity()
        activity?.requestedOrientation = if (forceLandscape) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        onDispose {
            activity?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}

fun isKiteChartEnabled(context: Context): Boolean =
    context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE)
        .getBoolean("adv_show_kite_chart", false)

fun openKiteChart(context: Context, scope: CoroutineScope, symbol: String) {
    val cleanSym = symbol.trim().uppercase()
    if (cleanSym.isNotBlank()) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        cm?.setPrimaryClip(android.content.ClipData.newPlainText("VCP Symbol", cleanSym))
        android.widget.Toast.makeText(context, "Copied $cleanSym — paste in Kite", android.widget.Toast.LENGTH_SHORT).show()
    }
    val launchedKiteApp = runCatching {
        context.packageManager.getPackageInfo("com.zerodha.kite3", 0)
        val kiteIntent = Intent(Intent.ACTION_VIEW, Uri.parse("kite://home")).apply {
            setPackage("com.zerodha.kite3")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(kiteIntent)
        true
    }.getOrDefault(false)

    if (launchedKiteApp || cleanSym.isBlank()) return

    scope.launch(Dispatchers.IO) {
        val tok = runCatching {
            val tokensObj = com.chaquo.python.Python.getInstance()
                .getModule("dashboard_server")
                .callAttr("get_kite_nse_tokens")
            tokensObj.callAttr("get", cleanSym)?.toString()?.takeIf { it != "None" && it.isNotBlank() }
        }.getOrNull()
        val encSym = Uri.encode(cleanSym)
        val webUrl = if (!tok.isNullOrBlank()) {
            "https://kite.zerodha.com/chart/ext/tvc/NSE/$encSym/${Uri.encode(tok)}"
        } else {
            "https://kite.zerodha.com/markets/nse/$encSym"
        }
        withContext(Dispatchers.Main) {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}
