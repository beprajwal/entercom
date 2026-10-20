package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.LoopTags
import com.beprajwal.entercom.core.NodeId

/**
 * Who connects to whom over BLE, so that each pair of members ends up with
 * one link. Shared by [BleTransport] and the policy simulation in tests.
 * Swift `BLELinkRules`.
 */
object BleLinkRules {
    /**
     * Normally the lower node ID is central: the higher one backs off when it
     * reads the lower ID at CTRL, and the pair gets exactly one link.
     */
    fun centralIsExpected(us: NodeId, peer: NodeId): Boolean = us < peer

    /**
     * Peripheral side, on a central's CTRL write: a lower-ID central is the
     * normal case. A higher-ID one is a lonely fallback (we never connected
     * to it ourselves, see [LinkSelector.lonelyAfter]): taken unless we
     * already hold a link to that node.
     */
    fun acceptsCentral(us: NodeId, central: NodeId, linkedToCentral: Boolean): Boolean = central < us || !linkedToCentral

    /**
     * When a fallback and a normal link to the same node both come up, the
     * one with the lower node ID as central stays: true when that's the link
     * where we are central. Both ends apply the same rule, so they agree on
     * which goes.
     */
    fun keepsOurCentralLink(us: NodeId, peer: NodeId): Boolean = us < peer

    /** What the peripheral does with a central's CTRL write. `toString` is what the transport logs. */
    sealed interface CtrlWriteDecision {
        /** Take it: the link comes up as [node] once it subscribes. */
        data class Accept(val node: NodeId) : CtrlWriteDecision {
            override fun toString() = "Accept($node)"
        }

        /** Another loop's phone (ATT 0x08, insufficient authorization): it gives up for a while. */
        data object ForeignLoop : CtrlWriteDecision

        /** A higher-ID fallback for a node we already hold a verified link to (ATT 0x0E, unlikely error). */
        data object Duplicate : CtrlWriteDecision

        /** Not a CTRL value. */
        data object Malformed : CtrlWriteDecision
    }

    /** What the central does after reading a peripheral's CTRL. */
    sealed interface CtrlReadDecision {
        /** Write our CTRL and subscribe: the link will be to [node]. */
        data class Proceed(val node: NodeId) : CtrlReadDecision {
            override fun toString() = "Proceed($node)"
        }

        /** Another loop's phone: disconnect and ignore it. */
        data object ForeignLoop : CtrlReadDecision

        /** [node] should be the central: disconnect and wait for it (or for it to turn lonely). */
        data class BackOff(val node: NodeId) : CtrlReadDecision {
            override fun toString() = "BackOff($node)"
        }

        data object Malformed : CtrlReadDecision
    }

    /**
     * The peripheral's rule for a central's CTRL write. [verifiedLink] says
     * whether we hold a link to a node that the message layer has verified
     * (`Messenger.isVerified`): a link a stranger raised by claiming that
     * node ID doesn't count, so it can't lock the real node out.
     */
    fun onCtrlWrite(
        value: ByteArray?,
        us: NodeId,
        tags: LoopTags?,
        nowMillis: Long = System.currentTimeMillis(),
        verifiedLink: (NodeId) -> Boolean,
    ): CtrlWriteDecision {
        val ctrl = BleCtrl.decode(value) ?: return CtrlWriteDecision.Malformed
        if (!LoopTags.accepts(ctrl.tag, tags, nowMillis)) return CtrlWriteDecision.ForeignLoop
        val linked = verifiedLink(ctrl.node)
        return if (acceptsCentral(us, ctrl.node, linked)) CtrlWriteDecision.Accept(ctrl.node) else CtrlWriteDecision.Duplicate
    }

    /**
     * The central's rule after reading CTRL. [lonely]: the selector says this
     * peripheral has left us without a link for [LinkSelector.lonelyAfter].
     * [verifiedLink] as in [onCtrlWrite].
     */
    fun onCtrlRead(
        value: ByteArray?,
        us: NodeId,
        tags: LoopTags?,
        nowMillis: Long = System.currentTimeMillis(),
        lonely: Boolean,
        verifiedLink: (NodeId) -> Boolean,
    ): CtrlReadDecision {
        val ctrl = BleCtrl.decode(value) ?: return CtrlReadDecision.Malformed
        if (!LoopTags.accepts(ctrl.tag, tags, nowMillis)) return CtrlReadDecision.ForeignLoop
        if (centralIsExpected(us, ctrl.node)) return CtrlReadDecision.Proceed(ctrl.node)
        return if (lonely && !verifiedLink(ctrl.node)) CtrlReadDecision.Proceed(ctrl.node) else CtrlReadDecision.BackOff(ctrl.node)
    }
}

/**
 * The one part of Swift's `BLERestoration` Android keeps: a connection stuck
 * mid-GATT gives its slot back. There is no state restoration on Android
 * (spec §2.3), so nothing here is "restored". A plain pending connect stays
 * armed: `connectGatt(autoConnect = false)` gives up on its own (status 133
 * after about 30 s) and `onConnectFailed` frees the slot.
 */
object BleConnectRules {
    const val CONNECT_TIMEOUT = 10.0

    /** One entry of the connection manager's pending connects. [connected]: the radio link is up, the GATT handshake not done. */
    data class PendingConnect(val started: Double, val connected: Boolean)

    /** Entries older than [timeout] at [now] that are stuck mid-GATT, in a stable order. */
    fun <ID : Comparable<ID>> staleConnects(pending: Map<ID, PendingConnect>, now: Double, timeout: Double = CONNECT_TIMEOUT): List<ID> =
        pending.filter { (_, p) -> p.connected && now - p.started > timeout }.keys.sorted()
}
