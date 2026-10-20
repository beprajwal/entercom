package com.beprajwal.entercom.voice

/** A snapshot of PCM already appended once to InputRing; each reader receives owned sample values. */
class CaptureFeed(val run: Long, val firstFrame: Long, samples: FloatArray) {
    private val owned = samples.copyOf()
    val samples: FloatArray get() = owned.copyOf()
}
