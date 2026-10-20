package com.beprajwal.entercom.voice
import org.junit.Assert.*
import org.junit.Test
class SampleRingTest {
    @Test fun appendBeyondCapacityKeepsTailAtAbsoluteIndices() {
        val ring=SampleRing(4);ring.append(FloatArray(10){it.toFloat()})
        assertEquals(10L,ring.written);assertEquals(6L,ring.oldest)
        assertArrayEquals(floatArrayOf(6f,7f,8f,9f),ring.slice(-10,100),0f)
        ring.append(floatArrayOf(10f));assertArrayEquals(floatArrayOf(7f,8f,9f,10f),ring.slice(0,20),0f)
    }
    @Test fun emptyAppendAndOutOfRangeSlicesAreEmpty() {
        val ring=SampleRing(4);ring.append(floatArrayOf());assertEquals(0L,ring.written)
        assertTrue(ring.slice(-10,20).isEmpty());ring.append(floatArrayOf(1f,2f))
        assertTrue(ring.slice(2,1).isEmpty());assertTrue(ring.slice(10,20).isEmpty())
    }
    @Test fun inputAndReturnedSamplesAreSnapshots() {
        val ring=SampleRing(4);val input=floatArrayOf(1f,2f);ring.append(input);input[0]=9f
        val copy=ring.slice(0,2);copy[0]=8f;assertArrayEquals(floatArrayOf(1f,2f),ring.slice(0,2),0f)
    }
    @Test(expected=IllegalArgumentException::class) fun capacityMustBePositive() { SampleRing(0) }
}
