package com.beprajwal.entercom.voice.android

import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.beprajwal.entercom.voice.RenderedFrameCounter
import com.beprajwal.entercom.voice.TrackDevice
import java.util.concurrent.atomic.AtomicBoolean

/** One float mono stream. The pure output owns its writer, generation and final release order. */
class AndroidAudioTrack(sampleRate: Int = 16000) : TrackDevice {
    private val closed = AtomicBoolean()
    private val handler = Handler(Looper.getMainLooper())
    private val head = RenderedFrameCounter()
    private var frozenHead: Long? = null
    private val track: AudioTrack
    private val routeListener = AudioRouting.OnRoutingChangedListener { routing ->
        // A route change is observation only; never restart a clip at zero or override the route.
        val device = (routing as? AudioTrack)?.routedDevice
        Log.d(TAG, "Output route type=${device?.type} id=${device?.id}")
    }
    val isClosed: Boolean get() = closed.get()

    init {
        require(sampleRate == 16000)
        val minimum = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        check(minimum > 0) { "Float audio output unavailable" }
        val created = AudioTrack.Builder()
            .setAudioAttributes(VoiceAudioAttributes.create())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minimum, sampleRate / 10 * Float.SIZE_BYTES))
            .build()
        try {
            check(created.state == AudioTrack.STATE_INITIALIZED)
            // Short cues/clips must not wait for the whole >=100ms stream buffer to fill.
            created.setStartThresholdInFrames(1)
            created.addOnRoutingChangedListener(routeListener, handler)
            track = created
        } catch (failure: Exception) {
            created.release()
            throw failure
        }
    }

    override fun write(samples: FloatArray, offset: Int, count: Int): Int =
        if (closed.get()) AudioTrack.ERROR_INVALID_OPERATION
        else track.write(samples, offset, count, AudioTrack.WRITE_NON_BLOCKING)

    override fun play() = track.play()
    override fun pause() = track.pause()
    @Synchronized override fun renderedFrames(): Long = frozenHead ?: head.update(track.playbackHeadPosition)
    @Synchronized override fun flush() {
        if (frozenHead == null) frozenHead = head.update(track.playbackHeadPosition)
        track.flush()
    }

    override fun setCompletionMarker(frames: Int, onReached: () -> Unit) {
        track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(track: AudioTrack) { if (!closed.get()) onReached() }
            override fun onPeriodicNotification(track: AudioTrack) = Unit
        }, handler)
        val status = track.setNotificationMarkerPosition(frames)
        if (status != AudioTrack.SUCCESS) Log.d(TAG, "Marker unavailable ($status); rendered-head polling remains active")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            track.setPlaybackPositionUpdateListener(null)
            track.removeOnRoutingChangedListener(routeListener)
        } finally { track.release() }
    }

    companion object { private const val TAG = "Entercom.voice" }
}
