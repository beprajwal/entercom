package com.beprajwal.entercom.core

import com.google.gson.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvelopeTest {
    companion object {
        val sample = Envelope(
            type = MessageType.PRESET, ttl = 1u, flags = 0u, msgId = 0x0102030405060708uL,
            senderId = NodeId(0x1112131415161718uL), timestampMillis = 0x0000018B2C3D4E5FuL, payload = byteArrayOf(0x02),
        )
        val golden = Hex.decode("01020100010203040506070811121314151617180000018b2c3d4e5f00012ab802")!!

        fun raw(fields: JsonObject) = RawEnvelope(
            rawType = fields.int("rawType").toUByte(), ttl = fields.int("ttl").toUByte(), flags = fields.int("flags").toUByte(),
            msgId = fields.u64("msgId"), senderId = NodeId(fields.u64("senderId")),
            timestampMillis = fields.u64("timestampMillis"), payload = fields.bytes("payload"),
        )

        fun assertFields(id: String, fields: JsonObject, raw: RawEnvelope) {
            assertEquals(id, raw(fields), raw)
            assertEquals(id, fields.bool("replayed"), raw.isReplayed)
        }

        fun errorName(e: Envelope.DecodeError): Pair<String, Int?> = when (e) {
            Envelope.DecodeError.TooShort -> "tooShort" to null
            Envelope.DecodeError.BadCrc -> "badCRC" to null
            is Envelope.DecodeError.UnsupportedVersion -> "unsupportedVersion" to e.version.toInt()
            is Envelope.DecodeError.UnknownType -> "unknownType" to e.type.toInt()
            Envelope.DecodeError.LengthMismatch -> "lengthMismatch" to null
        }

        /** `{"expect": fields}` or `{"error", "value"?}` against a decoder. */
        fun assertOutcome(id: String, outcome: JsonObject, decode: () -> RawEnvelope) {
            if (outcome.has("expect")) {
                assertFields(id, outcome.obj("expect"), decode())
            } else {
                val e = assertThrows(id, EnvelopeDecodeException::class.java) { decode() }
                val (name, value) = errorName(e.error)
                assertEquals(id, outcome.str("error"), name)
                assertEquals(id, if (outcome.has("value")) outcome.int("value") else null, value)
            }
        }
    }

    // Golden vectors

    @Test
    fun encodeCasesEncodeAndDecodeBothWays() {
        val cases = Fixtures.cases("envelope", "encode")
        assertEquals(45, cases.size)
        for (c in cases) {
            val raw = raw(c.obj("fields"))
            val bytes = c.bytes("header") + raw.payload
            assertArrayEquals(c.id, bytes, raw.encoded())
            assertArrayEquals(c.id, c.bytes("header"), raw.header(raw.payload.size))
            assertFields(c.id, c.obj("fields"), Envelope.decodeHeader(bytes))
            val typed = Envelope.decode(bytes)
            assertFields(c.id, c.obj("fields"), RawEnvelope(typed))
            assertArrayEquals(c.id, bytes, typed.encoded())
        }
    }

    @Test
    fun decodeCasesMatchBothDecoders() {
        for (c in Fixtures.cases("envelope", "decode")) {
            val bytes = c.bytes("bytes")
            assertOutcome(c.id, c.obj("decodeHeader")) { Envelope.decodeHeader(bytes) }
            assertOutcome(c.id, c.obj("decode")) { RawEnvelope(Envelope.decode(bytes)) }
        }
    }

    @Test
    fun oversizePayloadIsAnEncodeError() {
        val c = Fixtures.cases("envelope", "encodeError").single()
        val raw = raw(c.obj("fields")).copy(payload = ByteArray(c.int("payloadLength")))
        val e = assertThrows(EnvelopeEncodeException::class.java) { raw.encoded() }
        assertEquals(c.obj("encode").str("error"), "payloadTooLarge")
        assertEquals(Envelope.EncodeError.PayloadTooLarge(c.obj("encode").int("value")), e.error)
    }

    @Test
    fun headerForTheSealerMatches() {
        val c = Fixtures.cases("envelope", "header").single()
        assertArrayEquals(c.bytes("header"), raw(c.obj("fields")).header(c.int("payloadLength")))
    }

    // Ported from EnvelopeTests.swift

    @Test
    fun encodesAndDecodesTheGoldenBytes() {
        assertArrayEquals(golden, sample.encoded())
        assertEquals(sample, Envelope.decode(golden))
        assertEquals(RawEnvelope(sample), Envelope.decodeHeader(golden))
        assertEquals(sample, Envelope.from(Envelope.decodeHeader(golden)))
    }

    @Test
    fun roundTripsLargePayload() {
        val e = sample.copy(type = MessageType.VOICE_CLIP, payload = ByteArray(10_000) { it.toByte() })
        assertEquals(e, Envelope.decode(e.encoded()))
    }

    @Test
    fun presenceTypeRoundTrips() {
        assertEquals(4.toUByte(), MessageType.PRESENCE.raw)
        val e = sample.copy(type = MessageType.PRESENCE, ttl = 8u, payload = Presence.payload("Prajwal", listOf(NodeId(2u))))
        val decoded = Envelope.decode(e.encoded())
        assertEquals(e, decoded)
        assertEquals(Presence.Content("Prajwal", listOf(NodeId(2u))), Presence.decode(decoded.payload))
    }

    @Test
    fun unknownTypesDecodeHeaderOnlyAndReencodeIntact() {
        val t9 = golden.copyOf().also { it[1] = 9; fixCrc(it) }
        val raw = Envelope.decodeHeader(t9)
        assertEquals(9.toUByte(), raw.rawType)
        assertNull(Envelope.from(raw))
        assertArrayEquals(t9, raw.encoded())
        val e = assertThrows(EnvelopeDecodeException::class.java) { Envelope.decode(t9) }
        assertEquals(Envelope.DecodeError.UnknownType(9u), e.error)
    }

    @Test
    fun headerIsTheFirst32BytesOfTheEncoding() {
        val raw = RawEnvelope(sample)
        assertArrayEquals(raw.encoded().copyOf(32), raw.header(1))
        assertEquals(Envelope.HEADER_SIZE, raw.header(0).size)
        assertThrows(EnvelopeEncodeException::class.java) { raw.header(Envelope.MAX_PAYLOAD + 1) }
        assertThrows(IllegalArgumentException::class.java) { raw.header(-1) }
    }

    @Test
    fun replayedIsFlagBitZero() {
        assertFalse(sample.isReplayed)
        assertTrue(sample.copy(flags = 1u).isReplayed)
        assertTrue(sample.copy(flags = 0xFFu).isReplayed)
        assertFalse(sample.copy(flags = 0xFEu).isReplayed)
        assertEquals(1.toUByte(), Envelope.REPLAYED_FLAG)
    }

    @Test
    fun reliableTypesArePresetsConfigsAndEnds() {
        assertEquals(listOf(MessageType.PRESET, MessageType.LOOP_CONFIG, MessageType.LOOP_END), MessageType.allReliable)
        assertTrue(MessageType.LOOP_END.isReliable)
        for (t in listOf(MessageType.VOICE_CLIP, MessageType.HELLO, MessageType.PRESENCE, MessageType.ACK)) assertFalse(t.isReliable)
        assertEquals((1..7).map { it.toUByte() }, MessageType.entries.map { it.raw })
        assertEquals(MessageType.LOOP_END, MessageType.fromRaw(7u))
        assertNull(MessageType.fromRaw(0u))
        assertNull(MessageType.fromRaw(8u))
    }

    @Test
    fun nodeIdsAreNonZeroHexAndUnsignedOrdered() {
        repeat(1000) { assertNotEquals(0uL, NodeId.random().raw) }
        assertEquals("0102030405060708", NodeId(0x0102030405060708uL).toString())
        assertEquals("ffffffffffffffff", NodeId(ULong.MAX_VALUE).toString())
        assertEquals("0000000000000001", NodeId(1u).toString())
        assertTrue(NodeId(ULong.MAX_VALUE) > NodeId(1u))
        assertTrue(NodeId(0x8000000000000000uL) > NodeId(0x7FFFFFFFFFFFFFFFuL))
    }

    @Test
    fun envelopesCompareByValue() {
        assertEquals(sample, sample.copy(payload = byteArrayOf(2)))
        assertEquals(sample.hashCode(), sample.copy(payload = byteArrayOf(2)).hashCode())
        assertNotEquals(sample, sample.copy(payload = byteArrayOf(3)))
    }

    private fun fixCrc(bytes: ByteArray) {
        val crc = Crc16.ccittFalse(bytes, 0, 30).toInt()
        bytes[30] = (crc shr 8).toByte()
        bytes[31] = crc.toByte()
    }
}
