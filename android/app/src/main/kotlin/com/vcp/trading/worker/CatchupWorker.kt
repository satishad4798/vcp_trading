package com.vcp.trading.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.scheduler.AlarmScheduler
import com.vcp.trading.service.NotificationHelper
import com.vcp.trading.sync.DriveSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.LocalTime
import java.time.ZonedDateTime

class CatchupWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "CatchupWorker"
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val dataDir = VcpApp.getDataDir(applicationContext)
            val py = Python.getInstance()
            val appEntry = py.getModule("app_entry")
            val realMonitor = py.getModule("real_monitor")

            val nowIst = ZonedDateTime.now(AlarmScheduler.IST_ZONE)
            val todayStr = nowIst.toLocalDate().toString()
            val nowTime = nowIst.toLocalTime()
            val isTradingDay = nowIst.dayOfWeek.value <= 5 // Mon - Fri
            var shouldPushDrive = false

            if (isTradingDay) {
                val statusStr = appEntry.callAttr("get_status", dataDir.absolutePath).toString()
                val status = JSONObject(statusStr)
                val lastRun = status.optJSONObject("last_run")
                val lastRunDate = lastRun?.optString("run_date") ?: ""
                val lastRunTs = lastRun?.optString("ts") ?: ""

                val prefs = applicationContext.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE)
                val lastFullWindow = prefs.getString("last_scan_window_$todayStr", "") ?: ""

                // 1. Check missed 11:00 or 15:05 IST full scan windows
                val missedNoon = nowTime.isAfter(LocalTime.of(11, 0)) && lastRunDate != todayStr
                val missedPreClose = nowTime.isAfter(LocalTime.of(15, 5)) && lastFullWindow != "1505" && !lastRunTs.contains("T15:")
                if (missedNoon || missedPreClose) {
                    Log.i(TAG, "CatchupWorker running full scan (morning=$missedNoon, preClose=$missedPreClose)")
                    val resultStr = appEntry.callAttr("run_daily", dataDir.absolutePath).toString()
                    val resJson = JSONObject(resultStr)
                    if (resJson.optBoolean("success", false)) {
                        NotificationHelper.postFromArray(applicationContext, resJson.optJSONArray("notifications_to_post"))
                        if (nowTime.isAfter(LocalTime.of(15, 5))) {
                            prefs.edit().putString("last_scan_window_$todayStr", "1505").apply()
                        }
                        shouldPushDrive = true
                    } else {
                        NotificationHelper.postFromArray(
                            applicationContext,
                            org.json.JSONArray().put(
                                org.json.JSONObject()
                                    .put("title", "❌ VCP Scan Failed")
                                    .put("body", resJson.optString("error", "Daily scan failed").take(160))
                                    .put("tab", 0)
                            )
                        )
                    }
                }

                // 2. Hourly Real-Holdings Monitor (09:20 - 15:35 IST): stops, profit targets, +/-1% moves, today news
                if (nowTime.isAfter(LocalTime.of(9, 20)) && nowTime.isBefore(LocalTime.of(15, 40))) {
                    Log.i(TAG, "Running hourly Real Trades monitor & news watchdog...")
                    val monStr = realMonitor.callAttr("run_hourly_real_monitor", dataDir.absolutePath, true).toString()
                    val monJson = JSONObject(monStr)
                    val monAlerts = monJson.optJSONArray("notifications_to_post")
                    if (monAlerts != null && monAlerts.length() > 0) {
                        NotificationHelper.postFromArray(applicationContext, monAlerts)
                        shouldPushDrive = true
                    } else if (monJson.optInt("checked", 0) > 0) {
                        shouldPushDrive = true
                    }
                }

                // 3. Catch-up for 14:00 IST Active Real Holdings AI Review (does NOT re-run 12:00 scanner)
                val lastRealAiDate = prefs.getString("last_real_ai_date", "") ?: ""
                val realHoldingsCount = status.optJSONArray("real_holdings")?.length() ?: 0
                val geminiKey = com.vcp.trading.service.SecurePrefs.get(applicationContext).getString("gemini_api_key", "") ?: ""
                if (nowTime.isAfter(LocalTime.of(14, 0)) &&
                    lastRealAiDate != todayStr &&
                    realHoldingsCount > 0 &&
                    geminiKey.isNotBlank()
                ) {
                    Log.i(TAG, "CatchupWorker running 14:00 IST Real Holdings AI Review...")
                    val aiRes = com.vcp.trading.service.GeminiReviewService.runRealHoldingsReview(
                        applicationContext,
                        geminiKey,
                        "",
                        postNotifications = true
                    )
                    if (aiRes.isSuccess) {
                        prefs.edit().putString("last_real_ai_date", todayStr).apply()
                        shouldPushDrive = true
                    }
                }

                // 4. Daily Autonomous Agent Cycle (after 11:00 IST)
                val lastAgentDate = prefs.getString("last_agent_date", "") ?: ""
                if (nowTime.isAfter(LocalTime.of(11, 0)) && lastAgentDate != todayStr) {
                    if (lastAgentDate.isNotBlank()) {
                        val missedDays = runCatching {
                            java.time.temporal.ChronoUnit.DAYS.between(
                                java.time.LocalDate.parse(lastAgentDate.take(10)),
                                java.time.LocalDate.now()
                            )
                        }.getOrDefault(0L)
                        if (missedDays > 1) {
                            NotificationHelper.postFromArray(
                                applicationContext,
                                org.json.JSONArray().put(
                                    org.json.JSONObject()
                                        .put("title", "⚠️ Agent Run Missed")
                                        .put("body", "Last run was $lastAgentDate. Running catch-up now.")
                                        .put("tab", 2)
                                )
                            )
                        }
                    }
                    runCatching {
                        val agentResStr = appEntry.callAttr("run_agent_daily", dataDir.absolutePath, geminiKey).toString()
                        val agentJson = JSONObject(agentResStr)
                        if (agentJson.optBoolean("ok", false)) {
                            prefs.edit().putString("last_agent_date", todayStr).apply()
                            NotificationHelper.postFromArray(applicationContext, agentJson.optJSONArray("notifications_to_post"))
                            val buysCount = agentJson.optJSONArray("buys")?.length() ?: 0
                            NotificationHelper.postFromArray(
                                applicationContext,
                                org.json.JSONArray().put(
                                    org.json.JSONObject()
                                        .put("title", "🤖 Agent Run Passed")
                                        .put("body", "Completed for $todayStr ($buysCount new buy(s)).")
                                        .put("tab", 2)
                                )
                            )
                            shouldPushDrive = true
                        } else {
                            val errMsg = agentJson.optString("error", "Unknown error")
                            NotificationHelper.postFromArray(
                                applicationContext,
                                org.json.JSONArray().put(
                                    org.json.JSONObject()
                                        .put("title", "❌ Agent Run Failed")
                                        .put("body", errMsg.take(160))
                                        .put("tab", 2)
                                )
                            )
                        }
                    }.onFailure { err ->
                        Log.w(TAG, "CatchupWorker agent run failed: ${err.message}")
                        NotificationHelper.postFromArray(
                            applicationContext,
                            org.json.JSONArray().put(
                                org.json.JSONObject()
                                    .put("title", "❌ Agent Run Failed")
                                    .put("body", (err.message ?: "Execution error").take(160))
                                    .put("tab", 2)
                            )
                        )
                    }
                }

                // 4b. Background Deep AI Sync (2d for Holdings/Agent/Top5, 5d for Favourites; Watchlist on-demand)
                val lastDeepSyncDate = prefs.getString("last_deep_sync_date", "") ?: ""
                if (nowTime.isAfter(LocalTime.of(11, 0)) && lastDeepSyncDate != todayStr && geminiKey.isNotBlank()) {
                    val refreshed = com.vcp.trading.service.GeminiReviewService.syncStaleDeepReviews(
                        applicationContext,
                        geminiKey,
                        maxCount = 6
                    )
                    if (refreshed > 0) {
                        prefs.edit().putString("last_deep_sync_date", todayStr).apply()
                        shouldPushDrive = true
                    }
                }

                // 4. Once-nightly 20:45+ IST News Digest (holdings + Plan/Watchlist critical + 1x/day Gemini batch)
                val lastNightNewsDate = prefs.getString("last_night_news_date", "") ?: ""
                if (nowTime.isAfter(LocalTime.of(20, 45)) && lastNightNewsDate != todayStr) {
                    Log.i(TAG, "CatchupWorker running 9 PM IST Night News Digest...")
                    val nightStr = realMonitor.callAttr(
                        "run_hourly_real_monitor",
                        dataDir.absolutePath,
                        true,
                        true,
                        geminiKey
                    ).toString()
                    val nightJson = JSONObject(nightStr)
                    if (nightJson.optBoolean("ok", false)) {
                        prefs.edit().putString("last_night_news_date", todayStr).apply()
                        val nightAlerts = nightJson.optJSONArray("notifications_to_post")
                        if (nightAlerts != null && nightAlerts.length() > 0) {
                            NotificationHelper.postFromArray(applicationContext, nightAlerts)
                        }
                        shouldPushDrive = true
                    }
                }
            }

            if (shouldPushDrive && DriveSyncManager.isAutoSyncEnabled(applicationContext)) {
                DriveSyncManager.pushDatabaseNow(applicationContext, "hourly_monitor")
            }

            AlarmScheduler.scheduleNextDailyAlarm(applicationContext)
            AlarmScheduler.scheduleNextRealAiAlarm(applicationContext)
            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Error in CatchupWorker: ${e.message}", e)
            Result.retry()
        }
    }
}
