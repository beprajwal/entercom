package com.beprajwal.entercom.voice

import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * One serial blocking-read owner. stop invalidates admission before unblocking the device, never joins.
 * Status callbacks reduce synchronously under the same lock as append; observers must marshal, not wait.
 * The executor must serialize jobs, so a replacement cannot open until the old finally has released.
 */
class AudioRecordWorker(
    private val factory: CaptureFactory,
    private val executor: Executor,
    private val monotonicMillis: () -> Long = {System.nanoTime()/1_000_000},
    private val zeroReadBackoff: () -> Unit = {LockSupport.parkNanos(10_000_000)},
    private val scheduleTimeout: (Long,()->Unit)->AutoCloseable = { delay,task ->
        val timer=Timer("entercom.capture.startup",true)
        timer.schedule(object:TimerTask(){override fun run()=task()},delay)
        AutoCloseable{timer.cancel()}
    },
): StandbyInput, AutoCloseable {
    private class Session(val ring: InputRing,val epoch: Long,val listener: (InputStatus)->Unit) {
        var live=true
        var device: CaptureDevice?=null
        var state=CaptureSnapshot(InputAvailability.Stopped)
        var run=0L
        val stopped=AtomicBoolean()
        val filter=StreamingDecimate3()
    }
    private val admission=Any()
    private var current: Session?=null
    private var closed=false
    override fun start(ring: InputRing,captureEpoch: Long,onStatus: (InputStatus)->Unit) {
        stop()
        val session=synchronized(admission) {
            check(!closed){"Capture owner closed"}
            Session(ring,captureEpoch,onStatus).also {current=it;reduce(it,CaptureSnapshot(InputAvailability.Starting))}
        }
        try{executor.execute{capture(session)}}catch(error:Exception){fail(session,error)}
    }
    override fun stop() {
        val session=synchronized(admission) {
            current?.also {
                current=null;it.live=false
                reduce(it,CaptureSnapshot(InputAvailability.Stopped,"CAPTURE STOPPED"))
            }
        } ?: return
        stopDevice(session)
    }
    override fun close(){synchronized(admission){closed=true};stop()}
    override fun refreshStatus() {
        val session=synchronized(admission){current?.takeIf{it.live}} ?: return
        val device=synchronized(admission){session.device} ?: return
        try{refresh(session,device)}catch(error:Exception){fail(session,error)}
    }
    private fun refresh(session:Session,device:CaptureDevice) {
        val run=synchronized(admission){if(alive(session))session.run else null} ?: return
        val snapshot=device.snapshot()
        synchronized(admission) {
            // A callback observed during the query is newer than its potentially stale return value.
            if(alive(session)&&session.run==run)status(session,snapshot)
        }
    }
    private fun alive(session: Session)=current===session&&session.live
    /** Called only with admission held; observedFrame is frozen before any subsequent accepted read. */
    private fun reduce(session: Session,snapshot: CaptureSnapshot) {
        if(session.state==snapshot)return
        if(session.state.availability!=snapshot.availability) {
            session.run++
            if(snapshot.availability==InputAvailability.Active) {
                session.filter.reset();session.ring.noteRunStart()
            }
        }
        session.state=snapshot
        session.listener(InputStatus(session.epoch,snapshot.availability,session.ring.written,snapshot.reason))
    }
    private fun status(session: Session,snapshot: CaptureSnapshot)=synchronized(admission) {
        if(alive(session)&&!(snapshot.availability==InputAvailability.Starting&&session.state.reason=="CAPTURE START TIMEOUT"))
            reduce(session,snapshot)
    }
    private fun fail(session: Session,error: Exception) {
        val reason=if(error is SecurityException)"MIC PERMISSION DENIED" else error.message?:"CAPTURE FAILED"
        status(session,CaptureSnapshot(InputAvailability.Unavailable,reason))
    }
    private fun stopDevice(session: Session) {
        val device=synchronized(admission){session.device} ?: return
        if(session.stopped.compareAndSet(false,true))try{device.stop()}catch(_:Exception){/* finally still releases */}
    }
    private fun capture(session: Session) {
        var device: CaptureDevice?=null
        var observation: AutoCloseable?=null
        var deadline: AutoCloseable?=null
        try {
            if(!synchronized(admission){alive(session)})return
            device=try{factory.open(16000,3200)}catch(_:CaptureUnsupportedException){
                if(!synchronized(admission){alive(session)})return
                factory.open(48000,9600)
            }
            require(device.sampleRate==16000||device.sampleRate==48000){"Unexpected capture rate"}
            synchronized(admission){session.device=device}
            if(!synchronized(admission){alive(session)})return
            observation=device.observeStatus{status(session,it)}
            if(!synchronized(admission){alive(session)})return
            device.start()
            val started=monotonicMillis()
            refresh(session,device)
            deadline=scheduleTimeout(1000) {
                synchronized(admission) {
                    if(alive(session)&&session.state.availability==InputAvailability.Starting)
                        reduce(session,CaptureSnapshot(InputAvailability.Unavailable,"CAPTURE START TIMEOUT"))
                }
            }
            val buffer=ShortArray(device.sampleRate/50) // bounded 20 ms reads, never the device's entire buffer
            while(true) {
                val run=synchronized(admission){if(alive(session))session.run else null} ?: break
                val count=device.read(buffer)
                if(count<0) {
                    status(session,CaptureSnapshot(InputAvailability.Unavailable,if(count==-6)"CAPTURE DEAD_OBJECT" else "CAPTURE READ ERROR $count"))
                    break
                }
                require(count<=buffer.size){"Invalid capture read count"}
                synchronized(admission) {
                    if(alive(session)) {
                        if(session.state.availability==InputAvailability.Starting&&monotonicMillis()-started>=1000)
                            reduce(session,CaptureSnapshot(InputAvailability.Unavailable,"CAPTURE START TIMEOUT"))
                        if(run==session.run&&session.state.availability==InputAvailability.Active&&count>0) {
                            val samples=FloatArray(count){buffer[it]/32768f}
                            session.ring.append(if(device.sampleRate==48000)session.filter.process(samples) else samples)
                        }
                    }
                }
                if(count==0)zeroReadBackoff()
            }
        }catch(error:Exception){fail(session,error)}finally{
            synchronized(admission){session.live=false}
            // Invalidate before unregister; already-posted callbacks cannot reopen admission.
            deadline?.close()
            try{observation?.close()}catch(_:Exception){/* release even when unregister fails */}
            if(device!=null) {
                stopDevice(session)
                try{device.close()}catch(_:Exception){/* ownership retired exactly once */}
            }
        }
    }
}
