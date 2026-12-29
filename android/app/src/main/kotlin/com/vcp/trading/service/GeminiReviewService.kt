package com.vcp.trading.service

import android.content.Context
import android.util.Log
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.sync.DriveSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object GeminiReviewService {
    private const val TAG = "GeminiReviewService"
    private val HIGH_STAKES_MODELS = listOf(
        "gemini-helium",
        "gemini-3.6-flash",
        "gemini-3.7-flash",
        "gemini-3.8-flash",
        "gemini-3.5-flash",
        "gemini-flash-latest",
        "gemini-3.5-flash-lite",
        "gemini-flash-lite-latest",
    )
    private val FAST_VOLUME_MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-flash-lite-latest",
        "gemini-3.6-flash",
        "gemini-3.5-flash",
        "gemini-flash-latest",
    )
    private val modelCooldownUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun callGemini(model: String, apiKey: String, prompt: String, useSearch: Boolean): Pair<Int, String> {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json")
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 90_000
        }

        val requestBody = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", prompt))
                    })
                })
            })
            if (useSearch) {
                put("tools", JSONArray().apply {
                    put(JSONObject().put("google_search", JSONObject()))
                })
            }
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
                put("maxOutputTokens", 4096)
            })
        }

        OutputStreamWriter(conn.outputStream).use { writer ->
            writer.write(requestBody.toString())
            writer.flush()
        }

        val code = conn.responseCode
        val stream = if (code == 200) conn.inputStream else conn.errorStream
        val body = stream?.let { BufferedReader(InputStreamReader(it)).readText() } ?: ""
        return code to body
    }

    private fun extractResponseText(responseBody: String): String {
        val jsonResponse = JSONObject(responseBody)
        val parts = jsonResponse.getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            if (!part.optBoolean("thought", false)) {
                val t = part.optString("text", "")
                if (t.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(t)
                }
            }
        }
        return sb.toString().trim()
    }

    private fun executePromptWithFallback(
        apiKey: String,
        prompt: String,
        models: List<String> = FAST_VOLUME_MODELS
    ): Result<String> {
        var extractedText: String? = null
        var lastCode = 0
        var lastErr = ""
        val nowMs = System.currentTimeMillis()
        outer@ for (useSearch in listOf(true, false)) {
            for (model in models) {
                val coolUntil = modelCooldownUntilMs[model] ?: 0L
                if (coolUntil > nowMs) continue
                val (code, body) = callGemini(model, apiKey, prompt, useSearch)
                if (code == 200) {
                    val candidateText = runCatching { extractResponseText(body) }.getOrDefault("")
                    if (candidateText.isNotBlank()) {
                        extractedText = candidateText
                        break@outer
                    }
                    lastCode = 200
                    lastErr = "Empty text from $model"
                    Log.w(TAG, "Model $model (search=$useSearch) returned empty text, trying fallback")
                    continue
                }
                if (code == 429 || code == 503) {
                    modelCooldownUntilMs[model] = System.currentTimeMillis() + 5 * 60_000L
                }
                lastCode = code
                lastErr = body
                Log.w(TAG, "Model $model (search=$useSearch) failed ($code)")
                if (code !in listOf(400, 403, 404, 429, 503)) break@outer
            }
        }
        return if (extractedText != null) {
            Result.success(extractedText)
        } else {
            Result.failure(Exception("Gemini API error ($lastCode): $lastErr"))
        }
    }

    suspend fun runReview(context: Context, apiKey: String, symbolsCsv: String = ""): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (apiKey.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("Gemini API key is missing. Add it in Settings."))
            }

            val dataDir = VcpApp.getDataDir(context)
            val py = Python.getInstance()
            val appEntry = py.getModule("app_entry")

            // 1. Get the prompt for Actionable Plan shortlist (or specific single stock)
            val prompt = appEntry.callAttr("export_ai_prompt", dataDir.absolutePath, symbolsCsv).toString()

            // 2. Call Google AI Studio Gemini API (Flash-Lite first for Plan Review)
            val text = executePromptWithFallback(apiKey, prompt, FAST_VOLUME_MODELS).getOrElse {
                return@withContext Result.failure(it)
            }

            // 3. Record grades into SQLite via Python
            val recordResultStr = appEntry.callAttr("record_ai_review", dataDir.absolutePath, text).toString()
            val recordJson = JSONObject(recordResultStr)
            val success = recordJson.optBoolean("success", false)
            val count = recordJson.optInt("recorded_count", 0)

            if (success) {
                DriveSyncManager.pushIfEnabledAsync(context, "ai_review")
                Result.success(count)
            } else {
                Result.failure(Exception(recordJson.optString("error", "Failed to parse and record review")))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Gemini review failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun runRealHoldingsReview(
        context: Context,
        apiKey: String,
        symbolsCsv: String = "",
        postNotifications: Boolean = true
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (apiKey.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("Gemini API key is missing. Add it in Settings."))
            }

            val dataDir = VcpApp.getDataDir(context)
            val py = Python.getInstance()
            val appEntry = py.getModule("app_entry")

            val prompt = appEntry.callAttr("export_real_ai_prompt", dataDir.absolutePath, symbolsCsv).toString()
            if (prompt.isBlank()) {
                return@withContext Result.success(0)
            }

            val text = executePromptWithFallback(apiKey, prompt, HIGH_STAKES_MODELS).getOrElse {
                return@withContext Result.failure(it)
            }

            val recordResultStr = appEntry.callAttr("record_real_ai_review", dataDir.absolutePath, text).toString()
            val recordJson = JSONObject(recordResultStr)
            val success = recordJson.optBoolean("success", false)
            val count = recordJson.optInt("recorded_count", 0)

            if (success) {
                if (postNotifications) {
                    NotificationHelper.postFromArray(context, recordJson.optJSONArray("notifications_to_post"))
                }
                DriveSyncManager.pushIfEnabledAsync(context, "real_ai_review")
                Result.success(count)
            } else {
                Result.failure(Exception(recordJson.optString("error", "Failed to record real holdings review")))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Real holdings AI review failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun runDeepStockReview(
        context: Context,
        apiKey: String,
        symbol: String
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        try {
            if (apiKey.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("Gemini API key is missing. Add it in Settings."))
            }
            val cleanSym = symbol.trim().uppercase()
            if (cleanSym.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("Stock symbol is required."))
            }

            val dataDir = VcpApp.getDataDir(context)
            val py = Python.getInstance()
            val appEntry = py.getModule("app_entry")

            val prompt = appEntry.callAttr("export_deep_ai_prompt", dataDir.absolutePath, cleanSym).toString()
            if (prompt.isBlank()) {
                return@withContext Result.failure(Exception("Could not build Deep AI prompt for $cleanSym"))
            }

            val text = executePromptWithFallback(apiKey, prompt, FAST_VOLUME_MODELS).getOrElse {
                return@withContext Result.failure(it)
            }

            val recordResultStr = appEntry.callAttr("record_deep_ai_review", dataDir.absolutePath, cleanSym, text).toString()
            val recordJson = JSONObject(recordResultStr)
            if (recordJson.optBoolean("success", false)) {
                DriveSyncManager.pushIfEnabledAsync(context, "deep_ai_review")
                Result.success(recordJson.optJSONObject("review") ?: recordJson)
            } else {
                Result.failure(Exception(recordJson.optString("error", "Failed to parse Deep AI review")))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Deep AI stock review failed for $symbol: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun syncStaleDeepReviews(
        context: Context,
        apiKey: String,
        maxCount: Int = 6
    ): Int = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext 0
        var refreshed = 0
        try {
            val dataDir = VcpApp.getDataDir(context)
            val appEntry = Python.getInstance().getModule("app_entry")
            val targetsJson = JSONObject(appEntry.callAttr("get_stale_deep_ai_targets", dataDir.absolutePath, maxCount).toString())
            val targets = targetsJson.optJSONArray("targets") ?: return@withContext 0
            for (i in 0 until targets.length()) {
                val sym = targets.optJSONObject(i)?.optString("symbol", "") ?: ""
                if (sym.isBlank()) continue
                val res = runDeepStockReview(context, apiKey, sym)
                if (res.isSuccess) {
                    refreshed++
                } else {
                    val msg = res.exceptionOrNull()?.message ?: ""
                    Log.w(TAG, "Background Deep AI sync stopped on $sym: $msg")
                    if (msg.contains("429") || msg.contains("503")) break
                }
                if (i + 1 < targets.length()) {
                    kotlinx.coroutines.delay(4_500L)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Background Deep AI sync error: ${e.message}")
        }
        refreshed
    }
}
