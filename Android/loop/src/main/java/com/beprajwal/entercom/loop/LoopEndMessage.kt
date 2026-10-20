package com.beprajwal.entercom.loop

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import java.security.GeneralSecurityException

/**
 * "End for everyone": envelope type 7, reliable. Payload `loopId(16) ·
 * endedAt(8, ms, big-endian) · signature(64)`, an Ed25519 signature by the
 * starter's key over `"entercom-loop-end" · loopId · endedAt`.
 *
 * Tink signs deterministically (RFC 8032); CryptoKit signs with fresh
 * randomness. Both verify each other's signatures; `loop-end.json` pins the
 * deterministic bytes.
 */
object LoopEndMessage {
    const val RAW_TYPE: UByte = 7u
    const val SIGNATURE_SIZE = 64
    const val PAYLOAD_SIZE = LoopId.SIZE + 8 + SIGNATURE_SIZE
    private val DOMAIN = "entercom-loop-end".encodeToByteArray()

    /** The bytes the starter signs. */
    fun signedBytes(loopId: LoopId, endedAtMillis: ULong): ByteArray = WireWriter().apply {
        bytes(DOMAIN)
        bytes(loopId.bytes)
        u64(endedAtMillis)
    }.toByteArray()

    /** The end message for [loop], signed with its signing key: only the starter's phone can make one. */
    fun payload(loop: Loop, endedAtMillis: Long): ByteArray {
        val seed = loop.signingKey ?: throw LoopEndException(LoopEndError.NOT_STARTER)
        val millis = maxOf(0L, endedAtMillis).toULong()
        val signature = try {
            Ed25519Sign(seed).sign(signedBytes(loop.loopId, millis))
        } catch (_: GeneralSecurityException) {
            throw LoopEndException(LoopEndError.SIGNING_FAILED)
        }
        return WireWriter().apply {
            bytes(loop.loopId.bytes)
            u64(millis)
            bytes(signature)
        }.toByteArray()
    }
}

/** A verified end: the starter ended [loopId] at [endedAtMillis]. */
data class LoopEnd(val loopId: LoopId, val endedAtMillis: ULong, val endedBy: String)

/** Why this phone couldn't make an end message. */
enum class LoopEndError { NOT_STARTER, SIGNING_FAILED }

class LoopEndException(val error: LoopEndError) : Exception(error.name)

/** Why a received end message was dropped (and counted). */
enum class LoopEndRejection {
    /** Not `loopId · endedAt · signature` of the right length. */
    MALFORMED,

    /** The loop has no starter on record (joined with a v1 invite). */
    NO_STARTER,

    /** Names another loop. */
    WRONG_LOOP,

    /** Not signed by the starter's key. */
    BAD_SIGNATURE,
}

class LoopEndRejectionException(val rejection: LoopEndRejection) : Exception(rejection.name)

/** Checks a received end message against the starter's public key from the invite. */
fun Loop.verifyEnd(payload: ByteArray): LoopEnd {
    fun reject(r: LoopEndRejection): Nothing = throw LoopEndRejectionException(r)
    if (payload.size != LoopEndMessage.PAYLOAD_SIZE) reject(LoopEndRejection.MALFORMED)
    val starter = starter ?: reject(LoopEndRejection.NO_STARTER)
    val r = WireReader(payload)
    val loopId = LoopId.of(r.bytes(LoopId.SIZE))!!
    val millis = r.u64()
    val signature = r.bytes(LoopEndMessage.SIGNATURE_SIZE)
    if (loopId != this.loopId) reject(LoopEndRejection.WRONG_LOOP)
    try {
        Ed25519Verify(starter.publicKey).verify(signature, LoopEndMessage.signedBytes(loopId, millis))
    } catch (_: GeneralSecurityException) {
        reject(LoopEndRejection.BAD_SIGNATURE)
    } catch (_: RuntimeException) {
        // A starter key that isn't a curve point: whatever Tink throws, it doesn't verify.
        reject(LoopEndRejection.BAD_SIGNATURE)
    }
    return LoopEnd(loopId, millis, starter.name)
}
