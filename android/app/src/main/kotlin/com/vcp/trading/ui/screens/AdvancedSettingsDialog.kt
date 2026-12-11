package com.vcp.trading.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.vcp.trading.VcpApp
import com.vcp.trading.scheduler.AlarmScheduler
import org.json.JSONObject
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdvancedSettingsDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE) }
    val dataDir = remember { VcpApp.getDataDir(context) }
    val paperCfgFile = remember { File(dataDir, "config/paper.json") }

    val initialCfg = remember {
        runCatching {
            if (paperCfgFile.exists()) JSONObject(paperCfgFile.readText()) else JSONObject()
        }.getOrDefault(JSONObject())
    }
    val stratParams = remember { initialCfg.optJSONObject("strategy_params") ?: JSONObject() }

    var scan1Text by remember { mutableStateOf(prefs.getString("adv_scan1_time", "12:00") ?: "12:00") }
    var scan2Text by remember { mutableStateOf(prefs.getString("adv_scan2_time", "15:05") ?: "15:05") }
    var realAiText by remember { mutableStateOf(prefs.getString("adv_real_ai_time", "14:00") ?: "14:00") }

    var vcpFilterUrl by remember { mutableStateOf(prefs.getString("adv_vcp_filter_url", "") ?: "") }
    var tvLayoutUrl by remember {
        mutableStateOf(
            prefs.getString("adv_tv_layout_url", null)
                ?: initialCfg.optString("tradingview_layout_url", "https://in.tradingview.com/chart/")
        )
    }

    var riskPctText by remember {
        mutableStateOf(
            prefs.getString("adv_risk_pct", null)
                ?: initialCfg.optDouble("risk_pct", 1.0).toString()
        )
    }
    var maxStopPctText by remember {
        mutableStateOf(
            prefs.getString("adv_max_stop_pct", null)
                ?: (stratParams.optDouble("MAX_STOP_PCT", 0.08) * 100.0).toString()
        )
    }
    var buyZonePctText by remember {
        mutableStateOf(
            prefs.getString("adv_buy_zone_pct", null)
                ?: (stratParams.optDouble("BUY_ZONE_PCT", 0.05) * 100.0).toString()
        )
    }
    var volMultText by remember {
        mutableStateOf(
            prefs.getString("adv_vol_mult", null)
                ?: stratParams.optDouble("BREAKOUT_VOL_MULT", 1.4).toString()
        )
    }

    fun isValidHhMm(v: String): Boolean {
        val m = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(v.trim()) ?: return false
        val h = m.groupValues[1].toIntOrNull() ?: return false
        val min = m.groupValues[2].toIntOrNull() ?: return false
        return h in 0..23 && min in 0..59
    }

    fun openExternal(url: String) {
        val u = url.trim()
        if (u.isBlank()) {
            Toast.makeText(context, "Enter a URL first", Toast.LENGTH_SHORT).show()
            return
        }
        val fixed = if (u.startsWith("http://") || u.startsWith("https://")) u else "https://$u"
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fixed)))
        }.onFailure {
            Toast.makeText(context, "Invalid URL", Toast.LENGTH_SHORT).show()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        BackHandler { onDismiss() }
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = { Text("Advanced Settings", fontWeight = FontWeight.Bold) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // 1. Daily Schedule Times (IST)
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("⏰ Daily Alert & Scan Times (IST, Mon–Fri)", fontWeight = FontWeight.Bold)
                        Text(
                            "24-hour HH:mm format. Changes reschedule your daily alarms immediately.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = scan1Text,
                                onValueChange = { scan1Text = it },
                                label = { Text("Scan 1") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = scan2Text,
                                onValueChange = { scan2Text = it },
                                label = { Text("Scan 2") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = realAiText,
                                onValueChange = { realAiText = it },
                                label = { Text("Real AI") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                // 2. External VCP Filter & TradingView Layout Links
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("🔗 VCP Filter & Chart Links", fontWeight = FontWeight.Bold)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = vcpFilterUrl,
                                onValueChange = { vcpFilterUrl = it },
                                label = { Text("VCP Filter Link (Chartink / Screener URL)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(
                                onClick = { openExternal(vcpFilterUrl) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open Filter", modifier = Modifier.size(16.dp))
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = tvLayoutUrl,
                                onValueChange = { tvLayoutUrl = it },
                                label = { Text("TradingView Layout URL") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(
                                onClick = { openExternal(tvLayoutUrl) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open Layout", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }

                // 3. VCP Filter & Risk Config
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("🎛 VCP & Risk Parameters", fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = riskPctText,
                                onValueChange = { riskPctText = it },
                                label = { Text("Risk % / Trade") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = maxStopPctText,
                                onValueChange = { maxStopPctText = it },
                                label = { Text("Max Stop %") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = buyZonePctText,
                                onValueChange = { buyZonePctText = it },
                                label = { Text("Buy Zone %") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = volMultText,
                                onValueChange = { volMultText = it },
                                label = { Text("Breakout Vol ×") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = {
                            scan1Text = "12:00"
                            scan2Text = "15:05"
                            realAiText = "14:00"
                            riskPctText = "1.0"
                            maxStopPctText = "8.0"
                            buyZonePctText = "5.0"
                            volMultText = "1.4"
                            Toast.makeText(context, "Defaults restored (tap Save to apply)", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Reset Defaults", fontSize = 12.5.sp)
                    }
                    Button(
                        onClick = {
                            if (!isValidHhMm(scan1Text) || !isValidHhMm(scan2Text) || !isValidHhMm(realAiText)) {
                                Toast.makeText(context, "Use valid HH:mm (24h) times", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            val riskVal = (riskPctText.toDoubleOrNull() ?: 1.0).coerceIn(0.2, 5.0)
                            val maxStopVal = (maxStopPctText.toDoubleOrNull() ?: 8.0).coerceIn(2.0, 20.0)
                            val buyZoneVal = (buyZonePctText.toDoubleOrNull() ?: 5.0).coerceIn(1.0, 15.0)
                            val volVal = (volMultText.toDoubleOrNull() ?: 1.4).coerceIn(1.0, 5.0)

                            prefs.edit()
                                .putString("adv_scan1_time", scan1Text.trim())
                                .putString("adv_scan2_time", scan2Text.trim())
                                .putString("adv_real_ai_time", realAiText.trim())
                                .putString("adv_vcp_filter_url", vcpFilterUrl.trim())
                                .putString("adv_tv_layout_url", tvLayoutUrl.trim())
                                .putString("adv_risk_pct", riskVal.toString())
                                .putString("adv_max_stop_pct", maxStopVal.toString())
                                .putString("adv_buy_zone_pct", buyZoneVal.toString())
                                .putString("adv_vol_mult", volVal.toString())
                                .apply()

                            runCatching {
                                val cfg = if (paperCfgFile.exists()) JSONObject(paperCfgFile.readText()) else JSONObject()
                                cfg.put("risk_pct", riskVal)
                                cfg.put("tradingview_layout_url", tvLayoutUrl.trim())
                                val sp = cfg.optJSONObject("strategy_params") ?: JSONObject()
                                sp.put("MAX_STOP_PCT", maxStopVal / 100.0)
                                sp.put("BUY_ZONE_PCT", buyZoneVal / 100.0)
                                sp.put("BREAKOUT_VOL_MULT", volVal)
                                cfg.put("strategy_params", sp)
                                paperCfgFile.parentFile?.mkdirs()
                                paperCfgFile.writeText(cfg.toString(2))
                            }

                            AlarmScheduler.scheduleNextDailyAlarm(context)
                            AlarmScheduler.scheduleNextRealAiAlarm(context)
                            Toast.makeText(context, "Advanced settings saved & alarms updated!", Toast.LENGTH_SHORT).show()
                            onDismiss()
                        },
                        modifier = Modifier.weight(1.2f)
                    ) {
                        Text("Save & Reschedule", fontSize = 12.5.sp)
                    }
                }
            }
        }
    }
}
