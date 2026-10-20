package com.beprajwal.entercom.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Swift `ChunkerTests` (7) and `ble.json`'s chunker and reassembler vectors. */
class ChunkerTest {
    private val frame = ByteArray(1_000) { (it % 251).toByte() }

    @Test
    fun splitVectors() {
        for (c in Fixtures.cases("ble", "chunker.split")) {
            val chunks = Chunker.split(c.bytes("frame"), c.int("frameKey").toUShort(), c.int("maxChunkBytes"))
            assertEquals(c.id, c.obj("expect").strings("chunks"), chunks.map(Fixtures::hex))
        }
    }

    @Test
    fun reassemblerVectors() {
        for (c in Fixtures.cases("ble", "reassembler")) {
            val r = Reassembler()
            val frames = mutableListOf<String>()
            for (chunk in c.getAsJsonArray("chunks").map { it.asJsonObject }) {
                r.ingest(chunk.bytes("bytes"), chunk.int("at") / 10.0)?.let { frames += Fixtures.hex(it) }
            }
            val expect = c.obj("expect")
            assertEquals(c.id, expect.strings("frames"), frames)
            assertEquals(c.id, expect.int("pending"), r.pendingFrames)
        }
    }

    @Test
    fun splitSizesAndHeaders() {
        val chunks = Chunker.split(frame, 0x0A0Bu, 186)
        // 180 data bytes per chunk → ceil(1000/180) = 6 chunks
        assertEquals(6, chunks.size)
        assertTrue(chunks.all { it.size <= 186 })
        assertArrayEquals(byteArrayOf(0x0A, 0x0B, 0x00, 0x02, 0x00, 0x06), chunks[2].copyOf(6))
    }

    @Test
    fun emptyFrameIsOneHeaderOnlyChunk() {
        val r = Reassembler()
        val chunks = Chunker.split(ByteArray(0), 1u, 20)
        assertEquals(1, chunks.size)
        assertArrayEquals(ByteArray(0), r.ingest(chunks[0], 0.0))
    }

    @Test
    fun inOrderRoundTrip() {
        val r = Reassembler()
        var out: ByteArray? = null
        for (c in Chunker.split(frame, 7u, 100)) out = r.ingest(c, 0.0) ?: out
        assertArrayEquals(frame, out)
        assertEquals(0, r.pendingFrames)
    }

    @Test
    fun outOfOrderRoundTrip() {
        val r = Reassembler()
        var out: ByteArray? = null
        for (c in Chunker.split(frame, 7u, 100).reversed()) out = r.ingest(c, 0.0) ?: out
        assertArrayEquals(frame, out)
    }

    @Test
    fun interleavedFramesBothComplete() {
        val r = Reassembler()
        val other = ByteArray(300) { 0xEE.toByte() }
        val a = Chunker.split(frame, 1u, 100)
        val b = Chunker.split(other, 2u, 100)
        val done = mutableListOf<ByteArray>()
        for (i in 0 until maxOf(a.size, b.size)) {
            if (i < a.size) r.ingest(a[i], 0.0)?.let { done += it }
            if (i < b.size) r.ingest(b[i], 0.0)?.let { done += it }
        }
        assertEquals(2, done.size)
        assertTrue(done.any { it.contentEquals(frame) })
        assertTrue(done.any { it.contentEquals(other) })
    }

    @Test
    fun incompleteFrameTimesOut() {
        val r = Reassembler(timeout = 5.0)
        val chunks = Chunker.split(frame, 3u, 100)
        for (c in chunks.dropLast(1)) r.ingest(c, 0.0)
        assertEquals(1, r.pendingFrames)
        // The last chunk arrives after the timeout: the stale partial was
        // purged, so this lone chunk starts a new partial and nothing completes.
        assertNull(r.ingest(chunks.last(), 5.1))
        assertEquals(1, r.pendingFrames)
        r.purge(20.0)
        assertEquals(0, r.pendingFrames)
    }

    @Test
    fun malformedChunksIgnored() {
        val r = Reassembler()
        assertNull(r.ingest(byteArrayOf(1, 2, 3), 0.0)) // shorter than the header
        assertNull(r.ingest(byteArrayOf(0, 1, 0, 5, 0, 2, 9), 0.0)) // index ≥ count
        assertNull(r.ingest(byteArrayOf(0, 1, 0, 0, 0, 0, 9), 0.0)) // count 0
        assertEquals(0, r.pendingFrames)
    }
}
