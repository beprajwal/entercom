package com.beprajwal.entercom.core

import com.google.gson.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadsTest {
    private fun errorName(e: PayloadError) = when (e) {
        PayloadError.MALFORMED -> "malformed"
        PayloadError.TOO_LONG -> "tooLong"
    }

    /** Runs [decode] and checks it against `expect` (via [check]) or `error`. */
    private fun <T> outcome(c: JsonObject, decode: () -> T, check: (JsonObject, T) -> Unit) {
        if (c.has("error")) {
            val e = assertThrows(c.id, PayloadException::class.java) { decode() }
            assertEquals(c.id, c.str("error"), errorName(e.error))
        } else {
            check(c.obj("expect"), decode())
        }
    }

    private fun ids(c: JsonObject, key: String) = c.strings(key).map { NodeId(it.toULong(16)) }

    // Golden vectors

    @Test
    fun textPresetEncodeVectors() {
        for (c in Fixtures.cases("payloads", "textPreset.encode")) {
            val preset = TextPreset(c.str("label"), c.bool("urgent"))
            val expect = c.obj("expect")
            assertEquals(c.id, expect.str("label"), preset.label)
            assertArrayEquals(c.id, expect.bytes("payload"), preset.payload)
            assertEquals(c.id, expect.str("spokenText"), preset.spokenText)
        }
    }

    @Test
    fun textPresetDecodeVectors() {
        for (c in Fixtures.cases("payloads", "textPreset.decode")) {
            outcome(c, { TextPreset.decode(c.bytes("payload")) }) { e, p ->
                assertArrayEquals(c.id, e.bytes("labelUtf8"), p.label.encodeToByteArray())
                assertEquals(c.id, e.bool("urgent"), p.urgent)
            }
        }
    }

    @Test
    fun helloVectors() {
        for (c in Fixtures.cases("payloads", "hello.encode")) {
            assertArrayEquals(c.id, c.obj("expect").bytes("payload"), Hello.payload(c.str("name")))
        }
        for (c in Fixtures.cases("payloads", "hello.encodeBound")) {
            assertArrayEquals(c.id, c.obj("expect").bytes("payload"), Hello.payload(c.str("name"), NodeId(c.u64("recipient"))))
        }
        for (c in Fixtures.cases("payloads", "hello.decode")) {
            outcome(c, { Hello.decode(c.bytes("payload")) }) { e, name -> assertEquals(c.id, e.str("name"), name) }
        }
        for (c in Fixtures.cases("payloads", "hello.decodeBound")) {
            outcome(c, { Hello.decodeBound(c.bytes("payload")) }) { e, bound ->
                assertEquals(c.id, Hello.Bound(NodeId(e.u64("recipient")), e.str("name")), bound)
            }
        }
    }

    @Test
    fun presenceVectors() {
        for (c in Fixtures.cases("payloads", "presence.encode")) {
            assertArrayEquals(c.id, c.obj("expect").bytes("payload"), Presence.payload(c.str("name"), ids(c, "neighbours")))
        }
        for (c in Fixtures.cases("payloads", "presence.decode")) {
            outcome(c, { Presence.decode(c.bytes("payload")) }) { e, content ->
                val neighbours = if (e.isNull("neighbours")) null else ids(e, "neighbours")
                assertEquals(c.id, Presence.Content(e.str("name"), neighbours), content)
            }
        }
    }

    @Test
    fun ackVectors() {
        for (c in Fixtures.cases("payloads", "ack.encode")) {
            assertArrayEquals(c.id, c.obj("expect").bytes("payload"), Ack.payload(c.strings("msgIds").map { it.toULong(16) }))
        }
        for (c in Fixtures.cases("payloads", "ack.decode")) {
            outcome(c, { Ack.decode(c.bytes("payload")) }) { e, ids ->
                assertEquals(c.id, e.strings("msgIds").map { it.toULong(16) }, ids)
            }
        }
    }

    @Test
    fun voiceClipVectors() {
        for (c in Fixtures.cases("payloads", "voiceClip.encode")) {
            val clip = VoiceClip(c.int("codec").toUByte(), c.int("frameMs").toUByte(), c.strings("packets").map(Fixtures::hex))
            assertArrayEquals(c.id, c.obj("expect").bytes("payload"), clip.encoded())
            assertEquals(c.id, c.obj("expect").int("durationMillis") / 1000.0, clip.durationSeconds, 1e-9)
        }
        for (c in Fixtures.cases("payloads", "voiceClip.decode")) {
            outcome(c, { VoiceClip.decode(c.bytes("payload")) }) { e, clip ->
                val expected = VoiceClip(e.int("codec").toUByte(), e.int("frameMs").toUByte(), e.strings("packets").map(Fixtures::hex))
                assertEquals(c.id, expected, clip)
            }
        }
    }

    // Ported from PayloadTests.swift

    @Test
    fun textPresetIsFlagsThenLabel() {
        assertArrayEquals(byteArrayOf(1) + "HAZARD".encodeToByteArray(), TextPreset("HAZARD", true).payload)
        assertEquals(TextPreset("HELP", true), TextPreset.decode(byteArrayOf(1) + "HELP".encodeToByteArray()))
        assertEquals(16, TextPreset.MAX_LABEL_BYTES)
    }

    @Test
    fun textPresetTruncatesOnACharacterBoundary() {
        val preset = TextPreset("🚨".repeat(5), true)
        assertEquals("🚨".repeat(4), preset.label)
        assertEquals(17, preset.payload.size)
        val accent = TextPreset("ABCDEFGHIJKLMNOé", false)
        assertEquals("ABCDEFGHIJKLMNO", accent.label)
        assertEquals(accent, TextPreset.decode(accent.payload))
        assertEquals("SIXTEEN BYTES!!!", TextPreset("SIXTEEN BYTES!!!", false).label)
    }

    @Test
    fun textPresetIgnoresReservedFlagBits() {
        assertEquals(TextPreset("REST", false), TextPreset.decode(byteArrayOf(0xFE.toByte()) + "REST".encodeToByteArray()))
        assertEquals(TextPreset("REST", true), TextPreset.decode(byteArrayOf(0xFF.toByte()) + "REST".encodeToByteArray()))
    }

    @Test
    fun textPresetSpokenTextIsSentenceCase() {
        assertEquals("Which way?", TextPreset("WHICH WAY?", false).spokenText)
        assertEquals("Über", TextPreset("ÜBER", false).spokenText)
        assertEquals("🚨 sos", TextPreset("🚨 SOS", true).spokenText)
        assertEquals("", TextPreset("", false).spokenText)
    }

    @Test
    fun helloTruncatesOnACharacterBoundary() {
        val payload = Hello.payload("🚲".repeat(11))
        assertEquals(32, payload.size)
        assertEquals("🚲".repeat(8), Hello.decode(payload))
        assertEquals(PayloadError.TOO_LONG, assertThrows(PayloadException::class.java) { Hello.decode(ByteArray(33)) }.error)
    }

    @Test
    fun presenceKeepsAtMostSixteenNeighbours() {
        val ids = (1..20).map { NodeId(it.toULong()) }
        assertEquals(ids.take(16), Presence.decode(Presence.payload("N", ids)).neighbours)
        assertNull(Presence.decode("Prajwal".encodeToByteArray()).neighbours)
        assertEquals(Presence.Content("", null), Presence.decode(ByteArray(0)))
    }

    @Test
    fun ackRequiresOneToThirtyTwoIds() {
        assertThrows(IllegalArgumentException::class.java) { Ack.payload(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { Ack.payload((1..33).map { it.toULong() }) }
        assertEquals(listOf(7uL), Ack.decode(Ack.payload(7uL)))
    }

    @Test
    fun voiceClipRoundTripsAndKnowsItsDuration() {
        val clip = VoiceClip(packets = listOf(byteArrayOf(1, 2, 3), ByteArray(0), ByteArray(40) { 9 }))
        val bytes = clip.encoded()
        assertEquals(4 + 5 + 2 + 42, bytes.size)
        assertEquals(clip, VoiceClip.decode(bytes))
        assertEquals(0.06, clip.durationSeconds, 1e-12)
        assertThrows(PayloadException::class.java) { VoiceClip(packets = listOf(ByteArray(65_536))).encoded() }
    }

    @Test
    fun textMatchesSwiftCharacterAndWhitespaceRules() {
        assertEquals(listOf("👨\u200D👩\u200D👧", "🇳🇵", "e\u0301", "\r\n"), Text.characters("👨\u200D👩\u200D👧🇳🇵e\u0301\r\n"))
        assertTrue(Text.isWhitespace('\u0085'))
        assertTrue(Text.isWhitespace('\u00A0'))
        assertTrue(!Text.isWhitespace('\u001F'))
        assertTrue(!Text.isWhitespace('\u200B'))
        assertEquals("A", Text.decodeUtf8(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 0x41)))
        assertNull(Text.decodeUtf8(byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte())))
    }
}
