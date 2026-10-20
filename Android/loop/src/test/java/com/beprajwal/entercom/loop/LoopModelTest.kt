package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.NodeId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ported from LoopModelTests.swift, UniqueLabelTests.swift and StarterInviteTests.swift (StarterTests). */
class LoopModelTest {
    private fun modelError(block: () -> Unit): LoopModelError = assertThrows(LoopModelException::class.java) { block() }.error

    private fun keys(labels: List<String>, urgent: Int = 1) = labels.mapIndexed { i, l -> PresetKey(l, i == urgent) }

    @Test
    fun builtInsMatchTheSpec() {
        assertEquals(listOf("STOPPING", "HAZARD", "REGROUP", "PUNCTURE", "LEFT", "RIGHT"), LoopTemplate.RIDE.keys.map { it.label })
        assertEquals(listOf("HAZARD"), LoopTemplate.RIDE.keys.filter { it.urgent }.map { it.label })
        assertEquals(listOf("WAIT UP", "HELP", "WATER", "REST", "WHICH WAY?", "ALL GOOD"), LoopTemplate.TREK.keys.map { it.label })
        assertEquals(listOf("HELP"), LoopTemplate.TREK.keys.filter { it.urgent }.map { it.label })
        assertEquals(listOf("DINNER", "HELP", "COME HERE", "ON MY WAY", "CALL ME", "DOOR"), LoopTemplate.HOME.keys.map { it.label })
        assertEquals(listOf(TemplateId.RIDE, TemplateId.TREK, TemplateId.HOME), LoopTemplate.builtIns.map { it.id })
        assertEquals(listOf(1, 2, 3, 4), TemplateId.entries.map { it.raw.toInt() })
        assertEquals(listOf("RIDE", "TREK", "HOME", "CUSTOM"), TemplateId.entries.map { it.displayName })
        assertNull(TemplateId.fromRaw(9u))
    }

    @Test
    fun customNeedsSixKeysWithExactlyOneUrgent() {
        val keys = (1..6).map { PresetKey("K$it", it == 3) }
        assertEquals(keys, LoopTemplate(TemplateId.CUSTOM, keys).keys)
        assertEquals(LoopModelError.WrongKeyCount(5), modelError { LoopTemplate(TemplateId.CUSTOM, keys.take(5)) })
        assertEquals(LoopModelError.UrgentCount(0), modelError { LoopTemplate(TemplateId.CUSTOM, keys.map { it.copy(urgent = false) }) })
        assertEquals(
            LoopModelError.UrgentCount(2),
            modelError { LoopTemplate(TemplateId.CUSTOM, keys.mapIndexed { i, k -> k.copy(urgent = i < 2) }) },
        )
    }

    @Test
    fun labelsAreOneToSixteenUtf8Bytes() {
        val keys = LoopTemplate.RIDE.keys.toMutableList()
        keys[0] = PresetKey("A".repeat(16))
        LoopTemplate(TemplateId.CUSTOM, keys)
        keys[0] = PresetKey("é".repeat(9))
        assertEquals(LoopModelError.LabelLength(0), modelError { LoopTemplate(TemplateId.CUSTOM, keys) })
        keys[0] = PresetKey("")
        assertEquals(LoopModelError.LabelLength(0), modelError { LoopTemplate(TemplateId.CUSTOM, keys) })
    }

    @Test
    fun aNewTemplateRejectsRepeatedLabelsIgnoringCase() {
        assertEquals(
            LoopModelError.DuplicateLabel(3),
            modelError { LoopTemplate(TemplateId.CUSTOM, keys(listOf("OK", "HELP", "WAIT", "ok", "DONE", "GO"))) },
        )
        assertEquals(2, LoopTemplate.firstDuplicate(listOf("A", "B", "b")))
        assertNull(LoopTemplate.firstDuplicate(listOf("A", "B", "C")))
        // Canonically equivalent labels are the same label, as in Swift.
        assertEquals(1, LoopTemplate.firstDuplicate(listOf("CAFÉ", "cafe\u0301")))
        for (t in LoopTemplate.builtIns) assertNull(LoopTemplate.firstDuplicate(t.keys.map { it.label }))
    }

    @Test
    fun decodingAddsANumberToRepeats() {
        val t = LoopTemplate.decoding(TemplateId.CUSTOM, keys(listOf("OK", "OK", "WAIT", "ok", "OK 2", "GO"), urgent = 0))
        assertEquals(listOf("OK", "OK 2", "WAIT", "ok 3", "OK 2 2", "GO"), t.keys.map { it.label })
        assertNull(LoopTemplate.firstDuplicate(t.keys.map { it.label }))
        assertEquals(listOf(true, false, false, false, false, false), t.keys.map { it.urgent })
    }

    @Test
    fun aSuffixStaysWithinTheLabelLimit() {
        val long = "W".repeat(16)
        val t = LoopTemplate.decoding(TemplateId.CUSTOM, keys(listOf(long, long, "A", "B", "C", "D")))
        assertEquals("W".repeat(14) + " 2", t.keys[1].label)
        val emoji = "🚲".repeat(4)
        val e = LoopTemplate.decoding(TemplateId.CUSTOM, keys(listOf(emoji, emoji, "A", "B", "C", "D")))
        assertEquals("🚲".repeat(3) + " 2", e.keys[1].label)
    }

