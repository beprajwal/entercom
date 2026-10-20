package com.beprajwal.bleprobe

import android.os.Handler
import android.os.SystemClock

/**
 * Receive-side run tracker. A straight port of blepeer's `ReceiveTracker` /
 * BLESession's receive path (terminator, 200 ms grace drain, zero-data
 * suppression, generation counter). Every method must run on [handler]'s
 * thread; that confinement is the only synchronization. The @Volatile
 * fields are read by the UI thread for the live readout.
 */
class ReceiveTracker(
    private val handler: Handler,
    private val onRunClosed: (csvLine: String, stats: RunStats) -> Unit,
) {
    var role = "unknown"
    var mtu = 0

    @Volatile var liveReceived = 0; private set
    @Volatile var liveExpected = 0; private set
    @Volatile var liveKbps = 0.0; private set

    private var stats: RunStats? = null
    private var maxSeqExpected = 0
    private var lastChunkNanos = 0L
    private var lastLivePublishNanos = 0L
    private var terminatorCount: Int? = null
    private var runIndex = 0
    private var generation = 0

    /** Starts (or restarts) a run; a run still in progress is closed and logged first. */
    fun startRun() {
        if (stats != null) closeRun(generation)
        generation += 1
        runIndex += 1
        val now = SystemClock.elapsedRealtimeNanos()
        stats = RunStats(now)
        maxSeqExpected = 0
        lastChunkNanos = now
        lastLivePublishNanos = 0
        terminatorCount = null
        liveReceived = 0
        liveExpected = 0
    }

    fun handleChunk(data: ByteArray, receivedAtNanos: Long) {
        val chunk = Chunk.decode(data) ?: return

        if (chunk.isTerminator) {
            // Ignore a terminator with no run in progress, or a duplicate.
            if (stats == null || terminatorCount != null) return
            terminatorCount = chunk.sentAtNanos.toInt()
            val expectedGeneration = generation
            handler.postDelayed({ closeRun(expectedGeneration) }, 200)
            return
        }

        // Lazy start: the RX (notify) direction has no CTRL write, so a run
        // starts on its first data chunk.
        if (stats == null) startRun()

        lastChunkNanos = receivedAtNanos
        maxSeqExpected = maxOf(maxSeqExpected, (chunk.seq + 1).toInt())
        stats?.record(data.size, chunk.sentAtNanos, receivedAtNanos)
        liveReceived = stats?.received ?: 0
        liveExpected = maxSeqExpected

        if (receivedAtNanos - lastLivePublishNanos >= 250_000_000L) {
            liveKbps = stats?.liveKbps(receivedAtNanos) ?: 0.0
            lastLivePublishNanos = receivedAtNanos
        }
    }

    /** Link dropped before a terminator: close with the max(seq)+1 heuristic (blind to tail loss). */
    fun handleDisconnect() {
        if (stats == null || terminatorCount != null) return
        closeRun(generation, SystemClock.elapsedRealtimeNanos())
    }

    private fun closeRun(expectedGeneration: Int, endedAtOverride: Long? = null) {
        val s = stats
        if (expectedGeneration != generation || s == null) return
        s.close(terminatorCount ?: maxSeqExpected, endedAtOverride ?: lastChunkNanos)
        stats = null
        terminatorCount = null
        generation += 1
        liveKbps = 0.0

        if (s.received == 0) return // suppress zero-data runs
        onRunClosed(CsvLog.line("run$runIndex-mtu$mtu", role, s), s)
    }
}
