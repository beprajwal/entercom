package com.beprajwal.entercom.voice

enum class InputAvailability { Starting, Active, Silenced, Unavailable, Stopped }
data class InputStatus(val captureEpoch: Long, val availability: InputAvailability,
    val observedFrame: Long, val reason: String? = null)
interface StandbyInput {
    fun start(ring: InputRing, captureEpoch: Long, onStatus: (InputStatus) -> Unit)
    fun stop()
    /** Recheck the originating recorder immediately before admitting a cut. */
    fun refreshStatus() = Unit
}
data class CaptureSnapshot(val availability: InputAvailability, val reason: String? = null)
interface CaptureDevice {
    val sampleRate: Int
    fun observeStatus(listener: (CaptureSnapshot) -> Unit): AutoCloseable
    fun snapshot(): CaptureSnapshot
    fun start()
    fun read(dst: ShortArray): Int
    fun stop()
    fun close()
}
fun interface CaptureFactory { fun open(rate: Int, bufferBytes: Int): CaptureDevice }
/** Only unsupported configuration/uninitialized construction permits a rate fallback. */
class CaptureUnsupportedException(message: String, cause: Throwable? = null): Exception(message, cause)
