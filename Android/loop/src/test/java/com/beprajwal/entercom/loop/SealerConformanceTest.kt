package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.ByteReader
import com.beprajwal.entercom.core.Envelope
import com.beprajwal.entercom.core.Messenger
import com.beprajwal.entercom.core.MessageType
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.PayloadSealError
import com.beprajwal.entercom.core.PayloadSealException
import com.beprajwal.entercom.core.PayloadSealer
import com.beprajwal.entercom.core.RawEnvelope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** [LoopCipher] as core's [PayloadSealer], and the time windows the two layers must agree on. */
class SealerConformanceTest {
    private val cipher = LoopCipher(LoopFixtures.keyBytes)

    @Test
    fun loopCipherIsAPayloadSealer() {
        val sealer: PayloadSealer = cipher
        assertEquals(LoopCipher.OVERHEAD, sealer.overhead)
        val now = System.currentTimeMillis()
        val raw = RawEnvelope(MessageType.PRESET.raw, 8u, 0u, 1u, NodeId(2u), now.toULong(), ByteArray(5 + sealer.overhead))
        val header = raw.encoded().copyOf(Envelope.HEADER_SIZE)
        val sealed = sealer.seal("HELLO".encodeToByteArray(), header)
        assertArrayEquals("HELLO".encodeToByteArray(), sealer.open(sealed, header, now))
        val otherMsgId = header.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() }
        val e = assertThrows(PayloadSealException::class.java) { sealer.open(sealed, otherMsgId, now) }
        assertEquals(PayloadSealError.AUTH_FAILED, e.error)
    }

    @Test
    fun tagsAreTheCurrentTagsAsBigEndianWords() {
        val now = 1_760_000_000_000L
        val words = cipher.currentTags(now).map { ByteReader(it).u32()!! }
        assertEquals(words, cipher.tags(now))
        assertEquals(3, cipher.tags(now).size)
        assertNotEquals(words, LoopCipher(Crypto.randomBytes(32)).tags(now))
    }

    @Test
    fun storeAndForwardFitsInsideTheCipherWindow() {
        // A replayed reliable frame is at most reliableMaxOriginAge old by the
        // sender's clock; the receiver's clock may be off by the skew allowance.
        // It must still open.
        assertTrue(
            Messenger.RELIABLE_MAX_ORIGIN_AGE_SECONDS + Messenger.CLOCK_SKEW_ALLOWANCE_SECONDS <= LoopCipher.DEFAULT_MAX_AGE_MILLIS / 1000.0,
        )
    }

    @Test
    fun dedupOutlivesEveryFrameTheCipherStillOpens() {
        // An authentic frame opens until maxAge past its stamp, and its stamp may
        // be up to maxFutureSkew ahead of the receiver: dedup must remember it
        // for at least that long after first sight.
        val window = (LoopCipher.DEFAULT_MAX_AGE_MILLIS + LoopCipher.MAX_FUTURE_SKEW_MILLIS) / 1000.0
        assertTrue(Messenger.DEDUP_RETENTION_SECONDS >= window)
        assertTrue(Messenger.RELIABLE_DEDUP_RETENTION_SECONDS >= window)
        // ...and hold that many minutes of a busy mesh (≈ 18 msg/s).
        assertTrue(Messenger.DEDUP_CAPACITY / Messenger.DEDUP_RETENTION_SECONDS >= 16)
    }
}
