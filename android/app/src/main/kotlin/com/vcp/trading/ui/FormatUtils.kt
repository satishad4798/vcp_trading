package com.vcp.trading.ui

import java.util.Locale
import kotlin.math.abs

fun fmtIn(value: Double, decimals: Int = 2): String {
    val safe = if (value.isNaN() || value.isInfinite()) 0.0 else value
    val neg = safe < 0.0
    val formatted = String.format(Locale.US, "%.${decimals}f", abs(safe))
    val parts = formatted.split(".")
    val intPart = parts[0]
    val grouped = if (intPart.length <= 3) {
        intPart
    } else {
        val last3 = intPart.takeLast(3)
        val rest = intPart.dropLast(3).reversed().chunked(2).joinToString(",").reversed()
        "$rest,$last3"
    }
    val prefix = if (neg && grouped != "0" || (neg && parts.getOrNull(1)?.any { it != '0' } == true)) "-" else ""
    return if (parts.size == 2) "$prefix$grouped.${parts[1]}" else "$prefix$grouped"
}

fun fmtCurrencyOrMasked(
    value: Double,
    decimals: Int = 2,
    prefix: String = "",
    privacyMode: Boolean = false
): String = if (privacyMode) "₹•••••" else "$prefix₹${fmtIn(value, decimals)}"
