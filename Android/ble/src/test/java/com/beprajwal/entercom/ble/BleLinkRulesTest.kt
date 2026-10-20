package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.NodeId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Swift `BLELinkRulesTests` (3). */
class BleLinkRulesTest {
    @Test
    fun theLowerNodeIsCentral() {
        assertTrue(BleLinkRules.centralIsExpected(NodeId(1u), NodeId(2u)))
        assertFalse(BleLinkRules.centralIsExpected(NodeId(2u), NodeId(1u)))
    }

    /** A higher-ID central is a lonely fallback: taken unless we already hold a link to that node. */
    @Test
    fun aPeripheralTakesAHigherCentralOnlyWithoutAnotherLinkToIt() {
        assertTrue(BleLinkRules.acceptsCentral(NodeId(5u), NodeId(1u), linkedToCentral = true))
        assertTrue(BleLinkRules.acceptsCentral(NodeId(1u), NodeId(5u), linkedToCentral = false))
        assertFalse(BleLinkRules.acceptsCentral(NodeId(1u), NodeId(5u), linkedToCentral = true))
    }

    /** Two links between the same pair (a fallback crossing the normal one): the one with the lower ID as central stays. */
    @Test
    fun ofTwoLinksToOneNodeTheLowerCentralOneStays() {
        assertTrue(BleLinkRules.keepsOurCentralLink(NodeId(1u), NodeId(5u)))
        assertFalse(BleLinkRules.keepsOurCentralLink(NodeId(5u), NodeId(1u)))
    }
}
