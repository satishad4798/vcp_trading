package com.vcp.trading.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.chaquo.python.Python
import com.vcp.trading.MainActivity
import com.vcp.trading.R
import com.vcp.trading.VcpApp
import com.vcp.trading.scheduler.AlarmScheduler
import com.vcp.trading.sync.DriveSyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

class TradingService : Service() {

    companion object {
        private const val TAG = "TradingService"
        const val ACTION_EXECUTE_DAILY_RUN = "com.vcp.trading.ACTION_EXECUTE_DAILY_RUN"
        const val ACTION_RUN_FINISHED = "com.vcp.trading.ACTION_RUN_FINISHED"
        private const val ONGOING_NOTIFICATION_ID = 2001
        private const val ALERT_NOTIFICATION_ID = 2002
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "TradingService started with action: ${intent?.action}")

        val ongoingNotification = createOngoingNotification("Analyzing VCP setups & holding alerts...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                ONGOING_NOTIFICATION_ID,
                ongoingNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(ONGOING_NOTIFICATION_ID, ongoingNotification)
        }

        serviceScope.launch {
            try {
                executeAnalysis()
            } catch (e: Exception) {
                Log.e(TAG, "Error executing analysis: ${e.message}", e)
                NotificationHelper.postDirect(
                    this@TradingService,
                    ALERT_NOTIFICATION_ID,
                    "VCP Analysis Failed",
                    e.localizedMessage ?: "Unknown error",
                    openTab = 1
                )
            } finally {
                AlarmScheduler.scheduleNextDailyAlarm(this@TradingService)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private suspend fun executeAnalysis() {
        val dataDir = VcpApp.getDataDir(this)
        Log.i(TAG, "Running daily analysis with dataDir: ${dataDir.absolutePath}")

        val py = Python.getInstance()
        val appEntry = py.getModule("app_entry")
        val resultStr = appEntry.callAttr("run_daily", dataDir.absolutePath).toString()
        Log.i(TAG, "Analysis completed: $resultStr")

        val json = JSONObject(resultStr)
        val success = json.optBoolean("success", false)
        val toPost = json.optJSONArray("notifications_to_post")

        if (success && toPost != null && toPost.length() > 0) {
            NotificationHelper.postFromArray(this, toPost)
        } else if (!success) {
            NotificationHelper.postDirect(
                this,
                ALERT_NOTIFICATION_ID,
                json.optString("notification_title", "VCP Run Failed"),
                json.optString("notification_body", "Daily run encountered an error."),
                openTab = 1
            )
        }

        // Await Google Drive push while ForegroundService is still active
        if (success && DriveSyncManager.isAutoSyncEnabled(this)) {
            DriveSyncManager.pushDatabaseNow(this, "daily_scan")
        }

        val broadcast = Intent(ACTION_RUN_FINISHED).apply {
            putExtra("result_json", resultStr)
            setPackage(packageName)
        }
        sendBroadcast(broadcast)
    }

    private fun createOngoingNotification(content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, VcpApp.CHANNEL_RUNNING)
            .setContentTitle("VCP Trading")
            .setContentText(content)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
