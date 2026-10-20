package com.beprajwal.entercom.core

/**
 * The loop a radio speaks for: radios advertise today's loop tag and only link
 * to peers showing one of the current tags (today's, yesterday's, tomorrow's;
 * today's first), so phones of other loops never take a link slot.
 */
class LoopTags(private val provider: (nowMillis: Long) -> List<UInt>) {
    constructor(sealer: PayloadSealer) : this(sealer::tags)

    /** The tags a peer may show at [nowMillis]. */
    fun current(nowMillis: Long = System.currentTimeMillis()): List<UInt> = provider(nowMillis)

    /** What to advertise at [nowMillis]: today's tag. */
    fun advertised(nowMillis: Long = System.currentTimeMillis()): UInt? = provider(nowMillis).firstOrNull()

    companion object {
        /**
         * The accept rule both radios share. A tagged radio takes only peers
         * showing one of its current tags; an untagged one ([ours] null) only
         * untagged peers.
         */
        fun accepts(peerTag: UInt?, ours: LoopTags?, nowMillis: Long = System.currentTimeMillis()): Boolean {
            if (ours == null) return peerTag == null
            if (peerTag == null) return false
            return peerTag in ours.current(nowMillis)
        }

        /** Eight lower-case hex digits. */
        fun hex(tag: UInt): String = tag.toString(16).padStart(8, '0')

        fun parse(hex: String?): UInt? {
            if (hex == null || hex.length != 8) return null
            if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            return hex.toUInt(16)
        }

        /** Big-endian bytes. */
        fun bytes(tag: UInt): ByteArray = ByteWriter().apply { u32(tag) }.toByteArray()

        fun tag(data: ByteArray?): UInt? {
            if (data == null || data.size != 4) return null
            return ByteReader(data).u32()
        }
    }
}
