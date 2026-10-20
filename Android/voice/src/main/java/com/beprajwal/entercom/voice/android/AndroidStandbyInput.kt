package com.beprajwal.entercom.voice.android

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import com.beprajwal.entercom.voice.*
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** One read thread, no audio focus, communication mode, SCO or second PTT recorder. */
class AndroidStandbyInput: StandbyInput, AutoCloseable {
    private val lane=Executors.newSingleThreadExecutor{Thread(it,"entercom.capture")}
    private val worker=AudioRecordWorker(AndroidCaptureFactory(Executor{it.run()}),lane)
    override fun start(ring: InputRing,captureEpoch: Long,onStatus: (InputStatus)->Unit)=worker.start(ring,captureEpoch,onStatus)
    override fun stop()=worker.stop()
    override fun refreshStatus()=worker.refreshStatus()
    override fun close(){worker.close();lane.shutdown()} // queued invalidated starts drain without opening; never join Main
}

/** Platform construction owns failed candidates too, before reporting an unsupported rate. */
class AndroidCaptureFactory(private val callbackExecutor: Executor): CaptureFactory {
    @SuppressLint("MissingPermission") // Caller owns explicit RECORD_AUDIO authorization; SecurityException remains typed failure.
    override fun open(rate: Int,bufferBytes: Int): CaptureDevice {
        val minimum=AudioRecord.getMinBufferSize(rate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
        if(minimum<=0)throw CaptureUnsupportedException("Unsupported capture rate $rate")
        val record=try {
            AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(minimum,bufferBytes,rate/10*2)).build()
        }catch(error:IllegalArgumentException){throw CaptureUnsupportedException("Unsupported capture rate $rate",error)}
        catch(error:UnsupportedOperationException){throw CaptureUnsupportedException("Unsupported capture rate $rate",error)}
        if(record.state!=AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw CaptureUnsupportedException("Uninitialized capture rate $rate")
        }
        return AndroidCaptureDevice(record,callbackExecutor)
    }
}

private class AndroidCaptureDevice(private val record: AudioRecord,private val callbackExecutor: Executor): CaptureDevice {
    override val sampleRate: Int get()=record.sampleRate
    private val closed=AtomicBoolean()
    private val started=AtomicBoolean()
    override fun observeStatus(listener: (CaptureSnapshot)->Unit): AutoCloseable {
        val observing=AtomicBoolean(true)
        val callback=object: AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                if(observing.get()&&!closed.get()) {
                    val snapshot=try{snapshot()}catch(_:SecurityException){CaptureSnapshot(InputAvailability.Unavailable,"MIC PERMISSION DENIED")}
                    if(observing.get()&&!closed.get())listener(snapshot)
                }
            }
        }
        // Query this AudioRecord, never a global other-app recording configuration or output-focus state.
        record.registerAudioRecordingCallback(callbackExecutor,callback)
        return AutoCloseable{if(observing.compareAndSet(true,false))record.unregisterAudioRecordingCallback(callback)}
    }
    override fun snapshot(): CaptureSnapshot {
        if(closed.get())return CaptureSnapshot(InputAvailability.Unavailable,"CAPTURE CLOSED")
        if(!started.get())return CaptureSnapshot(InputAvailability.Starting)
        if(record.recordingState!=AudioRecord.RECORDSTATE_RECORDING)return CaptureSnapshot(InputAvailability.Unavailable,"CAPTURE STOPPED")
        val configuration=record.activeRecordingConfiguration ?: return CaptureSnapshot(InputAvailability.Starting)
        return if(configuration.isClientSilenced)CaptureSnapshot(InputAvailability.Silenced,"MIC SYSTEM SILENCED")
            else CaptureSnapshot(InputAvailability.Active)
    }
    override fun start() {
        check(!closed.get())
        record.startRecording()
        check(record.recordingState==AudioRecord.RECORDSTATE_RECORDING){"Capture failed to start"}
        started.set(true)
    }
    override fun read(dst: ShortArray)=record.read(dst,0,dst.size,AudioRecord.READ_BLOCKING)
    override fun stop(){if(started.compareAndSet(true,false))record.stop()}
    override fun close(){if(closed.compareAndSet(false,true))record.release()}
}
