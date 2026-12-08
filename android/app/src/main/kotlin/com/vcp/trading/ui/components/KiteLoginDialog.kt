package com.vcp.trading.ui.components

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.vcp.trading.service.KiteConnectService
import kotlinx.coroutines.launch
import java.net.URLEncoder

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun KiteLoginDialog(
    onSuccess: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val apiKey = remember { KiteConnectService.getApiKey(context) }

    var isExchanging by remember { mutableStateOf(false) }
    var captured by remember { mutableStateOf(false) }

    if (apiKey.isBlank()) {
        LaunchedEffect(Unit) {
            Toast.makeText(context, "Enter your Kite API Key in Settings first.", Toast.LENGTH_LONG).show()
            onDismiss()
        }
        return
    }

    val loginUrl = remember(apiKey) {
        "https://kite.zerodha.com/connect/login?v=3&api_key=" + URLEncoder.encode(apiKey, "UTF-8")
    }

    fun tryCaptureUrl(url: String?): Boolean {
        if (captured || url.isNullOrBlank()) return false
        if (!url.contains("request_token=")) return false
        val uri = try { Uri.parse(url) } catch (_: Exception) { return false }
        val reqToken = uri.getQueryParameter("request_token").orEmpty()
        if (reqToken.isBlank()) return false
        captured = true
        isExchanging = true
        scope.launch {
            val res = KiteConnectService.exchangeSessionToken(context, reqToken)
            isExchanging = false
            res.onSuccess { userName ->
                Toast.makeText(
                    context,
                    "Kite Connected (${userName.ifBlank { "Active today" }})!",
                    Toast.LENGTH_LONG
                ).show()
                onSuccess(userName)
            }.onFailure { err ->
                Toast.makeText(context, "Kite login failed: ${err.message}", Toast.LENGTH_LONG).show()
                onDismiss()
            }
        }
        return true
    }

    Dialog(
        onDismissRequest = { if (!isExchanging) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Login to Zerodha Kite", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    IconButton(onClick = { if (!isExchanging) onDismiss() }) {
                        Icon(Icons.Filled.Close, contentDescription = "Close")
                    }
                }
                HorizontalDivider()

                if (isExchanging) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator()
                            Text("Connecting to Kite…", fontSize = 14.sp)
                        }
                    }
                } else {
                    AndroidView(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                val cm = CookieManager.getInstance()
                                cm.setAcceptCookie(true)
                                cm.setAcceptThirdPartyCookies(this, true)
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                        return tryCaptureUrl(request?.url?.toString())
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                        if (tryCaptureUrl(url)) {
                                            view?.stopLoading()
                                        }
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?
                                    ) {
                                        tryCaptureUrl(request?.url?.toString())
                                    }
                                }
                                loadUrl(loginUrl)
                            }
                        }
                    )
                }
            }
        }
    }
}
