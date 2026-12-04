package com.vcp.trading

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.work.*
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.vcp.trading.scheduler.AlarmScheduler
import com.vcp.trading.worker.CatchupWorker
import java.io.File
import java.util.concurrent.TimeUnit

class VcpApp : Application() {

    companion object {
        const val CHANNEL_RUNNING = "vcp_channel_running"
        const val CHANNEL_ALERTS = "vcp_channel_alerts"
        const val CHANNEL_NEGATIVE_ALERTS = "vcp_channel_negative_alerts"
        const val CHANNEL_AI_REVIEWS = "vcp_channel_ai_reviews"
        lateinit var instance: VcpApp
            private set

        fun getDataDir(context: Context): File {
            val dir = File(context.filesDir, "vcp")
            if (!dir.exists()) {
                dir.mkdirs()
            }
            return dir
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this

        // 1. Initialize Chaquopy embedded CPython
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(this))
        }

        // 2. Setup Notification Channels
        createNotificationChannels()

        // 3. Schedule exact AlarmManager for 12:00 / 15:05 IST scan & 14:00 IST Real Holdings AI
        AlarmScheduler.scheduleNextDailyAlarm(this)
        AlarmScheduler.scheduleNextRealAiAlarm(this)

        // 4. Schedule periodic safety net WorkManager worker
        setupCatchupWorker()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = getSystemService(NotificationManager::class.java)

            val runningChannel = NotificationChannel(
                CHANNEL_RUNNING,
                "VCP Background Execution",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows ongoing progress while daily analysis is executing"
            }

            val alertsChannel = NotificationChannel(
                CHANNEL_ALERTS,
                "VCP Trade Alerts & Picks",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Daily top picks, positive moves, and profit targets"
                enableVibration(true)
            }

            val negativeChannel = NotificationChannel(
                CHANNEL_NEGATIVE_ALERTS,
                "Negative Holding Alerts & Risk News",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Stock drops (-1%, -2%...), stop-loss hits, and negative breaking news on real holdings"
                enableVibration(true)
            }

            val aiChannel = NotificationChannel(
                CHANNEL_AI_REVIEWS,
                "Real Holdings AI Reviews (2 PM)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Detailed 2:00 PM IST AI review of active real holdings, volume, price action & hold horizon"
                enableVibration(true)
            }

            notificationManager.createNotificationChannel(runningChannel)
            notificationManager.createNotificationChannel(alertsChannel)
            notificationManager.createNotificationChannel(negativeChannel)
            notificationManager.createNotificationChannel(aiChannel)
        }
    }

    private fun setupCatchupWorker() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val catchupRequest = PeriodicWorkRequestBuilder<CatchupWorker>(
            1, TimeUnit.HOURS
        )
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "VcpCatchupWorker",
            ExistingPeriodicWorkPolicy.KEEP,
            catchupRequest
        )
    }
}
