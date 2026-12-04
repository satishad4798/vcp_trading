package com.vcp.trading.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.OpenInNew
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
    val isDark = isSystemInDarkTheme()
    var selectedChartMode by remember { mutableIntStateOf(0) } // 0: TradingView Live, 1: VCP Minervini Dossier

    val hasDossier = remember(chartPath) {
        chartPath.isNotBlank() && File(chartPath).exists()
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
                                "LTP: ₹${String.format("%,.2f", ltp)} · Pivot: ₹${String.format("%,.2f", pivot)} · Stop: ₹${String.format("%,.1f", stop)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Open in external TradingView app button
                        OutlinedButton(
                            onClick = {
                                val url = "https://in.tradingview.com/chart/?symbol=NSE:$symbol"
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("TradingView", fontSize = 12.sp)
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(Icons.Filled.OpenInNew, contentDescription = "Open TradingView", modifier = Modifier.size(14.dp))
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Filled.Close, contentDescription = "Close", tint = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                // Mode Selector Bar (TradingView Live vs Minervini VCP Dossier)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = selectedChartMode == 0,
                        onClick = { selectedChartMode = 0 },
                        label = { Text("📊 Interactive Live Chart", fontSize = 12.sp) }
                    )
                    if (hasDossier) {
                        FilterChip(
                            selected = selectedChartMode == 1,
                            onClick = { selectedChartMode = 1 },
                            label = { Text("📐 VCP Minervini Setup", fontSize = 12.sp) }
                        )
                    }
                }

                // Chart Canvas Area
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(if (isDark) Color(0xFF131722) else Color(0xFFF8F9FA))
                ) {
                    if (selectedChartMode == 0) {
                        // Embedded TradingView Interactive Chart
                        AndroidView(
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    webViewClient = WebViewClient()
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    settings.loadWithOverviewMode = true
                                    settings.useWideViewPort = true
                                    settings.cacheMode = WebSettings.LOAD_DEFAULT

                                    val themeStr = if (isDark) "dark" else "light"
                                    val bgStr = if (isDark) "#131722" else "#ffffff"

                                    val html = """
                                        <!DOCTYPE html>
                                        <html>
                                        <head>
                                            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
                                            <style>
                                                body, html { margin: 0; padding: 0; width: 100%; height: 100%; background-color: $bgStr; overflow: hidden; }
                                                #tv_chart_container { width: 100%; height: 100%; }
                                            </style>
                                        </head>
                                        <body>
                                            <div id="tv_chart_container"></div>
                                            <script type="text/javascript" src="https://s3.tradingview.com/tv.js"></script>
                                            <script type="text/javascript">
                                                new TradingView.widget({
                                                    "autosize": true,
                                                    "symbol": "NSE:$symbol",
                                                    "interval": "D",
                                                    "timezone": "Asia/Kolkata",
                                                    "theme": "$themeStr",
                                                    "style": "1",
                                                    "locale": "in",
                                                    "toolbar_bg": "$bgStr",
                                                    "enable_publishing": false,
                                                    "hide_top_toolbar": false,
                                                    "hide_legend": false,
                                                    "save_image": false,
                                                    "container_id": "tv_chart_container",
                                                    "studies": [
                                                        "MASimple@tv-basicstudies",
                                                        "MAExp@tv-basicstudies"
                                                    ]
                                                });
                                            </script>
                                        </body>
                                        </html>
                                    """.trimIndent()
                                    loadDataWithBaseURL("https://in.tradingview.com", html, "text/html", "UTF-8", null)
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        // Minervini Dossier Chart Image
                        val chartFile = remember(chartPath) { File(chartPath) }
                        val bitmap = remember(chartFile) {
                            if (chartFile.exists()) BitmapFactory.decodeFile(chartFile.absolutePath) else null
                        }
                        if (bitmap != null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = "VCP Minervini Chart for $symbol",
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp)),
                                    contentScale = ContentScale.Fit
                                )
                            }
                        } else {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("No offline dossier image available for $symbol.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}
