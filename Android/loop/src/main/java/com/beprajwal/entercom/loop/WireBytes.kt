package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.ByteReader
import com.beprajwal.entercom.core.ByteWriter
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.Text

/**
 * Why bytes from a QR, a pasted code or the radio didn't decode into a loop or
 * a config. Untrusted input always fails with one of these, never a crash.
 */
sealed class LoopDecodeError {
    data class UnsupportedVersion(val version: UByte) : LoopDecodeError()

    /** The input ended mid-field. */
    data object Truncated : LoopDecodeError()

    /** Bytes left over after the last field. */
    data object TrailingBytes : LoopDecodeError()
    data object InvalidUtf8 : LoopDecodeError()
    data class UnknownTemplate(val template: UByte) : LoopDecodeError()

    /** Well-formed bytes describing an invalid loop (e.g. two urgent keys). */
    data class InvalidConfig(val error: LoopModelError) : LoopDecodeError()

    /** The text or URL isn't an `entercom://join/` invite. */
    data object NotAnInvite : LoopDecodeError()
}

class LoopDecodeException(val error: LoopDecodeError) : Exception(error.toString())

internal fun decodeFail(error: LoopDecodeError): Nothing = throw LoopDecodeException(error)

/** Big-endian writer for the loop formats, with `len(1) · UTF-8` strings. */
internal class WireWriter {
    private val w = ByteWriter()

    fun u8(v: UByte) = w.u8(v)
    fun u32(v: UInt) = w.u32(v)
    fun u64(v: ULong) = w.u64(v)
    fun bytes(d: ByteArray) = w.bytes(d)

    /** `len(1) · UTF-8 bytes`. Callers have already bounded the length. */
    fun shortString(s: String) {
        val utf8 = s.encodeToByteArray()
        u8(utf8.size.toUByte())
        bytes(utf8)
    }

    fun toByteArray() = w.toByteArray()
}

/** Big-endian reader that throws [LoopDecodeError.Truncated] on underrun. */
internal class WireReader(data: ByteArray) {
    private val r = ByteReader(data)

    val remaining: Int get() = r.remaining

    fun u8(): UByte = r.u8() ?: decodeFail(LoopDecodeError.Truncated)
    fun u32(): UInt = r.u32() ?: decodeFail(LoopDecodeError.Truncated)
    fun u64(): ULong = r.u64() ?: decodeFail(LoopDecodeError.Truncated)
    fun bytes(count: Int): ByteArray = r.bytes(count) ?: decodeFail(LoopDecodeError.Truncated)

    /** `len(1) · UTF-8 bytes`; the length is checked by the model so the error names the rule. */
    fun shortString(): String = Text.decodeUtf8(bytes(u8().toInt())) ?: decodeFail(LoopDecodeError.InvalidUtf8)

    fun finish() {
        if (remaining != 0) decodeFail(LoopDecodeError.TrailingBytes)
    }
}

/**
 * The config fields shared by invites and loop config messages:
 * `configVersion(4) · editor(8) · nameLen(1) · name · template(1) ·
 * 6 × (flags(1: bit0 urgent) · len(1) · label)`.
 */
internal object ConfigWire {
    private const val URGENT_FLAG = 1

    fun write(config: LoopConfig, w: WireWriter) {
        w.u32(config.version)
        w.u64(config.editor.raw)
        w.shortString(config.name)
        w.u8(config.template.id.raw)
        for (key in config.template.keys) {
            w.u8(if (key.urgent) URGENT_FLAG.toUByte() else 0u)
            w.shortString(key.label)
        }
    }

    /** Reserved key flag bits (1–7) are ignored, so a later build can add key attributes. */
    fun read(r: WireReader): LoopConfig {
        val version = r.u32()
        val editor = NodeId(r.u64())
        val name = r.shortString()
        val rawTemplate = r.u8()
        val keys = List(LoopTemplate.KEY_COUNT) {
            val flags = r.u8().toInt()
            PresetKey(r.shortString(), flags and URGENT_FLAG != 0)
        }
        val id = TemplateId.fromRaw(rawTemplate) ?: decodeFail(LoopDecodeError.UnknownTemplate(rawTemplate))
        try {
            return LoopConfig(name, LoopTemplate.decoding(id, keys), version, editor)
        } catch (e: LoopModelException) {
            decodeFail(LoopDecodeError.InvalidConfig(e.error))
        }
    }
}
