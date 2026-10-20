package com.beprajwal.entercom.ble

import com.beprajwal.entercom.ble.BleLinkRules.CtrlReadDecision
import com.beprajwal.entercom.ble.BleLinkRules.CtrlWriteDecision
import com.beprajwal.entercom.core.LoopTags
import com.beprajwal.entercom.core.NodeId
import org.junit.Assert.assertEquals
import org.junit.Test

/** The accept / refuse decisions `BleTransport` makes at the CTRL handshake (Swift `BLELinkPolicyTests`, 8). */
class BleLinkPolicyTest {
    private val us = NodeId(50u)
    private val ours = LoopTags { listOf(0xAAAA0001u, 0xAAAA0000u, 0xAAAA0002u) }
    private val theirs = 0xBBBB0001u

    private fun ctrl(node: ULong, tag: UInt?) = BleCtrl.encode(NodeId(node), tag)

    private fun write(value: ByteArray?, tags: LoopTags? = ours, verified: (NodeId) -> Boolean = { false }) =
        BleLinkRules.onCtrlWrite(value, us, tags, verifiedLink = verified)

    private fun read(value: ByteArray?, lonely: Boolean, verified: (NodeId) -> Boolean = { false }) =
        BleLinkRules.onCtrlRead(value, us, ours, lonely = lonely, verifiedLink = verified)

    // Peripheral side: a central writes its CTRL

    @Test
    fun aLowerIdCentralOfOurLoopIsAccepted() {
        assertEquals(CtrlWriteDecision.Accept(NodeId(10u)), write(ctrl(10u, 0xAAAA0001u)))
        // Yesterday's tag still counts (skew around midnight).
        assertEquals(CtrlWriteDecision.Accept(NodeId(10u)), write(ctrl(10u, 0xAAAA0000u)))
    }

    @Test
    fun anotherLoopsCentralIsRefusedAsForeign() {
        assertEquals(CtrlWriteDecision.ForeignLoop, write(ctrl(10u, theirs)))
        // Untagged while we have a loop, and tagged while we have none.
        assertEquals(CtrlWriteDecision.ForeignLoop, write(ctrl(10u, null)))
        assertEquals(CtrlWriteDecision.ForeignLoop, write(ctrl(10u, 1u), tags = null))
    }

    @Test
    fun aHigherIdFallbackIsRefusedOnlyWhenWeHoldAVerifiedLinkToIt() {
        val higher = ctrl(70u, 0xAAAA0001u)
        assertEquals(CtrlWriteDecision.Accept(NodeId(70u)), write(higher))
        assertEquals(CtrlWriteDecision.Duplicate, write(higher) { it == NodeId(70u) })
        // A lower-ID central is the normal case: accepted even then (the
        // transport keeps one link per node afterwards).
        assertEquals(CtrlWriteDecision.Accept(NodeId(10u)), write(ctrl(10u, 0xAAAA0001u)) { true })
    }

    @Test
    fun junkIsMalformed() {
        for (value in listOf(null, ByteArray(0), ByteArray(7), ByteArray(13))) {
            assertEquals(CtrlWriteDecision.Malformed, write(value))
        }
    }

    // Central side: we read a peripheral's CTRL

    @Test
    fun aHigherIdPeripheralOfOurLoopIsLinked() {
        assertEquals(CtrlReadDecision.Proceed(NodeId(70u)), read(ctrl(70u, 0xAAAA0001u), lonely = false))
    }

    @Test
    fun anotherLoopsPeripheralIsForeign() {
        assertEquals(CtrlReadDecision.ForeignLoop, read(ctrl(70u, theirs), lonely = true))
    }

    @Test
    fun aLowerIdPeripheralIsLeftToConnectToUsUnlessLonely() {
        val lower = ctrl(10u, 0xAAAA0001u)
        assertEquals(CtrlReadDecision.BackOff(NodeId(10u)), read(lower, lonely = false))
        assertEquals(CtrlReadDecision.Proceed(NodeId(10u)), read(lower, lonely = true))
        // Lonely, but a verified link to that node already exists.
        assertEquals(CtrlReadDecision.BackOff(NodeId(10u)), read(lower, lonely = true) { it == NodeId(10u) })
    }

    @Test
    fun junkReadIsMalformed() {
        assertEquals(CtrlReadDecision.Malformed, read(ByteArray(5), lonely = true))
    }

    @Test
    fun decisionsLogAsTheirNames() {
        assertEquals("Accept(000000000000000a)", CtrlWriteDecision.Accept(NodeId(10u)).toString())
        assertEquals("Duplicate", CtrlWriteDecision.Duplicate.toString())
        assertEquals("BackOff(000000000000000a)", CtrlReadDecision.BackOff(NodeId(10u)).toString())
        assertEquals("ForeignLoop", CtrlReadDecision.ForeignLoop.toString())
    }
}
