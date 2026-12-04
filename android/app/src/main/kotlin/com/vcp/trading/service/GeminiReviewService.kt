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
    private val MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.5-flash",
        "gemini-flash-latest",
        "gemini-flash-lite-latest",
        "gemini-2.5-flash-lite",
    )

    private fun callGemini(model: String, apiKey: String, prompt: String): Pair<Int, String> {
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
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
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

            // 2. Call Google AI Studio Gemini API with fallback across active models
            var responseText: String? = null
            var lastCode = 0
            var lastErr = ""
            for (model in MODELS) {
                val (code, body) = callGemini(model, apiKey, prompt)
                if (code == 200) {
                    responseText = body
                    break
                }
                lastCode = code
                lastErr = body
                Log.w(TAG, "Model $model failed ($code), trying fallback")
                if (code !in listOf(404, 429, 503)) break
            }
            if (responseText == null) {
                return@withContext Result.failure(Exception("Gemini API error ($lastCode): $lastErr"))
            }

            val jsonResponse = JSONObject(responseText)
            val candidate = jsonResponse.getJSONArray("candidates").getJSONObject(0)
            val content = candidate.getJSONObject("content")
            val text = content.getJSONArray("parts").getJSONObject(0).getString("text")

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
}
