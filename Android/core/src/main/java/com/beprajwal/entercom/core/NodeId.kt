package com.beprajwal.entercom.core

import java.security.SecureRandom

/** Random 64-bit device identity, generated once per install and persisted. */
@JvmInline
value class NodeId(val raw: ULong) : Comparable<NodeId> {
    override fun compareTo(other: NodeId): Int = raw.compareTo(other.raw)

    /** 16 lower-case hex digits, as on iOS. */
    override fun toString(): String = raw.toString(16).padStart(16, '0')

    companion object {
        private val rng = SecureRandom()

        /** Uniform over 1…2^64 − 1 (never 0). */
        fun random(): NodeId {
            while (true) {
                val v = rng.nextLong().toULong()
                if (v != 0uL) return NodeId(v)
            }
        }
    }
}
