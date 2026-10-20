package com.beprajwal.entercom.voice

/** One synchronized audio clock shared by capture, PTT and timed command cuts. */
class InputRing(seconds: Double = DEFAULT_SECONDS, preRollSeconds: Double = PRE_ROLL_SECONDS, capSeconds: Double = CAP_SECONDS) {
    private val ring = SampleRing(frames(seconds,positive=true).toInt())
    val preRollFrames = frames(preRollSeconds,positive=false)
    val capFrames = frames(capSeconds,positive=true)
    private var runStart = 0L
    private var runGeneration = 0L
    private val feedObservers = linkedSetOf<(CaptureFeed) -> Unit>()
    val captureRun: Long @Synchronized get() = runGeneration
    val runStartFrame: Long @Synchronized get() = runStart
    data class Mark(val start: Long, val tappedAt: Long) {
        init { require(start >= 0 && tappedAt >= 0) }
    }
    data class Piece(val start: Long, val samples: FloatArray)
    val written: Long @Synchronized get() = ring.written
    val audioNow: Double get() = written.toDouble()/SAMPLE_RATE
    fun append(samples: FloatArray) {
        val published = synchronized(this) {
            val first = ring.written
            ring.append(samples)
            if (samples.isEmpty() || feedObservers.isEmpty()) null
            else CaptureFeed(runGeneration, first, samples) to feedObservers.toList()
        }
        // Observers only offer to nonblocking queues; never run them while holding the ring lock.
        published?.let { (feed, observers) ->
            observers.forEach { observer -> runCatching { observer(feed) } }
        }
    }
    @Synchronized fun observeFeed(observer: (CaptureFeed) -> Unit): AutoCloseable {
        feedObservers += observer
        return AutoCloseable { synchronized(this) { feedObservers -= observer } }
    }
    @Synchronized fun slice(from: Long, to: Long) = ring.slice(from,to)
    @Synchronized fun noteRunStart() { runStart=ring.written; runGeneration++ }
    @Synchronized fun mark(): Mark = mark(ring.written,maxOf(ring.oldest,runStart),preRollFrames)
    @Synchronized fun cutPieces(mark: Mark, skipAfterTap: Long = 0, endFrame: Long = written): List<Piece> =
        clipRanges(mark,minOf(ring.written,endFrame.coerceAtLeast(0)),capFrames,skipAfterTap).mapNotNull { range ->
            val start=maxOf(range.first,ring.oldest)
            val samples=ring.slice(start,range.last+1)
            if(samples.isEmpty()) null else Piece(start,samples)
        }
    @Synchronized fun cut(mark: Mark, skipAfterTap: Long = 0, endFrame: Long = written): FloatArray {
        val pieces=cutPieces(mark,skipAfterTap,endFrame)
        val result=FloatArray(pieces.sumOf{it.samples.size});var offset=0
        pieces.forEach {it.samples.copyInto(result,offset);offset+=it.samples.size}
        return result
    }
    companion object {
        const val SAMPLE_RATE=16000
        const val DEFAULT_SECONDS=14.0
        const val PRE_ROLL_SECONDS=0.3
        const val CAP_SECONDS=10.0
        private fun frames(seconds: Double, positive: Boolean): Long {
            require(seconds.isFinite() && seconds >= 0 && (!positive || seconds > 0))
            val count=seconds*SAMPLE_RATE
            require(count <= Int.MAX_VALUE && (!positive || count >= 1))
            return count.toLong()
        }
        fun mark(written: Long, oldest: Long, preRoll: Long): Mark =
            Mark(maxOf(oldest,written-preRoll.coerceAtLeast(0)),written)
        fun clipRanges(mark: Mark, written: Long, cap: Long, skipAfterTap: Long): List<LongRange> {
            val end=minOf(written,saturatedAdd(mark.start,cap.coerceAtLeast(0)))
            if(end<=mark.start) return emptyList()
            val skipFrom=mark.tappedAt.coerceIn(mark.start,end)
            val skipTo=minOf(end,saturatedAdd(skipFrom,skipAfterTap.coerceAtLeast(0)))
            if(skipTo<=skipFrom) return listOf(mark.start until end)
            return listOf(mark.start until skipFrom,skipTo until end).filterNot{it.isEmpty()}
        }
        private fun saturatedAdd(start: Long, amount: Long): Long =
            if(amount > Long.MAX_VALUE-start) Long.MAX_VALUE else start+amount
    }
}
