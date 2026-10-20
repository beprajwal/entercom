package com.beprajwal.entercom.listen.android
import android.os.ParcelFileDescriptor
import com.beprajwal.entercom.listen.AudioSource
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One bounded OS pipe; close both endpoints before cancelling its IO writer to unblock write(). */
class AudioPipe(private val io: CoroutineDispatcher = Dispatchers.IO) : AudioSource {
    private val descriptors = ParcelFileDescriptor.createPipe()
    val read: ParcelFileDescriptor get() = descriptors[0]
    private val output = ParcelFileDescriptor.AutoCloseOutputStream(descriptors[1])
    private val closed = AtomicBoolean(false)
    private val inputFinished = AtomicBoolean(false)
    private val writer = Mutex()
    override suspend fun write(pcm16: ByteArray) {
        require(pcm16.size % 2 == 0)
        writer.withLock {
            check(!closed.get() && !inputFinished.get()) { "AUDIO PIPE CLOSED" }
            withContext(io) { output.write(pcm16) }
        }
    }
    /** Graceful EOF leaves the readable endpoint valid until the provider drains and terminates. */
    fun finishInput() {
        if (!inputFinished.compareAndSet(false, true)) return
        runCatching { output.close() }
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { descriptors[0].close() }
        runCatching { descriptors[1].close() }
        finishInput()
    }
}
