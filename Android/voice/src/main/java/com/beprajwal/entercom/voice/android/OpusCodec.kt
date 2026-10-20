package com.beprajwal.entercom.voice.android

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import com.beprajwal.entercom.voice.Decimate3
import com.beprajwal.entercom.voice.OpusToc
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Whole-clip mono Opus. No codec instance or streaming state survives a call. */
object OpusCodec {
    const val SAMPLE_RATE = 16_000
    const val FRAME_MS = 20
    const val FRAMES_PER_PACKET = 320
    const val BIT_RATE = 8_000
    private const val TIMEOUT_US = 100_000L
    private const val STALL_LIMIT = 50
    private const val DEADLINE_NS = 30_000_000_000L

    private fun audioFormat() = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, 1).apply {
        setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
        setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAMES_PER_PACKET * 2)
    }

    val canEncode: Boolean
        get() = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(audioFormat()) != null

    fun encode(samples: FloatArray): List<ByteArray> {
        if (samples.isEmpty()) return emptyList()
        val format = audioFormat()
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
            ?: error("No 16 kHz mono Opus encoder at $BIT_RATE bps")
        val codec = MediaCodec.createByCodecName(name)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val packets = mutableListOf<ByteArray>()
            val frameCount = (samples.size - 1) / FRAMES_PER_PACKET + 1
            pump(codec, frameCount, eosOnLastData = true, input = { frame, buffer ->
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                for (j in 0 until FRAMES_PER_PACKET) {
                    val index = frame * FRAMES_PER_PACKET + j
                    val value = if (index < samples.size) samples[index].coerceIn(-1f, 1f) else 0f
                    buffer.putShort((value * 32_768).toInt().coerceIn(-32_768, 32_767).toShort())
                }
            }, output = { buffer ->
                val packet = ByteArray(buffer.remaining()).also { buffer.get(it) }
                check(OpusToc.isTwentyMsSingleFrame(packet[0])) {
                    "Opus encoder $name emitted unsupported TOC 0x${(packet[0].toInt() and 255).toString(16)}; expected 20 ms x 1 frame"
                }
                packets += packet
            }, formatChanged = {})
            return packets
        } finally {
            // release also handles configure/start failures and an exceptional pump.
            codec.release()
        }
    }

    fun decode(packets: List<ByteArray>): FloatArray {
        if (packets.isEmpty()) return floatArrayOf()
        require(packets.all { it.isNotEmpty() }) { "Empty Opus packet" }
        val format = audioFormat().apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, packets.maxOf { it.size })
            // MediaCodec Opus CSD: identification header, pre-skip ns, seek pre-roll ns.
            // csd-1 overrides OpusHead's pre-skip; zero preserves the whole packet timeline.
            setByteBuffer("csd-0", ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("OpusHead".toByteArray(Charsets.US_ASCII))
                put(1.toByte()); put(1.toByte()); putShort(0.toShort()); putInt(SAMPLE_RATE)
                putShort(0.toShort()); put(0.toByte()); flip()
            })
            setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).apply { flip() })
            setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).apply { flip() })
        }
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val pcm = ByteArrayOutputStream()
            var outputRate = SAMPLE_RATE
            pump(codec, packets.size, eosOnLastData = false, input = { index, buffer ->
                buffer.put(packets[index])
            }, output = { buffer ->
                val data = ByteArray(buffer.remaining()).also { buffer.get(it) }
                pcm.write(data)
            }, formatChanged = { output ->
                val rate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                check(rate == SAMPLE_RATE || rate == 48_000) { "Unsupported Opus output sample rate: $rate Hz" }
                check(output.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1) { "Opus output must be mono" }
                if (output.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    check(output.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT) {
                        "Opus output must be PCM16"
                    }
                }
                check(pcm.size() == 0 || outputRate == rate) { "Opus output sample rate changed mid-clip: $outputRate to $rate Hz" }
                outputRate = rate
            })
            val bytes = pcm.toByteArray()
            check(bytes.size % 2 == 0) { "Opus output contains a partial PCM16 sample" }
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val samples = FloatArray(bytes.size / 2) { buffer.short / 32_768f }
            return if (outputRate == 48_000) Decimate3.apply48k(samples) else samples
        } finally {
            codec.release()
        }
    }

    /** Each input is a single packet/frame. Both data-bearing EOS and a separate empty EOS work. */
    private fun pump(
        codec: MediaCodec,
        count: Int,
        eosOnLastData: Boolean,
        input: (Int, ByteBuffer) -> Unit,
        output: (ByteBuffer) -> Unit,
        formatChanged: (MediaFormat) -> Unit,
    ) {
        var next = 0
        var eosSent = false
        var stalled = 0
        val start = System.nanoTime()
        val info = MediaCodec.BufferInfo()
        while (true) {
            check(System.nanoTime() - start < DEADLINE_NS) { "Opus codec exceeded 30 second pump deadline" }
            var progressed = false
            if (!eosSent) {
                val index = codec.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) {
                    val buffer = checkNotNull(codec.getInputBuffer(index)).apply { clear() }
                    val hasData = next < count
                    if (hasData) input(next, buffer)
                    val eos = !hasData || (eosOnLastData && next == count - 1)
                    codec.queueInputBuffer(index, 0, buffer.position(), next * FRAME_MS * 1_000L,
                        if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    if (hasData) next++
                    eosSent = eos
                    progressed = true
                }
            }
            when (val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { formatChanged(codec.outputFormat); progressed = true }
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                else -> if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val buffer = checkNotNull(codec.getOutputBuffer(index))
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            output(buffer)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    progressed = true
                }
            }
            stalled = if (progressed) 0 else stalled + 1
            check(stalled < STALL_LIMIT) { "Opus codec stalled waiting for input/output EOS" }
        }
    }
}
