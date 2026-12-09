package com.vcp.trading.ui.screens

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.vcp.trading.VcpApp
import com.vcp.trading.bridge.VcpBridge
import java.io.File

import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DashboardScreen(
    bridge: VcpBridge,
    darkTheme: Boolean,
    onNavigateToPlan: () -> Unit
) {
    val context = LocalContext.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var fileExists by remember { mutableStateOf(false) }

    val dataDir = remember { VcpApp.getDataDir(context) }
    val dashboardFile = remember { File(dataDir, "reports/dashboard.html") }

    val bgColor = if (darkTheme) android.graphics.Color.parseColor("#0d0d0d") else android.graphics.Color.parseColor("#f9f9f7")
    val themeAttr = if (darkTheme) "dark" else "light"

    fun refreshDashboard() {
        fileExists = dashboardFile.exists()
        if (fileExists) {
            webViewRef?.loadUrl("file://${dashboardFile.absolutePath}")
        }
    }

    LaunchedEffect(darkTheme) {
        webViewRef?.evaluateJavascript("document.documentElement.setAttribute('data-theme', '$themeAttr');", null)
    }

    LaunchedEffect(Unit) {
        refreshDashboard()
    }

    Scaffold(
        floatingActionButton = {
            FloatingActionButton(
                onClick = { bridge.runToday() },
                containerColor = MaterialTheme.colorScheme.primary
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = "Run Now")
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (!fileExists) {
                // Empty state when app first opened before any run
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = "VCP Trading Engine",
                        style = MaterialTheme.typography.headlineMedium
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Scheduled daily for 12:00 IST.\nTap below to run the first analysis now.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Button(onClick = { bridge.runToday() }) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Run Today's Analysis")
                    }
                }
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            setBackgroundColor(bgColor)
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                allowFileAccess = true
                                allowContentAccess = true
                                cacheMode = WebSettings.LOAD_NO_CACHE
                                allowFileAccessFromFileURLs = false
                                allowUniversalAccessFromFileURLs = false
                                builtInZoomControls = true
                                displayZoomControls = false
                                useWideViewPort = true
                                loadWithOverviewMode = true
                            }
                            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                                WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, darkTheme)
                            }
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    view?.evaluateJavascript("document.documentElement.setAttribute('data-theme', '$themeAttr');", null)
                                }
                            }
                            addJavascriptInterface(bridge, "Android")
                            webViewRef = this
                            loadUrl("file://${dashboardFile.absolutePath}")
                        }
                    },
                    update = { view ->
                        webViewRef = view
                        view.setBackgroundColor(bgColor)
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                            WebSettingsCompat.setAlgorithmicDarkeningAllowed(view.settings, darkTheme)
                        }
                        view.evaluateJavascript("document.documentElement.setAttribute('data-theme', '$themeAttr');", null)
                    }
                )
            }
        }
    }
}
