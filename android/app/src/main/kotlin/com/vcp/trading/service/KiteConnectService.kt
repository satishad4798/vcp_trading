package com.vcp.trading.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.browser.customtabs.CustomTabsIntent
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
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object KiteConnectService {
    private const val TAG = "KiteConnectService"
    private const val PREFS = "vcp_prefs"
    const val KEY_API_KEY = "kite_api_key"
    const val KEY_API_SECRET = "kite_api_secret"
    const val KEY_ACCESS_TOKEN = "kite_access_token"
    const val KEY_USER_NAME = "kite_user_name"
    const val KEY_TOKEN_DATE = "kite_token_date"
    const val KEY_USER_ID = "kite_user_id"
    const val KEY_PASSWORD = "kite_password"
    const val KEY_TOTP_SECRET = "kite_totp_secret"
    private val IST = ZoneId.of("Asia/Kolkata")

    private fun tradingSessionDateIst(): String {
        val now = ZonedDateTime.now(IST)
        val eff = if (now.hour < 6) now.minusDays(1) else now
        return eff.toLocalDate().toString()
    }

    fun getApiKey(context: Context): String =
        SecurePrefs.get(context).getString(KEY_API_KEY, "")?.trim() ?: ""

    fun getApiSecret(context: Context): String =
        SecurePrefs.get(context).getString(KEY_API_SECRET, "")?.trim() ?: ""

    fun getAccessToken(context: Context): String =
        SecurePrefs.get(context).getString(KEY_ACCESS_TOKEN, "")?.trim() ?: ""

    fun getUserName(context: Context): String =
        SecurePrefs.get(context).getString(KEY_USER_NAME, "")?.trim() ?: ""

    fun getUserId(context: Context): String =
        SecurePrefs.get(context).getString(KEY_USER_ID, "")?.trim() ?: ""

    fun getPassword(context: Context): String =
        SecurePrefs.get(context).getString(KEY_PASSWORD, "") ?: ""

    fun getTotpSecret(context: Context): String =
        SecurePrefs.get(context).getString(KEY_TOTP_SECRET, "")?.trim() ?: ""

    fun hasAutoLoginCredentials(context: Context): Boolean =
        getApiKey(context).isNotBlank() &&
            getApiSecret(context).isNotBlank() &&
            getUserId(context).isNotBlank() &&
            getPassword(context).isNotBlank() &&
            getTotpSecret(context).isNotBlank()

    fun isSessionValidToday(context: Context): Boolean {
        val prefs = SecurePrefs.get(context)
        val tok = prefs.getString(KEY_ACCESS_TOKEN, "").orEmpty()
        val dt = prefs.getString(KEY_TOKEN_DATE, "").orEmpty()
        return tok.isNotBlank() && dt == tradingSessionDateIst()
    }

    fun saveCredentials(context: Context, apiKey: String, apiSecret: String) {
        SecurePrefs.get(context).edit()
            .putString(KEY_API_KEY, apiKey.trim())
            .putString(KEY_API_SECRET, apiSecret.trim())
            .apply()
    }

    fun saveAutoLoginCredentials(context: Context, userId: String, password: String, totpSecret: String) {
        SecurePrefs.get(context).edit()
            .putString(KEY_USER_ID, userId.trim().uppercase())
            .putString(KEY_PASSWORD, password)
            .putString(KEY_TOTP_SECRET, totpSecret.replace(" ", "").trim().uppercase())
            .apply()
    }

    fun clearSession(context: Context) {
        SecurePrefs.get(context).edit()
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
        val uri = Uri.parse("https://kite.zerodha.com/connect/login?v=3&api_key=" + URLEncoder.encode(apiKey, "UTF-8"))
        try {
            val customTabs = CustomTabsIntent.Builder().setShowTitle(true).build()
            customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            customTabs.launchUrl(context, uri)
        } catch (_: Exception) {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
        }
        return Result.success(Unit)
    }

    private fun decodeBase32(input: String): ByteArray {
        val clean = input.uppercase().replace("=", "").replace(" ", "")
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val out = ArrayList<Byte>()
        var buffer = 0
        var bitsLeft = 0
        for (c in clean) {
            val idx = alphabet.indexOf(c)
            if (idx < 0) continue
            buffer = (buffer shl 5) or idx
            bitsLeft += 5
            if (bitsLeft >= 8) {
                out.add(((buffer shr (bitsLeft - 8)) and 0xFF).toByte())
                bitsLeft -= 8
            }
        }
        return out.toByteArray()
    }

    private fun generateTotp(base32Secret: String): String {
        val key = decodeBase32(base32Secret)
        val counter = System.currentTimeMillis() / 1000L / 30L
        val msg = ByteBuffer.allocate(8).putLong(counter).array()
        val mac = Mac.getInstance("HmacSHA1").apply {
            init(SecretKeySpec(key, "HmacSHA1"))
        }
        val hash = mac.doFinal(msg)
        val offset = hash[hash.size - 1].toInt() and 0x0F
        val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
            ((hash[offset + 1].toInt() and 0xFF) shl 16) or
            ((hash[offset + 2].toInt() and 0xFF) shl 8) or
            (hash[offset + 3].toInt() and 0xFF)
        val otp = binary % 1_000_000
        return "%06d".format(otp)
    }

    suspend fun autoLoginIfConfigured(context: Context): Result<String> = withContext(Dispatchers.IO) {
        try {
            val apiKey = getApiKey(context)
            val userId = getUserId(context)
            val password = getPassword(context)
            val totpSecret = getTotpSecret(context)
            if (apiKey.isBlank() || userId.isBlank() || password.isBlank() || totpSecret.isBlank()) {
                return@withContext Result.failure(IllegalStateException("Auto-login credentials not configured."))
            }

            val cookies = mutableMapOf<String, String>()
            fun captureCookies(conn: HttpURLConnection) {
                val hdrs = conn.headerFields["Set-Cookie"] ?: conn.headerFields["set-cookie"] ?: return
                for (h in hdrs) {
                    val kv = h.substringBefore(";").trim()
                    val eq = kv.indexOf('=')
                    if (eq > 0) cookies[kv.substring(0, eq)] = kv.substring(eq + 1)
                }
            }
            fun cookieHeader(): String = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

            // 1. Login with user_id + password
            val loginConn = (URL("https://kite.zerodha.com/api/login").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            OutputStreamWriter(loginConn.outputStream, Charsets.UTF_8).use {
                it.write(formEncode(mapOf("user_id" to userId, "password" to password)))
                it.flush()
            }
            captureCookies(loginConn)
            val loginRaw = (if (loginConn.responseCode in 200..299) loginConn.inputStream else loginConn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val loginJson = JSONObject(loginRaw)
            if (loginJson.optString("status") != "success") {
                return@withContext Result.failure(Exception(loginJson.optString("message", "Kite login failed")))
            }
            val requestId = loginJson.optJSONObject("data")?.optString("request_id").orEmpty()

            // 2. Submit 2FA TOTP
            val totpCode = generateTotp(totpSecret)
            val twofaConn = (URL("https://kite.zerodha.com/api/twofa").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("Cookie", cookieHeader())
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            OutputStreamWriter(twofaConn.outputStream, Charsets.UTF_8).use {
                it.write(
                    formEncode(
                        mapOf(
                            "user_id" to userId,
                            "request_id" to requestId,
                            "twofa_value" to totpCode,
                            "twofa_type" to "totp",
                            "skip_session" to ""
                        )
                    )
                )
                it.flush()
            }
            captureCookies(twofaConn)
            val twofaRaw = (if (twofaConn.responseCode in 200..299) twofaConn.inputStream else twofaConn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val twofaJson = JSONObject(twofaRaw)
            if (twofaJson.optString("status") != "success") {
                return@withContext Result.failure(Exception(twofaJson.optString("message", "Kite TOTP 2FA failed")))
            }

            // 3. Hit OAuth authorize URL and follow redirects until request_token appears
            var nextUrl = "https://kite.zerodha.com/connect/login?v=3&api_key=" + URLEncoder.encode(apiKey, "UTF-8")
            var reqToken = ""
            for (hop in 0 until 6) {
                val c = (URL(nextUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 20_000
                    setRequestProperty("Cookie", cookieHeader())
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                val code = c.responseCode
                captureCookies(c)
                val loc = c.getHeaderField("Location").orEmpty()
                if (loc.contains("request_token=")) {
                    reqToken = Uri.parse(loc).getQueryParameter("request_token").orEmpty()
                    break
                }
                if (code in 300..399 && loc.isNotBlank()) {
                    nextUrl = if (loc.startsWith("http")) loc else "https://kite.zerodha.com$loc"
                } else {
                    break
                }
            }
            if (reqToken.isBlank()) {
                return@withContext Result.failure(Exception("Could not obtain request_token during Kite auto-login"))
            }
            exchangeSessionToken(context, reqToken)
        } catch (e: Exception) {
            Log.e(TAG, "Kite auto-login failed: ${e.message}", e)
            Result.failure(e)
        }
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
            SecurePrefs.get(context).edit()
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
                if (hasAutoLoginCredentials(context)) {
                    autoLoginIfConfigured(context).getOrElse { err ->
                        return@withContext Result.failure(err)
                    }
                } else {
                    return@withContext Result.failure(IllegalStateException("Kite session expired or not logged in. Login in Settings or tap Sync Kite."))
                }
            }
            val apiKey = getApiKey(context)
            val accessToken = getAccessToken(context)

            val holdingsResp = requestKite("GET", "/portfolio/holdings", apiKey, accessToken)
            val holdingsArr = holdingsResp.optJSONArray("data") ?: JSONArray()

            val gttsJson = fetchGttsJson(apiKey, accessToken)
            val tradesJson = fetchTradesJson(apiKey, accessToken)

            val dataDir = VcpApp.getDataDir(context)
            val py = Python.getInstance()
            val appEntry = py.getModule("app_entry")
            val syncStr = appEntry.callAttr(
                "sync_kite_holdings",
                dataDir.absolutePath,
                holdingsArr.toString(),
                gttsJson,
                tradesJson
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

    internal fun roundToTick(price: Double, tick: Double = 0.10): Double {
        if (price <= 0.0 || price.isNaN() || price.isInfinite()) return 0.0
        val snapped = kotlin.math.round(price / tick) * tick
        return String.format(java.util.Locale.US, "%.2f", snapped.coerceAtLeast(tick)).toDouble()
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
                params["price"] = String.format(java.util.Locale.US, "%.2f", roundToTick(price))
            }
            if (orderType.uppercase() in listOf("SL", "SL-M") && triggerPrice > 0) {
                params["trigger_price"] = String.format(java.util.Locale.US, "%.2f", roundToTick(triggerPrice))
            }
            val res = requestKite("POST", "/orders/regular", apiKey, accessToken, params)
            val orderId = res.optJSONObject("data")?.optString("order_id").orEmpty()
            Result.success(orderId)
        } catch (e: Exception) {
            Log.e(TAG, "Kite placeRegularOrder failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    /** Active GTT list as JSON, or "null" when the fetch fails (Python then keeps the last known state). */
    private fun fetchGttsJson(apiKey: String, accessToken: String): String = try {
        requestKite("GET", "/gtt/triggers", apiKey, accessToken).optJSONArray("data")?.toString() ?: "null"
    } catch (e: Exception) {
        Log.w(TAG, "GTT fetch failed: ${e.message}")
        "null"
    }

    /** Same-day executed trades list as JSON, or "null" when unavailable (Python falls back to LTP estimate). */
    private fun fetchTradesJson(apiKey: String, accessToken: String): String = try {
        requestKite("GET", "/trades", apiKey, accessToken).optJSONArray("data")?.toString() ?: "null"
    } catch (e: Exception) {
        Log.w(TAG, "Trades fetch failed: ${e.message}")
        "null"
    }

    /**
     * Sets the single stop-loss GTT for [symbol]: modifies the existing one in place, or creates the first.
     * Python's plan_gtt_update decides from a fresh GTT list. Never creates after a failed check or modify.
     */
    suspend fun upsertGttStop(
        context: Context,
        symbol: String,
        qty: Int,
        stopTrigger: Double,
        lastPrice: Double,
        stopLimit: Double,
        createOnly: Boolean = false
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (!isSessionValidToday(context)) {
                return@withContext Result.failure(IllegalStateException("Kite session expired. Login to Kite first."))
            }
            val gttsJson = fetchGttsJson(getApiKey(context), getAccessToken(context))
            val plan = JSONObject(
                Python.getInstance().getModule("app_entry").callAttr(
                    "plan_gtt_update", VcpApp.getDataDir(context).absolutePath, symbol, lastPrice, gttsJson
                ).toString()
            )
            when (plan.optString("action")) {
                "CREATE" -> placeGttStop(context, symbol, qty, stopTrigger, lastPrice, 0.0, stopLimit)
                "MODIFY" -> if (createOnly) {
                    Result.failure(IllegalStateException("existing GTT kept, use Update GTT to change its qty/stop"))
                } else {
                    modifyGttStop(context, plan.getInt("gtt_id"), symbol, qty, stopTrigger, lastPrice, stopLimit)
                }
                else -> Result.failure(IllegalStateException(plan.optString("error", "GTT check failed")))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Kite upsertGttStop failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun placeGttStop(
        context: Context,
        symbol: String,
        qty: Int,
        stopTrigger: Double,
        lastPrice: Double,
        targetPrice: Double = 0.0,
        stopLimit: Double = 0.0
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (!isSessionValidToday(context)) {
                return@withContext Result.failure(IllegalStateException("Kite session expired. Login to Kite first."))
            }
            val apiKey = getApiKey(context)
            val accessToken = getAccessToken(context)
            val sym = symbol.trim().uppercase()
            val trig = roundToTick(stopTrigger)
            val slLimit = roundToTick(if (stopLimit > 0.0) stopLimit else (trig * 0.995).coerceAtLeast(0.10))
            val targ = roundToTick(targetPrice)
            val ltp = roundToTick(lastPrice)

            val isOco = targ > ltp && targ > trig
            val triggerType = if (isOco) "two-leg" else "single"
            val condition = JSONObject().apply {
                put("exchange", "NSE")
                put("tradingsymbol", sym)
                put("trigger_values", JSONArray().apply {
                    put(trig)
                    if (isOco) put(targ)
                })
                put("last_price", ltp)
            }
            val orders = JSONArray().apply {
                put(JSONObject().apply {
                    put("exchange", "NSE")
                    put("tradingsymbol", sym)
                    put("transaction_type", "SELL")
                    put("quantity", qty)
                    put("order_type", "LIMIT")
                    put("product", "CNC")
                    put("price", slLimit)
                })
                if (isOco) {
                    put(JSONObject().apply {
                        put("exchange", "NSE")
                        put("tradingsymbol", sym)
                        put("transaction_type", "SELL")
                        put("quantity", qty)
                        put("order_type", "LIMIT")
                        put("product", "CNC")
                        put("price", targ)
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
        lastPrice: Double,
        stopLimit: Double = 0.0
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (!isSessionValidToday(context)) {
                return@withContext Result.failure(IllegalStateException("Kite session expired. Login to Kite first."))
            }
            val apiKey = getApiKey(context)
            val accessToken = getAccessToken(context)
            val sym = symbol.trim().uppercase()
            val trig = roundToTick(newStopTrigger)
            val slLimit = roundToTick(if (stopLimit > 0.0) stopLimit else (trig * 0.995).coerceAtLeast(0.10))
            val ltp = roundToTick(lastPrice)

            val condition = JSONObject().apply {
                put("exchange", "NSE")
                put("tradingsymbol", sym)
                put("trigger_values", JSONArray().put(trig))
                put("last_price", ltp)
            }
            val orders = JSONArray().apply {
                put(JSONObject().apply {
                    put("exchange", "NSE")
                    put("tradingsymbol", sym)
                    put("transaction_type", "SELL")
                    put("quantity", qty)
                    put("order_type", "LIMIT")
                    put("product", "CNC")
                    put("price", slLimit)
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
