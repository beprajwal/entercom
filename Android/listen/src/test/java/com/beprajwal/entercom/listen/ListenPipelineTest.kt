package com.beprajwal.entercom.listen
import com.beprajwal.entercom.voice.InputRing
import com.beprajwal.entercom.voice.InputStatus
import com.beprajwal.entercom.voice.InputAvailability
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class FakeCapture: ListenCapture {
    override val ring=InputRing()
    override var run=1L
    override val level=0f
    override var live=true
    var leases=0
    private var callback:((AudioFeed)->Unit)?=null
    private var status:((InputStatus)->Unit)?=null
    override fun observeStatus(listener:(InputStatus)->Unit):AutoCloseable {status=listener;return AutoCloseable{status=null}}
    fun status(availability:InputAvailability){status?.invoke(InputStatus(run,availability,ring.written))}
    override fun acquire():AutoCloseable { leases++;return AutoCloseable{leases--} }
    override fun subscribe(feed:(AudioFeed)->Unit):AutoCloseable {callback=feed;return AutoCloseable{callback=null}}
    fun append(samples:FloatArray) {val first=ring.written;ring.append(samples);callback?.invoke(AudioFeed(run,first,samples))}
}
internal class FakePort: RecognitionPort {
    var callback:((RecognitionEvent)->Unit)?=null
    var session=0L
    var starts=0
    var closed=0
    var cancelled=0
    override fun start(session:Long,language:String,labels:List<String>,source:AudioSource,events:(RecognitionEvent)->Unit){
        this.session=session;callback=events;starts++
    }
    override fun cancel(){cancelled++}
    override fun close(){closed++}
    fun event(event:RecognitionEvent){callback?.invoke(event)}
}
internal class FakeSource:AudioSource {
    val writes=mutableListOf<ByteArray>()
    var closed=false
    var blocked=false
    override suspend fun write(pcm16:ByteArray) {if(blocked)awaitCancellation();writes+=pcm16.copyOf()}
    override fun close(){closed=true}
}
@OptIn(ExperimentalCoroutinesApi::class)
class ListenPipelineTest {
    @Test fun sharedFeedAppendsOnceRejectsOldCallbacksAndBalancesLease()=runTest {
        val capture=FakeCapture();val port=FakePort();val source=FakeSource();val segments=mutableListOf<AssembledResult>()
        val p=ListenPipeline(backgroundScope,capture,port,{source})
        p.start("en-US",listOf("HAZARD"),onSegment={segments+=it},onFailure={fail(it.toString())})
        capture.append(FloatArray(320){.25f});runCurrent()
        assertEquals(320,capture.ring.written);assertEquals(1,source.writes.size)
        val old=port.callback!!;val session=port.session
        port.event(RecognitionEvent.Text(session,"hazard",true));assertEquals(1,segments.size)
        p.stop();assertEquals(0,capture.leases);assertTrue(source.closed)
        old(RecognitionEvent.Text(session,"left",true));assertEquals(1,segments.size)
        assertEquals(320,capture.ring.written)
    }
    @Test fun stalledPipeOverflowFailsOnlyListenAndReleasesItsLease()=runTest {
        val capture=FakeCapture();val port=FakePort();val source=FakeSource().apply{blocked=true};val failures=mutableListOf<FailureKind>()
        capture.leases=1 // another existing PTT/standby owner
        val p=ListenPipeline(backgroundScope,capture,port,{source})
        p.start("en-US",emptyList(),onSegment={},onFailure={failures+=it})
        capture.append(FloatArray(320));runCurrent()
        repeat(11){capture.append(FloatArray(320))};runCurrent()
        assertEquals(listOf(FailureKind.Audio),failures);assertEquals(1,capture.leases);assertTrue(source.closed)
    }
    @Test fun overwrittenClipFailsInsteadOfTruncatedSuccess()=runTest {
        val capture=FakeCapture();val p=ListenPipeline(backgroundScope,capture,FakePort(),{FakeSource()})
        p.start("en-US",emptyList(),onSegment={},onFailure={})
        capture.ring.append(FloatArray(16000*15))
        assertThrows(ClipUnavailable::class.java){p.clip(0.0,1.0)}
        assertEquals(160,p.clip(14.0,14.01).size)
    }
    @Test fun cleanupFailureCannotLeakCaptureLease()=runTest {
        val c=FakeCapture()
        val throwing=object:RecognitionPort {
            override fun start(session:Long,language:String,labels:List<String>,source:AudioSource,events:(RecognitionEvent)->Unit){}
            override fun cancel(){throw IllegalStateException("provider died")}
            override fun close(){throw IllegalStateException("provider died")}
        }
        val p=ListenPipeline(backgroundScope,c,throwing,{FakeSource()})
        p.start("en-US",emptyList(),onSegment={},onFailure={})
        p.stop()
        assertEquals(0,c.leases)
    }
    @Test fun synchronousStopDuringAcquireFactoryOrSubscribeRetiresReturnedResources()=runTest {
        for(stage in listOf("acquire","factory","subscribe")){
            val base=FakeCapture();val port=FakePort();val source=FakeSource()
            lateinit var p:ListenPipeline
            val capture=object:ListenCapture by base {
                override fun acquire():AutoCloseable {
                    val lease=base.acquire();if(stage=="acquire")p.stop();return lease
                }
                override fun subscribe(feed:(AudioFeed)->Unit):AutoCloseable {
                    val subscription=base.subscribe(feed);if(stage=="subscribe")p.stop();return subscription
                }
            }
            p=ListenPipeline(backgroundScope,capture,port,{if(stage=="factory")p.stop();source})
            p.start("en-US",emptyList(),onSegment={},onFailure={})
            assertEquals(stage,0,base.leases)
            assertEquals(stage,0,port.starts)
            if(stage!="acquire")assertTrue(stage,source.closed)
        }
    }
    @Test fun firstSubmittedFeedBindsActualRunAfterNativeStartup()=runTest {
        val c=FakeCapture();val port=FakePort();val failures=mutableListOf<FailureKind>()
        val p=ListenPipeline(backgroundScope,c,port,{FakeSource()})
        p.start("en-US",emptyList(),onSegment={},onFailure={failures+=it})
        c.run=2;c.append(FloatArray(320));runCurrent()
        assertTrue(failures.isEmpty())
        c.run=3;c.append(FloatArray(320));runCurrent()
        assertEquals(listOf(FailureKind.Audio),failures)
    }
    @Test fun cutRejectsRunChangeEvenBeforeMainStatusOrNextFeed()=runTest {
        val c=FakeCapture();val p=ListenPipeline(backgroundScope,c,FakePort(),{FakeSource()})
        p.start("en-US",emptyList(),onSegment={},onFailure={})
        c.append(FloatArray(320));runCurrent();c.run++
        assertThrows(ClipUnavailable::class.java){p.clip(0.0,.02)}
        p.stop();assertThrows(ClipUnavailable::class.java){p.clip(0.0,.02)}
    }
    @Test fun unsupportedSourceNeverStartsAnotherRecorder()=runTest {
        val c=FakeCapture();val port=FakePort();val source=FakeSource();val errors=mutableListOf<FailureKind>()
        val p=ListenPipeline(backgroundScope,c,port,{source})
        p.start("en-US",emptyList(),onSegment={},onFailure={errors+=it})
        port.event(RecognitionEvent.Failed(port.session,FailureKind.UnsupportedSource))
        assertEquals(listOf(FailureKind.UnsupportedSource),errors);assertEquals(0,c.leases);assertTrue(source.closed)
    }
}
