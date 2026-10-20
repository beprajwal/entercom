package com.beprajwal.entercom.voice

import com.google.gson.JsonParser
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SignalsTest {
    @Test fun pinsSwiftFixtureSourceLevels() {
        val fixture = JsonParser.parseString(File(System.getProperty("entercom.fixtures"), "opus.json").readText()).asJsonObject
        for (c in fixture.getAsJsonArray("cases")) {
            val clip = c.asJsonObject
            val source = if (clip["id"].asString == "noise") Signals.noise() else Signals.tone440()
            assertEquals(16_000, source.size)
            assertEquals(clip["sourceRmsE4"].asInt, Signals.rmsE4(source))
        }
    }
    @Test fun tonePeakAndAmplitude() {
        assertEquals(440.0, Signals.peakHz(Signals.tone440()), 4.0)
        assertTrue(Signals.tone440().all { it in -0.3f..0.3f })
    }
    @Test fun deterministicRecipesAndEmptyMeasurements() {
        assertArrayEquals(Signals.noise(), Signals.noise(), 0f)
        assertEquals(0.0, Signals.rms(floatArrayOf()), 0.0)
        assertEquals(0.0, Signals.peakHz(FloatArray(100)), 0.0)
        assertEquals(0, Signals.noise(0).size)
        assertEquals(321, Signals.tone440(321).size)
    }
}
