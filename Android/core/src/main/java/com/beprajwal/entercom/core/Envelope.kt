package com.beprajwal.entercom.core

enum class MessageType(val raw: UByte) {
    VOICE_CLIP(1u),
    PRESET(2u),
    HELLO(3u),

    /** Periodic "I'm here", flooded mesh-wide so every node can build a roster. */
    PRESENCE(4u),

    /** "I delivered your message": payload is the acknowledged msgIds (see [Ack]). */
    ACK(5u),

    /** The loop's whole config, flooded when a member edits it. Opaque to core. */
    LOOP_CONFIG(6u),

    /** The loop's starter ended it for everyone. Opaque to core. */
    LOOP_END(7u),
    ;

    /**
     * Reliable types are acknowledged by every recipient and kept for
     * store-and-forward replay: presets, loop configs and loop ends.
     */
    val isReliable: Boolean get() = this in allReliable

    companion object {
        val allReliable: List<MessageType> = listOf(PRESET, LOOP_CONFIG, LOOP_END)

        fun fromRaw(raw: UByte): MessageType? = entries.firstOrNull { it.raw == raw }
    }
}

/** Thrown by [Envelope.decode] and [Envelope.decodeHeader]. */
class EnvelopeDecodeException(val error: Envelope.DecodeError) : Exception(error.toString())

/** Thrown by [RawEnvelope.encoded] and [RawEnvelope.header]. */
class EnvelopeEncodeException(val error: Envelope.EncodeError) : Exception(error.toString())

/**
 * Wire envelope: fixed 32-byte big-endian header + opaque payload.
 *
 * | off | size | field       |
 * |-----|------|-------------|
 * | 0   | 1    | version (1) |
 * | 1   | 1    | type        |
 * | 2   | 1    | ttl         |
 * | 3   | 1    | flags       |
 * | 4   | 8    | msgId       |
 * | 12  | 8    | senderId    |
 * | 20  | 8    | timestamp, ms since Unix epoch |
 * | 28  | 2    | payloadLen  |
 * | 30  | 2    | CRC-16/CCITT-FALSE over bytes 0–29 |
 *
 * Flags bit 0 ([REPLAYED_FLAG]): a store-and-forward replay. Bits 1–7 are
 * reserved and carried as-is.
 */
class Envelope(
    val type: MessageType,
    val ttl: UByte = 1u,
    val flags: UByte = 0u,
    val msgId: ULong,
    val senderId: NodeId,
    val timestampMillis: ULong,
    val payload: ByteArray,
) {
    sealed class DecodeError {
        data object TooShort : DecodeError()
        data object BadCrc : DecodeError()
        data class UnsupportedVersion(val version: UByte) : DecodeError()
        data class UnknownType(val type: UByte) : DecodeError()
        data object LengthMismatch : DecodeError()
    }

    sealed class EncodeError {
        data class PayloadTooLarge(val length: Int) : EncodeError()
    }

    val isReplayed: Boolean get() = flags and REPLAYED_FLAG != 0.toUByte()

    fun copy(
        type: MessageType = this.type, ttl: UByte = this.ttl, flags: UByte = this.flags, msgId: ULong = this.msgId,
        senderId: NodeId = this.senderId, timestampMillis: ULong = this.timestampMillis, payload: ByteArray = this.payload,
    ) = Envelope(type, ttl, flags, msgId, senderId, timestampMillis, payload)

    fun encoded(): ByteArray = RawEnvelope(this).encoded()

    override fun equals(other: Any?): Boolean = other is Envelope && RawEnvelope(this) == RawEnvelope(other)

    override fun hashCode(): Int = RawEnvelope(this).hashCode()

    override fun toString(): String = "Envelope(${RawEnvelope(this)})"

    companion object {
        const val VERSION: UByte = 1u
        const val REPLAYED_FLAG: UByte = 1u
        const val HEADER_SIZE = 32
        const val MAX_PAYLOAD = 65_535

        /** The typed envelope for a decoded header of a known type, else null. */
        fun from(raw: RawEnvelope): Envelope? {
            val type = MessageType.fromRaw(raw.rawType) ?: return null
            return Envelope(type, raw.ttl, raw.flags, raw.msgId, raw.senderId, raw.timestampMillis, raw.payload)
        }

        /** Full decode: header checks plus a known [MessageType]. */
        fun decode(data: ByteArray): Envelope {
            val raw = decodeHeader(data)
            return from(raw) ?: throw EnvelopeDecodeException(DecodeError.UnknownType(raw.rawType))
        }

        /**
         * Permissive decode: checks length, CRC and version but accepts any
         * type byte, so a node can dedup and relay types added by newer builds.
         */
        fun decodeHeader(data: ByteArray): RawEnvelope {
            if (data.size < HEADER_SIZE) throw EnvelopeDecodeException(DecodeError.TooShort)
            val storedCrc = ((data[30].toInt() and 0xFF) shl 8) or (data[31].toInt() and 0xFF)
            if (Crc16.ccittFalse(data, 0, 30).toInt() != storedCrc) throw EnvelopeDecodeException(DecodeError.BadCrc)
            val r = ByteReader(data)
            val version = r.u8()!!
            if (version != VERSION) throw EnvelopeDecodeException(DecodeError.UnsupportedVersion(version))
            val rawType = r.u8()!!
            val ttl = r.u8()!!
            val flags = r.u8()!!
            val msgId = r.u64()!!
            val sender = r.u64()!!
            val timestamp = r.u64()!!
            val length = r.u16()!!.toInt()
            r.u16() // CRC, already checked
            if (r.remaining != length) throw EnvelopeDecodeException(DecodeError.LengthMismatch)
            return RawEnvelope(rawType, ttl, flags, msgId, NodeId(sender), timestamp, r.bytes(length)!!)
        }
    }
}

