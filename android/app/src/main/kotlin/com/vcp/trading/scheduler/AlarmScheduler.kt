package com.vcp.trading.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vcp.trading.receiver.DailyAlarmReceiver
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

object AlarmScheduler {
    private const val TAG = "AlarmScheduler"
    const val REQUEST_CODE_DAILY_ALARM = 1001
    const val REQUEST_CODE_REAL_AI_ALARM = 1002
    val IST_ZONE: ZoneId = ZoneId.of("Asia/Kolkata")

    // Default daily scan windows & Real AI time (overridable in Advanced Settings)
    val DEFAULT_SCAN_1: LocalTime = LocalTime.of(12, 0, 0)
    val DEFAULT_SCAN_2: LocalTime = LocalTime.of(15, 5, 0)
    val DEFAULT_REAL_AI_TIME: LocalTime = LocalTime.of(14, 0, 0)

    fun parseTimeOrDefault(raw: String?, fallback: LocalTime): LocalTime {
        if (raw.isNullOrBlank()) return fallback
        return runCatching {
            val parts = raw.trim().split(":")
            val h = parts[0].toInt().coerceIn(0, 23)
            val m = parts.getOrElse(1) { "0" }.toInt().coerceIn(0, 59)
            LocalTime.of(h, m, 0)
        }.getOrDefault(fallback)
    }

    fun getScanWindows(context: Context): List<LocalTime> {
        val prefs = context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE)
        val t1 = parseTimeOrDefault(prefs.getString("adv_scan1_time", "12:00"), DEFAULT_SCAN_1)
        val t2 = parseTimeOrDefault(prefs.getString("adv_scan2_time", "15:05"), DEFAULT_SCAN_2)
        return listOf(t1, t2).distinct().sorted()
    }

    fun getRealAiTime(context: Context): LocalTime {
        val prefs = context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE)
        return parseTimeOrDefault(prefs.getString("adv_real_ai_time", "14:00"), DEFAULT_REAL_AI_TIME)
    }

    fun scheduleNextDailyAlarm(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val windows = getScanWindows(context)

        val nowIst = ZonedDateTime.now(IST_ZONE)
        var targetDate = nowIst.toLocalDate()
        var targetTime = windows.firstOrNull { t ->
            nowIst.toLocalTime().isBefore(t)
        }

        if (targetTime == null || targetDate.dayOfWeek == DayOfWeek.SATURDAY || targetDate.dayOfWeek == DayOfWeek.SUNDAY) {
            if (targetTime == null) {
                targetDate = targetDate.plusDays(1)
            }
            while (targetDate.dayOfWeek == DayOfWeek.SATURDAY || targetDate.dayOfWeek == DayOfWeek.SUNDAY) {
                targetDate = targetDate.plusDays(1)
            }
            targetTime = windows.first()
        }

        val targetDateTime = ZonedDateTime.of(targetDate, targetTime, IST_ZONE)
        val triggerAtMillis = targetDateTime.toInstant().toEpochMilli()

        val intent = Intent(context, DailyAlarmReceiver::class.java).apply {
            action = DailyAlarmReceiver.ACTION_TRIGGER_DAILY_RUN
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_DAILY_ALARM,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val showIntent = Intent(context, com.vcp.trading.MainActivity::class.java)
        val showPendingIntent = PendingIntent.getActivity(
            context,
            0,
            showIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmClockInfo = AlarmManager.AlarmClockInfo(triggerAtMillis, showPendingIntent)
        try {
            alarmManager.setAlarmClock(alarmClockInfo, pendingIntent)
            Log.i(TAG, "Scheduled exact AlarmClock for: $targetDateTime ($triggerAtMillis)")

            context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE)
                .edit()
                .putLong("next_run_timestamp", triggerAtMillis)
                .putString("next_run_text", "${targetDate} ${targetTime.toString().take(5)} IST")
                .apply()
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException scheduling exact alarm: ${e.message}")
        }
    }

    fun scheduleNextRealAiAlarm(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val realAiTime = getRealAiTime(context)

        val nowIst = ZonedDateTime.now(IST_ZONE)
        var targetDate = nowIst.toLocalDate()
        if (!nowIst.toLocalTime().isBefore(realAiTime) ||
            targetDate.dayOfWeek == DayOfWeek.SATURDAY ||
            targetDate.dayOfWeek == DayOfWeek.SUNDAY
        ) {
            targetDate = targetDate.plusDays(1)
            while (targetDate.dayOfWeek == DayOfWeek.SATURDAY || targetDate.dayOfWeek == DayOfWeek.SUNDAY) {
                targetDate = targetDate.plusDays(1)
            }
        }

        val targetDateTime = ZonedDateTime.of(targetDate, realAiTime, IST_ZONE)
        val triggerAtMillis = targetDateTime.toInstant().toEpochMilli()

        val intent = Intent(context, DailyAlarmReceiver::class.java).apply {
            action = DailyAlarmReceiver.ACTION_TRIGGER_REAL_AI_REVIEW
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_REAL_AI_ALARM,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val showIntent = Intent(context, com.vcp.trading.MainActivity::class.java)
        val showPendingIntent = PendingIntent.getActivity(
            context,
            1,
            showIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMillis, showPendingIntent), pendingIntent)
            Log.i(TAG, "Scheduled 14:00 IST Real Holdings AI alarm for: $targetDateTime")
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException scheduling Real AI alarm: ${e.message}")
        }
    }
}
