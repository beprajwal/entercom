package com.beprajwal.entercom.voice

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class Decimate3Test {
    private fun tone(hz: Int) = FloatArray(48_000) { sin(2 * PI * hz * it / 48_000).toFloat() }
    @Test fun emptyAndShortLengths() {
        for (n in 0..100) assertEquals(n / 3, Decimate3.apply48k(FloatArray(n)).size)
    }
    @Test fun preservesVoiceBandAmplitude() {
        val result = Decimate3.apply48k(tone(440))
        assertEquals(16_000, result.size)
        assertEquals(sqrt(0.5), Signals.rms(result.copyOfRange(100,15_900)), 0.007)
    }
    @Test fun rejectsTenKhzByFortyDb() {
        val result = Decimate3.apply48k(tone(10_000)).copyOfRange(100,15_900)
        assertTrue("stop band RMS ${Signals.rms(result)}", Signals.rms(result) / sqrt(0.5) <= 0.01)
    }
}
