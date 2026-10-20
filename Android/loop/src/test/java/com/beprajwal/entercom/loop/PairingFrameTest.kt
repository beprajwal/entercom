package com.beprajwal.entercom.loop

import com.google.gson.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PairingFrameTest {
    private fun frame(json: JsonObject): PairingFrame = when (json.str("type")) {
        "pair1" -> PairingFrame.Pair1(json.bytes("body"))
        "pair2" -> PairingFrame.Pair2(json.bytes("body"))
        "pair3" -> PairingFrame.Pair3(json.bytes("body"))
        else -> PairingFrame.Refused(PairingError.entries.single { PairingTest.name(it) == json.str("reason") })
    }

    @Test
    fun encodingsMatchSwift() {
        val cases = Fixtures.cases("pairing", "frame.encode")
        assertEquals(PairingError.entries.size + 4, cases.size)
        for (c in cases) {
            val f = frame(c.obj("frame"))
            assertArrayEquals(c.id, c.obj("expect").bytes("bytes"), f.encoded)
            assertEquals(c.id, f, PairingFrame.decode(f.encoded))
        }
    }

    @Test
    fun decodingsMatchSwift() {
        for (c in Fixtures.cases("pairing", "frame.decode")) {
            if (c.has("error")) {
                val e = assertThrows(c.id, PairingException::class.java) { PairingFrame.decode(c.bytes("bytes")) }
                assertEquals(c.id, c.str("error"), PairingTest.name(e.error))
            } else {
                assertEquals(c.id, frame(c.obj("expect")), PairingFrame.decode(c.bytes("bytes")))
            }
        }
    }

    @Test
    fun everyReasonRoundTrips() {
        for ((i, reason) in listOf(
            PairingError.BUSY, PairingError.EXPIRED, PairingError.LOCKED, PairingError.USED, PairingError.MALFORMED, PairingError.AUTH_FAILED,
        ).withIndex()) {
            val f = PairingFrame.Refused(reason)
            assertArrayEquals(byteArrayOf(4, (i + 1).toByte()), f.encoded)
            assertEquals(f, PairingFrame.decode(f.encoded))
        }
    }
}
