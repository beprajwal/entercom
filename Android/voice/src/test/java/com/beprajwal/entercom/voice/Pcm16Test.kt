package com.beprajwal.entercom.voice
import org.junit.Assert.*
import org.junit.Test
class Pcm16Test {
    @Test fun encodingClampsFiniteSamplesToLittleEndianPcm16() {
        assertArrayEquals(byteArrayOf(1,-128,1,-128,0,0,-1,127,-1,127),Pcm16.encode(floatArrayOf(-2f,-1f,0f,1f,2f)))
        assertArrayEquals(floatArrayOf(-1f,0f,32767f/32768),Pcm16.decode(byteArrayOf(0,-128,0,0,-1,127)),0f)
    }
    @Test(expected=IllegalArgumentException::class) fun rejectsNonfiniteSamples() { Pcm16.encode(floatArrayOf(Float.NaN)) }
    @Test(expected=IllegalArgumentException::class) fun rejectsPartialSamples() { Pcm16.decode(byteArrayOf(0)) }
    @Test fun codecBufferCopiesOnlyOutputWindowAndLeavesPositionUntouched() {
        val source=java.nio.ByteBuffer.wrap(byteArrayOf(99,1,2,3,98)).apply{position(1)}
        assertArrayEquals(byteArrayOf(1,2,3),CodecBuffers.copyWindow(source,1,3))
        assertEquals(1,source.position())
        source.put(1,9);assertArrayEquals(byteArrayOf(9),CodecBuffers.copyWindow(source,1,1))
    }
    @Test(expected=IllegalArgumentException::class) fun outputWindowCannotEscapeCodecBuffer() {
        CodecBuffers.copyWindow(java.nio.ByteBuffer.allocate(4),2,Int.MAX_VALUE)
    }

}
