package com.vcp.trading.ui.components

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.sync.DriveSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreatePriceAlertDialog(
    initialSymbol: String,
    initialLtp: Double = 0.0,
    existingAlert: JSONObject? = null,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val editId = existingAlert?.optInt("id", 0) ?: 0
    var symbol by remember { mutableStateOf(existingAlert?.optString("symbol")?.ifBlank { initialSymbol } ?: initialSymbol) }
    var condition by remember { mutableStateOf(existingAlert?.optString("condition")?.ifBlank { "ABOVE" } ?: "ABOVE") }
    val ltpVal = if (initialLtp > 0) initialLtp else (existingAlert?.optDouble("baseline_price", 0.0) ?: 0.0)
    var targetText by remember {
        mutableStateOf(
            if (existingAlert != null && existingAlert.optDouble("target_value", 0.0) > 0) {
                existingAlert.optDouble("target_value").toString()
            } else if (ltpVal > 0) {
                String.format("%.2f", ltpVal * 1.02)
            } else ""
        )
    }
    var alertName by remember {
        mutableStateOf(existingAlert?.optString("name", "") ?: if (initialSymbol.isNotBlank()) "$initialSymbol Alert" else "")
    }
    var repeatMode by remember {
        mutableStateOf(existingAlert?.optString("repeat_mode")?.ifBlank { "ONE_TIME" } ?: "ONE_TIME")
    }
    var saving by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val condOptions = listOf(
        "ABOVE" to "Above ≥",
        "BELOW" to "Below ≤",
        "PCT_UP" to "% Up ≥",
        "PCT_DOWN" to "% Down ≤"
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(if (editId > 0) "Edit Price Alert" else "🔔 Set Price Alert", fontWeight = FontWeight.Bold)
                if (ltpVal > 0) {
                    Text(
                        "Current LTP: ₹${String.format("%.2f", ltpVal)}",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = symbol,
                    onValueChange = { symbol = it.uppercase().trim() },
                    label = { Text("Stock Symbol (NSE)") },
                    enabled = initialSymbol.isBlank() && editId == 0,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = alertName,
                    onValueChange = { alertName = it },
                    label = { Text("Alert Name / Note") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Condition", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    condOptions.forEach { (key, label) ->
                        val selected = condition == key
                        FilterChip(
                            selected = selected,
                            onClick = {
                                condition = key
                                if (key == "PCT_UP" || key == "PCT_DOWN") {
                                    if ((targetText.toDoubleOrNull() ?: 0.0) > 50.0) targetText = "3.0"
                                } else if (ltpVal > 0 && (targetText.toDoubleOrNull() ?: 0.0) < 20.0 && ltpVal > 30.0) {
                                    targetText = String.format("%.2f", if (key == "BELOW") ltpVal * 0.97 else ltpVal * 1.02)
                                }
                            },
                            label = { Text(label, fontSize = 10.sp, maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                OutlinedTextField(
                    value = targetText,
                    onValueChange = { targetText = it },
                    label = {
                        Text(if (condition.startsWith("PCT_")) "Target % Move (e.g. 3.0)" else "Target Price (₹)")
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (ltpVal > 0 && !condition.startsWith("PCT_")) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(-5, -3, 2, 5).forEach { pct ->
                            OutlinedButton(
                                onClick = {
                                    condition = if (pct < 0) "BELOW" else "ABOVE"
                                    targetText = String.format("%.2f", ltpVal * (1.0 + pct / 100.0))
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text("${if (pct > 0) "+" else ""}$pct%", fontSize = 10.5.sp)
                            }
                        }
                    }
                }
                Text("Trigger Mode", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = repeatMode == "ONE_TIME",
                        onClick = { repeatMode = "ONE_TIME" },
                        label = { Text("One-time", fontSize = 11.sp) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = repeatMode == "REPEAT_UNTIL_OFF",
                        onClick = { repeatMode = "REPEAT_UNTIL_OFF" },
                        label = { Text("Repeat (Fresh Cross)", fontSize = 10.5.sp, maxLines = 1) },
                        modifier = Modifier.weight(1.4f)
                    )
                }
                if (errorMsg != null) {
                    Text(errorMsg!!, color = Color(0xFFFF5252), fontSize = 11.sp)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !saving,
                onClick = {
                    val tv = targetText.toDoubleOrNull()
                    if (symbol.isBlank()) {
                        errorMsg = "Enter a valid stock symbol"
                        return@Button
                    }
                    if (tv == null || tv <= 0.0) {
                        errorMsg = "Enter a valid positive target"
                        return@Button
                    }
                    saving = true
                    errorMsg = null
                    scope.launch(Dispatchers.IO) {
                        val payload = JSONObject().apply {
                            if (editId > 0) put("id", editId)
                            put("symbol", symbol)
                            put("name", alertName.ifBlank { "$symbol $condition $tv" })
                            put("condition", condition)
                            put("target_value", tv)
                            put("baseline_price", ltpVal)
                            put("repeat_mode", repeatMode)
                            put("enabled", true)
                        }
                        val outStr = Python.getInstance().getModule("app_entry")
                            .callAttr("save_price_alert", VcpApp.getDataDir(context).absolutePath, payload.toString())
                            .toString()
                        val out = JSONObject(outStr)
                        withContext(Dispatchers.Main) {
                            saving = false
                            if (out.optBoolean("ok", false)) {
                                DriveSyncManager.pushIfEnabledAsync(context, "price_alert")
                                Toast.makeText(context, "Alert saved for $symbol", Toast.LENGTH_SHORT).show()
                                onSaved()
                            } else {
                                errorMsg = out.optString("error", "Failed to save alert")
                            }
                        }
                    }
                }
            ) {
                Text(if (saving) "Saving..." else "Save Alert")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
        shape = RoundedCornerShape(14.dp)
    )
}
