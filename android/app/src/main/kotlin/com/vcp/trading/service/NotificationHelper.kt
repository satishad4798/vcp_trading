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
    private const val GROUP_NEGATIVE = "vcp_group_negative"
    private const val GROUP_REAL_AI = "vcp_group_real_ai"
    private const val GROUP_AGENT = "vcp_group_agent"
    private const val GROUP_POSITIVE = "vcp_group_positive"

    private const val SUMMARY_ID_NEGATIVE = 9101
    private const val SUMMARY_ID_REAL_AI = 9102
    private const val SUMMARY_ID_POSITIVE = 9103
    private const val SUMMARY_ID_AGENT = 9104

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
        val category = item.optString("category", "")
        val explicitGroup = item.optString("group", "")
        val tab = item.optInt("tab", 1)

        val baseId = when (kind) {
            "HOLDING_ALERT" -> 2100
            "SWAP_ALERT" -> 2200
            "INTRADAY_MOVE" -> 2300
            "NEWS_ALERT" -> 2400
            "TOP_PICKS" -> 2500
            "REAL_AI_REVIEW" -> 2700
            "NEGATIVE_ALERT" -> 2800
            "AGENT_TRADE" -> 2900
            else -> 2600
        }
        val notifId = baseId + (if (symbol.isNotBlank()) (symbol.hashCode() and 0x7F) else offset)

        val isNegative = explicitGroup == "negative" ||
            kind == "NEGATIVE_ALERT" ||
            category in listOf("SELL", "LOSS_MOVE", "NEG_NEWS")
        val isRealAi = explicitGroup == "real_ai" ||
            kind == "REAL_AI_REVIEW" ||
            category == "REAL_AI"
        val isAgent = explicitGroup == "agent" ||
            kind == "AGENT_TRADE" ||
            category == "AGENT_TRADE"

        val (channelId, groupKey, summaryId, summaryTitle) = when {
            isNegative -> Quad(
                VcpApp.CHANNEL_NEGATIVE_ALERTS,
                GROUP_NEGATIVE,
                SUMMARY_ID_NEGATIVE,
                "🚨 Negative Alerts & Risk News"
            )
            isAgent -> Quad(
                VcpApp.CHANNEL_ALERTS,
                GROUP_AGENT,
                SUMMARY_ID_AGENT,
                "🤖 Autonomous Agent Trades"
            )
            isRealAi -> Quad(
                VcpApp.CHANNEL_AI_REVIEWS,
                GROUP_REAL_AI,
                SUMMARY_ID_REAL_AI,
                "🤖 Real Holdings AI Reviews"
            )
            else -> Quad(
                VcpApp.CHANNEL_ALERTS,
                GROUP_POSITIVE,
                SUMMARY_ID_POSITIVE,
                "📈 VCP Picks & Gains"
            )
        }

        postDirect(context, notifId, title, body, tab, channelId, groupKey, summaryId, summaryTitle, symbol, category)
    }

    private data class Quad(
        val channelId: String,
        val groupKey: String,
        val summaryId: Int,
        val summaryTitle: String
    )

    fun postDirect(
        context: Context,
        notifId: Int,
        title: String,
        body: String,
        openTab: Int = 0,
        channelId: String = VcpApp.CHANNEL_ALERTS,
        groupKey: String = GROUP_POSITIVE,
        summaryId: Int = SUMMARY_ID_POSITIVE,
        summaryTitle: String = "📈 VCP Picks & Gains",
        symbol: String = "",
        category: String = ""
    ) {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("open_tab", openTab)
            putExtra("notif_title", title)
            putExtra("notif_body", body)
            putExtra("notif_symbol", symbol)
            putExtra("notif_category", category)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notifBuilder = NotificationCompat.Builder(context, channelId)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setGroup(groupKey)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)

        val isSingleStock = symbol.isNotBlank() &&
            symbol != "null" &&
            symbol.uppercase() !in setOf("SYSTEM", "SYNC", "MACRO", "ALL") &&
            symbol.trim().matches(Regex("^[A-Za-z0-9._&-]{1,20}$"))
        if (isSingleStock) {
            val tvIntent = Intent(
                Intent.ACTION_VIEW,
                android.net.Uri.parse(com.vcp.trading.ui.tradingViewChartUrl(symbol))
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val tvPending = PendingIntent.getActivity(
                context,
                notifId + 10000,
                tvIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            notifBuilder.addAction(0, "TV Chart", tvPending)

            if (com.vcp.trading.ui.isKiteChartEnabled(context)) {
                val kiteIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("kite://home")).apply {
                    setPackage("com.zerodha.kite3")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val kitePending = PendingIntent.getActivity(
                    context,
                    notifId + 20000,
                    kiteIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                notifBuilder.addAction(0, "Kite", kitePending)
            }
        }

        val notification = notifBuilder.build()

        val summaryNotification = NotificationCompat.Builder(context, channelId)
            .setContentTitle(summaryTitle)
            .setContentText(title)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setGroup(groupKey)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        nm.notify(notifId, notification)
        nm.notify(summaryId, summaryNotification)
    }
}
