package com.beprajwal.entercom.listen
import com.beprajwal.entercom.voice.TranscriptSegment
import org.junit.Assert.*
import org.junit.Test
class WakeWordDetectorTest {
    @Test fun lastWholeWakeDeduplicatesOnBothClocksAndResetKeepsWallDebounce() {
        var now = 0.0
        val d = WakeWordDetector(now={now})
        assertNull(d.ingest(TranscriptSegment("superintercom",0.0,1.0,false)))
        val hit = d.ingest(TranscriptSegment.timed("entercom left intercom right",1.0,5.0,false))!!
        assertEquals("right",hit.after)
        assertEquals(3,hit.wordsThroughWake)
        assertEquals(4.0,hit.wordEnd,0.0)
        now=1.99;d.resetAudioClock()
        assertNull(d.ingest(TranscriptSegment("entercom",0.0,1.0,false)))
        now=2.0
        assertNotNull(d.ingest(TranscriptSegment("entercom",0.0,1.0,false)))
        now=4.0
        assertNull(d.ingest(TranscriptSegment("intercom",0.0,1.99,true)))
        assertNotNull(d.ingest(TranscriptSegment("intercom",1.0,2.0,true)))
        d.suppress(10.0);now=10.0
        assertNull(d.ingest(TranscriptSegment("enter com",8.0,10.0,true)))
        assertNotNull(d.ingest(TranscriptSegment("enter com",9.0,10.01,true)))
    }
    @Test fun variantsNormalizeWhenChanged() {
        val d=WakeWordDetector(variants=listOf("HELLO RADIO"),now={0.0})
        assertEquals("hello radio",d.ingest(TranscriptSegment("Hello radio!",0.0,1.0,true))!!.variant)
    }
}
