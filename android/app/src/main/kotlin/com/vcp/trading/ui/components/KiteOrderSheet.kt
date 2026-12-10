package com.vcp.trading.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.vcp.trading.ui.theme.LocalIsDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.service.BiometricAuthHelper
import com.vcp.trading.service.KiteConnectService
import com.vcp.trading.sync.DriveSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder

data class KiteOrderPrefill(
    val symbol: String,
    val transactionType: String = "BUY",
    val qty: Int = 1,
    val price: Double = 0.0,
    val stopPrice: Double = 0.0,
    val orderType: String = "LIMIT",
    val gttOnly: Boolean = false,
    val stopLimit: Double = 0.0,
    val tradeId: Int = 0
)

@Composable
fun KiteOrderConfirmDialog(
    prefill: KiteOrderPrefill,
    onCompleted: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val dataDir = remember { VcpApp.getDataDir(context) }
    val scope = rememberCoroutineScope()
    val isDark = LocalIsDarkTheme.current

    var txType by remember { mutableStateOf(prefill.transactionType) }
    var orderType by remember { mutableStateOf(prefill.orderType) }
    var qtyText by remember { mutableStateOf(prefill.qty.coerceAtLeast(1).toString()) }
    var priceText by remember { mutableStateOf(if (prefill.price > 0) String.format("%.2f", prefill.price) else "") }
    var stopText by remember { mutableStateOf(if (prefill.stopPrice > 0) String.format(java.util.Locale.US, "%.2f", prefill.stopPrice) else "") }
    var stopLimitText by remember {
        val lim = if (prefill.stopLimit > 0) prefill.stopLimit else if (prefill.stopPrice > 0) kotlin.math.round((prefill.stopPrice * 0.995) * 10.0) / 10.0 else 0.0
        mutableStateOf(if (lim > 0) String.format(java.util.Locale.US, "%.2f", lim) else "")
    }
    var limitEditedManually by remember { mutableStateOf(false) }
    var includeGtt by remember { mutableStateOf(prefill.stopPrice > 0 || prefill.gttOnly) }

    var isSubmitting by remember { mutableStateOf(false) }
    var statusError by remember { mutableStateOf<String?>(null) }
    val mathA = remember { (2..9).random() }
    val mathB = remember { (2..9).random() }
    var mathInput by remember { mutableStateOf("") }
    var showPublisherWebView by remember { mutableStateOf(false) }

    val sessionOk = KiteConnectService.isSessionValidToday(context)
    val apiKey = KiteConnectService.getApiKey(context)

    Dialog(
        onDismissRequest = { if (!isSubmitting) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 660.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (prefill.gttOnly) "🛡 Confirm Kite GTT Stop: ${prefill.symbol}"
                        else "🚀 Confirm Kite Order: ${prefill.symbol}",
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    )
                    IconButton(onClick = { if (!isSubmitting) onDismiss() }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Close")
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (!sessionOk) {
                        Surface(
                            color = Color(0xFFFAB219).copy(alpha = 0.16f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Kite not logged in today.",
                                    fontSize = 12.sp,
                                    color = if (isDark) Color(0xFFFAB219) else Color(0xFF8D5B00),
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = {
                                    KiteConnectService.startOAuthLogin(context).onFailure { err ->
                                        Toast.makeText(context, err.message ?: "Set API Key in Settings", Toast.LENGTH_LONG).show()
                                    }
                                }) {
                                    Text("Login Kite", fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    if (!prefill.gttOnly) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("BUY", "SELL").forEach { side ->
                                FilterChip(
                                    selected = txType == side,
                                    onClick = { txType = side },
                                    label = { Text(side, fontWeight = FontWeight.Bold) }
                                )
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                            listOf("LIMIT", "MARKET", "SL-M").forEach { ot ->
                                FilterChip(
                                    selected = orderType == ot,
                                    onClick = { orderType = ot },
                                    label = { Text(ot, fontSize = 11.5.sp) }
                                )
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = qtyText,
                            onValueChange = { qtyText = it },
                            label = { Text("Qty") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        if (!prefill.gttOnly) {
                            OutlinedTextField(
                                value = priceText,
                                onValueChange = { priceText = it },
                                label = { Text(if (orderType == "SL-M") "Trigger (₹)" else "Price (₹)") },
                                singleLine = true,
                                modifier = Modifier.weight(1.4f)
                            )
                        }
                    }

                    if (!prefill.gttOnly && txType == "BUY") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = includeGtt, onCheckedChange = { includeGtt = it })
                            Text("Also place GTT Stop-Loss order after BUY", fontSize = 12.5.sp)
                        }
                    }

                    if (includeGtt || prefill.gttOnly) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = stopText,
                                onValueChange = { txt ->
                                    stopText = txt
                                    if (!limitEditedManually) {
                                        val v = txt.toDoubleOrNull()
                                        if (v != null && v > 0) {
                                            val snapped = kotlin.math.round((v * 0.995) * 10.0) / 10.0
                                            stopLimitText = String.format(java.util.Locale.US, "%.2f", snapped)
                                        }
                                    }
                                },
                                label = { Text("GTT Trigger (₹)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = stopLimitText,
                                onValueChange = {
                                    stopLimitText = it
                                    limitEditedManually = true
                                },
                                label = { Text("GTT Limit Price (₹)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Text(
                            "Portfolio card uses GTT Limit Price as Stop-Loss. Default Limit is -0.5% below Trigger (0.10 tick).",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    OutlinedTextField(
                        value = mathInput,
                        onValueChange = { mathInput = it; statusError = null },
                        label = { Text("Safety Check: What is $mathA + $mathB ?") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (statusError != null) {
                        Surface(
                            color = Color(0xFFEB5757).copy(alpha = 0.14f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                statusError!!,
                                fontSize = 12.sp,
                                color = Color(0xFFEB5757),
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        enabled = !isSubmitting,
                        onClick = {
                            if (mathInput.trim().toIntOrNull() != mathA + mathB) {
                                statusError = "Solve $mathA + $mathB = ? to confirm real Kite action."
                                return@Button
                            }
                            val qty = qtyText.toIntOrNull()?.coerceAtLeast(1) ?: 1
                            val price = priceText.toDoubleOrNull() ?: prefill.price
                            val stop = stopText.toDoubleOrNull() ?: prefill.stopPrice
                            val stopLimit = stopLimitText.toDoubleOrNull() ?: 0.0
                            val effectiveLimit = if (stopLimit > 0.0) kotlin.math.round(stopLimit * 10.0) / 10.0
                            else kotlin.math.round((stop * 0.995) * 10.0) / 10.0
                            val authTitle = if (prefill.gttOnly) "Confirm Kite GTT: ${prefill.symbol}" else "Confirm Kite $txType: ${prefill.symbol}"
                            val authSub = if (prefill.gttOnly) "Qty $qty • Trigger ₹$stop • Limit ₹$effectiveLimit" else "Qty $qty @ ₹$price"
                            BiometricAuthHelper.authenticateForOrder(
                                context = context,
                                title = authTitle,
                                subtitle = authSub,
                                onError = { msg -> statusError = msg },
                                onAuthorized = {
                                    isSubmitting = true
                                    statusError = null
                                    scope.launch {
                                if (prefill.gttOnly) {
                                    if (stop <= 0) {
                                        isSubmitting = false
                                        statusError = "Enter a valid Stop Trigger price."
                                        return@launch
                                    }
                                    val gttRes = KiteConnectService.upsertGttStop(context, prefill.symbol, qty, stop, price, effectiveLimit)
                                    gttRes.onSuccess { gttId ->
                                        if (prefill.tradeId > 0) {
                                            withContext(Dispatchers.IO) {
                                                Python.getInstance().getModule("app_entry")
                                                    .callAttr("record_gtt", dataDir.absolutePath, prefill.tradeId, gttId, stop, effectiveLimit, qty)
                                                DriveSyncManager.pushIfEnabledAsync(context, "kite_gtt_update")
                                            }
                                        }
                                        isSubmitting = false
                                        Toast.makeText(context, "Kite GTT #$gttId active (Trig ₹$stop, Limit ₹$effectiveLimit)!", Toast.LENGTH_LONG).show()
                                        onCompleted()
                                    }.onFailure { err ->
                                        isSubmitting = false
                                        statusError = err.message ?: "Kite GTT failed"
                                    }
                                } else {
                                    val ordRes = KiteConnectService.placeRegularOrder(
                                        context = context,
                                        symbol = prefill.symbol,
                                        transactionType = txType,
                                        qty = qty,
                                        orderType = orderType,
                                        price = if (orderType == "LIMIT") price else 0.0,
                                        triggerPrice = if (orderType == "SL-M") price else 0.0
                                    )
                                    ordRes.onSuccess { orderId ->
                                        var extraMsg = "Kite Order #$orderId placed!"
                                        if (includeGtt && txType == "BUY" && stop > 0) {
                                            val gttRes = KiteConnectService.upsertGttStop(context, prefill.symbol, qty, stop, price, effectiveLimit, createOnly = true)
                                            gttRes.onSuccess { gid -> extraMsg += " + GTT SL #$gid @ ₹$effectiveLimit" }
                                                .onFailure { gErr -> extraMsg += " (GTT note: ${gErr.message})" }
                                        }
                                        if (txType == "BUY") {
                                            withContext(Dispatchers.IO) {
                                                val today = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).toLocalDate().toString()
                                                Python.getInstance().getModule("app_entry")
                                                    .callAttr("add_real_trade", dataDir.absolutePath, prefill.symbol, today, price, qty, effectiveLimit, "{\"source\":\"KITE_ORDER\",\"order_id\":\"$orderId\"}", null)
                                                DriveSyncManager.pushIfEnabledAsync(context, "kite_order")
                                            }
                                        }
                                        isSubmitting = false
                                        Toast.makeText(context, extraMsg, Toast.LENGTH_LONG).show()
                                        onCompleted()
                                    }.onFailure { err ->
                                        isSubmitting = false
                                        statusError = (err.message ?: "Order failed") + "\nTip: If Zerodha reports IP error, use Open Kite Basket below."
                                    }
                                }
                            }
                                }
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (isSubmitting) "Sending to Kite…"
                            else if (prefill.gttOnly) "Confirm & Update GTT on Kite"
                            else "Confirm & Send $txType to Kite API"
                        )
                    }

                    if (!prefill.gttOnly) {
                        OutlinedButton(
                            onClick = {
                                if (apiKey.isBlank()) {
                                    statusError = "Enter your Kite API Key in Settings first to use Kite Basket."
                                    return@OutlinedButton
                                }
                                val stop = stopText.toDoubleOrNull() ?: prefill.stopPrice
                                if (stop > 0) {
                                    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cb.setPrimaryClip(ClipData.newPlainText("SL", String.format("%.2f", stop)))
                                    Toast.makeText(context, "Stop ₹$stop copied for your GTT!", Toast.LENGTH_SHORT).show()
                                }
                                showPublisherWebView = true
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Open Kite Basket (Browser Fallback)")
                        }
                    }
                }
            }
        }
    }

    if (showPublisherWebView) {
        val qty = qtyText.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val price = priceText.toDoubleOrNull() ?: prefill.price
        val basketJson = KiteConnectService.buildKiteBasketJson(
            symbol = prefill.symbol,
            transactionType = txType,
            qty = qty,
            orderType = orderType,
            price = price,
            triggerPrice = if (orderType == "SL-M") price else 0.0
        )
        Dialog(
            onDismissRequest = { showPublisherWebView = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Kite Basket: ${prefill.symbol} (SL ₹$stopText copied)", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        IconButton(onClick = { showPublisherWebView = false }) {
                            Icon(Icons.Filled.Close, contentDescription = "Close")
                        }
                    }
                    AndroidView(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                webViewClient = WebViewClient()
                                val postBody = ("api_key=" + URLEncoder.encode(apiKey, "UTF-8") +
                                    "&data=" + URLEncoder.encode(basketJson, "UTF-8")).toByteArray(Charsets.UTF_8)
                                postUrl("https://kite.zerodha.com/connect/basket", postBody)
                            }
                        }
                    )
                }
            }
        }
    }
}
