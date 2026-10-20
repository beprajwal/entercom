package com.beprajwal.entercom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmokeTest {
    @Test
    fun readsTheSwiftFixtures() {
        val fixture = Fixtures.load("crc16")
        assertEquals("crc16", fixture.get("name").asString)
        assertEquals("swift", fixture.get("generatedBy").asString)
        assertTrue(Fixtures.cases("crc16").size > 30)
        assertEquals(listOf(0x01.toByte(), 0xAB.toByte()), Fixtures.hex("01ab").toList())
    }
}
