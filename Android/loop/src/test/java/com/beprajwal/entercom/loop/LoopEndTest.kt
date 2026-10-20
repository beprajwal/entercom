package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.MessageType
import com.beprajwal.entercom.core.NodeId
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LoopEndTest {
    companion object {
        const val ENDED_AT = 1_792_400_000_500L

        fun rejection(block: () -> Unit) = assertThrows(LoopEndRejectionException::class.java) { block() }.rejection

        fun name(r: LoopEndRejection) = when (r) {
            LoopEndRejection.MALFORMED -> "malformed"
            LoopEndRejection.NO_STARTER -> "noStarter"
            LoopEndRejection.WRONG_LOOP -> "wrongLoop"
            LoopEndRejection.BAD_SIGNATURE -> "badSignature"
        }
    }

    // Golden vectors

    @Test
    fun publicKeysAndDeterministicSignaturesMatch() {
        for (c in Fixtures.cases("loop-end", "publicKey")) {
            assertArrayEquals(c.id, c.obj("expect").bytes("publicKey"), Loop.publicKeyFor(c.bytes("seed")))
        }
        for (c in Fixtures.cases("loop-end", "sign")) {
            val signature = Ed25519Sign(c.bytes("seed")).sign(c.bytes("message"))
            assertArrayEquals(c.id, c.obj("expect").bytes("signature"), signature)
        }
    }

    @Test
    fun signedBytesAndPayloadMatchSwift() {
        val signed = Fixtures.cases("loop-end", "signedBytes").single()
        assertArrayEquals(
            signed.obj("expect").bytes("bytes"),
            LoopEndMessage.signedBytes(LoopId.of(signed.bytes("loopId"))!!, signed.u64("endedAtMillis")),
        )
        val c = Fixtures.cases("loop-end", "payload").single()
        val starterLoop = LoopFixtures.loop(c.obj("loop"), signingKey = c.bytes("seed"))
        val payload = LoopEndMessage.payload(starterLoop, c.u64("endedAtMillis").toLong())
        assertArrayEquals(c.obj("expect").bytes("payload"), payload)
    }

    @Test
    fun verifyMatchesSwiftForEveryCase() {
        val cases = Fixtures.cases("loop-end", "verify")
        assertEquals(16, cases.size)
        for (c in cases) {
            val loop = LoopFixtures.loop(c.obj("loop"))
            val payload = c.bytes("payload")
            if (c.has("error")) {
                assertEquals(c.id, c.str("error"), name(rejection { loop.verifyEnd(payload) }))
            } else {
                val e = c.obj("expect")
                assertEquals(c.id, LoopEnd(LoopId.of(e.bytes("loopId"))!!, e.u64("endedAtMillis"), e.str("endedBy")), loop.verifyEnd(payload))
            }
        }
    }

    // Ported from LoopEndTests.swift

    @Test
    fun payloadIsLoopIdEndedAtSignature() {
        val payload = LoopEndMessage.payload(LoopFixtures.starterLoop, ENDED_AT)
        assertEquals(88, payload.size)
        assertArrayEquals(LoopFixtures.loopId.bytes, payload.copyOf(16))
        assertArrayEquals(Fixtures.hex("000001a1535d85f4"), payload.copyOfRange(16, 24))
        assertEquals(MessageType.LOOP_END.raw, LoopEndMessage.RAW_TYPE)
        val signed = "entercom-loop-end".encodeToByteArray() + payload.copyOf(24)
        assertArrayEquals(signed, LoopEndMessage.signedBytes(LoopFixtures.loopId, ENDED_AT.toULong()))
        Ed25519Verify(LoopFixtures.starterPublicKey).verify(payload.copyOfRange(24, 88), signed)
    }

    @Test
    fun aMemberAcceptsTheStartersEnd() {
        val end = LoopFixtures.memberLoop.verifyEnd(LoopEndMessage.payload(LoopFixtures.starterLoop, ENDED_AT))
        assertEquals(LoopEnd(LoopFixtures.loopId, ENDED_AT.toULong(), "ANA"), end)
    }

    @Test
    fun onlyTheStarterCanSign() {
        for (loop in listOf(LoopFixtures.memberLoop, LoopFixtures.loop)) {
            val e = assertThrows(LoopEndException::class.java) { LoopEndMessage.payload(loop, ENDED_AT) }
            assertEquals(LoopEndError.NOT_STARTER, e.error)
        }
    }

    @Test
    fun anotherLoopsEndIsRejected() {
        val own = Loop.create("MINE", LoopTemplate.RIDE, NodeId(7u), starterName = "EVE")
        val foreign = LoopEndMessage.payload(own, ENDED_AT)
        assertEquals(LoopEndRejection.WRONG_LOOP, rejection { LoopFixtures.memberLoop.verifyEnd(foreign) })
        val rebound = LoopFixtures.loopId.bytes + foreign.copyOfRange(16, 88)
        assertEquals(LoopEndRejection.BAD_SIGNATURE, rejection { LoopFixtures.memberLoop.verifyEnd(rebound) })
    }

    @Test
    fun tamperingAnyByteAfterTheLoopIdIsRejected() {
        val payload = LoopEndMessage.payload(LoopFixtures.starterLoop, ENDED_AT)
        for (i in 16 until payload.size) {
            val tampered = payload.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertEquals("byte $i", LoopEndRejection.BAD_SIGNATURE, rejection { LoopFixtures.memberLoop.verifyEnd(tampered) })
        }
    }

    @Test
    fun aNegativeEndTimeClampsToZero() {
        val payload = LoopEndMessage.payload(LoopFixtures.starterLoop, -5)
        assertEquals(0uL, LoopFixtures.memberLoop.verifyEnd(payload).endedAtMillis)
    }
}
