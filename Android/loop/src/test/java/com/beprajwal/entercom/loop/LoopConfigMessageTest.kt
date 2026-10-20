package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.MessageType
import com.beprajwal.entercom.core.NodeId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class LoopConfigMessageTest {
    private fun rejection(block: () -> Unit) = assertThrows(LoopConfigRejectionException::class.java) { block() }.rejection

    // Golden vectors

    @Test
    fun payloadsMatchSwift() {
        for (c in Fixtures.cases("loop-config", "payload")) {
            val config = LoopFixtures.config(c.obj("config"))
            assertArrayEquals(c.id, c.bytes("payload"), LoopConfigMessage.payload(config))
            assertEquals(c.id, config, LoopConfigMessage.decode(c.bytes("payload")))
        }
        for (c in Fixtures.cases("loop-config", "decode")) {
            InviteTest.assertLoopOutcomeOf(c) { LoopConfigMessage.decode(c.bytes("payload")) }
        }
    }

    @Test
    fun mergeMatchesSwiftForEveryPair() {
        val cases = Fixtures.cases("loop-config", "merge")
        assertEquals(25, cases.size)
        for (c in cases) {
            val a = LoopFixtures.config(c.obj("a"))
            val b = LoopFixtures.config(c.obj("b"))
            val expected = LoopFixtures.config(c.obj("expect").obj("merged"))
            assertEquals(c.id, expected, LoopConfig.merge(a, b))
            assertEquals(c.id, expected, LoopConfig.merge(b, a))
            assertEquals(c.id, c.obj("expect").bool("aSupersedesB"), a.supersedes(b))
        }
    }

    @Test
    fun mergeIsAssociativeAndIdempotentOverTheFixtureConfigs() {
        val configs = Fixtures.cases("loop-config", "merge").map { LoopFixtures.config(it.obj("a")) }.distinct()
        for (x in configs) {
            assertEquals(x, LoopConfig.merge(x, x))
            for (y in configs) for (z in configs) {
                assertEquals(LoopConfig.merge(LoopConfig.merge(x, y), z), LoopConfig.merge(x, LoopConfig.merge(y, z)))
            }
        }
    }

    @Test
    fun applyingMatchesSwift() {
        for (c in Fixtures.cases("loop-config", "applying")) {
            val current = LoopFixtures.config(c.obj("current"))
            val incoming = LoopFixtures.config(c.obj("incoming"))
            val sender = NodeId(c.u64("sentBy"))
            if (c.has("error")) {
                val expected = if (c.str("error") == "editorMismatch") LoopConfigRejection.EDITOR_MISMATCH else LoopConfigRejection.VERSION_JUMP
                assertEquals(c.id, expected, rejection { current.applying(incoming, sender) })
            } else {
                val result = c.obj("expect")
                val expected = if (result.isNull("result")) null else LoopFixtures.config(result.obj("result"))
                assertEquals(c.id, expected, current.applying(incoming, sender))
            }
        }
    }

    // Ported from PresetConfigTests.swift (LoopConfigMessageTests)

    @Test
    fun isTypeSixAndReliable() {
        assertEquals(MessageType.LOOP_CONFIG.raw, LoopConfigMessage.RAW_TYPE)
        assertEquals(1000u, MAX_VERSION_JUMP)
    }

    @Test
    fun payloadIsTheInviteMinusLoopIdAndKey() {
        val invite = LoopInvite.encode(LoopFixtures.loop)
        assertArrayEquals(invite.copyOfRange(1 + 16 + 32, invite.size), LoopConfigMessage.payload(LoopFixtures.config()))
    }

    @Test
    fun rejectsEveryTruncationAndTrailingBytes() {
        val payload = LoopConfigMessage.payload(LoopFixtures.config())
        for (length in 0 until payload.size) {
            val e = assertThrows(LoopDecodeException::class.java) { LoopConfigMessage.decode(payload.copyOf(length)) }
            assertEquals(LoopDecodeError.Truncated, e.error)
        }
        val e = assertThrows(LoopDecodeException::class.java) { LoopConfigMessage.decode(payload + byteArrayOf(0)) }
        assertEquals(LoopDecodeError.TrailingBytes, e.error)
    }

    @Test
    fun concurrentEditsConvergeInAnyArrivalOrder() {
        val base = LoopFixtures.config(version = 4u, editor = NodeId(1u))
        val edits = listOf(
            base.edited(NodeId(10u), name = "ALPHA"),
            base.edited(NodeId(30u), template = LoopTemplate.TREK),
            base.edited(NodeId(20u), name = "GAMMA", template = LoopTemplate.HOME),
            base,
        )
        for (order in permutations(edits)) {
            assertEquals(edits[1], order.fold(base) { acc, c -> LoopConfig.merge(acc, c) })
        }
    }

    @Test
    fun receiversApplyOnlyNewerConfigs() {
        val current = LoopFixtures.config(name = "OLD", version = 4u, editor = NodeId(5u))
        val newer = LoopFixtures.config(name = "NEW", version = 5u, editor = NodeId(1u))
        assertEquals(newer, current.applying(newer, newer.editor))
        assertNull(current.applying(current, current.editor))
        assertEquals(LoopConfigRejection.EDITOR_MISMATCH, rejection { current.applying(current, NodeId(7u)) })
    }

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) listOf(items) else items.indices.flatMap { i ->
            permutations(items.filterIndexed { j, _ -> j != i }).map { listOf(items[i]) + it }
        }
}
