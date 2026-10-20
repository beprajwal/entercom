package com.beprajwal.bleprobe

import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID

// SPIKE-01 GATT contract and wire format. Byte-for-byte the same as the
// Swift side: BLEKit/GATTContract.swift, BLEKit/RunConfig.swift and
// AwareProbe/MeasureCore (Chunk, RunStats, CSVLog).

/** Peripheral hosts the service; central writes TX + CTRL and subscribes to RX. */
object Gatt {
    val SERVICE: UUID = UUID.fromString("E5C0DE01-0001-4B45-9E10-EA75C0DE0001")
    val TX: UUID = UUID.fromString("E5C0DE01-0002-4B45-9E10-EA75C0DE0001")   // write-without-response
    val RX: UUID = UUID.fromString("E5C0DE01-0003-4B45-9E10-EA75C0DE0001")   // notify
    val CTRL: UUID = UUID.fromString("E5C0DE01-0004-4B45-9E10-EA75C0DE0001") // write (with response): RunConfig
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

/**
 * Wire format: [seq: UInt32 BE][sentAtNanos: UInt64 BE][payload zeros].
 * seq == 0xFFFFFFFF is a run terminator whose sentAtNanos field carries the
 * sender's true chunk count (payload empty). Senders write it 3x ~50 ms apart.
 */
data class Chunk(val seq: Long, val sentAtNanos: Long, val payloadSize: Int) {
    fun encoded(): ByteArray =
        ByteBuffer.allocate(HEADER_SIZE + payloadSize)
            .putInt(seq.toInt())
            .putLong(sentAtNanos)
            .array()

    val isTerminator: Boolean get() = seq == TERMINATOR_SEQ

    companion object {
        const val HEADER_SIZE = 12
        const val TERMINATOR_SEQ = 0xFFFFFFFFL

        fun terminator(count: Int) = Chunk(TERMINATOR_SEQ, count.toLong(), 0)

        fun decode(data: ByteArray): Chunk? {
            if (data.size < HEADER_SIZE) return null
            val b = ByteBuffer.wrap(data)
            val seq = b.int.toLong() and 0xFFFFFFFFL
            val sent = b.long
            return Chunk(seq, sent, data.size - HEADER_SIZE)
        }
    }
}

/** CTRL payload: three UInt32 BE (chunkSize, count, gapMillis), written by the central before a run. */
data class RunConfig(val chunkSize: Int, val count: Int, val gapMillis: Int) {
    fun encoded(): ByteArray =
        ByteBuffer.allocate(ENCODED_SIZE).putInt(chunkSize).putInt(count).putInt(gapMillis).array()

    companion object {
        const val ENCODED_SIZE = 12
        fun decode(data: ByteArray): RunConfig? {
            if (data.size < ENCODED_SIZE) return null
            val b = ByteBuffer.wrap(data)
            return RunConfig(b.int, b.int, b.int)
        }
    }
}

/**
 * Receive-side run statistics. Same arithmetic as MeasureCore.RunStats: bytes
 * count the whole encoded chunk (header included), kbps = bytes*8/secs/1000.
 * Latency is only meaningful on one device (cross-device clocks are unsynced).
 */
class RunStats(val startedAtNanos: Long) {
    var received = 0; private set
    var bytes = 0L; private set
    var expected = 0; private set
    private var latencySumNanos = 0.0
    private var endedAtNanos = 0L

    fun record(bytes: Int, sentAtNanos: Long, receivedAtNanos: Long) {
        received += 1
        this.bytes += bytes
        latencySumNanos += if (receivedAtNanos >= sentAtNanos) (receivedAtNanos - sentAtNanos).toDouble() else 0.0
    }

    fun close(expectedCount: Int, endedAtNanos: Long) {
        expected = expectedCount
        this.endedAtNanos = endedAtNanos
    }

    val lossPercent: Double
        get() = if (expected == 0) 0.0 else (expected - received).toDouble() / expected * 100

    fun liveKbps(nowNanos: Long): Double {
        val secs = if (nowNanos > startedAtNanos) (nowNanos - startedAtNanos) / 1e9 else 0.0
        return if (secs <= 0) 0.0 else bytes * 8 / secs / 1000
    }

    val kbps: Double
        get() {
            val secs = (endedAtNanos - startedAtNanos) / 1e9
            return if (secs <= 0) 0.0 else bytes * 8 / secs / 1000
        }

    val durationSecs: Double get() = (endedAtNanos - startedAtNanos) / 1e9

    val meanLatencyMillis: Double
        get() = if (received == 0) 0.0 else latencySumNanos / received / 1e6
}

object CsvLog {
    const val HEADER = "run,role,expected,received,loss_pct,kbps,mean_latency_ms"

    fun line(run: String, role: String, s: RunStats): String =
        String.format(
            Locale.US, "%s,%s,%d,%d,%.2f,%.1f,%.2f",
            run, role, s.expected, s.received, s.lossPercent, s.kbps, s.meanLatencyMillis,
        )
}
