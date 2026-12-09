package com.vcp.trading.ui

import com.vcp.trading.ui.components.TOUR_STEPS
import com.vcp.trading.ui.components.shouldAutoRunFirstScan
import com.vcp.trading.ui.components.shouldShowOnboarding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingLogicTest {
    @Test
    fun showsOnlyForFreshAndNotDismissedUsers() {
        assertTrue(shouldShowOnboarding(initialized = false, dismissed = false))
        assertFalse(shouldShowOnboarding(initialized = true, dismissed = false))
        assertFalse(shouldShowOnboarding(initialized = false, dismissed = true))
        assertFalse(shouldShowOnboarding(initialized = true, dismissed = true))
    }

    @Test
    fun tourStartsWithScanAndCoversAllKeyTargets() {
        assertEquals("scan", TOUR_STEPS.first().targetKey)
        val keys = TOUR_STEPS.map { it.targetKey }
        assertTrue(keys.containsAll(listOf(
            "scan", "gemini_ai", "claude_ai",
            "card_ai_report", "card_chart", "card_live_chart",
            "market_badge", "search", "notifications", "settings",
            "settings_alerts", "settings_gemini", "settings_drive", "settings_kite",
            "nav_portfolio", "nav_shadow", "nav_watch", "nav_orders"
        )))
    }

    @Test
    fun autoRunsFirstScanOnlyForFreshUsersOnce() {
        assertTrue(shouldAutoRunFirstScan(initialized = false, autoScanDone = false))
        assertFalse(shouldAutoRunFirstScan(initialized = true, autoScanDone = false))
        assertFalse(shouldAutoRunFirstScan(initialized = false, autoScanDone = true))
        assertFalse(shouldAutoRunFirstScan(initialized = true, autoScanDone = true))
    }
}
