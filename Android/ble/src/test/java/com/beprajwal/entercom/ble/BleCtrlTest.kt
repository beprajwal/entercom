package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.NodeId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** M3 spec §3: the CTRL handshake value is `nodeId(8) · loopTag(4)` (Swift `CtrlValueTests` + `ble.json`). */
class BleCtrlTest {
    @Test
    fun encodeVectors() {
        for (c in Fixtures.cases("ble", "ctrl.encode")) {
            val tag = if (c.isNull("tag")) null else c.get("tag").asLong.toUInt()
            val value = BleCtrl.encode(NodeId(c.u64("node")), tag)
            assertEquals(c.id, c.obj("expect").str("value"), Fixtures.hex(value))
        }
    }

    @Test
    fun decodeVectors() {
        for (c in Fixtures.cases("ble", "ctrl.decode")) {
            val expect = c.obj("expect")
            val decoded = BleCtrl.decode(c.bytes("value"))
            if (expect.has("error")) {
                assertNull(c.id, decoded)
            } else {
                val tag = if (expect.isNull("tag")) null else expect.get("tag").asLong.toUInt()
                assertEquals(c.id, BleCtrl.Ctrl(NodeId(expect.u64("node")), tag), decoded)
            }
        }
    }

    @Test
    fun layoutIsNodeThenTagBigEndian() {
        val value = BleCtrl.encode(NodeId(0x0102030405060708uL), 0xA1B2C3D4u)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte()), value)
        assertEquals(BleCtrl.Ctrl(NodeId(0x0102030405060708uL), 0xA1B2C3D4u), BleCtrl.decode(value))
    }

    @Test
    fun untaggedIsTheM2EightByteForm() {
        val value = BleCtrl.encode(NodeId(5uL), null)
        assertEquals(8, value.size)
        assertEquals(BleCtrl.Ctrl(NodeId(5uL), null), BleCtrl.decode(value))
    }

    @Test
    fun otherLengthsAreRejected() {
        for (count in listOf(0, 7, 9, 11, 13)) assertNull(BleCtrl.decode(ByteArray(count)))
        assertNull(BleCtrl.decode(null))
    }
}
