package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.NodeId
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class LoopIndexTest {
    @Test fun readsActualSwiftFormatTwoDatesReasonsAndUnsignedIdsWithoutLoss() {
        val index = LoopIndex.decode(swiftIndex())
        val first = index.saved.first()
        assertEquals(LoopFixtures.loopId, index.activeLoopId)
        assertEquals(2, index.saved.size)
        assertEquals(1_760_000_000_123L, first.joinedAtMillis)
        assertEquals(1_760_000_060_123L, first.lastOnAirMillis)
        assertEquals(UInt.MAX_VALUE, first.config.version)
        assertEquals(NodeId(ULong.MAX_VALUE), first.config.editor)
        assertEquals(setOf(NodeId(11u), NodeId(ULong.MAX_VALUE)), first.nodesSeen)
        assertEquals(NodeId(ULong.MAX_VALUE), first.starter!!.nodeId)
        assertEquals(1_792_396_800_123uL, first.starter.startedAtMillis)
        assertArrayEquals(LoopFixtures.starterPublicKey, first.starter.publicKey)
        assertEquals(listOf("ANA", "BO"), first.membersSeen)
        assertEquals(listOf(PastReason.Left, PastReason.EndedBy("ANA")), index.past.map { it.reason })
        assertEquals(listOf(1_760_000_300_123L, 1_760_000_180_123L), index.past.map { it.endedAtMillis })
        assertEquals(setOf(index.past.last().loopId), index.endedLoopIds)
        assertNull(index.saved.last().starter)
    }

    @Test fun explicitEncoderWritesSwiftFieldShapesAndNoSecretMaterial() {
        val library = storeLibrary()
        val bytes = LoopIndex.encode(library)
        val text = bytes.decodeToString()
        val json = JsonParser.parseString(text).asJsonObject
        assertEquals(2, json.get("format").asInt)
        assertTrue(json.has("activeLoopId") && json.has("endedLoopIds"))
        val saved = json.getAsJsonArray("saved").first().asJsonObject
        assertTrue(saved.has("joinedAt") && saved.has("lastOnAir") && saved.has("nodesSeen"))
        assertFalse(saved.has("joinedAtMillis"))
        val starter = saved.getAsJsonObject("starter")
        assertEquals(Base64.getEncoder().encodeToString(LoopFixtures.starterPublicKey), starter.get("publicKey").asString)
        val reason = json.getAsJsonArray("past").first().asJsonObject.getAsJsonObject("reason")
        assertEquals("DI", reason.getAsJsonObject("endedBy").get("_0").asString)
        for (entry in library.saved) {
            assertFalse(text.contains(Base64.getEncoder().encodeToString(entry.loop.keyData)))
            entry.loop.signingKey?.let { assertFalse(text.contains(Base64.getEncoder().encodeToString(it))) }
        }
        assertFalse(text.contains("signingKey") || text.contains("keyData"))
        assertEquals(library, indexLibrary(bytes, library))
    }

    @Test fun oldOptionalNodeAndTombstoneFieldsDefaultWithoutLosingHistory() {
        val json = JsonParser.parseString(swiftIndex().decodeToString()).asJsonObject
        json.remove("endedLoopIds")
        json.getAsJsonArray("saved").forEach { it.asJsonObject.remove("nodesSeen") }
        val index = LoopIndex.decode(json.toString().encodeToByteArray())
        assertTrue(index.saved.all { it.nodesSeen.isEmpty() })
        val keys = RecordingLoopKeys().apply {
            for (record in index.saved) items[record.loopId.hex] = LoopFixtures.keyBytes
        }
        val library = FileLoopStore(RecordingLoopFiles().apply { bytes = json.toString().encodeToByteArray() }, keys).peek()
        assertTrue(library.hasEnded(index.past.last().loopId))
    }

    @Test fun corruptUnknownOrInvalidConfigIndexesThrowInsteadOfBecomingEmpty() {
        for (text in listOf("{", "null", "[]", "{}", "{\"format\":3,\"saved\":[],\"past\":[]}",
            "{format:2,saved:[],past:[]}", "{\"format\":2,\"saved\":[],\"past\":[]} trailing")) {
            assertThrows("corrupt: $text", Exception::class.java) { LoopIndex.decode(text.encodeToByteArray()) }
        }
        val json = JsonParser.parseString(swiftIndex().decodeToString()).asJsonObject
        json.getAsJsonArray("saved").first().asJsonObject.addProperty("name", "A".repeat(33))
        assertThrows(Exception::class.java) { LoopIndex.decode(json.toString().encodeToByteArray()) }
    }

    @Test fun unsignedBoundariesAndMalformedIdentifiersAreValidatedExactly() {
        for ((field, value) in listOf("editor" to "18446744073709551616", "version" to "4294967296", "loopId" to "bad")) {
            val json = JsonParser.parseString(swiftIndex().decodeToString()).asJsonObject
            val record = json.getAsJsonArray("saved").first().asJsonObject
            if (field == "loopId") record.addProperty(field, value)
            else record.add(field, JsonPrimitive(value.toBigInteger()))
            assertThrows(Exception::class.java) { LoopIndex.decode(json.toString().encodeToByteArray()) }
        }
    }

    @Test fun millisecondDatesBeforeAndAfterReferenceEpochRoundTrip() {
        for (time in listOf(-123L, 0L, 978_307_200_000L, 1_760_000_000_123L)) {
            val library = LoopLibrary().add(LoopFixtures.loop, time)
            assertEquals(time, LoopIndex.decode(LoopIndex.encode(library)).saved.single().joinedAtMillis)
        }
    }

    private fun indexLibrary(bytes: ByteArray, original: LoopLibrary): LoopLibrary {
        val keys = RecordingLoopKeys()
        for (entry in original.saved) {
            keys.items[entry.loop.loopId.hex] = entry.loop.keyData
            entry.loop.signingKey?.let { keys.items[entry.loop.loopId.hex + ".starter"] = it }
        }
        return FileLoopStore(RecordingLoopFiles().apply { this.bytes = bytes }, keys).peek()
    }
}

internal fun swiftIndex(): ByteArray = requireNotNull(LoopIndexTest::class.java.getResourceAsStream("/loop-index-swift.json")).use { it.readBytes() }
