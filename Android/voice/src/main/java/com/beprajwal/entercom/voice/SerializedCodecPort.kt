package com.beprajwal.entercom.voice

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One codec operation at a time, including suspension during drain and cancellation while queued. */
class SerializedCodecPort(private val delegate:CodecPort,private val dispatcher:CoroutineDispatcher):CodecPort {
    private val operations=Mutex()
    override suspend fun encode(samples:FloatArray):List<ByteArray> {
        val owned=samples.copyOf()
        return withContext(dispatcher){operations.withLock{delegate.encode(owned)}}
    }
    override suspend fun decode(packets:List<ByteArray>):FloatArray {
        val owned=packets.map{it.copyOf()}
        return withContext(dispatcher){operations.withLock{delegate.decode(owned)}}
    }
}
