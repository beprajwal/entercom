package com.beprajwal.entercom.voice

import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class AudioRecordWorkerTest {
    private class Lane:Executor {val tasks=ArrayDeque<Runnable>();override fun execute(command:Runnable){tasks.addLast(command)};fun run(){tasks.removeFirst().run()}}
    private class Device(override val sampleRate:Int=16000):CaptureDevice {
        var status=CaptureSnapshot(InputAvailability.Active);var listener:((CaptureSnapshot)->Unit)?=null
        var starts=0;var stops=0;var closes=0;var unregisters=0;var startError:Exception?=null
        var read:(ShortArray)->Int={-6}
        override fun observeStatus(listener:(CaptureSnapshot)->Unit):AutoCloseable {this.listener=listener;return AutoCloseable{unregisters++;this.listener=null}}
        override fun snapshot()=status
        fun emit(value:InputAvailability){status=CaptureSnapshot(value);listener?.invoke(status)}
        override fun start(){starts++;startError?.let{throw it}}
        override fun read(dst:ShortArray)=read.invoke(dst)
        override fun stop(){stops++}
        override fun close(){closes++}
    }
    @Test fun prefers16kAndNormalizesPartialReadsAndReportsOneFatalStatus() {
        val lane=Lane();val device=Device();val requests=mutableListOf<Int>();val statuses=mutableListOf<InputStatus>();val ring=InputRing()
        var reads=0;device.read={dst->if(reads++==0){dst[0]=Short.MIN_VALUE;dst[1]=Short.MAX_VALUE;2}else -6}
        val worker=AudioRecordWorker(CaptureFactory{rate,bytes->requests+=rate;assertEquals(3200,bytes);device},lane)
        worker.start(ring,7,statuses::add);lane.run()
        assertEquals(listOf(16000),requests);assertArrayEquals(floatArrayOf(-1f,32767f/32768),ring.slice(0,2),0f)
        assertEquals(listOf(InputAvailability.Starting,InputAvailability.Active,InputAvailability.Unavailable),statuses.map{it.availability})
        assertEquals(2L,statuses.last().observedFrame);assertTrue(statuses.last().reason!!.contains("DEAD_OBJECT"))
        assertEquals(1,device.closes);assertEquals(1,device.unregisters);worker.close()
    }
    @Test fun unsupported16kFallsBackTo48kAndPreservesStreamingAcrossPartialReads() {
        val lane=Lane();val device=Device(48000);val requests=mutableListOf<Int>();val ring=InputRing();var read=0
        device.read={dst->if(read++<7){dst[0]=16384;1}else -1}
        val worker=AudioRecordWorker(CaptureFactory{rate,_->requests+=rate;if(rate==16000)throw CaptureUnsupportedException("unsupported");device},lane)
        worker.start(ring,1){};lane.run();assertEquals(listOf(16000,48000),requests);assertEquals(2L,ring.written);assertEquals(1,device.closes)
    }
    @Test fun permissionOrStartFailureNeverTriggersFallbackAndReleasesCandidate() {
        for(error in listOf(SecurityException("denied"),IllegalStateException("start"))){
            val lane=Lane();val device=Device();device.startError=error;var opens=0;val statuses=mutableListOf<InputStatus>()
            val worker=AudioRecordWorker(CaptureFactory{_,_->opens++;device},lane)
            worker.start(InputRing(),1,statuses::add);lane.run();assertEquals(1,opens);assertEquals(1,device.closes);assertEquals(1,device.unregisters)
            assertEquals(InputAvailability.Unavailable,statuses.last().availability)
        }
    }
    @Test fun bothUnsupportedRatesProduceOneFailureAndNoRetryStorm() {
        val lane=Lane();var opens=0;val statuses=mutableListOf<InputStatus>()
        val worker=AudioRecordWorker(CaptureFactory{_,_->opens++;throw CaptureUnsupportedException("no input")},lane)
        worker.start(InputRing(),3,statuses::add);lane.run();assertEquals(2,opens);assertEquals(1,statuses.count{it.availability==InputAvailability.Unavailable});assertTrue(lane.tasks.isEmpty())
    }
    @Test fun zeroReadsBackOffAndDoNotAddFrames() {
        val lane=Lane();val device=Device();var reads=0;var yields=0;val ring=InputRing()
        device.read={if(reads++<3)0 else -1}
        val worker=AudioRecordWorker(CaptureFactory{_,_->device},lane,zeroReadBackoff={yields++})
        worker.start(ring,1){};lane.run();assertEquals(3,yields);assertEquals(0L,ring.written)
    }
    @Test fun stopInvalidatesReadBeforeAppendAndIsIdempotent() {
        val lane=Lane();val device=Device();val ring=InputRing();val statuses=mutableListOf<InputStatus>()
        val worker=AudioRecordWorker(CaptureFactory{_,_->device},lane)
        device.read={dst->worker.stop();assertEquals(1,device.stops);dst.fill(3000);dst.size}
        worker.start(ring,4,statuses::add);lane.run();worker.stop();worker.close()
        assertEquals(0L,ring.written);assertEquals(InputAvailability.Stopped,statuses.last().availability);assertEquals(1,device.closes);assertEquals(1,device.stops)
    }
    @Test fun restartWaitsForPreviousWorkerFinallyAndStaleCallbacksCannotReachReplacement() {
        val lane=Lane();val first=Device();val second=Device();val ring=InputRing();val events=mutableListOf<InputStatus>();var opens=0
        val worker=AudioRecordWorker(CaptureFactory{_,_->if(opens++==0)first else{assertEquals(1,first.closes);second}},lane)
        first.read={worker.start(ring,2,events::add);1};second.read={-1}
        worker.start(ring,1,events::add);lane.run();lane.run()
        assertEquals(1,first.closes);assertEquals(1,second.closes);assertEquals(0L,ring.written)
        val count=events.size;first.listener?.invoke(CaptureSnapshot(InputAvailability.Active));assertEquals(count,events.size)
    }
    @Test fun stopUnblocksARealBlockedReadWithoutJoiningCallingThread() {
        val entered=CountDownLatch(1);val stopped=CountDownLatch(1);val ended=CountDownLatch(1);val ring=InputRing()
        val device=object:CaptureDevice{
            override val sampleRate=16000;var closes=0
            override fun observeStatus(listener:(CaptureSnapshot)->Unit)=AutoCloseable{}
            override fun snapshot()=CaptureSnapshot(InputAvailability.Active)
            override fun start()=Unit
            override fun read(dst:ShortArray):Int{entered.countDown();check(stopped.await(2,TimeUnit.SECONDS));dst[0]=1;return 1}
            override fun stop(){stopped.countDown()}
            override fun close(){closes++;ended.countDown()}
        }
        val worker=AudioRecordWorker(CaptureFactory{_,_->device},Executor{Thread(it,"test.capture").start()})
        try{worker.start(ring,1){};assertTrue(entered.await(2,TimeUnit.SECONDS));worker.stop();assertTrue(ended.await(2,TimeUnit.SECONDS));assertEquals(0L,ring.written);assertEquals(1,device.closes)}finally{worker.close()}
    }
    @Test fun silenceFreezesObservedFrameAndRejectsInFlightReadThenRecoveryStartsNewRun() {
        val lane=Lane();val device=Device();val ring=InputRing();val events=mutableListOf<InputStatus>();var reads=0
        val worker=AudioRecordWorker(CaptureFactory{_,_->device},lane)
        device.read={dst->when(reads++){
            0->{dst.fill(100);100}
            1->{device.emit(InputAvailability.Silenced);dst.fill(200);100}
            2->{assertEquals(100L,ring.written);device.emit(InputAvailability.Active);assertEquals(100L,ring.mark().start);dst.fill(300);100}
            3->{dst.fill(400);100}
            else->-1}}
        worker.start(ring,12,events::add);lane.run()
        assertEquals(100L,events.single{it.availability==InputAvailability.Silenced}.observedFrame)
        assertEquals(200L,ring.written);assertEquals(100L,ring.mark().start);assertEquals(1,device.starts)
    }
    @Test fun nullStartingConfigurationNeverAdmitsReadAndTimesOutWithoutRmsInference() {
        val lane=Lane();val device=Device();device.status=CaptureSnapshot(InputAvailability.Starting);val ring=InputRing();val events=mutableListOf<InputStatus>();var now=0L;var reads=0
        device.read={dst->now+=600;if(reads++<3){dst.fill(Short.MAX_VALUE);100}else -1}
        val worker=AudioRecordWorker(CaptureFactory{_,_->device},lane,monotonicMillis={now})
        worker.start(ring,1,events::add);lane.run();assertEquals(0L,ring.written)
        assertTrue(events.none{it.availability==InputAvailability.Active});assertTrue(events.any{it.reason=="CAPTURE START TIMEOUT"})
    }
    @Test fun refreshReadsOriginatingSnapshotAndCloseDropsAlreadyQueuedSession() {
        val lane=Lane();val device=Device();val ring=InputRing();val events=mutableListOf<InputStatus>();lateinit var worker:AudioRecordWorker
        device.read={device.status=CaptureSnapshot(InputAvailability.Silenced);worker.refreshStatus();worker.stop();0}
        worker=AudioRecordWorker(CaptureFactory{_,_->device},lane);worker.start(ring,1,events::add);lane.run()
        assertTrue(events.any{it.availability==InputAvailability.Silenced})
        var opens=0;val closed=AudioRecordWorker(CaptureFactory{_,_->opens++;device},lane);closed.start(ring,2){};closed.close();lane.run();assertEquals(0,opens)
    }
    @Test fun fallbackCandidateStartFailureReleasesItWithoutTryingAnotherRate() {
        val lane=Lane();val device=Device(48000);device.startError=IllegalStateException("48k start failed")
        var attempts=0;val events=mutableListOf<InputStatus>()
        val worker=AudioRecordWorker(CaptureFactory{_,_->if(attempts++==0)throw CaptureUnsupportedException("16k uninitialized");device},lane)
        worker.start(InputRing(),1,events::add);lane.run()
        assertEquals(2,attempts);assertEquals(1,device.closes);assertEquals(1,device.unregisters)
        assertEquals(1,events.count{it.availability==InputAvailability.Unavailable})
    }
    @Test fun factoryPermissionFailureNeverFallsBackAndReadExceptionStillCleansUp() {
        val lane=Lane();var attempts=0;val events=mutableListOf<InputStatus>()
        AudioRecordWorker(CaptureFactory{_,_->attempts++;throw SecurityException("permission")},lane)
            .start(InputRing(),1,events::add)
        lane.run();assertEquals(1,attempts);assertEquals("MIC PERMISSION DENIED",events.last().reason)
        val device=Device();device.read={throw IllegalStateException("read failed")}
        AudioRecordWorker(CaptureFactory{_,_->device},lane).start(InputRing(),2,events::add)
        lane.run();assertEquals(1,device.closes);assertEquals(1,device.unregisters);assertEquals("read failed",events.last().reason)
    }

}
