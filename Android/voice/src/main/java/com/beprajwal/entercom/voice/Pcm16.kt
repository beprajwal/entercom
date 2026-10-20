package com.beprajwal.entercom.voice
import java.nio.ByteBuffer
import java.nio.ByteOrder
object Pcm16 {
    fun encode(samples: FloatArray): ByteArray {
        require(samples.size<=Int.MAX_VALUE/2)
        val buffer=ByteBuffer.allocate(samples.size*2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach {require(it.isFinite());buffer.putShort((it.coerceIn(-1f,1f)*32767f).toInt().toShort())}
        return buffer.array()
    }
    fun decode(bytes: ByteArray): FloatArray {
        require(bytes.size%2==0)
        val buffer=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size/2){buffer.short/32768f}
    }
}
