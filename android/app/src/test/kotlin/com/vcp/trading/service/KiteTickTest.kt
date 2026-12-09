package com.vcp.trading.service

import org.junit.Assert.assertEquals
import org.junit.Test

class KiteTickTest {
    @Test
    fun roundToTick_snapsToTenPaiseTick() {
        assertEquals(434.10, KiteConnectService.roundToTick(434.14), 0.0001)
        assertEquals(434.20, KiteConnectService.roundToTick(434.16), 0.0001)
        assertEquals(995.00, KiteConnectService.roundToTick(1000.0 * 0.995), 0.0001)
    }
}
