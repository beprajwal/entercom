package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.ByteReader
import com.beprajwal.entercom.core.ByteWriter
import com.beprajwal.entercom.core.Envelope
import com.beprajwal.entercom.core.PayloadSealError
import com.beprajwal.entercom.core.PayloadSealException
import com.beprajwal.entercom.core.PayloadSealer

/**
 * Seals and opens envelope payloads with the loop key (M3 spec §3), byte for
 * byte as `LoopCipher.swift`.
 *
 * Sealed payload: `loopTag(4) · nonce(12) · ciphertext · tag(16)` under
 * AES-256-GCM with `encKey`. The 32-byte header is the associated data, with
 * the relay-mutable fields masked: ttl (byte 2), the replayed flag (byte 3
 * bit 0) and the CRC (bytes 30–31).
 *
 * Keys: `encKey = HKDF-SHA256(loopKey, ∅, "entercom-enc-v1", 32)`,
 * `tagKey = HKDF-SHA256(loopKey, ∅, "entercom-tag-v1", 32)`; the loop tag is
 * `HMAC-SHA256(tagKey, "entercom-loop-tag" · day(u32 BE))[0..4]`.
 *
 * Freshness: `open` rejects authentic frames stamped more than
 * [maxAgeMillis] ago or [MAX_FUTURE_SKEW_MILLIS] ahead ([PayloadSealError.STALE]).
 */
class LoopCipher(key: ByteArray, val maxAgeMillis: Long = DEFAULT_MAX_AGE_MILLIS) : PayloadSealer {
    private val encKey = encryptionKey(key)
    private val tagKey = tagKey(key)

    constructor(loop: Loop, maxAgeMillis: Long = DEFAULT_MAX_AGE_MILLIS) : this(loop.keyData, maxAgeMillis)

    override val overhead: Int get() = OVERHEAD

    /** First 4 bytes of `HMAC-SHA256(tagKey, "entercom-loop-tag" · day)`. */
    fun tag(epochDay: UInt): ByteArray {
        val message = ByteWriter().apply {
            bytes(LOOP_TAG_LABEL)
            u32(epochDay)
        }.toByteArray()
        return Crypto.hmacSha256(tagKey, message).copyOf(TAG_SIZE)
    }

    /** Today's, yesterday's and tomorrow's tags (wrapping at the ends of u32), today's first. */
    fun currentTags(nowMillis: Long): List<ByteArray> {
        val day = epochDay(nowMillis)
        return listOf(tag(day), tag(day - 1u), tag(day + 1u))
    }

    override fun tags(nowMillis: Long): List<UInt> = currentTags(nowMillis).map { ByteReader(it).u32()!! }

    override fun seal(payload: ByteArray, header32: ByteArray): ByteArray =
        seal(payload, header32, Crypto.randomBytes(NONCE_SIZE))

    /** [seal] with an explicit nonce: the golden vectors pin exact bytes. Never reuse a nonce outside tests. */
    internal fun seal(payload: ByteArray, header32: ByteArray, nonce: ByteArray): ByteArray {
        if (header32.size != Envelope.HEADER_SIZE || nonce.size != NONCE_SIZE) throw PayloadSealException(PayloadSealError.MALFORMED)
        val box = Crypto.aesGcmSeal(encKey, nonce, payload, associatedData(header32))
        return tag(epochDayOfTimestamp(timestampMillis(header32))) + nonce + box
    }

    override fun open(sealed: ByteArray, header32: ByteArray, nowMillis: Long): ByteArray {
        if (header32.size != Envelope.HEADER_SIZE || sealed.size < OVERHEAD) throw PayloadSealException(PayloadSealError.MALFORMED)
        val claimed = sealed.copyOf(TAG_SIZE)
        // Check all three without short-circuiting, so timing says nothing about which matched.
        val known = currentTags(nowMillis).map { Crypto.constantTimeEquals(claimed, it) }
        if (true !in known) throw PayloadSealException(PayloadSealError.FOREIGN_LOOP)
        val nonce = sealed.copyOfRange(TAG_SIZE, TAG_SIZE + NONCE_SIZE)
        val box = sealed.copyOfRange(TAG_SIZE + NONCE_SIZE, sealed.size)
        val plaintext = Crypto.aesGcmOpen(encKey, nonce, box, associatedData(header32))
            ?: throw PayloadSealException(PayloadSealError.AUTH_FAILED)
        // Checked after authentication, so STALE means an authentic but old (or far-future) frame.
        if (!isFresh(timestampMillis(header32), nowMillis)) throw PayloadSealException(PayloadSealError.STALE)
        return plaintext
    }

    private fun isFresh(stampMillis: ULong, nowMillis: Long): Boolean {
        if (stampMillis > Long.MAX_VALUE.toULong()) return false
        val age = try {
            Math.subtractExact(nowMillis, stampMillis.toLong())
        } catch (_: ArithmeticException) {
            return false
        }
        return age <= maxAgeMillis && -age <= MAX_FUTURE_SKEW_MILLIS
    }

    companion object {
        const val TAG_SIZE = 4
        const val NONCE_SIZE = 12
        const val MAC_SIZE = 16

        /** Bytes a sealed payload adds to the plaintext. */
        const val OVERHEAD = TAG_SIZE + NONCE_SIZE + MAC_SIZE

        /** With the future skew, inside core's 17-minute dedup memory. */
        const val DEFAULT_MAX_AGE_MILLIS = 14 * 60_000L
        const val MAX_FUTURE_SKEW_MILLIS = 2 * 60_000L

        val ENC_LABEL = "entercom-enc-v1".encodeToByteArray()
        val TAG_LABEL = "entercom-tag-v1".encodeToByteArray()
        val LOOP_TAG_LABEL = "entercom-loop-tag".encodeToByteArray()
        private const val MILLIS_PER_DAY = 86_400_000L

        /** `HKDF-SHA256(loopKey, salt: ∅, info: "entercom-enc-v1")`, 32 B. */
        fun encryptionKey(root: ByteArray): ByteArray = Hkdf.deriveKey(root, null, ENC_LABEL, 32)

        /** `HKDF-SHA256(loopKey, salt: ∅, info: "entercom-tag-v1")`, 32 B. */
        fun tagKey(root: ByteArray): ByteArray = Hkdf.deriveKey(root, null, TAG_LABEL, 32)

        /** Whole UTC days since 1970; negative dates clamp to 0, far-future ones to u32 max. */
        fun epochDay(nowMillis: Long): UInt {
            val day = Math.floorDiv(nowMillis, MILLIS_PER_DAY)
            return day.coerceIn(0L, UInt.MAX_VALUE.toLong()).toUInt()
        }

        private fun epochDayOfTimestamp(stampMillis: ULong): UInt =
            (stampMillis / MILLIS_PER_DAY.toULong()).coerceAtMost(UInt.MAX_VALUE.toULong()).toUInt()

        /** The loop tag a sealed payload claims, or null if it's too short. */
        fun loopTag(sealed: ByteArray): ByteArray? = if (sealed.size >= OVERHEAD) sealed.copyOf(TAG_SIZE) else null

        /** The header's timestamp (bytes 20–27, big-endian ms since 1970). */
        fun timestampMillis(header32: ByteArray): ULong = ByteReader(header32.copyOfRange(20, 28)).u64()!!

        /** The header with the relay-mutable fields zeroed. */
        fun associatedData(header32: ByteArray): ByteArray = header32.copyOf().also {
            it[2] = 0
            it[3] = (it[3].toInt() and Envelope.REPLAYED_FLAG.toInt().inv()).toByte()
            it[30] = 0
            it[31] = 0
        }
    }
}
