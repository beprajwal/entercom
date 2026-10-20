package com.beprajwal.entercom.voice
import java.nio.ByteBuffer

/** Copies exactly BufferInfo's window without mutating the codec-owned buffer position. */
object CodecBuffers {
    fun copyWindow(buffer: ByteBuffer, offset: Int, size: Int): ByteArray {
        require(offset>=0 && size>=0 && offset<=buffer.capacity()-size)
        val view=buffer.duplicate().apply{clear();position(offset);limit(offset+size)}
        return ByteArray(size).also{view.get(it)}
    }
}
