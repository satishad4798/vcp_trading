package com.vcp.trading.service

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

object SecurePrefs {
    private const val TAG = "SecurePrefs"
    private const val ENCRYPTED_NAME = "vcp_secure_prefs"
    private const val LEGACY_NAME = "vcp_prefs"

    private val SECRET_KEYS = listOf(
        "kite_api_key",
        "kite_api_secret",
        "kite_access_token",
        "kite_user_name",
        "kite_token_date",
        "kite_user_id",
        "kite_password",
        "kite_totp_secret",
        "gemini_api_key",
        "drive_sync_secret",
    )

    @Volatile
    private var cached: SharedPreferences? = null

    fun get(context: Context): SharedPreferences {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val appCtx = context.applicationContext
            val enc = try {
                val masterKey = MasterKey.Builder(appCtx)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    appCtx,
                    ENCRYPTED_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } catch (e: Exception) {
                Log.w(TAG, "EncryptedSharedPreferences unavailable, falling back to private prefs: ${e.message}")
                appCtx.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE)
            }
            migrateLegacySecrets(appCtx, enc)
            cached = enc
            return enc
        }
    }

    private fun migrateLegacySecrets(context: Context, enc: SharedPreferences) {
        val legacy = context.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE)
        if (enc === legacy) return

        val legacyEditor = legacy.edit()
        val encEditor = enc.edit()
        var migrated = false
        for (key in SECRET_KEYS) {
            if (legacy.contains(key)) {
                val value = legacy.getString(key, null)
                if (!value.isNullOrEmpty() && enc.getString(key, null).isNullOrEmpty()) {
                    encEditor.putString(key, value)
                }
                legacyEditor.remove(key)
                migrated = true
            }
        }
        if (migrated) {
            encEditor.apply()
            legacyEditor.apply()
        }
    }
}
