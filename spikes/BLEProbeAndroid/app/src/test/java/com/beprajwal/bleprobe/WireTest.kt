package com.beprajwal.bleprobe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WireTest {
    @Test
    fun chunkMatchesSwiftLayout() {
        val bytes = Chunk(seq = 0x01020304, sentAtNanos = 0x0A0B0C0D0E0F1011, payloadSize = 3).encoded()
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0, 0, 0),
            bytes,
        )
        assertEquals(Chunk(0x01020304, 0x0A0B0C0D0E0F1011, 3), Chunk.decode(bytes))
    }

    @Test
    fun terminatorRoundTrips() {
        val t = Chunk.decode(Chunk.terminator(500).encoded())!!
        assertTrue(t.isTerminator)
        assertEquals(500L, t.sentAtNanos)
        assertEquals(0, t.payloadSize)
        assertEquals(12, Chunk.terminator(500).encoded().size)
    }

    @Test
    fun runConfigMatchesSwiftLayout() {
        val bytes = RunConfig(180, 500, 5).encoded()
        assertArrayEquals(byteArrayOf(0, 0, 0, 180.toByte(), 0, 0, 1, 0xF4.toByte(), 0, 0, 0, 5), bytes)
        assertEquals(RunConfig(180, 500, 5), RunConfig.decode(bytes))
    }

    @Test
    fun csvLineMatchesSwiftFormat() {
        val s = RunStats(0)
        repeat(9) { s.record(192, 0, 0) }
        s.close(expectedCount = 10, endedAtNanos = 1_000_000_000)
        assertEquals("run1-mtu512,central-android,10,9,10.00,13.8,0.00", CsvLog.line("run1-mtu512", "central-android", s))
    }
}
