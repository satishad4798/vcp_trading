package com.vcp.trading.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.chaquo.python.Python
import com.vcp.trading.VcpApp
import com.vcp.trading.sync.DriveSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.ZoneId
import java.time.ZonedDateTime

object KiteConnectService {
    private const val TAG = "KiteConnectService"
    private const val PREFS = "vcp_prefs"
    const val KEY_API_KEY = "kite_api_key"
    const val KEY_API_SECRET = "kite_api_secret"
    const val KEY_ACCESS_TOKEN = "kite_access_token"
    const val KEY_USER_NAME = "kite_user_name"
    const val KEY_TOKEN_DATE = "kite_token_date"
    private val IST = ZoneId.of("Asia/Kolkata")

    private fun tradingSessionDateIst(): String {
        val now = ZonedDateTime.now(IST)
        val eff = if (now.hour < 6) now.minusDays(1) else now
        return eff.toLocalDate().toString()
    }

    fun getApiKey(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_API_KEY, "")?.trim() ?: ""

    fun getApiSecret(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_API_SECRET, "")?.trim() ?: ""

    fun getAccessToken(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ACCESS_TOKEN, "")?.trim() ?: ""

    fun getUserName(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_USER_NAME, "")?.trim() ?: ""

    fun isSessionValidToday(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tok = prefs.getString(KEY_ACCESS_TOKEN, "").orEmpty()
        val dt = prefs.getString(KEY_TOKEN_DATE, "").orEmpty()
        return tok.isNotBlank() && dt == tradingSessionDateIst()
    }

