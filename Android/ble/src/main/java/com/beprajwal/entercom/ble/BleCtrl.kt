package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.ByteReader
import com.beprajwal.entercom.core.ByteWriter
import com.beprajwal.entercom.core.LoopTags
import com.beprajwal.entercom.core.NodeId

/**
 * The CTRL characteristic's value (M3 spec §3): `nodeId(8) · loopTag(4)`,
 * big-endian, read from the peripheral and written by the central. An
 * untagged radio (no loop) uses M2's bare 8-byte node ID. Swift `BLECtrl`.
 */
object BleCtrl {
    data class Ctrl(val node: NodeId, val tag: UInt?)

    fun encode(node: NodeId, tag: UInt?): ByteArray {
        val w = ByteWriter()
        w.u64(node.raw)
        if (tag != null) w.bytes(LoopTags.bytes(tag))
        return w.toByteArray()
    }

    /** Null unless 8 (untagged) or 12 (tagged) bytes. */
    fun decode(data: ByteArray?): Ctrl? {
        if (data == null || (data.size != 8 && data.size != 12)) return null
        val r = ByteReader(data)
        val node = NodeId(r.u64() ?: return null)
        return Ctrl(node, if (data.size == 12) r.u32() else null)
    }
}
