package com.vcp.trading.ui

import java.text.NumberFormat
import java.util.Locale

private val EN_IN: Locale = Locale.Builder().setLanguage("en").setRegion("IN").build()

fun fmtIn(value: Double, decimals: Int = 2): String {
    val safe = if (value.isNaN() || value.isInfinite()) 0.0 else value
    val nf = NumberFormat.getNumberInstance(EN_IN).apply {
        minimumFractionDigits = decimals
        maximumFractionDigits = decimals
        isGroupingUsed = true
    }
    return nf.format(safe)
}
