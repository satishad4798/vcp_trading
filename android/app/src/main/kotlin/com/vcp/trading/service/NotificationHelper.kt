package com.vcp.trading.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.vcp.trading.MainActivity
import com.vcp.trading.R
import com.vcp.trading.VcpApp
import org.json.JSONArray
import org.json.JSONObject

object NotificationHelper {

    fun postFromArray(context: Context, arr: JSONArray?) {
        if (arr == null || arr.length() == 0) return
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            postOne(context, item, i)
        }
    }

    fun postOne(context: Context, item: JSONObject, offset: Int = 0) {
        val kind = item.optString("kind", "TOP_PICKS")
        val title = item.optString("title", "VCP Alert")
        val body = item.optString("body", "")
        val symbol = item.optString("symbol", "")
        val tab = item.optInt("tab", 1)

        val baseId = when (kind) {
            "HOLDING_ALERT" -> 2100
            "SWAP_ALERT" -> 2200
            "INTRADAY_MOVE" -> 2300
            "NEWS_ALERT" -> 2400
            "TOP_PICKS" -> 2500
            else -> 2600
        }
        val notifId = baseId + (if (symbol.isNotBlank()) (symbol.hashCode() and 0x7F) else offset)

        postDirect(context, notifId, title, body, tab)
    }

    fun postDirect(context: Context, notifId: Int, title: String, body: String, openTab: Int = 1) {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("open_tab", openTab)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, VcpApp.CHANNEL_ALERTS)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        nm.notify(notifId, notification)
    }
}
