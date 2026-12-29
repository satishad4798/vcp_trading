package com.vcp.trading.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.bridge.VcpBridge
import com.vcp.trading.service.SecurePrefs
import com.vcp.trading.sync.DriveSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

private const val DEFAULT_VCP_FILTER_URL = "https://chartink.com/screener/sam47"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdvancedSettingsDialog(
    onDismiss: () -> Unit,
    bridge: VcpBridge? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current
    val prefs = remember { context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE) }
    val securePrefs = remember { SecurePrefs.get(context) }
    val dataDir = remember { VcpApp.getDataDir(context) }
    val dbFile = remember { File(dataDir, "data/paper/paper.db") }
    val paperCfgFile = remember { File(dataDir, "config/paper.json") }

    val initialCfg = remember {
        runCatching {
            if (paperCfgFile.exists()) JSONObject(paperCfgFile.readText()) else JSONObject()
        }.getOrDefault(JSONObject())
    }
    val stratParams = remember { initialCfg.optJSONObject("strategy_params") ?: JSONObject() }

    var vcpFilterUrl by remember {
        val saved = prefs.getString("adv_vcp_filter_url", "")?.trim().orEmpty()
        mutableStateOf(saved.ifBlank { DEFAULT_VCP_FILTER_URL })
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

    var driveUrl by remember { mutableStateOf(prefs.getString(DriveSyncManager.KEY_URL, "") ?: "") }
    var driveSecret by remember { mutableStateOf(securePrefs.getString(DriveSyncManager.KEY_SECRET, "") ?: "") }
    var driveAutoSync by remember { mutableStateOf(prefs.getBoolean(DriveSyncManager.KEY_AUTO_SYNC, true)) }
    var driveLastStatus by remember { mutableStateOf(prefs.getString(DriveSyncManager.KEY_LAST_STATUS, "Not synced yet") ?: "Not synced yet") }
    var isSyncingNow by remember { mutableStateOf(false) }

    var showResetAgentConfirm by remember { mutableStateOf(false) }
    var showKiteChart by remember { mutableStateOf(prefs.getBoolean("adv_show_kite_chart", false)) }
    var errorLogsText by remember { mutableStateOf("") }
    var showErrorLogs by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                dbFile.parentFile?.mkdirs()
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dbFile).use { output ->
                        input.copyTo(output)
                    }
                }
                Toast.makeText(context, "paper.db imported successfully!", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(context, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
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
                // 1. VCP Screener Link
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("🔗 VCP Screener Link", fontWeight = FontWeight.Bold)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = vcpFilterUrl,
                                onValueChange = { vcpFilterUrl = it },
                                label = { Text("Chartink VCP Filter URL") },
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
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("📈 Show Kite Chart Link", fontWeight = FontWeight.Medium, fontSize = 13.5.sp)
                                Text(
                                    "Adds a Kite chart button on stock cards across Plan, Watch, Portfolio & Agent",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = showKiteChart,
                                onCheckedChange = { enabled ->
                                    showKiteChart = enabled
                                    prefs.edit().putBoolean("adv_show_kite_chart", enabled).apply()
                                    if (enabled) {
                                        scope.launch(Dispatchers.IO) {
                                            runCatching {
                                                Python.getInstance().getModule("dashboard_server")
                                                    .callAttr("get_kite_nse_tokens")
                                            }
                                        }
                                    }
                                }
                            )
                        }
                    }
                }

                // 2. VCP & Risk Parameters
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
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = {
                                    vcpFilterUrl = DEFAULT_VCP_FILTER_URL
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
                                    val riskVal = (riskPctText.toDoubleOrNull() ?: 1.0).coerceIn(0.2, 5.0)
                                    val maxStopVal = (maxStopPctText.toDoubleOrNull() ?: 8.0).coerceIn(2.0, 20.0)
                                    val buyZoneVal = (buyZonePctText.toDoubleOrNull() ?: 5.0).coerceIn(1.0, 15.0)
                                    val volVal = (volMultText.toDoubleOrNull() ?: 1.4).coerceIn(1.0, 5.0)
                                    val cleanFilter = vcpFilterUrl.trim().ifBlank { DEFAULT_VCP_FILTER_URL }
                                    vcpFilterUrl = cleanFilter

                                    prefs.edit()
                                        .putString("adv_vcp_filter_url", cleanFilter)
                                        .putString("adv_risk_pct", riskVal.toString())
                                        .putString("adv_max_stop_pct", maxStopVal.toString())
                                        .putString("adv_buy_zone_pct", buyZoneVal.toString())
                                        .putString("adv_vol_mult", volVal.toString())
                                        .apply()

                                    runCatching {
                                        val cfg = if (paperCfgFile.exists()) JSONObject(paperCfgFile.readText()) else JSONObject()
                                        cfg.put("risk_pct", riskVal)
                                        val sp = cfg.optJSONObject("strategy_params") ?: JSONObject()
                                        sp.put("MAX_STOP_PCT", maxStopVal / 100.0)
                                        sp.put("BUY_ZONE_PCT", buyZoneVal / 100.0)
                                        sp.put("BREAKOUT_VOL_MULT", volVal)
                                        cfg.put("strategy_params", sp)
                                        paperCfgFile.parentFile?.mkdirs()
                                        paperCfgFile.writeText(cfg.toString(2))
                                    }

                                    Toast.makeText(context, "Advanced parameters saved!", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1.2f)
                            ) {
                                Text("Save Parameters", fontSize = 12.5.sp)
                            }
                        }
                    }
                }

                // 3. Google Drive Auto-Sync (Mobile -> Mac Webview)
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.CloudUpload, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Google Drive Sync (Mobile -> Mac)", fontWeight = FontWeight.Bold)
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            "Automatically pushes paper.db to VCP_Sync on Google Drive so your Mac Webview mirrors Mobile 1:1. Set SYNC_SECRET in Apps Script to any password you choose.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TextButton(
                                onClick = { openExternal("https://script.google.com/") },
                                contentPadding = PaddingValues(0.dp)
                            ) {
                                Text("🔗 Open Apps Script →", fontSize = 12.sp)
                            }
                            TextButton(
                                onClick = { openExternal("https://github.com/satishad4798/vcp_trading/blob/main/docs/SETUP_AND_ARCHITECTURE.md#2-google-drive-sync-setup-optional-for-mac-mirror") },
                                contentPadding = PaddingValues(0.dp)
                            ) {
                                Text("📖 Setup Guide →", fontSize = 12.sp)
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = driveUrl,
                            onValueChange = { driveUrl = it },
                            label = { Text("Apps Script Web App URL (https://script.google.com/...)") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = driveSecret,
                            onValueChange = { driveSecret = it },
                            label = { Text("Sync Secret") },
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Auto-sync after scans & trades", style = MaterialTheme.typography.bodyMedium)
                            Switch(
                                checked = driveAutoSync,
                                onCheckedChange = {
                                    driveAutoSync = it
                                    prefs.edit().putBoolean(DriveSyncManager.KEY_AUTO_SYNC, it).apply()
                                }
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            "Status: $driveLastStatus",
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    prefs.edit()
                                        .putString(DriveSyncManager.KEY_URL, driveUrl.trim())
                                        .putBoolean(DriveSyncManager.KEY_AUTO_SYNC, driveAutoSync)
                                        .apply()
                                    securePrefs.edit()
                                        .putString(DriveSyncManager.KEY_SECRET, driveSecret.trim())
                                        .apply()
                                    Toast.makeText(context, "Drive sync settings saved!", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Save")
                            }
                            Button(
                                enabled = !isSyncingNow,
                                onClick = {
                                    prefs.edit()
                                        .putString(DriveSyncManager.KEY_URL, driveUrl.trim())
                                        .putBoolean(DriveSyncManager.KEY_AUTO_SYNC, driveAutoSync)
                                        .apply()
                                    securePrefs.edit()
                                        .putString(DriveSyncManager.KEY_SECRET, driveSecret.trim())
                                        .apply()
                                    isSyncingNow = true
                                    scope.launch {
                                        val res = DriveSyncManager.pushDatabaseNow(context, "manual")
                                        isSyncingNow = false
                                        driveLastStatus = prefs.getString(DriveSyncManager.KEY_LAST_STATUS, "") ?: ""
                                        res.onSuccess { msg ->
                                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                        }.onFailure { err ->
                                            Toast.makeText(context, "Sync failed: ${err.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1.3f)
                            ) {
                                Text(if (isSyncingNow) "Syncing..." else "Push DB Now")
                            }
                        }
                    }
                }

                // 4. Data Migration & Backup
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("Data Migration & Backup", fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            "Import existing paper.db account history from Mac, or export backups.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = { importLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Filled.FileUpload, contentDescription = null)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Import DB")
                            }
                            Button(
                                onClick = {
                                    if (dbFile.exists()) {
                                        try {
                                            val uri = FileProvider.getUriForFile(
                                                context,
                                                "${context.packageName}.fileprovider",
                                                dbFile
                                            )
                                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                type = "application/octet-stream"
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(Intent.createChooser(shareIntent, "Backup paper.db"))
                                        } catch (e: Exception) {
                                            Toast.makeText(context, "Export error: ${e.message}", Toast.LENGTH_SHORT).show()
                                        }
                                    } else {
                                        Toast.makeText(context, "No paper.db created yet.", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Filled.FileDownload, contentDescription = null)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Export DB")
                            }
                        }
                    }
                }

                // 5. Battery Optimization Exemption
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row {
                            Icon(Icons.Filled.BatteryAlert, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Battery Optimization Exemption", fontWeight = FontWeight.Bold)
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            "To guarantee 11:00 & 15:05 IST alarms fire on OEM devices (Samsung, Xiaomi, OnePlus), disable battery optimizations.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                context.startActivity(intent)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Open Battery Settings")
                        }
                    }
                }

                // 6. Reset Autonomous Agent Book
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("🤖 Reset Autonomous Agent Book", fontWeight = FontWeight.Bold)
                            Text(
                                "Clears agent open/closed trades & watchlist and resets virtual capital to ₹10,00,000 (10% / ₹1L max cap)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { showResetAgentConfirm = true },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF5252))
                        ) {
                            Text("Reset", fontSize = 12.sp)
                        }
                    }
                }

                // 7. Error Logs
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("🪵 Error Logs", fontWeight = FontWeight.Bold)
                                Text(
                                    "Recent Agent / Scan / Gemini failures for debugging",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedButton(onClick = {
                                scope.launch(Dispatchers.IO) {
                                    val textOut = try {
                                        val res = Python.getInstance().getModule("app_entry")
                                            .callAttr("get_error_logs", dataDir.absolutePath).toString()
                                        val arr = JSONObject(res).optJSONArray("logs")
                                        val sb = StringBuilder()
                                        if (arr != null && arr.length() > 0) {
                                            for (i in 0 until arr.length()) {
                                                val o = arr.getJSONObject(i)
                                                sb.append("[${o.optString("created_at")}] ${o.optString("source")}: ${o.optString("message")}\n")
                                                val det = o.optString("details")
                                                if (det.isNotBlank()) sb.append("  $det\n")
                                            }
                                        } else {
                                            sb.append("No errors logged.")
                                        }
                                        sb.toString()
                                    } catch (e: Exception) {
                                        "Failed to load logs: ${e.message}"
                                    }
                                    withContext(Dispatchers.Main) {
                                        errorLogsText = textOut
                                        showErrorLogs = !showErrorLogs
                                    }
                                }
                            }) {
                                Text(if (showErrorLogs) "Hide" else "View", fontSize = 12.sp)
                            }
                        }
                        if (showErrorLogs) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                errorLogsText,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    clipboardManager.setText(AnnotatedString(errorLogsText))
                                    Toast.makeText(context, "Error logs copied", Toast.LENGTH_SHORT).show()
                                }) {
                                    Text("Copy Logs", fontSize = 12.sp)
                                }
                                OutlinedButton(onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        Python.getInstance().getModule("app_entry")
                                            .callAttr("clear_error_logs", dataDir.absolutePath)
                                        withContext(Dispatchers.Main) {
                                            errorLogsText = "No errors logged."
                                        }
                                    }
                                }) {
                                    Text("Clear", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }

                // News Sources Blocklist Manager
                var showNewsSources by remember { mutableStateOf(false) }
                var newsSources by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("📰 News Sources (Blocklist)", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                                Text(
                                    "All seen sources tracked. Toggle OFF to block.",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = {
                                showNewsSources = !showNewsSources
                                if (showNewsSources) {
                                    scope.launch(Dispatchers.IO) {
                                        val res = runCatching {
                                            JSONObject(
                                                Python.getInstance().getModule("app_entry")
                                                    .callAttr("get_news_sources", dataDir.absolutePath).toString()
                                            )
                                        }.getOrNull()
                                        val arr = res?.optJSONArray("sources") ?: org.json.JSONArray()
                                        val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                                        withContext(Dispatchers.Main) { newsSources = list }
                                    }
                                }
                            }) {
                                Text(if (showNewsSources) "Hide" else "Manage", fontSize = 12.sp)
                            }
                        }
                        if (showNewsSources) {
                            Spacer(modifier = Modifier.height(6.dp))
                            if (newsSources.isEmpty()) {
                                Text("No sources tracked yet.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                newsSources.forEach { ns ->
                                    val sName = ns.optString("source_name", "")
                                    val blocked = ns.optInt("is_blocked", 0) == 1
                                    val cnt = ns.optInt("seen_count", 0)
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(sName, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                            Text(
                                                if (blocked) "BLOCKED • seen ${cnt}x" else "Allowed • seen ${cnt}x",
                                                fontSize = 10.sp,
                                                color = if (blocked) Color(0xFFEB5757) else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Switch(
                                            checked = !blocked,
                                            onCheckedChange = { allow ->
                                                scope.launch(Dispatchers.IO) {
                                                    val res = runCatching {
                                                        JSONObject(
                                                            Python.getInstance().getModule("app_entry")
                                                                .callAttr("set_news_source_blocked", dataDir.absolutePath, sName, !allow)
                                                                .toString()
                                                        )
                                                    }.getOrNull()
                                                    val arr = res?.optJSONArray("sources") ?: org.json.JSONArray()
                                                    val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                                                    DriveSyncManager.pushIfEnabledAsync(context, "news_source")
                                                    withContext(Dispatchers.Main) { newsSources = list }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showResetAgentConfirm) {
        AlertDialog(
            onDismissRequest = { showResetAgentConfirm = false },
            title = { Text("Reset Agent Book?", fontWeight = FontWeight.Bold) },
            text = { Text("Resets virtual Agent capital to ₹10,00,000, clears open/closed agent trades & watchlist, and resets config to baseline (10% / ₹1L max alloc).") },
            confirmButton = {
                Button(onClick = {
                    showResetAgentConfirm = false
                    if (bridge != null) {
                        bridge.resetAgentBook { _, msg ->
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        scope.launch(Dispatchers.IO) {
                            Python.getInstance().getModule("app_entry")
                                .callAttr("reset_agent_book", context.filesDir.absolutePath)
                            DriveSyncManager.pushIfEnabledAsync(context, "agent_reset")
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Agent Book reset to ₹10,00,000 baseline.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }) { Text("Reset") }
            },
            dismissButton = {
                TextButton(onClick = { showResetAgentConfirm = false }) { Text("Cancel") }
            }
        )
    }
}
