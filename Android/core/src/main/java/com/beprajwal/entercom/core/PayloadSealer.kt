package com.beprajwal.entercom.core

/**
 * Why a sealed payload was refused. Every case means the same to the
 * messenger: drop the frame, count it, don't relay it, don't let it touch the
 * roster or dedup.
 */
enum class PayloadSealError {
    /** Not our loop's tag for yesterday, today or tomorrow: another loop's traffic. */
    FOREIGN_LOOP,

    /** Our loop tag but authentication failed: tampered, corrupted, or an authenticated header field changed. */
    AUTH_FAILED,

    /** Too short to hold the sealing overhead, or a header that isn't 32 bytes. */
    MALFORMED,

    /** Authentic, but its authenticated timestamp is outside the freshness window. */
    STALE,
}

class PayloadSealException(val error: PayloadSealError) : Exception(error.name)

/**
 * Seals and opens envelope payloads for one loop (`LoopCipher` in `loop`).
 *
 * - [seal] gets the final 32-byte header, whose payloadLen is already
 *   `payload.size + overhead`, and returns exactly that many bytes.
 * - [open] must accept the frame after relays changed ttl, the header CRC and
 *   the replayed flag (and nothing else).
 * - [tags] are the loop tags a radio advertises (first) and accepts (any).
 *
 * Both throw [PayloadSealException].
 */
interface PayloadSealer {
    val overhead: Int
    fun seal(payload: ByteArray, header32: ByteArray): ByteArray
    fun open(sealed: ByteArray, header32: ByteArray, nowMillis: Long): ByteArray
    fun tags(nowMillis: Long): List<UInt>
}
