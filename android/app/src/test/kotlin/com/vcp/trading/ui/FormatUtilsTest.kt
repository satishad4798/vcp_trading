package com.vcp.trading.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class FormatUtilsTest {
    @Test
    fun fmtIn_formatsIndianGrouping() {
        assertEquals("1,00,000.00", fmtIn(100000.0, 2))
        assertEquals("12,34,567.50", fmtIn(1234567.5, 2))
        assertEquals("999.00", fmtIn(999.0, 2))
    }

    @Test
    fun fmtIn_handlesNaNAndInfinitySafely() {
        assertEquals("0.00", fmtIn(Double.NaN, 2))
        assertEquals("0.00", fmtIn(Double.POSITIVE_INFINITY, 2))
        assertEquals("0.00", fmtIn(Double.NEGATIVE_INFINITY, 2))
    }

    @Test
    fun fmtCurrencyOrMasked_masksOnlyWhenPrivacyEnabled() {
        assertEquals("₹•••••", fmtCurrencyOrMasked(125000.0, 2, "+", privacyMode = true))
        assertEquals("+₹1,25,000.00", fmtCurrencyOrMasked(125000.0, 2, "+", privacyMode = false))
    }
}