/**
 * An envelope whose type byte may be one this build doesn't know: the result
 * of [Envelope.decodeHeader]. Same wire format as [Envelope].
 */
class RawEnvelope(
    val rawType: UByte,
    val ttl: UByte,
    val flags: UByte,
    val msgId: ULong,
    val senderId: NodeId,
    val timestampMillis: ULong,
    val payload: ByteArray,
) {
    constructor(envelope: Envelope) : this(
        envelope.type.raw, envelope.ttl, envelope.flags, envelope.msgId, envelope.senderId, envelope.timestampMillis,
        envelope.payload,
    )

    val isReplayed: Boolean get() = flags and Envelope.REPLAYED_FLAG != 0.toUByte()

    fun copy(
        rawType: UByte = this.rawType, ttl: UByte = this.ttl, flags: UByte = this.flags, msgId: ULong = this.msgId,
        senderId: NodeId = this.senderId, timestampMillis: ULong = this.timestampMillis, payload: ByteArray = this.payload,
    ) = RawEnvelope(rawType, ttl, flags, msgId, senderId, timestampMillis, payload)

    fun encoded(): ByteArray = header(payload.size) + payload

    /**
     * The 32-byte header this envelope would have with a payload of
     * [payloadLength] bytes (CRC included): what a [PayloadSealer] binds the
     * sealed payload to before the payload exists.
     */
    fun header(payloadLength: Int): ByteArray {
        require(payloadLength >= 0) { "negative payload length" }
        if (payloadLength > Envelope.MAX_PAYLOAD) {
            throw EnvelopeEncodeException(Envelope.EncodeError.PayloadTooLarge(payloadLength))
        }
        val w = ByteWriter()
        w.u8(Envelope.VERSION)
        w.u8(rawType)
        w.u8(ttl)
        w.u8(flags)
        w.u64(msgId)
        w.u64(senderId.raw)
        w.u64(timestampMillis)
        w.u16(payloadLength.toUShort())
        w.u16(Crc16.ccittFalse(w.toByteArray()))
        return w.toByteArray()
    }

    override fun equals(other: Any?): Boolean =
        other is RawEnvelope && rawType == other.rawType && ttl == other.ttl && flags == other.flags &&
            msgId == other.msgId && senderId == other.senderId && timestampMillis == other.timestampMillis &&
            payload.contentEquals(other.payload)

    override fun hashCode(): Int =
        listOf(rawType, ttl, flags, msgId, senderId, timestampMillis).hashCode() * 31 + payload.contentHashCode()

    override fun toString(): String =
        "RawEnvelope(type=$rawType, ttl=$ttl, flags=$flags, msgId=${msgId.toString(16)}, sender=$senderId, " +
            "timestamp=$timestampMillis, payload=${payload.size} B)"
}
