package com.beprajwal.entercom.listen
import org.junit.Assert.*
import org.junit.Test
class SessionClockTest {
    @Test fun nonzeroRestartUsesRingCoordinatesAndRejectsGapsAndOldRuns() {
        val c=SessionClock();c.beginSession(1,7)
        assertTrue(c.submitted(AudioFeed(7,32000,FloatArray(320))))
        assertEquals(2.0,c.firstSeconds!!,0.0)
        assertEquals(2.02,c.audioNow,1e-9)
        assertFalse(c.submitted(AudioFeed(7,32640,FloatArray(320))))
        assertFalse(c.submitted(AudioFeed(8,32320,FloatArray(320))))
        assertEquals(2.02,c.audioNow,1e-9)
        c.beginSession(2,7);assertTrue(c.submitted(AudioFeed(7,32320,FloatArray(320))))
        assertEquals(2.02,c.firstSeconds!!,1e-9)
        assertEquals(2.03,c.relativeSeconds(10)!!,1e-9)
        assertNull(c.relativeSeconds(-1));assertNull(c.relativeSeconds(1000))
    }
}
