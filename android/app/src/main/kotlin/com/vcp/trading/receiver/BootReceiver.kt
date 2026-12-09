package com.vcp.trading.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.vcp.trading.scheduler.AlarmScheduler

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            AlarmScheduler.scheduleNextDailyAlarm(context)
            AlarmScheduler.scheduleNextRealAiAlarm(context)
        }
    }
}
