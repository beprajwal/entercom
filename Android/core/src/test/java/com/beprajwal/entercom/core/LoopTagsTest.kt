package com.beprajwal.entercom.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ported from LoopTagsTests.swift. */
class LoopTagsTest {
    private val dayMillis = 86_400_000L
    private val tags = LoopTags { now ->
        val day = (now / dayMillis).toUInt()
        listOf(0x1000u + day, 0x1000u + day - 1u, 0x1000u + day + 1u)
    }
    private val noon = 20_000 * dayMillis + 43_200_000

    @Test
    fun advertisesTodaysTagAndAcceptsAnyCurrentOne() {
        assertEquals(0x1000u + 20_000u, tags.advertised(noon))
        for (tag in listOf(0x1000u + 19_999u, 0x1000u + 20_000u, 0x1000u + 20_001u)) {
            assertTrue(LoopTags.accepts(tag, tags, noon))
        }
        assertFalse(LoopTags.accepts(0x1000u + 20_002u, tags, noon))
        assertFalse(LoopTags.accepts(null, tags, noon))
    }

    @Test
    fun anUntaggedRadioOnlyLinksToUntaggedPeers() {
        assertTrue(LoopTags.accepts(null, null, noon))
        assertFalse(LoopTags.accepts(7u, null, noon))
    }

    @Test
    fun theAdvertisedTagRollsOverAtUtcMidnight() {
        assertNotEquals(tags.advertised(20_001 * dayMillis - 1), tags.advertised(20_001 * dayMillis))
    }

    @Test
    fun hexIsEightLowerCaseDigits() {
        assertEquals("00ab12cd", LoopTags.hex(0x00AB12CDu))
        assertEquals("ffffffff", LoopTags.hex(UInt.MAX_VALUE))
        assertEquals(0x00AB12CDu, LoopTags.parse("00ab12cd"))
        assertEquals(0x00AB12CDu, LoopTags.parse("00AB12CD"))
        assertNull(LoopTags.parse("ab12cd"))
        assertNull(LoopTags.parse("0ab12cd"))
        assertNull(LoopTags.parse("000ab12cd"))
        assertNull(LoopTags.parse("zzzzzzzz"))
        assertNull(LoopTags.parse("+0ab12cd"))
        assertNull(LoopTags.parse("０0ab12cd"))
        assertNull(LoopTags.parse(null))
    }

    @Test
    fun bigEndianBytes() {
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), LoopTags.bytes(0x01020304u))
        assertEquals(0x01020304u, LoopTags.tag(byteArrayOf(1, 2, 3, 4)))
        assertEquals(0xFFFFFFFFu, LoopTags.tag(ByteArray(4) { -1 }))
        assertNull(LoopTags.tag(byteArrayOf(1, 2, 3)))
        assertNull(LoopTags.tag(null))
    }

    @Test
    fun tagsComeFromTheSealer() {
        val sealer = object : PayloadSealer {
            override val overhead = 0
            override fun seal(payload: ByteArray, header32: ByteArray) = payload
            override fun open(sealed: ByteArray, header32: ByteArray, nowMillis: Long) = sealed
            override fun tags(nowMillis: Long) = listOf(nowMillis.toUInt(), 9u)
        }
        val fromSealer = LoopTags(sealer)
        assertEquals(listOf(5u, 9u), fromSealer.current(5))
        assertEquals(5u, fromSealer.advertised(5))
    }

    @Test
    fun sealErrorsAreTheFourSwiftCases() {
        assertEquals(listOf("FOREIGN_LOOP", "AUTH_FAILED", "MALFORMED", "STALE"), PayloadSealError.entries.map { it.name })
        assertEquals(PayloadSealError.STALE, PayloadSealException(PayloadSealError.STALE).error)
    }
}
