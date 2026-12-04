package com.vcp.trading.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.vcp.trading.scheduler.AlarmScheduler
import com.vcp.trading.service.TradingService

class DailyAlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "DailyAlarmReceiver"
        const val ACTION_TRIGGER_DAILY_RUN = "com.vcp.trading.ACTION_TRIGGER_DAILY_RUN"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.i(TAG, "Received broadcast action: $action")

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Re-arm alarm clock after system restart or app update
                AlarmScheduler.scheduleNextDailyAlarm(context)
            }
            ACTION_TRIGGER_DAILY_RUN -> {
                // Acquire temporary wakelock to ensure service starts safely
                val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val wakeLock = powerManager?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "vcp:DailyAlarmWakeLock"
                )?.apply {
                    setReferenceCounted(false)
                    acquire(30_000) // 30 sec max timeout
                }

                try {
                    val serviceIntent = Intent(context, TradingService::class.java).apply {
                        this.action = TradingService.ACTION_EXECUTE_DAILY_RUN
                    }
                    ContextCompat.startForegroundService(context, serviceIntent)
                } finally {
                    // Re-schedule the alarm for the next trading day
                    AlarmScheduler.scheduleNextDailyAlarm(context)
                    if (wakeLock?.isHeld == true) {
                        wakeLock.release()
                    }
                }
            }
        }
    }
}
