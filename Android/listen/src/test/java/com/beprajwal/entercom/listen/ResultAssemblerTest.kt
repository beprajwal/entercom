package com.beprajwal.entercom.listen
import org.junit.Assert.*
import org.junit.Test
class ResultAssemblerTest {
    private fun clock()=SessionClock().apply {beginSession(4,2);submitted(AudioFeed(2,160000,FloatArray(16000)))}
    @Test fun partialIdentityIsStableAndStartsOnlyStayEstimated() {
        val c=clock();val a=ResultAssembler(c)
        a.speechBegan(4)
        c.submitted(AudioFeed(2,176000,FloatArray(16000)))
        val p=a.assemble(RecognitionEvent.Text(4,"entercom",false,listOf(Part("entercom",100))))!!
        assertEquals(11.0,p.segment.start,0.0);assertEquals(TimingQuality.Estimated,p.quality);assertTrue(p.segment.words.isEmpty())
        c.submitted(AudioFeed(2,192000,FloatArray(16000)))
        val f=a.assemble(RecognitionEvent.Text(4,"entercom hazard",true))!!
        assertEquals(p.segment.start,f.segment.start,0.0)
        assertNull(a.assemble(RecognitionEvent.Text(4,"entercom hazard",true)))
        assertNull(a.assemble(RecognitionEvent.Text(3,"old",true)))
        a.speechBegan(4);assertNotNull(a.assemble(RecognitionEvent.Text(4,"entercom hazard",true)))
    }
    @Test fun completeIntervalsMustBeMonotonicAndInsideSubmittedPcm() {
        val c=clock();val a=ResultAssembler(c)
        val reliable=a.assemble(RecognitionEvent.Text(4,"hello radio",false,listOf(Part("hello",100,300),Part("radio",400,700))))!!
        assertEquals(TimingQuality.Words,reliable.quality)
        assertEquals(10.1,reliable.segment.words.first().start,1e-9)
        listOf(listOf(Part("hello",100)),listOf(Part("hello",-1,300)),listOf(Part("hello",400,300)),
            listOf(Part("hello",200,400),Part("radio",100,500)),listOf(Part("hello",100,2000)),
            listOf(Part("wrong",100,300))).forEach { parts ->
            val coarse=a.assemble(RecognitionEvent.Text(4,"hello radio",false,parts))!!
            assertEquals(TimingQuality.Estimated,coarse.quality);assertTrue(coarse.segment.words.isEmpty())
        }
    }
}
