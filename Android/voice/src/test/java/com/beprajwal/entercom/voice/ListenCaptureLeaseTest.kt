package com.beprajwal.entercom.voice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor
@OptIn(ExperimentalCoroutinesApi::class)
class ListenCaptureLeaseTest {
    @Test fun standbyPttAndListenShareOneRecorderAndOnlyLastLeaseStopsIt()=runTest {
        val input=FakeStandbyInput();val mic=StandbyMic(input,scope=this,ownerDispatcher=StandardTestDispatcher(testScheduler))
        try {
            val listen=mic.acquireListenCapture();runCurrent();assertTrue(mic.isLive);assertEquals(1,input.starts)
            mic.setWanted(true);mic.requestTemporaryCapture();runCurrent();assertEquals(1,input.starts)
            mic.setWanted(false);mic.releaseTemporaryCapture();assertTrue(mic.isLive);assertEquals(0,input.stops)
            val second=mic.acquireListenCapture();listen.close();assertTrue(mic.isLive)
            second.close();second.close();assertEquals(1,input.stops);assertFalse(mic.isLive)
        }finally{mic.close()}
    }
    @Test fun runIdentityExistsWhenCaptureLeaseStarts()=runTest {
        val input=FakeStandbyInput();val mic=StandbyMic(input,scope=this,ownerDispatcher=StandardTestDispatcher(testScheduler))
        try {
            val lease=mic.acquireListenCapture();val run=mic.ring.captureRun
            assertTrue(run>0);runCurrent();assertEquals(run,mic.ring.captureRun)
            input.emit(InputAvailability.Silenced);input.emit(InputAvailability.Active);runCurrent();assertEquals(run,mic.ring.captureRun)
            lease.close();val next=mic.acquireListenCapture();assertTrue(mic.ring.captureRun>run);next.close()
        }finally{mic.close()}
    }
    @Test fun actualWorkerStartupAndUnsilenceAdvanceRunBeforeTheirFirstAcceptedPcm()=runTest {
        val tasks=ArrayDeque<Runnable>();lateinit var worker:AudioRecordWorker
        val device=object:CaptureDevice {
            override val sampleRate=16000
            var callback:((CaptureSnapshot)->Unit)?=null
            var reads=0
            override fun observeStatus(listener:(CaptureSnapshot)->Unit):AutoCloseable{callback=listener;return AutoCloseable{callback=null}}
            override fun snapshot()=CaptureSnapshot(InputAvailability.Active)
            override fun start(){}
            override fun read(dst:ShortArray):Int {
                when(reads++){
                    0->{dst.fill(1000);return 320}
                    1->{callback?.invoke(CaptureSnapshot(InputAvailability.Silenced));callback?.invoke(CaptureSnapshot(InputAvailability.Active));dst.fill(9000);return 320}
                    2->{dst.fill(2000);return 320}
                    else->{worker.stop();return -1}
                }
            }
            override fun stop(){}
            override fun close(){}
        }
        worker=AudioRecordWorker(CaptureFactory{_,_->device},Executor{tasks+=it},scheduleTimeout={_,_->AutoCloseable{}})
        val mic=StandbyMic(worker,scope=this,ownerDispatcher=StandardTestDispatcher(testScheduler))
        val feeds=mutableListOf<CaptureFeed>();val watching=mic.ring.observeFeed(feeds::add)
        try {
            val lease=mic.acquireListenCapture();val provisional=mic.ring.captureRun
            tasks.removeFirst().run();runCurrent()
            assertEquals(2,feeds.size)
            assertTrue(feeds.first().run>provisional)
            assertTrue(feeds.last().run>feeds.first().run)
            assertEquals(listOf(0L,320L),feeds.map{it.firstFrame})
            assertEquals(640,mic.ring.written)
            assertEquals(320,mic.ring.mark().start) // no pre-roll across silenced audio
            assertFalse(mic.ring.slice(0,640).any{it==9000/32768f})
            lease.close()
        }finally{watching.close();mic.close()}
    }
    @Test fun feedIsPublishedAfterOneAppendAndOwnedOutsideRecorderBuffer() {
        val ring=InputRing();ring.noteRunStart();val received=mutableListOf<CaptureFeed>()
        val first=ring.observeFeed{feed->received+=feed;feed.samples.fill(99f)}
        val second=ring.observeFeed{feed->assertArrayEquals(floatArrayOf(.25f,.5f),feed.samples,0f)}
        val samples=floatArrayOf(.25f,.5f);ring.append(samples);samples.fill(0f)
        assertEquals(2,ring.written);assertEquals(0,received.single().firstFrame)
        assertEquals(ring.captureRun,received.single().run)
        assertArrayEquals(floatArrayOf(.25f,.5f),ring.slice(0,2),0f)
        assertArrayEquals(floatArrayOf(.25f,.5f),received.single().samples,0f)
        first.close();second.close();ring.append(floatArrayOf(1f));assertEquals(1,received.size)
    }
}
