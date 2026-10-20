package com.beprajwal.entercom.core

import java.io.ByteArrayOutputStream

/** Big-endian append helpers for building wire formats. */
class ByteWriter {
    private val out = ByteArrayOutputStream()

    val size: Int get() = out.size()

    fun u8(v: UByte) = out.write(v.toInt())

    fun u16(v: UShort) {
        val x = v.toInt()
        out.write(x ushr 8)
        out.write(x)
    }

    fun u32(v: UInt) {
        for (shift in 24 downTo 0 step 8) out.write((v shr shift).toInt())
    }

    fun u64(v: ULong) {
        for (shift in 56 downTo 0 step 8) out.write((v shr shift).toInt())
    }

    fun bytes(d: ByteArray) = out.write(d, 0, d.size)

    fun toByteArray(): ByteArray = out.toByteArray()
}

/**
 * Big-endian cursor over a byte buffer. Every read returns null on underrun
 * instead of throwing, so malformed frames from the radio are rejected, never
 * crash the app. A failed read consumes nothing.
 */
class ByteReader(data: ByteArray) {
    private val bytes = data.copyOf()

    var offset = 0
        private set

    val remaining: Int get() = bytes.size - offset

    fun u8(): UByte? {
        if (remaining < 1) return null
        return bytes[offset++].toUByte()
    }

    fun u16(): UShort? {
        if (remaining < 2) return null
        return (read(2)).toUShort()
    }

    fun u32(): UInt? {
        if (remaining < 4) return null
        return read(4).toUInt()
    }

    fun u64(): ULong? {
        if (remaining < 8) return null
        return read(8)
    }

    fun bytes(count: Int): ByteArray? {
        if (count < 0 || remaining < count) return null
        return bytes.copyOfRange(offset, offset + count).also { offset += count }
    }

    private fun read(count: Int): ULong {
        var v = 0uL
        repeat(count) { v = (v shl 8) or bytes[offset++].toUByte().toULong() }
        return v
    }
}

/**
 * CRC-16/CCITT-FALSE: poly 0x1021, init 0xFFFF, no reflection, no final XOR.
 * Check value for ASCII "123456789" is 0x29B1.
 */
object Crc16 {
    fun ccittFalse(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): UShort {
        var crc = 0xFFFF
        for (i in from until to) {
            crc = crc xor ((bytes[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
            crc = crc and 0xFFFF
        }
        return crc.toUShort()
    }
}

/** Lower-case hex, as the golden vectors and logs use it. */
object Hex {
    private const val DIGITS = "0123456789abcdef"

    fun encode(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            append(DIGITS[(b.toInt() shr 4) and 0xF])
            append(DIGITS[b.toInt() and 0xF])
        }
    }

    /** Null unless `text` is an even number of hex digits (either case). */
    fun decode(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(text[2 * i], 16)
            val lo = Character.digit(text[2 * i + 1], 16)
            if (hi < 0 || lo < 0 || !text[2 * i].isAsciiHex() || !text[2 * i + 1].isAsciiHex()) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun Char.isAsciiHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
