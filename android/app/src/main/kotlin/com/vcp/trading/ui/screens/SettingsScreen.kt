package com.vcp.trading.ui.screens

import com.vcp.trading.ui.fmtIn

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Key
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.bridge.VcpBridge
import com.vcp.trading.service.KiteConnectService
import com.vcp.trading.service.NotificationHelper
import com.vcp.trading.service.SecurePrefs
import com.vcp.trading.sync.DriveSyncManager
import com.vcp.trading.ui.components.KiteLoginDialog
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    currentThemeMode: String = "system",
    onThemeModeChanged: (String) -> Unit = {},
    onShowDemo: () -> Unit = {},
    activeTourTarget: String? = null,
    onRegisterTourTarget: (String, Rect) -> Unit = { _, _ -> },
    bridge: VcpBridge? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE) }
    val securePrefs = remember { SecurePrefs.get(context) }

    var apiKey by remember { mutableStateOf(securePrefs.getString("gemini_api_key", "") ?: "") }
    var nextRunText by remember { mutableStateOf(prefs.getString("next_run_text", "12:00 IST (Next Trading Day)") ?: "") }
    var driveUrl by remember { mutableStateOf(prefs.getString(DriveSyncManager.KEY_URL, "") ?: "") }
    var driveSecret by remember { mutableStateOf(securePrefs.getString(DriveSyncManager.KEY_SECRET, "") ?: "") }
    var driveAutoSync by remember { mutableStateOf(prefs.getBoolean(DriveSyncManager.KEY_AUTO_SYNC, true)) }
    var driveLastStatus by remember { mutableStateOf(prefs.getString(DriveSyncManager.KEY_LAST_STATUS, "Not synced yet") ?: "Not synced yet") }
    var isSyncingNow by remember { mutableStateOf(false) }
    var realCapitalText by remember { mutableStateOf(prefs.getString("real_capital_str", "1000000") ?: "1000000") }
    var idealStockText by remember { mutableStateOf(prefs.getString("ideal_stock_amount_str", "100000") ?: "100000") }
    var kiteApiKey by remember { mutableStateOf(KiteConnectService.getApiKey(context)) }
    var kiteApiSecret by remember { mutableStateOf(KiteConnectService.getApiSecret(context)) }
    var kiteUserId by remember { mutableStateOf(KiteConnectService.getUserId(context)) }
    var kitePassword by remember { mutableStateOf(KiteConnectService.getPassword(context)) }
    var kiteTotpSecret by remember { mutableStateOf(KiteConnectService.getTotpSecret(context)) }
    var showAutoLoginFields by remember { mutableStateOf(KiteConnectService.hasAutoLoginCredentials(context)) }
    var showKiteLoginDialog by remember { mutableStateOf(false) }
    var isSyncingKite by remember { mutableStateOf(false) }
    var kiteSessionOk by remember { mutableStateOf(KiteConnectService.isSessionValidToday(context)) }
    var kiteUserName by remember { mutableStateOf(KiteConnectService.getUserName(context)) }

    val dataDir = remember { VcpApp.getDataDir(context) }
    val dbFile = remember { File(dataDir, "data/paper/paper.db") }

    var notifyAiHold by remember { mutableStateOf(false) }
    var moveStepPct by remember { mutableIntStateOf(2) }
    var includeNewsAlerts by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            try {
                val res = Python.getInstance().getModule("app_entry")
                    .callAttr("get_notification_prefs", dataDir.absolutePath).toString()
                val obj = JSONObject(res)
                withContext(Dispatchers.Main) {
                    notifyAiHold = obj.optBoolean("notify_ai_hold", false)
                    moveStepPct = obj.optInt("intraday_move_step_pct", 2)
                    includeNewsAlerts = obj.optBoolean("include_news", true)
                }
            } catch (_: Exception) {}
        }
    }

    fun saveNotifPrefs(hold: Boolean, step: Int, news: Boolean) {
        notifyAiHold = hold
        moveStepPct = step
        includeNewsAlerts = news
        scope.launch(Dispatchers.IO) {
            try {
                Python.getInstance().getModule("app_entry")
                    .callAttr("set_notification_prefs", dataDir.absolutePath, hold, step, news)
            } catch (_: Exception) {}
        }
    }

    // File picker launcher to import paper.db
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

    Scaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0.dp),
                title = { Text("Settings & Data") }
            )
        }
    ) { padding ->
        val scrollState = rememberScrollState()
        val cardOffsets = remember { mutableStateMapOf<String, Int>() }
        LaunchedEffect(activeTourTarget) {
            val y = activeTourTarget?.let { cardOffsets[it] }
            if (y != null) {
                scrollState.animateScrollTo((y - 40).coerceAtLeast(0))
            }
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            fun openUrl(url: String) {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            }

            // App Demo / Walkthrough & GitHub Setup Guide
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onShowDemo,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("📖 App Demo", fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = { openUrl("https://github.com/satishad4798/vcp_trading#advanced--optional-setup") },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("🔗 GitHub Guide", fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
            }

            // Theme Setting Card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.DarkMode, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Appearance", fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        val options = listOf("System", "Dark", "Light")
                        val values = listOf("system", "dark", "light")
                        options.forEachIndexed { index, label ->
                            val value = values[index]
                            SegmentedButton(
                                selected = currentThemeMode == value,
                                onClick = {
                                    prefs.edit().putString("theme_mode", value).apply()
                                    onThemeModeChanged(value)
                                },
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size)
                            ) {
                                Text(label)
                            }
                        }
                    }
                }
            }

            // Section 1: Execution Schedule & Action Alerts
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned {
                        cardOffsets["settings_alerts"] = it.positionInParent().y.toInt()
                        onRegisterTourTarget("settings_alerts", it.boundsInRoot())
                    }
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Daily Schedule & Action Alerts", fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text("Full VCP Scans: 12:00 & 15:05 IST (Mon–Fri)", style = MaterialTheme.typography.bodyMedium)
                    Text("Hourly Real Monitor: Stops, Targets, Intraday Moves & News (09:20–15:35 IST)", style = MaterialTheme.typography.bodySmall)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("Next Full Scan: $nextRunText", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    Spacer(modifier = Modifier.height(8.dp))

                    Text("Intraday Holding Move Alerts", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(0 to "Off", 1 to "±1%", 2 to "±2%", 3 to "±3%").forEach { (step, label) ->
                            FilterChip(
                                selected = moveStepPct == step,
                                onClick = { saveNotifPrefs(notifyAiHold, step, includeNewsAlerts) },
                                label = { Text(label, fontSize = 12.sp) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("AI \"HOLD\" Notifications", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            Text("Off = notify only on EXIT / SELL / TRIM", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = notifyAiHold,
                            onCheckedChange = { saveNotifPrefs(it, moveStepPct, includeNewsAlerts) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Breaking News Alerts", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            Text("Today-only Google News for holdings", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = includeNewsAlerts,
                            onCheckedChange = { saveNotifPrefs(notifyAiHold, moveStepPct, it) }
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                NotificationHelper.postDirect(
                                    context,
                                    2199,
                                    "🔔 VCP Test Alert",
                                    "Action notifications are working! You will get lockscreen alerts for Top Picks, ±1% Holding Moves, Stops/Targets & Breaking News.",
                                    openTab = 0
                                )
                                Toast.makeText(context, "Test notification sent!", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Test Alert")
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        val resStr = Python.getInstance().getModule("real_monitor")
                                            .callAttr("run_hourly_real_monitor", dataDir.absolutePath, true)
                                            .toString()
                                        val resJson = JSONObject(resStr)
                                        val arr = resJson.optJSONArray("notifications_to_post")
                                        val checked = resJson.optInt("checked", 0)
                                        if (arr != null && arr.length() > 0) {
                                            NotificationHelper.postFromArray(context, arr)
                                        }
                                        withContext(Dispatchers.Main) {
                                            val msg = if (checked == 0) "No open Real Trades to monitor."
                                            else "Checked $checked Real holding(s): ${arr?.length() ?: 0} new alert(s)."
                                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(context, "Monitor error: ${e.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1.2f)
                        ) {
                            Text("Check Real Now")
                        }
                    }
                }
            }

            // Section 2: AI Review API Key
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned {
                        cardOffsets["settings_gemini"] = it.positionInParent().y.toInt()
                        onRegisterTourTarget("settings_gemini", it.boundsInRoot())
                    }
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row {
                        Icon(Icons.Filled.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Google AI Studio (Gemini Free API)", fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "Enables 100% automated in-app AI review without copy-pasting. Get a free key at aistudio.google.com.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    TextButton(
                        onClick = { openUrl("https://aistudio.google.com/apikey") },
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Text("🔗 Get Free Gemini API Key →", fontSize = 12.sp)
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text("Gemini API Key") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = {
                            securePrefs.edit().putString("gemini_api_key", apiKey.trim()).apply()
                            Toast.makeText(context, "API Key saved!", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Save Key")
                    }
                }
            }

            // Section 2.2: Real Trading Capital (used for 1% risk sizing & Swap Advisor)
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.AccountBalanceWallet, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Real Portfolio Capital", fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "Sets 1% risk sizing (₹10,000/trade on ₹10L), Swap Suggestions above 80% deployment, and AI 'Add More' pyramid headroom vs Ideal Allocation.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = realCapitalText,
                        onValueChange = { realCapitalText = it },
                        label = { Text("Total Capital (₹, default 1000000)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = idealStockText,
                        onValueChange = { idealStockText = it },
                        label = { Text("Ideal Allocation / Stock (₹, default 100000)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = {
                            val cap = realCapitalText.toDoubleOrNull() ?: 1000000.0
                            val idealAmt = idealStockText.toDoubleOrNull() ?: 100000.0
                            prefs.edit()
                                .putString("real_capital_str", cap.toLong().toString())
                                .putString("ideal_stock_amount_str", idealAmt.toLong().toString())
                                .apply()
                            scope.launch(Dispatchers.IO) {
                                val appEntry = Python.getInstance().getModule("app_entry")
                                appEntry.callAttr("set_real_capital", dataDir.absolutePath, cap)
                                appEntry.callAttr("set_ideal_stock_amount", dataDir.absolutePath, idealAmt)
                                DriveSyncManager.pushIfEnabledAsync(context, "ideal_stock_amount")
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Saved: Capital ₹${fmtIn(cap, 0)} • Ideal/Stock ₹${fmtIn(idealAmt, 0)}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Save Capital & Ideal Size")
                    }
                }
            }

            // Section 2.5: Google Drive Auto-Sync (Mobile -> Mac Webview)
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned {
                        cardOffsets["settings_drive"] = it.positionInParent().y.toInt()
                        onRegisterTourTarget("settings_drive", it.boundsInRoot())
                    }
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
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
                            onClick = { openUrl("https://script.google.com/") },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text("🔗 Open Apps Script →", fontSize = 12.sp)
                        }
                        TextButton(
                            onClick = { openUrl("https://github.com/satishad4798/vcp_trading/blob/main/docs/SETUP_AND_ARCHITECTURE.md#2-google-drive-sync-setup-optional-for-mac-mirror") },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text("📖 Setup Guide →", fontSize = 12.sp)
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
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

            // Section 3: Data Migration & Backup
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Data Migration & Backup", fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "Import your existing ₹5L paper account history from your Mac, or export backups.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(14.dp))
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

            // Section 4: Battery Optimization
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row {
                        Icon(Icons.Filled.BatteryAlert, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Battery Optimization Exemption", fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "To guarantee 12:00 IST alarms fire on OEM devices (Samsung, Xiaomi, OnePlus), disable battery optimizations.",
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

            // Section 4.5: Zerodha Kite Connect
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned {
                        cardOffsets["settings_kite"] = it.positionInParent().y.toInt()
                        onRegisterTourTarget("settings_kite", it.boundsInRoot())
                    }
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.AccountBalanceWallet, contentDescription = null, tint = Color(0xFFFF5722))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Zerodha Kite Connect", fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "Sync CNC holdings & GTT stops into Real Trades. Create an app in Kite Developer Console (Redirect URL: https://127.0.0.1/kite-callback) and optionally enable External TOTP for hands-free login.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TextButton(
                            onClick = { openUrl("https://developers.kite.trade/") },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text("🔗 Kite Console →", fontSize = 11.5.sp)
                        }
                        TextButton(
                            onClick = { openUrl("https://support.zerodha.com/category/your-zerodha-account/login-credentials/login-problems/articles/totp-login") },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text("🔗 TOTP Guide →", fontSize = 11.5.sp)
                        }
                        TextButton(
                            onClick = { openUrl("https://github.com/satishad4798/vcp_trading#2-zerodha-kite-sync--gtt-stop-loss") },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text("📖 Repo Docs →", fontSize = 11.5.sp)
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    kiteSessionOk = KiteConnectService.isSessionValidToday(context)
                    kiteUserName = KiteConnectService.getUserName(context)
                    Text(
                        if (kiteSessionOk) "✅ Connected today${if (kiteUserName.isNotBlank()) " ($kiteUserName)" else ""}"
                        else "🔒 Session not active today (Kite tokens expire 6:00 AM IST)",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (kiteSessionOk) Color(0xFF00C087) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = kiteApiKey,
                        onValueChange = { kiteApiKey = it },
                        label = { Text("Kite API Key") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = kiteApiSecret,
                        onValueChange = { kiteApiSecret = it },
                        label = { Text("Kite API Secret") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    TextButton(
                        onClick = { showAutoLoginFields = !showAutoLoginFields },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                    ) {
                        Text(
                            if (showAutoLoginFields) "▼ Hide 1-Tap Auto-Login (User ID + TOTP)"
                            else "▶ Setup 1-Tap Auto-Login (Optional — No Daily Prompts)",
                            fontSize = 12.sp
                        )
                    }
                    if (showAutoLoginFields) {
                        Spacer(modifier = Modifier.height(4.dp))
                        OutlinedTextField(
                            value = kiteUserId,
                            onValueChange = { kiteUserId = it.uppercase() },
                            label = { Text("Kite User ID (e.g. AB1234)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedTextField(
                            value = kitePassword,
                            onValueChange = { kitePassword = it },
                            label = { Text("Kite Password (stored locally)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedTextField(
                            value = kiteTotpSecret,
                            onValueChange = { kiteTotpSecret = it },
                            label = { Text("Kite TOTP Secret Key (32-char Base32)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                KiteConnectService.saveCredentials(context, kiteApiKey, kiteApiSecret)
                                KiteConnectService.saveAutoLoginCredentials(context, kiteUserId, kitePassword, kiteTotpSecret)
                                Toast.makeText(context, "Kite credentials saved!", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Save Keys")
                        }
                        Button(
                            onClick = {
                                KiteConnectService.saveCredentials(context, kiteApiKey, kiteApiSecret)
                                KiteConnectService.saveAutoLoginCredentials(context, kiteUserId, kitePassword, kiteTotpSecret)
                                if (kiteApiKey.isBlank()) {
                                    Toast.makeText(context, "Enter your Kite API Key first.", Toast.LENGTH_LONG).show()
                                } else {
                                    showKiteLoginDialog = true
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (kiteSessionOk) "Re-Login Kite" else "Login to Kite")
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        enabled = !isSyncingKite,
                        onClick = {
                            isSyncingKite = true
                            scope.launch {
                                val res = KiteConnectService.syncHoldingsToDb(context)
                                isSyncingKite = false
                                res.onSuccess { js ->
                                    val addCnt = js.optJSONArray("added")?.length() ?: 0
                                    val updCnt = js.optJSONArray("updated")?.length() ?: 0
                                    val tot = js.optInt("total_kite", 0)
                                    Toast.makeText(
                                        context,
                                        "Synced $tot Kite holdings (+$addCnt new, $updCnt updated)",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }.onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Sync failed", Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isSyncingKite) "Syncing Kite…" else "↻ Sync Holdings from Kite Now")
                    }
                }
            }

            var showResetAgentConfirm by remember { mutableStateOf(false) }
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

            var showAdvancedSettings by remember { mutableStateOf(false) }
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("⚙️ Advanced Settings", fontWeight = FontWeight.Bold)
                        Text(
                            "Daily alert/scan times, VCP filter link, and risk/VCP parameters",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(onClick = { showAdvancedSettings = true }) {
                        Text("Open →", fontSize = 12.sp)
                    }
                }
            }
            if (showAdvancedSettings) {
                AdvancedSettingsDialog(onDismiss = { showAdvancedSettings = false })
            }
        }
    }

    if (showKiteLoginDialog) {
        KiteLoginDialog(
            onSuccess = {
                kiteSessionOk = KiteConnectService.isSessionValidToday(context)
                kiteUserName = KiteConnectService.getUserName(context)
                showKiteLoginDialog = false
            },
            onDismiss = { showKiteLoginDialog = false }
        )
    }
}
