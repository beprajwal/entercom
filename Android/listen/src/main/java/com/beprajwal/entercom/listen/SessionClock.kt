package com.beprajwal.entercom.listen

/** Recognition's submitted PCM ledger on the one input ring's absolute 16kHz clock. */
enum class TimingQuality { Estimated, Words }
class SessionClock {
    var session: Long = -1; private set
    var run: Long = -1; private set
    var firstFrame: Long? = null; private set
    var submittedFrameEnd: Long? = null; private set
    val firstSeconds: Double? get() = firstFrame?.let(::seconds)
    val audioNow: Double get() = submittedFrameEnd?.let(::seconds) ?: 0.0
    fun beginSession(session: Long, run: Long) {
        this.session = session; this.run = run; firstFrame = null; submittedFrameEnd = null
    }
    fun submitted(feed: AudioFeed): Boolean {
        if (feed.run != run || feed.firstFrame < 0 || feed.samples.isEmpty()) return false
        val length = feed.samples.size.toLong()
        if (feed.firstFrame > Long.MAX_VALUE - length) return false
        submittedFrameEnd?.let { if (feed.firstFrame != it) return false }
        if (firstFrame == null) firstFrame = feed.firstFrame
        submittedFrameEnd = feed.firstFrame + length
        return true
    }
    fun relativeSeconds(milliseconds: Long): Double? {
        val start = firstFrame ?: return null
        val end = submittedFrameEnd ?: return null
        if (milliseconds < 0) return null
        val seconds = seconds(start) + milliseconds.toDouble() / 1000.0
        return seconds.takeIf { it.isFinite() && it <= seconds(end) + 1e-9 }
    }
    companion object { fun seconds(frame: Long) = frame.toDouble() / 16000.0 }
}
