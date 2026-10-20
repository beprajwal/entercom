package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.Envelope
import com.beprajwal.entercom.core.MessageType
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.PayloadSealError
import com.beprajwal.entercom.core.PayloadSealException
import com.beprajwal.entercom.core.RawEnvelope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class LoopCipherTest {
    companion object {
        val keyBytes = ByteArray(32) { (0xA0 + it).toByte() }
        val cipher = LoopCipher(keyBytes)
        val plaintext = "HAZARD".encodeToByteArray()

        /** 2025-10-09T08:53:20Z: epoch day 20370. */
        const val NOW = 1_760_000_000_000L
        const val DAY = 20_370u

        fun header(ttl: Int = 6, flags: Int = 0, plaintextCount: Int = plaintext.size, at: Long = NOW): ByteArray =
            RawEnvelope(
                MessageType.PRESET.raw, ttl.toUByte(), flags.toUByte(), 0xDEADBEEFuL, NodeId(77u), at.toULong(), ByteArray(0),
            ).header(plaintextCount + LoopCipher.OVERHEAD)

        fun errorName(e: PayloadSealError) = when (e) {
            PayloadSealError.FOREIGN_LOOP -> "foreignLoop"
            PayloadSealError.AUTH_FAILED -> "authFailed"
            PayloadSealError.MALFORMED -> "malformed"
            PayloadSealError.STALE -> "stale"
        }

        fun sealError(block: () -> Unit): PayloadSealError = assertThrows(PayloadSealException::class.java) { block() }.error
    }

    // Golden vectors: loop-tags.json

    @Test
    fun derivedKeysMatchSwift() {
        for (c in Fixtures.cases("loop-tags", "keys")) {
            val root = c.bytes("rootKey")
            assertArrayEquals(c.id, c.obj("expect").bytes("encKey"), LoopCipher.encryptionKey(root))
            assertArrayEquals(c.id, c.obj("expect").bytes("tagKey"), LoopCipher.tagKey(root))
        }
    }

    @Test
    fun loopTagsMatchSwift() {
        for (c in Fixtures.cases("loop-tags", "tag")) {
            val tag = LoopCipher(c.bytes("rootKey")).tag(c.get("epochDay").asLong.toUInt())
            assertArrayEquals(c.id, c.obj("expect").bytes("tag"), tag)
        }
        for (c in Fixtures.cases("loop-tags", "current")) {
            val now = c.get("nowMillis").asLong
            val loopCipher = LoopCipher(c.bytes("rootKey"))
            val expect = c.obj("expect")
            assertEquals(c.id, expect.get("epochDay").asLong.toUInt(), LoopCipher.epochDay(now))
            assertEquals(c.id, expect.strings("currentTags"), loopCipher.currentTags(now).map(Fixtures::hex))
            assertEquals(c.id, expect.getAsJsonArray("tags").map { it.asLong.toUInt() }, loopCipher.tags(now))
        }
    }

    // Golden vectors: loop-cipher.json

    @Test
    fun sealWithAFixedNonceMatchesSwift() {
        for (c in Fixtures.cases("loop-cipher", "seal")) {
            val sealed = LoopCipher(c.bytes("key")).seal(c.bytes("plaintext"), c.bytes("header32"), c.bytes("nonce"))
            assertArrayEquals(c.id, c.obj("expect").bytes("sealed"), sealed)
            assertArrayEquals(c.id, c.obj("expect").bytes("aad"), LoopCipher.associatedData(c.bytes("header32")))
        }
        for (c in Fixtures.cases("loop-cipher", "sealError")) {
            val error = sealError { LoopCipher(c.bytes("key")).seal(c.bytes("plaintext"), c.bytes("header32"), c.bytes("nonce")) }
            assertEquals(c.id, c.str("error"), errorName(error))
        }
    }

    @Test
    fun openMatchesSwiftForEveryCase() {
        val cases = Fixtures.cases("loop-cipher", "open")
        assertEquals(30, cases.size)
        for (c in cases) {
            val loopCipher = LoopCipher(c.bytes("key"))
            val open = { loopCipher.open(c.bytes("sealed"), c.bytes("header32"), c.get("nowMillis").asLong) }
            if (c.has("error")) {
                assertEquals(c.id, c.str("error"), errorName(sealError { open() }))
            } else {
                assertArrayEquals(c.id, c.obj("expect").bytes("plaintext"), open())
            }
        }
    }

    // Ported from LoopCipherTests.swift

    @Test
    fun randomNonceSealOpensAndDiffers() {
        val h = header()
        val sealed = cipher.seal(plaintext, h)
        assertEquals(plaintext.size + 32, sealed.size)
        assertArrayEquals(cipher.tag(DAY), sealed.copyOf(4))
        assertArrayEquals(plaintext, cipher.open(sealed, h, NOW))
        val again = cipher.seal(plaintext, h)
        assertNotEquals(sealed.copyOfRange(4, 16).toList(), again.copyOfRange(4, 16).toList())
        val emptyHeader = header(plaintextCount = 0)
        val empty = cipher.seal(ByteArray(0), emptyHeader)
        assertEquals(32, empty.size)
        assertArrayEquals(ByteArray(0), cipher.open(empty, emptyHeader, NOW))
    }

    @Test
    fun overheadIs32() {
        assertEquals(32, cipher.overhead)
        assertEquals(32, LoopCipher.OVERHEAD)
    }

    @Test
    fun relayHopsStillAuthenticate() {
        val sealed = cipher.seal(plaintext, header(ttl = 6))
        assertArrayEquals(plaintext, cipher.open(sealed, header(ttl = 5), NOW))
        assertArrayEquals(plaintext, cipher.open(sealed, header(ttl = 2, flags = 1), NOW))
    }

    @Test
    fun everyHeaderByteButTtlAndCrcIsAuthenticated() {
        val h = header()
        val sealed = cipher.seal(plaintext, h)
        for (i in 0 until Envelope.HEADER_SIZE) {
            if (i == 2 || i == 30 || i == 31) continue
            val changed = h.copyOf().also { it[i] = (it[i].toInt() xor 0x02).toByte() }
            assertEquals("byte $i", PayloadSealError.AUTH_FAILED, sealError { cipher.open(sealed, changed, NOW) })
        }
    }

    @Test
    fun freshnessWindowIsFourteenMinutesBackTwoForward() {
        assertEquals(14 * 60_000L, LoopCipher.DEFAULT_MAX_AGE_MILLIS)
        assertEquals(2 * 60_000L, LoopCipher.MAX_FUTURE_SKEW_MILLIS)
        val h = header()
        val sealed = cipher.seal(plaintext, h)
        assertArrayEquals(plaintext, cipher.open(sealed, h, NOW + 14 * 60_000))
        assertEquals(PayloadSealError.STALE, sealError { cipher.open(sealed, h, NOW + 14 * 60_000 + 1000) })
        val strict = LoopCipher(keyBytes, maxAgeMillis = 60_000)
        assertArrayEquals(plaintext, strict.open(sealed, h, NOW + 60_000))
        assertEquals(PayloadSealError.STALE, sealError { strict.open(sealed, h, NOW + 61_000) })
        assertArrayEquals(plaintext, cipher.open(sealed, h, NOW - 120_000))
        assertEquals(PayloadSealError.STALE, sealError { cipher.open(sealed, h, NOW - 121_000) })
    }

    @Test
    fun aFarFutureStampIsStaleNotACrash() {
        val h = header(at = 0).also { for (i in 20 until 28) it[i] = 0xFF.toByte() }
        val sealed = cipher.seal(plaintext, h)
        // Its tag (day u32 max) is "yesterday" at day 0, so it authenticates and is then stale.
        assertEquals(PayloadSealError.STALE, sealError { cipher.open(sealed, h, 0L) })
    }

    @Test
    fun epochDayIsUtcDaysClampedAtZero() {
        assertEquals(DAY, LoopCipher.epochDay(NOW))
        assertEquals(0u, LoopCipher.epochDay(0))
        assertEquals(0u, LoopCipher.epochDay(86_399_999))
        assertEquals(1u, LoopCipher.epochDay(86_400_000))
        assertEquals(0u, LoopCipher.epochDay(-1))
        assertEquals(0u, LoopCipher.epochDay(Long.MIN_VALUE))
        assertEquals(UInt.MAX_VALUE, LoopCipher.epochDay(Long.MAX_VALUE))
    }

    @Test
    fun associatedDataZeroesOnlyTheRelayFields() {
        val h = ByteArray(32) { 0xFF.toByte() }
        val aad = LoopCipher.associatedData(h)
        for (i in 0 until 32) {
            val expected = when (i) {
                2, 30, 31 -> 0
                3 -> 0xFE
                else -> 0xFF
            }
            assertEquals("byte $i", expected, aad[i].toInt() and 0xFF)
        }
        assertEquals(0xFF.toByte(), h[2]) // the input is untouched
    }

    @Test
    fun malformedInputIsRejected() {
        val h = header()
        val sealed = cipher.seal(plaintext, h)
        for (length in 0 until 32) {
            assertEquals(PayloadSealError.MALFORMED, sealError { cipher.open(sealed.copyOf(length), h, NOW) })
        }
        assertNull(LoopCipher.loopTag(byteArrayOf(1, 2, 3)))
        assertArrayEquals(sealed.copyOf(4), LoopCipher.loopTag(sealed))
        assertEquals(PayloadSealError.MALFORMED, sealError { cipher.open(sealed, h.copyOf(31), NOW) })
        assertEquals(PayloadSealError.MALFORMED, sealError { cipher.seal(plaintext, ByteArray(33)) })
    }

    @Test
    fun otherLoopsAreForeign() {
        val h = header()
        val sealed = cipher.seal(plaintext, h)
        assertEquals(PayloadSealError.FOREIGN_LOOP, sealError { LoopCipher(Crypto.randomBytes(32)).open(sealed, h, NOW) })
        val stranger = LoopCipher(Crypto.randomBytes(32)).seal(plaintext, h)
        val spliced = cipher.tag(DAY) + stranger.copyOfRange(4, stranger.size)
        assertEquals(PayloadSealError.AUTH_FAILED, sealError { cipher.open(spliced, h, NOW) })
    }
}
