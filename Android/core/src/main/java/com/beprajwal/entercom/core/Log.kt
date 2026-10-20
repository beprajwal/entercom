package com.beprajwal.entercom.core

/** Where log lines go. `app` installs one over `android.util.Log`; `core` itself can't import it. */
fun interface LogSink {
    fun log(category: String, message: String)
}

/**
 * Log channels for link timing on device, as `EntercomLog` on iOS. Silent
 * until a sink is installed (so tests stay quiet). Node and link IDs are
 * logged verbatim: they are random per install and say nothing about the member.
 */
object EntercomLog {
    const val SUBSYSTEM = "com.beprajwal.entercom"

    @Volatile
    var sink: LogSink = LogSink { _, _ -> }

    val messenger = Category("messenger")
    val ble = Category("ble")

    /** App lifecycle while locked: foreground / background, radios paused / resumed. */
    val lifecycle = Category("lifecycle")

    /** The standby mic: start, stop, clips cut, interruptions. */
    val standby = Category("standby")

    /** Audio focus and ducking around received clips. */
    val audio = Category("audio")

    class Category(val name: String) {
        fun notice(message: String) = sink.log(name, message)
    }
}
