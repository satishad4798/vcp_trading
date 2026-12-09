package com.vcp.trading.sync

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.service.SecurePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object DriveSyncManager {
    private const val TAG = "DriveSyncManager"
    private const val PREFS_NAME = "vcp_prefs"
    private val bgScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    const val KEY_URL = "drive_sync_url"
    const val KEY_SECRET = "drive_sync_secret"
    const val KEY_AUTO_SYNC = "drive_auto_sync"
    const val KEY_LAST_SYNC = "drive_last_sync"
    const val KEY_LAST_STATUS = "drive_last_status"

    fun isConfigured(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_URL, "")?.trim().orEmpty()
        val secret = SecurePrefs.get(context).getString(KEY_SECRET, "")?.trim().orEmpty()
        return url.startsWith("https://") && secret.isNotEmpty()
    }

    fun isAutoSyncEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return isConfigured(context) && prefs.getBoolean(KEY_AUTO_SYNC, true)
    }

    /** Fire-and-forget auto push after daily scans, AI reviews, or trade logging. */
    fun pushIfEnabledAsync(context: Context, triggerReason: String = "auto") {
        val appCtx = context.applicationContext
        if (!isAutoSyncEnabled(appCtx)) return
        bgScope.launch {
            val res = pushDatabaseNow(appCtx, triggerReason)
            res.onSuccess { msg -> Log.i(TAG, "Auto-sync ($triggerReason) succeeded: $msg") }
               .onFailure { err -> Log.w(TAG, "Auto-sync ($triggerReason) failed: ${err.message}") }
        }
    }

    suspend fun pushDatabaseNow(context: Context, triggerReason: String = "manual"): Result<String> = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val syncUrl = prefs.getString(KEY_URL, "")?.trim().orEmpty()
        val secret = SecurePrefs.get(context).getString(KEY_SECRET, "")?.trim().orEmpty()

        if (!syncUrl.startsWith("https://") || secret.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("Configure Apps Script URL and Secret in Settings first."))
        }

        val tmpFile = File(context.cacheDir, "paper_sync_snapshot.db")
        try {
            val dataDir = VcpApp.getDataDir(context)
            val py = Python.getInstance()
            val appEntry = py.getModule("app_entry")
            val snapJson = JSONObject(appEntry.callAttr("export_db_snapshot", dataDir.absolutePath, tmpFile.absolutePath).toString())

            if (!snapJson.optBoolean("ok", false)) {
                val err = snapJson.optString("error", "Snapshot creation failed")
                saveSyncStatus(prefs, "Failed: $err")
                return@withContext Result.failure(IllegalStateException(err))
            }

            val dbBytes = tmpFile.readBytes()
            val b64 = Base64.encodeToString(dbBytes, Base64.NO_WRAP)

            val payload = JSONObject().apply {
                put("secret", secret)
                put("filename", "paper.db")
                put("content_b64", b64)
                put("meta", JSONObject().apply {
                    put("source", "android")
                    put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                    put("trigger", triggerReason)
                    put("last_run_date", snapJson.optString("last_run_date", ""))
                    put("market_state", snapJson.optString("market_state", ""))
                    put("exported_at_ist", nowIstString())
                })
            }

            val responseStr = postWithAppsScriptRedirect(syncUrl, payload.toString()).trim()
            if (responseStr.startsWith("<")) {
                val err = "Apps Script returned HTML instead of JSON. Check Web App access is set to 'Anyone' and URL ends in /exec."
                saveSyncStatus(prefs, "Failed: $err")
                return@withContext Result.failure(RuntimeException(err))
            }
            val respJson = JSONObject(responseStr)
            if (respJson.optBoolean("ok", false)) {
                val kb = dbBytes.size / 1024
                val ts = nowIstString()
                saveSyncStatus(prefs, "Synced ($kb KB) at $ts")
                prefs.edit().putString(KEY_LAST_SYNC, ts).apply()
                Result.success("Synced $kb KB to Google Drive ($ts)")
            } else {
                val err = respJson.optString("error", "Unknown Drive sync error")
                saveSyncStatus(prefs, "Failed: $err")
                Result.failure(RuntimeException(err))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Drive push error: ${e.message}", e)
            saveSyncStatus(prefs, "Failed: ${e.message}")
            Result.failure(e)
        } finally {
            if (tmpFile.exists()) tmpFile.delete()
        }
    }

    private fun postWithAppsScriptRedirect(targetUrl: String, jsonBody: String): String {
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 45_000
        }
        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
            it.write(jsonBody)
            it.flush()
        }

        val code = conn.responseCode
        // Apps Script Web Apps return 302 redirecting to script.googleusercontent.com to fetch the doPost JSON output
        if (code in 301..308) {
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            if (!location.isNullOrBlank()) {
                val getConn = (URL(location).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 20_000
                    readTimeout = 30_000
                }
                val getCode = getConn.responseCode
                val text = if (getCode in 200..299) {
                    getConn.inputStream.bufferedReader().use { it.readText() }
                } else {
                    getConn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $getCode"
                }
                getConn.disconnect()
                return text
            }
        }

        val text = if (code in 200..299) {
            conn.inputStream.bufferedReader().use { it.readText() }
        } else {
            val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $code"
            conn.disconnect()
            throw RuntimeException("Server returned $code: $err")
        }
        conn.disconnect()
        return text
    }

    private fun saveSyncStatus(prefs: android.content.SharedPreferences, status: String) {
        prefs.edit().putString(KEY_LAST_STATUS, status).apply()
    }

    private fun nowIstString(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'IST'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        return fmt.format(Date())
    }
}
