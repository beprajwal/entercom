package com.beprajwal.entercom.ble

/**
 * BLE-internal framing. One envelope ("frame") is split into GATT-sized
 * chunks, each prefixed with a 6-byte header `frameKey(2) · index(2) ·
 * count(2)`, big-endian. Core never sees chunks, only whole reassembled
 * frames. Swift `Chunker`.
 */
object Chunker {
    const val HEADER_SIZE = 6

    /**
     * Splits [frame] into chunks no longer than [maxChunkBytes] (header
     * included). An empty frame still produces one header-only chunk.
     */
    fun split(frame: ByteArray, frameKey: UShort, maxChunkBytes: Int): List<ByteArray> {
        require(maxChunkBytes > HEADER_SIZE) { "chunk must fit header plus data" }
        val body = maxChunkBytes - HEADER_SIZE
        val count = maxOf(1, (frame.size + body - 1) / body)
        require(count <= 0xFFFF) { "frame too large for chunk count field" }
        return List(count) { index ->
            val start = index * body
            val end = minOf(start + body, frame.size)
            val chunk = ByteArray(HEADER_SIZE + (end - start))
            for ((i, v) in listOf(frameKey.toInt(), index, count).withIndex()) {
                chunk[i * 2] = (v ushr 8).toByte()
                chunk[i * 2 + 1] = v.toByte()
            }
            frame.copyInto(chunk, HEADER_SIZE, start, end)
            chunk
        }
    }
}

/**
 * Rebuilds frames from chunks arriving on one link. Chunks may arrive out of
 * order and frames may interleave; a frame not completed within [timeout]
 * seconds is discarded. Time is injected for tests. Swift `Reassembler`.
 * Not thread-safe: one per link, used on the transport's thread.
 */
class Reassembler(val timeout: Double = 5.0) {
    private class Partial(val count: Int, val firstSeen: Double) {
        val parts = HashMap<Int, ByteArray>()
    }

    private val partials = HashMap<Int, Partial>()

    val pendingFrames: Int get() = partials.size

    /** The completed frame when [chunk] was its last missing piece. */
    fun ingest(chunk: ByteArray, now: Double): ByteArray? {
        purge(now)
        if (chunk.size < Chunker.HEADER_SIZE) return null
        fun u16(at: Int) = ((chunk[at].toInt() and 0xFF) shl 8) or (chunk[at + 1].toInt() and 0xFF)
        val key = u16(0)
        val index = u16(2)
        val count = u16(4)
        if (count <= 0 || index >= count) return null

        var partial = partials[key] ?: Partial(count, now)
        // A reused key with a different count means the old frame was abandoned.
        if (partial.count != count) partial = Partial(count, now)
        partial.parts[index] = chunk.copyOfRange(Chunker.HEADER_SIZE, chunk.size)

        if (partial.parts.size != partial.count) {
            partials[key] = partial
            return null
        }
        partials.remove(key)
        val out = java.io.ByteArrayOutputStream()
        for (i in 0 until partial.count) out.write(partial.parts.getValue(i))
        return out.toByteArray()
    }

    fun purge(now: Double) {
        partials.values.removeAll { now - it.firstSeen > timeout }
    }
}