    @Test
    fun loopConfigNameIsAtMostThirtyTwoBytes() {
        LoopConfig("N".repeat(32), LoopTemplate.RIDE, 1u, NodeId(1u))
        assertEquals(LoopModelError.NameTooLong, modelError { LoopConfig("🚲".repeat(9), LoopTemplate.RIDE, 1u, NodeId(1u)) })
        assertEquals("🚲".repeat(8), LoopConfig.fittingName("🚲".repeat(9)))
    }

    @Test
    fun lastWriterWinsByVersionThenEditor() {
        val v1 = LoopFixtures.config(version = 1u, editor = NodeId(9u))
        val v2 = LoopFixtures.config(version = 2u, editor = NodeId(1u))
        assertTrue(v2.supersedes(v1))
        assertFalse(v1.supersedes(v2))
        val low = LoopFixtures.config(name = "A", version = 3u, editor = NodeId(1u))
        val high = LoopFixtures.config(name = "B", version = 3u, editor = NodeId(ULong.MAX_VALUE))
        assertTrue(high.supersedes(low))
        assertFalse(low.supersedes(high))
        assertFalse(v1.supersedes(v1))
        assertTrue(LoopFixtures.config(version = UInt.MAX_VALUE).supersedes(LoopFixtures.config(version = 0x7FFFFFFFu)))
    }

    @Test
    fun editingBumpsVersionAndRecordsTheEditor() {
        val base = LoopFixtures.config(version = 7u, editor = NodeId(1u))
        val edited = base.edited(NodeId(42u), name = "TREK DAY", template = LoopTemplate.TREK)
        assertEquals(8u, edited.version)
        assertEquals(NodeId(42u), edited.editor)
        assertEquals("TREK DAY", edited.name)
        assertEquals(LoopTemplate.TREK, edited.template)
        assertTrue(edited.supersedes(base))
        assertEquals(UInt.MAX_VALUE, LoopFixtures.config(version = UInt.MAX_VALUE).edited(NodeId(2u)).version)
    }

    @Test
    fun createMakesRandomIdKeyAndStarter() {
        val a = Loop.create("SUNDAY RIDE", LoopTemplate.RIDE, NodeId(5u), starterName = "ANA", nowMillis = 1_800_000_000_000)
        val b = Loop.create("SUNDAY RIDE", LoopTemplate.RIDE, NodeId(5u))
        assertNotEquals(a.loopId, b.loopId)
        assertFalse(a.keyData.contentEquals(b.keyData))
        assertEquals(32, a.keyData.size)
        assertEquals(1u, a.config.version)
        assertEquals(NodeId(5u), a.config.editor)
        assertEquals("SUNDAY RIDE", a.name)
        assertTrue(a.isStarter)
        val starter = a.starter!!
        assertEquals(NodeId(5u), starter.nodeId)
        assertEquals("ANA", starter.name)
        assertEquals(1_800_000_000_000uL, starter.startedAtMillis)
        assertArrayEquals(Loop.publicKeyFor(a.signingKey!!), starter.publicKey)
        assertFalse(starter.publicKey.contentEquals(b.starter!!.publicKey))
        val trimmed = Loop.create("R", LoopTemplate.RIDE, NodeId(1u), starterName = "🚲".repeat(9))
        assertEquals("🚲".repeat(8), trimmed.starter!!.name)
    }

    @Test
    fun starterNameIsAtMostThirtyTwoBytesAndKeyThirtyTwo() {
        assertEquals(LoopModelError.NameTooLong, modelError { LoopStarter(LoopFixtures.starterPublicKey, NodeId(1u), "N".repeat(33), 0u) })
        assertEquals(LoopModelError.BadStarterKey, modelError { LoopStarter(ByteArray(31), NodeId(1u), "ANA", 0u) })
    }

    @Test
    fun aMemberCopyHasNoSigningKey() {
        val member = LoopFixtures.starterLoop.withoutSigningKey
        assertEquals(LoopFixtures.memberLoop, member)
        assertFalse(member.isStarter)
        assertNotEquals(LoopFixtures.starterLoop, member)
        assertNull(member.signingKey)
    }

    @Test
    fun theSigningKeyMustBeTheStarters() {
        assertThrows(IllegalArgumentException::class.java) {
            Loop(LoopFixtures.loopId, LoopFixtures.keyBytes, LoopFixtures.config(), LoopFixtures.starter, ByteArray(32))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Loop(LoopFixtures.loopId, LoopFixtures.keyBytes, LoopFixtures.config(), null, LoopFixtures.starterSeed)
        }
        assertThrows(IllegalArgumentException::class.java) { Loop(LoopFixtures.loopId, ByteArray(16), LoopFixtures.config()) }
    }

    @Test
    fun loopIdIsSixteenBytesAndEqualityComparesTheKey() {
        assertNull(LoopId.of(ByteArray(15)))
        assertNull(LoopId.of(ByteArray(17)))
        assertEquals("000102030405060708090a0b0c0d0e0f", LoopFixtures.loopId.hex)
        assertEquals(LoopFixtures.loop, LoopFixtures.loop)
        assertNotEquals(LoopFixtures.loop, Loop(LoopFixtures.loopId, Crypto.randomBytes(32), LoopFixtures.config()))
    }

    @Test
    fun textPresetFromAKey() {
        for (t in LoopTemplate.builtIns) {
            for (key in t.keys) {
                val preset = key.toTextPreset()
                assertEquals(key.label, preset.label)
                assertEquals(key.urgent, preset.urgent)
            }
        }
    }
}