    fun saveCredentials(context: Context, apiKey: String, apiSecret: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_API_KEY, apiKey.trim())
            .putString(KEY_API_SECRET, apiSecret.trim())
            .apply()
    }

    fun clearSession(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_TOKEN_DATE)
            .remove(KEY_USER_NAME)
            .apply()
    }

    fun startOAuthLogin(context: Context): Result<Unit> {
        val apiKey = getApiKey(context)
        if (apiKey.isBlank()) {
            return Result.failure(IllegalArgumentException("Enter your Kite API Key in Settings first."))
        }
        val url = "https://kite.zerodha.com/connect/login?v=3&api_key=" + URLEncoder.encode(apiKey, "UTF-8")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.startActivity(intent)
        return Result.success(Unit)
    }

    private fun sha256Hex(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun formEncode(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) ->
            URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
        }

    private fun requestKite(
        method: String,
        endpoint: String,
        apiKey: String,
        accessToken: String = "",
        formParams: Map<String, String>? = null
    ): JSONObject {
        val url = URL("https://api.kite.trade$endpoint")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 25_000
            setRequestProperty("X-Kite-Version", "3")
            setRequestProperty("Accept", "application/json")
            if (accessToken.isNotBlank()) {
                setRequestProperty("Authorization", "token $apiKey:$accessToken")
            }
            if (formParams != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
        }
        if (formParams != null) {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { w ->
                w.write(formEncode(formParams))
                w.flush()
            }
        }
        val code = conn.responseCode
        val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        val parsed = try { JSONObject(raw) } catch (_: Exception) { JSONObject().put("message", raw) }
        if (code !in 200..299 || parsed.optString("status") == "error") {
            val msg = parsed.optString("message").ifBlank { "Kite HTTP $code" }
            throw RuntimeException(msg)
        }
        return parsed
    }

    suspend fun exchangeSessionToken(context: Context, requestToken: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val apiKey = getApiKey(context)
            val apiSecret = getApiSecret(context)
            if (apiKey.isBlank() || apiSecret.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("Kite API Key / Secret missing in Settings."))
            }
            val checksum = sha256Hex(apiKey + requestToken.trim() + apiSecret)
            val res = requestKite(
                method = "POST",
                endpoint = "/session/token",
                apiKey = apiKey,
                formParams = mapOf(
                    "api_key" to apiKey,
                    "request_token" to requestToken.trim(),
                    "checksum" to checksum
                )
            )
            val data = res.optJSONObject("data")
                ?: return@withContext Result.failure(Exception("Missing data in Kite session response"))
            val token = data.optString("access_token")
            val userName = data.optString("user_name").ifBlank { data.optString("user_id") }
            if (token.isBlank()) {
                return@withContext Result.failure(Exception("Empty access_token from Kite"))
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_ACCESS_TOKEN, token)
                .putString(KEY_USER_NAME, userName)
                .putString(KEY_TOKEN_DATE, tradingSessionDateIst())
                .apply()
            Result.success(userName)
        } catch (e: Exception) {
            Log.e(TAG, "Kite session exchange failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun syncHoldingsToDb(context: Context): Result<JSONObject> = withContext(Dispatchers.IO) {
        try {
            if (!isSessionValidToday(context)) {
                return@withContext Result.failure(IllegalStateException("Kite session expired or not logged in. Login in Settings or tap Sync Kite."))
            }
            val apiKey = getApiKey(context)
            val accessToken = getAccessToken(context)

            val holdingsResp = requestKite("GET", "/portfolio/holdings", apiKey, accessToken)
            val holdingsArr = holdingsResp.optJSONArray("data") ?: JSONArray()

            val gttsArr = try {
                requestKite("GET", "/gtt/triggers", apiKey, accessToken).optJSONArray("data") ?: JSONArray()
            } catch (e: Exception) {
                Log.w(TAG, "Optional GTT fetch skipped: ${e.message}")
                JSONArray()
            }

            val dataDir = VcpApp.getDataDir(context)
            val py = Python.getInstance()
            val appEntry = py.getModule("app_entry")
            val syncStr = appEntry.callAttr(
                "sync_kite_holdings",
                dataDir.absolutePath,
                holdingsArr.toString(),
                gttsArr.toString()
            ).toString()
            val syncJson = JSONObject(syncStr)
            if (!syncJson.optBoolean("success", false)) {
                return@withContext Result.failure(Exception(syncJson.optString("error", "Sync failed")))
            }
            DriveSyncManager.pushIfEnabledAsync(context, "kite_sync")
            Result.success(syncJson)
        } catch (e: Exception) {
            Log.e(TAG, "Kite syncHoldings failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun placeRegularOrder(
        context: Context,
        symbol: String,
        transactionType: String,
        qty: Int,
        orderType: String,
        price: Double = 0.0,
        triggerPrice: Double = 0.0
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (!isSessionValidToday(context)) {
                return@withContext Result.failure(IllegalStateException("Kite session expired. Login to Kite first."))
            }
            val apiKey = getApiKey(context)
            val accessToken = getAccessToken(context)
            val params = mutableMapOf(
                "exchange" to "NSE",
                "tradingsymbol" to symbol.trim().uppercase(),
                "transaction_type" to transactionType.uppercase(),
                "quantity" to qty.toString(),
                "product" to "CNC",
                "order_type" to orderType.uppercase(),
                "validity" to "DAY"
            )
            if (orderType.uppercase() in listOf("LIMIT", "SL") && price > 0) {
                params["price"] = String.format("%.2f", price)
            }
            if (orderType.uppercase() in listOf("SL", "SL-M") && triggerPrice > 0) {
                params["trigger_price"] = String.format("%.2f", triggerPrice)
            }
            val res = requestKite("POST", "/orders/regular", apiKey, accessToken, params)
            val orderId = res.optJSONObject("data")?.optString("order_id").orEmpty()
            Result.success(orderId)
        } catch (e: Exception) {
            Log.e(TAG, "Kite placeRegularOrder failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun placeGttStop(
        context: Context,
        symbol: String,
        qty: Int,
        stopTrigger: Double,
        lastPrice: Double,
        targetPrice: Double = 0.0
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (!isSessionValidToday(context)) {
                return@withContext Result.failure(IllegalStateException("Kite session expired. Login to Kite first."))
            }
            val apiKey = getApiKey(context)
            val accessToken = getAccessToken(context)
            val sym = symbol.trim().uppercase()
            val slLimit = (stopTrigger * 0.995).coerceAtLeast(0.05)

            val isOco = targetPrice > lastPrice && targetPrice > stopTrigger
            val triggerType = if (isOco) "two-leg" else "single"
            val condition = JSONObject().apply {
                put("exchange", "NSE")
                put("tradingsymbol", sym)
                put("trigger_values", JSONArray().apply {
                    put(String.format("%.2f", stopTrigger).toDouble())
                    if (isOco) put(String.format("%.2f", targetPrice).toDouble())
                })
                put("last_price", String.format("%.2f", lastPrice).toDouble())
            }
            val orders = JSONArray().apply {
                put(JSONObject().apply {
                    put("exchange", "NSE")
                    put("tradingsymbol", sym)
                    put("transaction_type", "SELL")
                    put("quantity", qty)
                    put("order_type", "LIMIT")
                    put("product", "CNC")
                    put("price", String.format("%.2f", slLimit).toDouble())
                })
                if (isOco) {
                    put(JSONObject().apply {
                        put("exchange", "NSE")
                        put("tradingsymbol", sym)
                        put("transaction_type", "SELL")
                        put("quantity", qty)
                        put("order_type", "LIMIT")
                        put("product", "CNC")
                        put("price", String.format("%.2f", targetPrice).toDouble())
                    })
                }
            }
            val res = requestKite(
                "POST",
                "/gtt/triggers",
                apiKey,
                accessToken,
                mapOf(
                    "type" to triggerType,
                    "condition" to condition.toString(),
                    "orders" to orders.toString()
                )
            )
            val triggerId = res.optJSONObject("data")?.optInt("trigger_id", 0) ?: 0
            Result.success(triggerId)
        } catch (e: Exception) {
            Log.e(TAG, "Kite placeGttStop failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun modifyGttStop(
        context: Context,
        gttId: Int,
        symbol: String,
        qty: Int,
        newStopTrigger: Double,
        lastPrice: Double
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (!isSessionValidToday(context)) {
                return@withContext Result.failure(IllegalStateException("Kite session expired. Login to Kite first."))
            }
            val apiKey = getApiKey(context)
            val accessToken = getAccessToken(context)
            val sym = symbol.trim().uppercase()
            val slLimit = (newStopTrigger * 0.995).coerceAtLeast(0.05)

            val condition = JSONObject().apply {
                put("exchange", "NSE")
                put("tradingsymbol", sym)
                put("trigger_values", JSONArray().put(String.format("%.2f", newStopTrigger).toDouble()))
                put("last_price", String.format("%.2f", lastPrice).toDouble())
            }
            val orders = JSONArray().apply {
                put(JSONObject().apply {
                    put("exchange", "NSE")
                    put("tradingsymbol", sym)
                    put("transaction_type", "SELL")
                    put("quantity", qty)
                    put("order_type", "LIMIT")
                    put("product", "CNC")
                    put("price", String.format("%.2f", slLimit).toDouble())
                })
            }
            val res = requestKite(
                "PUT",
                "/gtt/triggers/$gttId",
                apiKey,
                accessToken,
                mapOf(
                    "type" to "single",
                    "condition" to condition.toString(),
                    "orders" to orders.toString()
                )
            )
            val triggerId = res.optJSONObject("data")?.optInt("trigger_id", gttId) ?: gttId
            Result.success(triggerId)
        } catch (e: Exception) {
            Log.e(TAG, "Kite modifyGttStop failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    fun buildKiteBasketJson(
        symbol: String,
        transactionType: String,
        qty: Int,
        orderType: String,
        price: Double,
        triggerPrice: Double = 0.0
    ): String {
        val obj = JSONObject().apply {
            put("variety", "regular")
            put("exchange", "NSE")
            put("tradingsymbol", symbol.trim().uppercase())
            put("transaction_type", transactionType.uppercase())
            put("order_type", orderType.uppercase())
            put("product", "CNC")
            put("quantity", qty)
            if (orderType.uppercase() in listOf("LIMIT", "SL") && price > 0) {
                put("price", String.format("%.2f", price).toDouble())
            }
            if (orderType.uppercase() in listOf("SL", "SL-M") && triggerPrice > 0) {
                put("trigger_price", String.format("%.2f", triggerPrice).toDouble())
            }
        }
        return JSONArray().put(obj).toString()
    }
}
