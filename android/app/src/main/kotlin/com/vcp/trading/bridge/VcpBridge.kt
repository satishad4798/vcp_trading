package com.vcp.trading.bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.service.GeminiReviewService
import com.vcp.trading.service.NotificationHelper
import com.vcp.trading.service.SecurePrefs
import com.vcp.trading.service.TradingService
import com.vcp.trading.sync.DriveSyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class VcpBridge(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onRefreshNeeded: () -> Unit
) {
    fun notifyRefresh() {
        onRefreshNeeded()
    }

    @JavascriptInterface
    fun runToday() {
        scope.launch(Dispatchers.Main) {
            Toast.makeText(context, "Starting VCP daily run...", Toast.LENGTH_SHORT).show()
            val intent = Intent(context, TradingService::class.java).apply {
                action = TradingService.ACTION_EXECUTE_DAILY_RUN
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    @JavascriptInterface
    fun aiReview() = aiReview("")

    fun aiReview(symbolsCsv: String = "", onFinished: (() -> Unit)? = null) {
        val apiKey = SecurePrefs.get(context).getString("gemini_api_key", "") ?: ""
        val targetLabel = if (symbolsCsv.isBlank()) "Actionable Plan" else symbolsCsv

        if (apiKey.isNotBlank()) {
            scope.launch(Dispatchers.Main) {
                Toast.makeText(context, "Running Gemini AI review on $targetLabel...", Toast.LENGTH_SHORT).show()
                val result = GeminiReviewService.runReview(context, apiKey, symbolsCsv)
                result.onSuccess { count ->
                    Toast.makeText(context, "AI review recorded $count grade(s)!", Toast.LENGTH_LONG).show()
                    onRefreshNeeded()
                    onFinished?.invoke()
                }.onFailure { err ->
                    Toast.makeText(context, "Review failed: ${err.message}", Toast.LENGTH_LONG).show()
                    onFinished?.invoke()
                }
            }
        } else {
            exportPromptAndShare(symbolsCsv)
            onFinished?.invoke()
        }
    }

    fun realHoldingsAiReview(symbolsCsv: String = "", onFinished: (() -> Unit)? = null) {
        val apiKey = SecurePrefs.get(context).getString("gemini_api_key", "") ?: ""
        if (apiKey.isNotBlank()) {
            scope.launch(Dispatchers.Main) {
                Toast.makeText(context, "Running Gemini AI review on active Real Holdings...", Toast.LENGTH_SHORT).show()
                val result = GeminiReviewService.runRealHoldingsReview(context, apiKey, symbolsCsv, postNotifications = true)
                result.onSuccess { count ->
                    Toast.makeText(
                        context,
                        if (count > 0) "Real Holdings AI review saved ($count)!" else "No open Real Trades to review.",
                        Toast.LENGTH_LONG
                    ).show()
                    onRefreshNeeded()
                    onFinished?.invoke()
                }.onFailure { err ->
                    Toast.makeText(context, "Real AI Review failed: ${err.message}", Toast.LENGTH_LONG).show()
                    onFinished?.invoke()
                }
            }
        } else {
            exportRealPromptAndShare(symbolsCsv)
            onFinished?.invoke()
        }
    }

    fun exportRealPromptAndShare(symbolsCsv: String = "") {
        scope.launch(Dispatchers.IO) {
            try {
                val dataDir = VcpApp.getDataDir(context)
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                val prompt = appEntry.callAttr("export_real_ai_prompt", dataDir.absolutePath, symbolsCsv).toString()
                withContext(Dispatchers.Main) {
                    if (prompt.isBlank()) {
                        Toast.makeText(context, "No open Real Trades to review.", Toast.LENGTH_SHORT).show()
                        return@withContext
                    }
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("VCP Real Holdings AI Prompt", prompt))
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, prompt)
                        putExtra(Intent.EXTRA_TITLE, "VCP Real Holdings AI Prompt")
                    }
                    val chooser = Intent.createChooser(shareIntent, "Share Real Holdings prompt to Claude or Gemini").apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    context.startActivity(chooser)
                    Toast.makeText(context, "Prompt copied! Paste to Claude & tap Paste Review in Real Trades.", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    @JavascriptInterface
    fun exportPromptAndShare() = exportPromptAndShare("")

    fun exportPromptAndShare(symbolsCsv: String = "") {
        scope.launch(Dispatchers.IO) {
            try {
                val dataDir = VcpApp.getDataDir(context)
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                val prompt = appEntry.callAttr("export_ai_prompt", dataDir.absolutePath, symbolsCsv).toString()

                withContext(Dispatchers.Main) {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("VCP AI Review Prompt", prompt))

                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, prompt)
                        putExtra(Intent.EXTRA_TITLE, "VCP AI Review Prompt")
                    }
                    val chooser = Intent.createChooser(shareIntent, "Share prompt to Claude or Gemini").apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    context.startActivity(chooser)
                    Toast.makeText(context, "Prompt copied to clipboard!", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Failed to export prompt: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun deepAiAnalyzeStock(symbol: String, onFinished: (Result<JSONObject>) -> Unit) {
        scope.launch(Dispatchers.Main) {
            val apiKey = SecurePrefs.get(context).getString("gemini_api_key", "") ?: ""
            if (apiKey.isBlank()) {
                exportDeepPromptAndShare(symbol)
                onFinished(Result.failure(IllegalArgumentException("Gemini API key missing — Deep AI prompt copied to clipboard instead.")))
                return@launch
            }
            Toast.makeText(context, "Running Deep AI research for $symbol…", Toast.LENGTH_SHORT).show()
            val res = GeminiReviewService.runDeepStockReview(context, apiKey, symbol)
            res.onSuccess {
                onRefreshNeeded()
                Toast.makeText(context, "Deep AI analysis ready for $symbol!", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(context, "Deep AI failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
            onFinished(res)
        }
    }

    fun exportDeepPromptAndShare(symbol: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val dataDir = VcpApp.getDataDir(context)
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                val prompt = appEntry.callAttr("export_deep_ai_prompt", dataDir.absolutePath, symbol).toString()
                withContext(Dispatchers.Main) {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("VCP Deep AI Prompt ($symbol)", prompt))
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, prompt)
                        putExtra(Intent.EXTRA_TITLE, "VCP Deep AI Prompt ($symbol)")
                    }
                    val chooser = Intent.createChooser(shareIntent, "Share Deep AI prompt for $symbol").apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    context.startActivity(chooser)
                    Toast.makeText(context, "Deep AI prompt copied for $symbol!", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Failed to export Deep AI prompt: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun recordManualAiReview(reviewText: String, onDone: (Boolean, String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            try {
                val dataDir = VcpApp.getDataDir(context)
                val py = Python.getInstance()
                val appEntry = py.getModule("app_entry")
                val res = JSONObject(appEntry.callAttr("record_ai_review", dataDir.absolutePath, reviewText).toString())
                val ok = res.optBoolean("success", false)
                if (ok) {
                    DriveSyncManager.pushIfEnabledAsync(context, "ai_review_manual")
                    withContext(Dispatchers.Main) {
                        onRefreshNeeded()
                        onDone(true, "Recorded ${res.optInt("recorded_count", 0)} AI grade(s)!")
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        onDone(false, res.optString("error", "Could not parse JSON review"))
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onDone(false, e.message ?: "Error recording review")
                }
            }
        }
    }

    fun runAgentDaily(onDone: (Boolean, String) -> Unit) {
        val apiKey = SecurePrefs.get(context).getString("gemini_api_key", "") ?: ""
        scope.launch(Dispatchers.IO) {
            try {
                val dataDir = VcpApp.getDataDir(context)
                val res = JSONObject(
                    Python.getInstance().getModule("app_entry")
                        .callAttr("run_agent_daily", dataDir.absolutePath, apiKey).toString()
                )
                if (res.optBoolean("ok", false)) {
                    val todayStr = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).toLocalDate().toString()
                    context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE).edit().putString("last_agent_date", todayStr).apply()
                    NotificationHelper.postFromArray(context, res.optJSONArray("notifications_to_post"))
                    DriveSyncManager.pushIfEnabledAsync(context, "agent_cycle")
                    val src = res.optString("decision_source", "LOCAL_HEURISTIC")
                    val srcLabel = if (src == "GEMINI_AI") "🤖 Gemini AI" else "⚙️ Local Heuristic"
                    val summary = res.optString("summary", "Agent cycle complete")
                    val toastMsg = if (summary.startsWith("[")) summary else "$srcLabel: $summary"
                    withContext(Dispatchers.Main) {
                        onRefreshNeeded()
                        onDone(true, toastMsg)
                    }
                } else {
                    withContext(Dispatchers.Main) { onDone(false, res.optString("error", "Agent run failed")) }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onDone(false, e.message ?: "Agent error") }
            }
        }
    }

    fun copyAgentPrompt() {
        scope.launch(Dispatchers.IO) {
            try {
                val dataDir = VcpApp.getDataDir(context)
                val prompt = Python.getInstance().getModule("app_entry")
                    .callAttr("export_agent_prompt_text", dataDir.absolutePath).toString()
                withContext(Dispatchers.Main) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("VCP Agent Prompt", prompt))
                    Toast.makeText(context, "Agent prompt copied! Paste into Claude Code / LLM.", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Copy failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun applyAgentResponse(responseText: String, onDone: (Boolean, String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            try {
                val dataDir = VcpApp.getDataDir(context)
                val res = JSONObject(
                    Python.getInstance().getModule("app_entry")
                        .callAttr("apply_agent_prompt_response", dataDir.absolutePath, responseText).toString()
                )
                if (res.optBoolean("ok", false)) {
                    val todayStr = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).toLocalDate().toString()
                    context.getSharedPreferences("vcp_prefs", Context.MODE_PRIVATE).edit().putString("last_agent_date", todayStr).apply()
                    NotificationHelper.postFromArray(context, res.optJSONArray("notifications_to_post"))
                    DriveSyncManager.pushIfEnabledAsync(context, "agent_apply")
                    withContext(Dispatchers.Main) {
                        onRefreshNeeded()
                        onDone(true, res.optString("summary", "Agent response applied!"))
                    }
                } else {
                    withContext(Dispatchers.Main) { onDone(false, res.optString("error", "Invalid agent JSON")) }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onDone(false, e.message ?: "Apply failed") }
            }
        }
    }

    fun resetAgentBook(onDone: (Boolean, String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            try {
                val dataDir = VcpApp.getDataDir(context)
                val res = JSONObject(
                    Python.getInstance().getModule("app_entry")
                        .callAttr("reset_agent_book", dataDir.absolutePath).toString()
                )
                DriveSyncManager.pushIfEnabledAsync(context, "agent_reset")
                withContext(Dispatchers.Main) {
                    onRefreshNeeded()
                    onDone(res.optBoolean("ok", true), "Agent Book reset to ₹10,00,000 baseline.")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onDone(false, e.message ?: "Reset failed") }
            }
        }
    }

    fun deletePostExitTracking(trackId: Int, onDone: (Boolean) -> Unit = {}) {
        scope.launch(Dispatchers.IO) {
            try {
                val dataDir = VcpApp.getDataDir(context)
                Python.getInstance().getModule("app_entry")
                    .callAttr("delete_post_exit_tracking", dataDir.absolutePath, trackId)
                DriveSyncManager.pushIfEnabledAsync(context, "post_exit_delete")
                withContext(Dispatchers.Main) {
                    onRefreshNeeded()
                    onDone(true)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onDone(false) }
            }
        }
    }
}
