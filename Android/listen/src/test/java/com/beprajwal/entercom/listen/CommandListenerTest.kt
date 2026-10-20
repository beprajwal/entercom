package com.beprajwal.entercom.listen
import com.beprajwal.entercom.voice.TranscriptSegment
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
@OptIn(ExperimentalCoroutinesApi::class)
class CommandListenerTest {
    @Test fun cancellationWinsOverPendingTimerAndLateFinal()=runTest {
        val results=mutableListOf<CommandResult>()
        val l=CommandListener(KeyMatcher(listOf("HAZARD")),Boundary(0.0),ListenTrigger.Button,
            scope=backgroundScope, now={testScheduler.currentTime/1000.0},audioNow={4.0},cutClip={_,_->floatArrayOf(1f)},onFinish={results+=it})
        l.startTimer();l.cancel();advanceTimeBy(5000);runCurrent()
        l.ingest(TranscriptSegment("hazard",0.0,1.0,true))
        assertEquals(listOf(CommandResult.Cancelled),results)
    }
    @Test fun speechAttachesBoundedClipAndClosesOnce()=runTest {
        val results=mutableListOf<CommandResult>()
        var range=0.0 to 0.0
        val l=CommandListener(KeyMatcher(listOf("HAZARD")),Boundary(3.0),ListenTrigger.Wake,
            scope=backgroundScope,now={testScheduler.currentTime/1000.0},audioNow={7.0},
            cutClip={a,b->range=a to b;floatArrayOf(1f,2f)},onFinish={results+=it})
        l.startTimer();l.ingest(TranscriptSegment("the bridge is out",3.2,4.4,true))
        advanceTimeBy(1200);runCurrent()
        assertEquals(3.0,range.first,0.0);assertEquals(4.8,range.second,0.000001)
        assertArrayEquals(floatArrayOf(1f,2f),(results.single() as CommandResult.Clip).samples,0f)
        l.tick();assertEquals(1,results.size)
    }
}
