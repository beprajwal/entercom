package com.beprajwal.entercom.ble

import com.beprajwal.entercom.ble.BleConnectRules.PendingConnect
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Swift `BLERestorationTests.onlyStuckOrRestoredConnectsTimeOut` without the
 * restored entry (no state restoration on Android): only connects stuck
 * mid-GATT time out; a plain pending connect stays armed.
 */
class BleConnectRulesTest {
    @Test
    fun onlyStuckConnectsTimeOut() {
        val pending = mapOf(
            1 to PendingConnect(started = 100.0, connected = true), // young
            2 to PendingConnect(started = 95.0, connected = true),
            3 to PendingConnect(started = 89.9, connected = true), // stuck mid-GATT
            5 to PendingConnect(started = 0.0, connected = false), // pending, out of range: armed
        )
        assertEquals(listOf(3), BleConnectRules.staleConnects(pending, now = 100.0))
        assertEquals(listOf(2, 3), BleConnectRules.staleConnects(pending, now = 100.0, timeout = 4.0))
        assertEquals(emptyList<Int>(), BleConnectRules.staleConnects(emptyMap<Int, PendingConnect>(), now = 100.0))
        assertEquals(10.0, BleConnectRules.CONNECT_TIMEOUT, 0.0)
    }
}
