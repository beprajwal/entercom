package com.beprajwal.entercom.voice

import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class InputStatusTest {
    private class Device:CaptureDevice {
        override val sampleRate=48000
        var snapshot=CaptureSnapshot(InputAvailability.Active)
        var callback:((CaptureSnapshot)->Unit)?=null
        var snapshotHook:(()->CaptureSnapshot)?=null
        var read:(ShortArray)->Int={-1}
        var closes=0;var unregistered=0;var unregisterFails=false
        override fun observeStatus(listener:(CaptureSnapshot)->Unit):AutoCloseable {
            callback=listener
            return AutoCloseable{unregistered++;if(unregisterFails)throw IllegalStateException("unregister")}
        }
        fun emit(value:InputAvailability){snapshot=CaptureSnapshot(value);callback?.invoke(snapshot)}
        override fun snapshot()=snapshotHook?.invoke()?:snapshot
        override fun start()=Unit
        override fun read(dst:ShortArray)=read.invoke(dst)
        override fun stop()=Unit
        override fun close(){closes++}
    }
    @Test fun rapidSilencedThenActiveIsNotConflatedAndOldReadCannotCrossRunBoundary() {
        val device=Device();val ring=InputRing();val statuses=mutableListOf<InputStatus>();var reads=0
        device.read={dst->dst.fill(1000);when(reads++){
            0->9
            1->{device.emit(InputAvailability.Silenced);device.emit(InputAvailability.Active);9}
            2->9
            else->-1}}
        val worker=AudioRecordWorker(CaptureFactory{_,_->device},Executor{it.run()})
        worker.start(ring,10,statuses::add)
        assertEquals(6L,ring.written)
        assertEquals(listOf(InputAvailability.Starting,InputAvailability.Active,InputAvailability.Silenced,InputAvailability.Active,InputAvailability.Unavailable),statuses.map{it.availability})
        assertEquals(listOf(0L,0L,3L,3L,6L),statuses.map{it.observedFrame})
        val fresh=StreamingDecimate3().process(FloatArray(9){1000/32768f})
        assertArrayEquals(fresh,ring.slice(3,6),0f)
        assertEquals(3L,ring.mark().start)
    }
    @Test fun startupDeadlineClosesAdmissionEvenIfReadHasNotReturnedAndNullRefreshCannotRearmIt() {
        val device=Device();device.snapshot=CaptureSnapshot(InputAvailability.Starting)
        val ring=InputRing();val events=mutableListOf<InputStatus>();var timeout:(()->Unit)?=null;var cancelled=0
        lateinit var worker:AudioRecordWorker
        device.read={dst->timeout!!();worker.refreshStatus();dst.fill(30000);worker.stop();9}
        worker=AudioRecordWorker(CaptureFactory{_,_->device},Executor{it.run()},scheduleTimeout={delay,task->assertEquals(1000L,delay);timeout=task;AutoCloseable{cancelled++}})
        worker.start(ring,3,events::add)
        assertEquals(0L,ring.written)
        assertEquals(listOf(InputAvailability.Starting,InputAvailability.Unavailable,InputAvailability.Stopped),events.map{it.availability})
        assertEquals("CAPTURE START TIMEOUT",events[1].reason);assertEquals(1,cancelled)
        val count=events.size;timeout!!();device.emit(InputAvailability.Active);assertEquals(count,events.size)
    }
    @Test fun silenceAndSuccessfulZeroAmplitudeAudioAreIndependentOfOutputFocus() {
        val device=Device();val ring=InputRing();val events=mutableListOf<InputStatus>();var reads=0
        device.read={dst->dst.fill(0);when(reads++){
            0->30 // Quiet input is still valid capture.
            1->{device.emit(InputAvailability.Silenced);30}
            2->30 // Successful muted reads never advance the valid audio clock.
            else->-1}}
        AudioRecordWorker(CaptureFactory{_,_->device},Executor{it.run()}).start(ring,1,events::add)
        assertEquals(10L,ring.written);assertEquals(10L,events.single{it.availability==InputAvailability.Silenced}.observedFrame)
        assertEquals(1,device.closes);assertEquals(1,device.unregistered)
    }
    @Test fun staleListenerAndCleanupErrorCannotLeakOrPublishAfterOwnerRetires() {
        val device=Device();device.unregisterFails=true;val events=mutableListOf<InputStatus>()
        val worker=AudioRecordWorker(CaptureFactory{_,_->device},Executor{it.run()})
        worker.start(InputRing(),42,events::add);val count=events.size
        device.emit(InputAvailability.Silenced);device.emit(InputAvailability.Active)
        assertEquals(count,events.size);assertEquals(1,device.closes);assertEquals(1,device.unregistered)
        worker.close();worker.close();assertEquals(1,device.closes)
    }
    @Test fun snapshotTakenBeforeSilenceCannotReopenAdmissionAfterItsCallback() {
        val device=Device();val ring=InputRing();val events=mutableListOf<InputStatus>();var reads=0
        lateinit var worker:AudioRecordWorker
        device.read={dst->dst.fill(1000);when(reads++){
            0->{device.snapshotHook={device.emit(InputAvailability.Silenced);CaptureSnapshot(InputAvailability.Active)};worker.refreshStatus();30}
            1->30
            else->-1}}
        worker=AudioRecordWorker(CaptureFactory{_,_->device},Executor{it.run()})
        worker.start(ring,1,events::add)
        assertEquals(0L,ring.written)
        assertEquals(1,events.count{it.availability==InputAvailability.Active})
    }

}
