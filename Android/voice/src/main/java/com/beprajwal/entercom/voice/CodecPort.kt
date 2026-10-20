package com.beprajwal.entercom.voice

/** Per-clip codec operations; callers retain no mutable buffers owned by an implementation. */
interface CodecPort {
    suspend fun encode(samples: FloatArray): List<ByteArray>
    suspend fun decode(packets: List<ByteArray>): FloatArray
}
