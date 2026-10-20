package com.beprajwal.entercom.voice

import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.beprajwal.entercom.core.VoiceClip
import com.beprajwal.entercom.voice.android.OpusCodec
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Hardware gate: these tests must run on the actual target; host/APK builds cannot prove interop. */
@RunWith(AndroidJUnit4::class)
class OpusCodecDeviceTest {
    private val sources get() = listOf("tone440" to Signals.tone440(), "noise" to Signals.noise())

    @Test fun encoderAndDecoderExist() {
        assertTrue("No 16 kHz mono Opus encoder", OpusCodec.canEncode)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 16_000, 1)
        assertNotNull("No Opus decoder", MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format))
    }

    @Test fun iosPacketsDecodeToSource() {
        val context = InstrumentationRegistry.getInstrumentation().context
        val fixture = context.assets.open("opus.json").bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
        assertEquals(2, fixture.getAsJsonArray("cases").size())
        for (entry in fixture.getAsJsonArray("cases")) {
            val c = entry.asJsonObject
            val id = c["id"].asString
            val packets = c.getAsJsonArray("packets").map { unhex(it.asString) }
            assertPackets(packets)
            assertDecoded(id, OpusCodec.decode(packets), c["samples"].asInt,
                c["sourceRmsE4"].asInt / 10_000.0)
        }
    }

    @Test fun encodesTwentyMsPacketsAtEightKbps() {
        for ((id, source) in sources) {
            val packets = OpusCodec.encode(source)
            assertPackets(packets)
            assertTrue("$id: ${packets.size} packets", packets.size in 48..52)
            val bytes = packets.sumOf { it.size }
            assertTrue("$id: $bytes bytes", bytes in 600..1_600)
        }
    }

    @Test fun roundTripPreservesLengthAndEnergy() {
        assertTrue(OpusCodec.encode(floatArrayOf()).isEmpty())
        assertTrue(OpusCodec.decode(emptyList()).isEmpty())
        for ((id, source) in sources) {
            assertDecoded(id, OpusCodec.decode(OpusCodec.encode(source)), source.size, Signals.rms(source))
        }
        // A short tail still occupies an exact 320-sample frame.
        val short = OpusCodec.encode(Signals.tone440(321))
        assertPackets(short)
        assertTrue("short tail: ${short.size} packets", short.size in 2..3)
    }

    @Test fun tenSecondClipMeetsSizeAndTimeBudget() {
        val source = Signals.tone440(160_000)
        val encodeStart = System.nanoTime()
        val packets = OpusCodec.encode(source)
        val encodeNs = System.nanoTime() - encodeStart
        val decodeStart = System.nanoTime()
        val decoded = OpusCodec.decode(packets)
        val decodeNs = System.nanoTime() - decodeStart
        Log.i("EntercomOpus", "10s encode=${encodeNs / 1_000_000}ms decode=${decodeNs / 1_000_000}ms bytes=${packets.sumOf { it.size }}")
        assertPackets(packets)
        assertTrue("ten-second packet count: ${packets.size}", packets.size in 498..502)
        // Scale the one-second 600..1,600 B VBR tolerance; a steady tone compresses below 10 KB.
        assertTrue("ten-second bytes: ${packets.sumOf { it.size }}", packets.sumOf { it.size } in 6_000..16_000)
        assertDecoded("tone440", decoded, source.size, Signals.rms(source))
        assertTrue("encode ${encodeNs / 1_000_000}ms", encodeNs < 1_000_000_000)
        assertTrue("decode ${decodeNs / 1_000_000}ms", decodeNs < 1_000_000_000)
    }

    @Test fun writesAndroidFixture() {
        val cases = sources.map { (id, source) ->
            val packets = OpusCodec.encode(source)
            assertPackets(packets)
            assertDecoded(id, OpusCodec.decode(packets), source.size, Signals.rms(source))
            mapOf(
                "id" to id, "kind" to "clip", "sampleRate" to 16_000, "samples" to source.size,
                "sourceRmsE4" to Signals.rmsE4(source), "peakHz" to if (id == "tone440") 440 else 0,
                "packets" to packets.map(::hex), "voiceClip" to hex(VoiceClip(packets = packets).encoded()),
            )
        }
        val json = GsonBuilder().setPrettyPrinting().create().toJson(
            mapOf("name" to "opus-android", "generatedBy" to "android", "cases" to cases))
        val dir = requireNotNull(InstrumentationRegistry.getInstrumentation().context.getExternalFilesDir(null))
        val destination = File(dir, "opus-android.json")
        destination.writeText(json + "\n")
        Log.i("EntercomOpus", "Wrote ${destination.absolutePath}")
    }

    private fun assertPackets(packets: List<ByteArray>) {
        assertTrue("empty encoded clip", packets.isNotEmpty())
        packets.forEachIndexed { index, packet ->
            assertTrue("packet $index empty", packet.isNotEmpty())
            assertTrue("packet $index TOC=${packet[0].toInt() and 255}", OpusToc.isTwentyMsSingleFrame(packet[0]))
        }
    }

    private fun assertDecoded(id: String, decoded: FloatArray, samples: Int, rms: Double) {
        assertTrue("$id: ${decoded.size} samples", absDifference(decoded.size, samples) <= 320)
        val ratio = Signals.rms(decoded) / rms
        assertEquals("$id RMS ratio", 1.0, ratio, if (id == "noise") 0.25 else 0.10)
        if (id == "tone440") assertEquals("tone peak", 440.0, Signals.peakHz(decoded), 4.0)
    }

    private fun absDifference(a: Int, b: Int) = kotlin.math.abs(a - b)
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun unhex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
