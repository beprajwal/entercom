package com.beprajwal.entercom.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BytesTest {
    @Test
    fun crc16MatchesEveryFixture() {
        val cases = Fixtures.cases("crc16")
        assertEquals(33, cases.size)
        for (c in cases) {
            val crc = Crc16.ccittFalse(c.bytes("input"))
            assertEquals(c.id, c.obj("expect").str("crc"), "%04x".format(crc.toInt()))
        }
    }

    @Test
    fun crc16CheckValue() {
        assertEquals(0x29B1.toUShort(), Crc16.ccittFalse("123456789".encodeToByteArray()))
        assertEquals(0xFFFF.toUShort(), Crc16.ccittFalse(ByteArray(0)))
        // A range of a larger buffer.
        val padded = byteArrayOf(9) + "123456789".encodeToByteArray() + byteArrayOf(9)
        assertEquals(0x29B1.toUShort(), Crc16.ccittFalse(padded, 1, 10))
    }

    @Test
    fun writerIsBigEndian() {
        val w = ByteWriter()
        w.u8(0xABu)
        w.u16(0x0102u)
        w.u32(0x03040506u)
        w.u64(0x0708090A0B0C0D0EuL)
        w.bytes(byteArrayOf(0x0F))
        assertArrayEquals(Hex.decode("ab0102030405060708090a0b0c0d0e0f"), w.toByteArray())
        assertEquals(16, w.size)
    }

    @Test
    fun readerReadsBigEndianAndCountsRemaining() {
        val r = ByteReader(Hex.decode("ab0102030405060708090a0b0c0d0e0f")!!)
        assertEquals(16, r.remaining)
        assertEquals(0xABu.toUByte(), r.u8())
        assertEquals(0x0102u.toUShort(), r.u16())
        assertEquals(0x03040506u, r.u32())
        assertEquals(0x0708090A0B0C0D0EuL, r.u64())
        assertEquals(1, r.remaining)
        assertArrayEquals(byteArrayOf(0x0F), r.bytes(1))
        assertEquals(0, r.remaining)
        assertEquals(16, r.offset)
    }

    @Test
    fun readerReturnsNullOnUnderrunAndNeverThrows() {
        assertNull(ByteReader(ByteArray(0)).u8())
        assertNull(ByteReader(ByteArray(1)).u16())
        assertNull(ByteReader(ByteArray(3)).u32())
        assertNull(ByteReader(ByteArray(7)).u64())
        assertNull(ByteReader(ByteArray(2)).bytes(3))
        assertNull(ByteReader(ByteArray(2)).bytes(-1))
        // A failed read consumes nothing.
        val r = ByteReader(ByteArray(7) { it.toByte() })
        assertNull(r.u64())
        assertEquals(7, r.remaining)
        assertArrayEquals(ByteArray(0), r.bytes(0))
        assertEquals(0x00010203u, r.u32())
    }

    @Test
    fun readerCopiesItsInput() {
        val data = byteArrayOf(1, 2)
        val r = ByteReader(data)
        data[0] = 9
        assertEquals(1.toUByte(), r.u8())
    }

    @Test
    fun hexIsLowerCaseAndStrict() {
        assertEquals("00abff", Hex.encode(byteArrayOf(0, 0xAB.toByte(), 0xFF.toByte())))
        assertArrayEquals(byteArrayOf(0, 0xAB.toByte(), 0xFF.toByte()), Hex.decode("00ABff"))
        assertArrayEquals(ByteArray(0), Hex.decode(""))
        assertNull(Hex.decode("abc"))
        assertNull(Hex.decode("zz"))
        assertNull(Hex.decode("+1"))
    }
}
