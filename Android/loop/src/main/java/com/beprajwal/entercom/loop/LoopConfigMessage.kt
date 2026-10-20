package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.NodeId

/**
 * Loop config message: envelope type 6, reliable. Carries the whole config —
 * byte for byte the invite's tail after loopId and key — so any one copy
 * brings a member up to date.
 */
object LoopConfigMessage {
    const val RAW_TYPE: UByte = 6u

    fun payload(config: LoopConfig): ByteArray = WireWriter().also { ConfigWire.write(config, it) }.toByteArray()

    /** Throws [LoopDecodeException]. */
    fun decode(payload: ByteArray): LoopConfig {
        val r = WireReader(payload)
        val config = ConfigWire.read(r)
        r.finish()
        return config
    }
}

/** Why a received loop config message was dropped (see [applying]). */
enum class LoopConfigRejection {
    /** The config's editor isn't the envelope's sender. */
    EDITOR_MISMATCH,

    /** More than [MAX_VERSION_JUMP] versions ahead of ours. */
    VERSION_JUMP,
}

class LoopConfigRejectionException(val rejection: LoopConfigRejection) : Exception(rejection.name)

/** Largest version step a received config may take over ours. */
const val MAX_VERSION_JUMP: UInt = 1000u

/**
 * Last-writer-wins merge: higher version, then higher editor; identical stamps
 * fall back to the encoded bytes (unsigned, lexicographic) so the result is
 * order-independent. Commutative, associative and idempotent.
 */
fun LoopConfig.Companion.merge(a: LoopConfig, b: LoopConfig): LoopConfig {
    if (a.supersedes(b)) return a
    if (b.supersedes(a)) return b
    val ea = LoopConfigMessage.payload(a)
    val eb = LoopConfigMessage.payload(b)
    return if (lexicographicallyPrecedes(ea, eb)) b else a
}

private fun lexicographicallyPrecedes(a: ByteArray, b: ByteArray): Boolean {
    for (i in 0 until minOf(a.size, b.size)) {
        val x = a[i].toInt() and 0xFF
        val y = b[i].toInt() and 0xFF
        if (x != y) return x < y
    }
    return a.size < b.size
}

/**
 * The config to switch to when [incoming] arrives in a loop config message
 * sent by [sentBy] (the envelope's senderId), or null to keep this one.
 * Throws [LoopConfigRejectionException] when the editor isn't the sender or
 * the version jumps more than [MAX_VERSION_JUMP] past ours.
 */
fun LoopConfig.applying(incoming: LoopConfig, sentBy: NodeId): LoopConfig? {
    if (incoming.editor != sentBy) throw LoopConfigRejectionException(LoopConfigRejection.EDITOR_MISMATCH)
    if (incoming.version.toULong() > version.toULong() + MAX_VERSION_JUMP.toULong()) {
        throw LoopConfigRejectionException(LoopConfigRejection.VERSION_JUMP)
    }
    val merged = LoopConfig.merge(this, incoming)
    return if (merged == this) null else merged
}
