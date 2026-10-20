package com.beprajwal.entercom.listen
import com.beprajwal.entercom.voice.TranscriptSegment
import org.junit.Assert.*
import org.junit.Test
class CommandWindowTest {
    private fun window()=CommandWindow(KeyMatcher(listOf("HAZARD")),Boundary(0.0),0.0)
    @Test fun repeatedPartialDoesNotExtendDeadline() {
        val w=window()
        w.ingest(TranscriptSegment("hazard",0.1,0.5,false),0.6)
        w.ingest(TranscriptSegment("hazard",0.1,0.5,false),1.1)
        assertEquals(1.8,w.nextDeadline!!,0.000001)
        assertNull(w.tick(1.79));assertEquals(Outcome.Preset("HAZARD"),w.tick(1.8))
        assertNull(w.tick(2.0));assertNull(w.ingest(TranscriptSegment("hazard",0.1,0.5,true),2.0))
    }
    @Test fun untimedWakeRefinementDropsPositionAndFinalClosesOnce() {
        val w=CommandWindow(KeyMatcher(listOf("HAZARD")),Boundary(1.6,1.0,1),10.0)
        w.ingest(TranscriptSegment("intercom",1.0,1.6,false),10.0)
        assertEquals("",w.heard)
        assertEquals(Outcome.Preset("HAZARD"),w.ingest(TranscriptSegment("intercom hazard",1.0,2.3,true),10.4))
    }
    @Test fun silenceAndHardCapAndSupersededPartials() {
        assertEquals(Outcome.Silence,window().tick(4.7))
        val w=window()
        w.ingest(TranscriptSegment("the",0.2,0.5,false),0.5)
        w.ingest(TranscriptSegment("bridge out",0.6,1.2,false),0.8)
        w.ingest(TranscriptSegment("the bridge is out",0.2,1.4,true),1.0)
        assertEquals("the bridge is out",w.heard)
        assertEquals(Outcome.Speech,w.tick(10.0))
    }
}
