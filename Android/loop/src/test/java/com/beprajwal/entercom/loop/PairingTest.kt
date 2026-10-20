package com.beprajwal.entercom.loop

import com.google.crypto.tink.subtle.X25519
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PairingTest {
    companion object {
        val code = PairingCode.parse("K7QM-4XRD-P2AB")!!
        val nonce = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val secret = PairingSecret(code, nonce, 1000)
        val wrongSecret = PairingSecret(PairingCode.parse("K7QM-4XRD-P2AC")!!, nonce, 1000)
        const val T0 = 1_760_000_000_000L
        const val TIMEOUT = PairingInviter.DEFAULT_PENDING_TIMEOUT_MILLIS

        fun inviter() = PairingInviter(LoopFixtures.loop, secret, T0)
        fun at(seconds: Double) = T0 + (seconds * 1000).toLong()
        fun error(block: () -> Unit) = assertThrows(PairingException::class.java) { block() }.error

        fun name(e: PairingError) = when (e) {
            PairingError.EXPIRED -> "expired"
            PairingError.LOCKED -> "locked"
            PairingError.USED -> "used"
            PairingError.BUSY -> "busy"
            PairingError.MALFORMED -> "malformed"
            PairingError.AUTH_FAILED -> "authFailed"
        }

        fun secret(c: com.google.gson.JsonObject) = PairingSecret(PairingCode.parse(c.str("code"))!!, c.bytes("nonce"), c.int("iterations"))
    }

    // Golden vectors

    @Test
    fun handshakeTranscriptsMatchSwiftByteForByte() {
        val cases = Fixtures.cases("pairing", "handshake")
        assertEquals(2, cases.size)
        for (c in cases) {
            val e = c.obj("expect")
            val s = secret(c)
            val a = c.bytes("joinerPrivate")
            val b = c.bytes("inviterPrivate")
            assertArrayEquals(c.id, e.bytes("kc"), s.kc)
            assertArrayEquals(c.id, e.bytes("a"), X25519.publicFromPrivate(a))
            assertArrayEquals(c.id, e.bytes("b"), X25519.publicFromPrivate(b))
            val shared = X25519.computeSharedSecret(b, e.bytes("a"))
            assertArrayEquals(c.id, e.bytes("shared"), shared)
            assertArrayEquals(c.id, e.bytes("shared"), X25519.computeSharedSecret(a, e.bytes("b")))
            assertArrayEquals(c.id, e.bytes("kp"), PairingCrypto.sessionKey(shared, s.kc, e.bytes("a"), e.bytes("b")))

            val loop = LoopFixtures.loop(c.obj("loop"))
            assertArrayEquals(c.id, c.bytes("invite"), LoopInvite.encode(loop))
            val joiner = PairingJoiner(s, a)
            assertArrayEquals(c.id, e.bytes("pair1"), joiner.pair1)
            val inviter = PairingInviter(loop, s, T0)
            val reply = inviter.receivePair1(joiner.pair1, T0, b, c.bytes("gcmNonce"))
            assertArrayEquals(c.id, e.bytes("pair2"), reply.pair2)
            val joined = joiner.receivePair2(e.bytes("pair2"))
            assertEquals(c.id, loop, joined.loop)
            assertArrayEquals(c.id, e.bytes("pair3"), joined.pair3)
            inviter.receivePair3(joined.pair3, reply.session, T0)
            assertEquals(c.id, 1, inviter.joinedCount)
        }
    }

    @Test
    fun joinerCasesMatchSwift() {
        for (c in Fixtures.cases("pairing", "joiner.receivePair2")) {
            val joiner = PairingJoiner(secret(c), c.bytes("joinerPrivate"))
            if (c.has("error")) {
                assertEquals(c.id, c.str("error"), name(error { joiner.receivePair2(c.bytes("pair2")) }))
            } else {
                val joined = joiner.receivePair2(c.bytes("pair2"))
                assertEquals(c.id, LoopFixtures.loop(c.obj("expect").obj("loop")), joined.loop)
                assertArrayEquals(c.id, c.obj("expect").bytes("pair3"), joined.pair3)
            }
        }
    }

    @Test
    fun inviterCasesMatchSwift() {
        for (c in Fixtures.cases("pairing", "inviter.receivePair1")) {
            val inviter = PairingInviter(LoopFixtures.loop(c.obj("loop")), secret(c), 0)
            val receive = { inviter.receivePair1(c.bytes("pair1"), 1000, c.bytes("inviterPrivate")) }
            if (c.has("error")) {
                assertEquals(c.id, c.str("error"), name(error { receive() }))
                assertEquals(c.id, c.int("failedAttempts"), inviter.failedAttempts)
            } else {
                val reply = receive()
                val e = c.obj("expect")
                assertArrayEquals(c.id, e.bytes("b"), reply.pair2.copyOf(32))
                assertEquals(c.id, e.int("pair2Length"), reply.pair2.size)
                assertEquals(c.id, e.int("failedAttempts"), inviter.failedAttempts)
            }
        }
    }

    // Ported from PairingTests.swift (PairingHandshakeTests)

    @Test
    fun happyPathDeliversTheIdenticalLoop() {
        val inviter = inviter()
        assertArrayEquals(secret.pairingTag, inviter.pairingTag)
        assertArrayEquals(secret.advertisement, inviter.advertisement)
        val joiner = PairingJoiner(secret)
        assertEquals(32, joiner.pair1.size)
        val reply = inviter.receivePair1(joiner.pair1, at(30.0))
        assertEquals(32 + 12 + LoopInvite.encode(LoopFixtures.loop).size + 16, reply.pair2.size)
        val joined = joiner.receivePair2(reply.pair2)
        assertEquals(LoopFixtures.loop, joined.loop)
        assertEquals(32, joined.pair3.size)
        inviter.receivePair3(joined.pair3, reply.session, at(31.0))
        assertEquals(PairingInviter.Status.USED, inviter.status(at(31.0)))
        assertEquals(1, inviter.joinedCount)
    }

    @Test
    fun pendingTimeoutIsFifteenSecondsAndInjectable() {
        assertEquals(15_000L, PairingInviter.DEFAULT_PENDING_TIMEOUT_MILLIS)
        val inviter = PairingInviter(LoopFixtures.loop, secret, T0, pendingTimeoutMillis = 2_000)
        inviter.receivePair1(PairingJoiner(secret).pair1, T0)
        assertEquals(PairingError.BUSY, error { inviter.receivePair1(PairingJoiner(secret).pair1, at(1.9)) })
        inviter.receivePair1(PairingJoiner(secret).pair1, at(2.0))
    }

    @Test
    fun wrongCodeFailsAndCountsAnAttempt() {
        val inviter = inviter()
        val impostor = PairingJoiner(wrongSecret)
        val reply = inviter.receivePair1(impostor.pair1, T0)
        assertEquals(PairingError.AUTH_FAILED, error { impostor.receivePair2(reply.pair2) })
        assertEquals(1, inviter.failedAttempts)
        assertEquals(PairingInviter.Status.OPEN, inviter.status(T0))
        val joiner = PairingJoiner(secret)
        assertEquals(PairingError.BUSY, error { inviter.receivePair1(joiner.pair1, at(1.0)) })
        val second = inviter.receivePair1(joiner.pair1, T0 + TIMEOUT)
        val joined = joiner.receivePair2(second.pair2)
        inviter.receivePair3(joined.pair3, second.session, T0 + TIMEOUT)
        assertEquals(LoopFixtures.loop, joined.loop)
        assertEquals(1, inviter.joinedCount)
    }

    @Test
    fun wrongPair3EndsTheSession() {
        val inviter = inviter()
        val joiner = PairingJoiner(secret)
        val reply = inviter.receivePair1(joiner.pair1, T0)
        assertEquals(PairingError.AUTH_FAILED, error { inviter.receivePair3(ByteArray(32), reply.session, T0) })
        assertEquals(PairingInviter.Status.OPEN, inviter.status(T0))
        assertEquals(1, inviter.failedAttempts)
        val pair3 = joiner.receivePair2(reply.pair2).pair3
        assertEquals(PairingError.AUTH_FAILED, error { inviter.receivePair3(pair3, reply.session, T0) })
        inviter.receivePair1(PairingJoiner(secret).pair1, T0)
    }

    @Test
    fun fiveFailuresLockTheCode() {
        val inviter = inviter()
        for (attempt in 1..5) {
            val impostor = PairingJoiner(wrongSecret)
            val reply = inviter.receivePair1(impostor.pair1, T0 + (attempt - 1) * TIMEOUT)
            assertEquals(PairingError.AUTH_FAILED, error { impostor.receivePair2(reply.pair2) })
            assertEquals(attempt, inviter.failedAttempts)
        }
        val later = T0 + 5 * TIMEOUT
        assertEquals(PairingInviter.Status.LOCKED, inviter.status(later))
        assertEquals(PairingError.LOCKED, error { inviter.receivePair1(PairingJoiner(secret).pair1, later) })
    }

    @Test
    fun anHonestFifthAttemptSucceeds() {
        val inviter = inviter()
        for (attempt in 0 until 4) inviter.receivePair1(PairingJoiner(wrongSecret).pair1, T0 + attempt * TIMEOUT)
        val now = T0 + 4 * TIMEOUT
        val joiner = PairingJoiner(secret)
        val reply = inviter.receivePair1(joiner.pair1, now)
        assertEquals(PairingInviter.Status.LOCKED, inviter.status(now))
        val joined = joiner.receivePair2(reply.pair2)
        inviter.receivePair3(joined.pair3, reply.session, now + 1000)
        assertEquals(PairingInviter.Status.USED, inviter.status(now + 1000))
        assertEquals(1, inviter.joinedCount)
    }

    @Test
    fun codeExpiresAfterTenMinutesButAnInTimeSessionLands() {
        assertEquals(600_000L, PairingInviter.VALIDITY_MILLIS)
        val expired = inviter()
        assertEquals(PairingInviter.Status.EXPIRED, expired.status(at(600.0)))
        assertEquals(PairingError.EXPIRED, error { expired.receivePair1(PairingJoiner(secret).pair1, at(601.0)) })

        val inviter = inviter()
        val joiner = PairingJoiner(secret)
        val reply = inviter.receivePair1(joiner.pair1, at(599.0))
        assertEquals(PairingInviter.Status.EXPIRED, inviter.status(at(600.0)))
        inviter.receivePair3(joiner.receivePair2(reply.pair2).pair3, reply.session, at(601.0))
        assertEquals(PairingInviter.Status.USED, inviter.status(at(601.0)))
    }

    @Test
    fun aReplayedPair1CannotKillAnHonestSession() {
        val inviter = inviter()
        val joiner = PairingJoiner(secret)
        val reply = inviter.receivePair1(joiner.pair1, T0)
        assertEquals(PairingError.BUSY, error { inviter.receivePair1(joiner.pair1, at(1.0)) })
        assertEquals(1, inviter.failedAttempts)
        inviter.receivePair3(joiner.receivePair2(reply.pair2).pair3, reply.session, at(2.0))
        assertEquals(1, inviter.joinedCount)
    }

    @Test
    fun aTimedOutSessionIsReplaced() {
        val inviter = inviter()
        val first = PairingJoiner(secret)
        val second = PairingJoiner(secret)
        val a = inviter.receivePair1(first.pair1, T0)
        assertEquals(PairingError.BUSY, error { inviter.receivePair1(second.pair1, T0 + TIMEOUT - 100) })
        val b = inviter.receivePair1(second.pair1, T0 + TIMEOUT)
        assertEquals(PairingError.AUTH_FAILED, error { inviter.receivePair3(first.receivePair2(a.pair2).pair3, a.session, T0 + TIMEOUT) })
        inviter.receivePair3(second.receivePair2(b.pair2).pair3, b.session, T0 + TIMEOUT + 1000)
        assertEquals(1, inviter.joinedCount)
    }

    @Test
    fun aLateButUnreplacedPair3StillLands() {
        val inviter = inviter()
        val joiner = PairingJoiner(secret)
        val reply = inviter.receivePair1(joiner.pair1, T0)
        inviter.receivePair3(joiner.receivePair2(reply.pair2).pair3, reply.session, T0 + 5 * TIMEOUT)
        assertEquals(PairingInviter.Status.USED, inviter.status(T0 + 5 * TIMEOUT))
    }

    @Test
    fun codeIsSingleUse() {
        val inviter = inviter()
        val first = PairingJoiner(secret)
        val reply = inviter.receivePair1(first.pair1, T0)
        val pair3 = first.receivePair2(reply.pair2).pair3
        inviter.receivePair3(pair3, reply.session, T0)
        assertEquals(PairingError.USED, error { inviter.receivePair1(PairingJoiner(secret).pair1, T0 + TIMEOUT) })
        assertEquals(PairingError.USED, error { inviter.receivePair3(pair3, reply.session, T0) })
        assertEquals(1, inviter.joinedCount)
    }

    @Test
    fun tamperedOrShortPair2Fails() {
        val inviter = inviter()
        val joiner = PairingJoiner(secret)
        val pair2 = inviter.receivePair1(joiner.pair1, T0).pair2
        for (index in listOf(0, 31, 32, 43, 44, pair2.size / 2, pair2.size - 1)) {
            val tampered = pair2.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertEquals("byte $index", PairingError.AUTH_FAILED, error { joiner.receivePair2(tampered) })
        }
        assertEquals(PairingError.MALFORMED, error { joiner.receivePair2(pair2.copyOf(59)) })
    }

    @Test
    fun malformedPair1IsRejectedWithoutCharge() {
        val inviter = inviter()
        assertEquals(PairingError.MALFORMED, error { inviter.receivePair1(ByteArray(31), T0) })
        assertEquals(PairingError.MALFORMED, error { inviter.receivePair1(ByteArray(33), T0) })
        assertEquals(PairingError.MALFORMED, error { inviter.receivePair1(ByteArray(32), T0) }) // low order
        assertEquals(0, inviter.failedAttempts)
    }

    @Test
    fun pair2IsBoundToTheJoinersKeyAndTheTranscriptOrder() {
        val inviter = inviter()
        val joiner = PairingJoiner(secret)
        val other = PairingJoiner(secret)
        assertEquals(PairingError.AUTH_FAILED, error { joiner.receivePair2(inviter.receivePair1(other.pair1, T0).pair2) })

        val a = X25519.generatePrivateKey()
        val b = X25519.generatePrivateKey()
        val pubA = X25519.publicFromPrivate(a)
        val pubB = X25519.publicFromPrivate(b)
        val shared = X25519.computeSharedSecret(b, pubA)
        val n = Crypto.randomBytes(12)
        val swapped = PairingCrypto.sessionKey(shared, secret.kc, pubB, pubA)
        val bad = pubB + n + Crypto.aesGcmSeal(swapped, n, LoopInvite.encode(LoopFixtures.loop), null)
        assertEquals(PairingError.AUTH_FAILED, error { PairingJoiner(secret, a).receivePair2(bad) })
        val right = PairingCrypto.sessionKey(shared, secret.kc, pubA, pubB)
        val good = pubB + n + Crypto.aesGcmSeal(right, n, LoopInvite.encode(LoopFixtures.loop), null)
        assertEquals(LoopFixtures.loop, PairingJoiner(secret, a).receivePair2(good).loop)
    }

    @Test
    fun pair3FromAnotherSessionIsRejected() {
        val inviter = inviter()
        val other = inviter()
        inviter.receivePair1(PairingJoiner(secret).pair1, T0)
        val b = PairingJoiner(secret)
        val replyB = other.receivePair1(b.pair1, T0)
        assertEquals(PairingError.AUTH_FAILED, error { inviter.receivePair3(b.receivePair2(replyB.pair2).pair3, replyB.session, T0) })
    }

    @Test
    fun joinerGetsAPreviewToConfirmBeforeSaving() {
        val inviter = inviter()
        val joiner = PairingJoiner(secret)
        val preview = joiner.receivePair2(inviter.receivePair1(joiner.pair1, T0).pair2).loop.preview
        assertEquals(LoopPreview(LoopFixtures.loop), preview)
        assertEquals("SUNDAY RIDE", preview.name)
        assertEquals(TemplateId.RIDE, preview.templateId)
        assertEquals(listOf("STOPPING", "HAZARD", "REGROUP", "PUNCTURE", "LEFT", "RIGHT"), preview.keyLabels)
        assertEquals("HAZARD", preview.urgentLabel)
        assertEquals("JOIN SUNDAY RIDE (RIDE)?", preview.confirmPrompt)
    }

    @Test
    fun rightCodeWrongNonceFails() {
        val inviter = inviter()
        val joiner = PairingJoiner(PairingSecret(code, ByteArray(8), 1000))
        assertEquals(PairingError.AUTH_FAILED, error { joiner.receivePair2(inviter.receivePair1(joiner.pair1, T0).pair2) })
    }
}
