package com.beprajwal.entercom.voice

/** Bounded samples addressed by the lifetime audio clock, not array offsets. */
class SampleRing(val capacity: Int) {
    init { require(capacity > 0) }
    private val storage = FloatArray(capacity)
    var written: Long = 0
        private set
    val oldest: Long get() = (written-capacity).coerceAtLeast(0)
    fun append(samples: FloatArray) {
        val end = Math.addExact(written,samples.size.toLong())
        val skip = (samples.size-capacity).coerceAtLeast(0)
        var cursor = written+skip
        for(index in skip until samples.size) storage[(cursor++ % capacity).toInt()] = samples[index]
        written = end
    }
    fun slice(from: Long, to: Long): FloatArray {
        val lo=maxOf(from,oldest);val hi=minOf(to,written)
        if(lo>=hi) return floatArrayOf()
        return FloatArray((hi-lo).toInt()) { storage[((lo+it)%capacity).toInt()] }
    }
}
