package com.beprajwal.entercom.core

enum class PayloadError { MALFORMED, TOO_LONG }

class PayloadException(val error: PayloadError) : Exception(error.name)

/**
 * Preset payload: `flags(1: bit0 urgent) · label(UTF-8, 1…16 B)`. The label
 * itself travels, so the receiver speaks whatever text it gets.
 *
 * The constructor trims [label] on a character boundary to [MAX_LABEL_BYTES],
 * so the payload is always valid UTF-8.
 */
class TextPreset(label: String, val urgent: Boolean) {
    val label: String = Text.trimmed(label, MAX_LABEL_BYTES)

    val payload: ByteArray get() = byteArrayOf(if (urgent) URGENT_FLAG.toByte() else 0) + label.encodeToByteArray()

    /**
     * What the receiver's TTS says: sentence case, since many voices spell
     * all-caps words letter by letter ("WHICH WAY?" → "Which way?").
     */
    val spokenText: String
        get() {
            val lower = Text.lowercased(label)
            val first = Text.characters(lower).firstOrNull() ?: return lower
            return Text.uppercased(first) + lower.substring(first.length)
        }

    override fun equals(other: Any?) = other is TextPreset && label == other.label && urgent == other.urgent
    override fun hashCode() = label.hashCode() * 31 + urgent.hashCode()
    override fun toString() = "TextPreset($label, urgent=$urgent)"

    companion object {
        const val MAX_LABEL_BYTES = 16
        const val URGENT_FLAG: UByte = 1u

        /** Reserved flag bits are ignored for forward compatibility. */
        fun decode(payload: ByteArray): TextPreset {
            if (payload.size <= 1) throw PayloadException(PayloadError.MALFORMED)
            val labelBytes = payload.copyOfRange(1, payload.size)
            if (labelBytes.size > MAX_LABEL_BYTES) throw PayloadException(PayloadError.TOO_LONG)
            val label = Text.decodeUtf8(labelBytes) ?: throw PayloadException(PayloadError.MALFORMED)
            return TextPreset(label, payload[0].toInt() and URGENT_FLAG.toInt() != 0)
        }
    }
}

/** Hello payload: the sender's display name, UTF-8, at most 32 bytes. */
object Hello {
    const val MAX_NAME_BYTES = 32

    /** Truncates on a character boundary so the result stays valid UTF-8. */
    fun payload(displayName: String): ByteArray = Text.trimmed(displayName, MAX_NAME_BYTES).encodeToByteArray()

    fun decode(payload: ByteArray): String {
        if (payload.size > MAX_NAME_BYTES) throw PayloadException(PayloadError.TOO_LONG)
        return Text.decodeUtf8(payload) ?: throw PayloadException(PayloadError.MALFORMED)
    }

    /** Sealed loops: `recipient(8, big-endian) · name`, addressed to the node at the other end of the link. */
    fun payload(displayName: String, recipient: NodeId): ByteArray {
        val w = ByteWriter()
        w.u64(recipient.raw)
        w.bytes(payload(displayName))
        return w.toByteArray()
    }

    data class Bound(val recipient: NodeId, val name: String)

    fun decodeBound(payload: ByteArray): Bound {
        val r = ByteReader(payload)
        val recipient = r.u64() ?: throw PayloadException(PayloadError.MALFORMED)
        return Bound(NodeId(recipient), decode(r.bytes(r.remaining)!!))
    }
}

/**
 * Presence payload: `nameLen(1) · name (UTF-8, ≤ 32 B) · count(1) ·
 * nodeId(8, big-endian) × count`. We send at most [MAX_NEIGHBOURS]; a longer
 * list is accepted and read up to [MAX_NEIGHBOURS]. [decode] also accepts the
 * bare-name form older builds send (neighbours unknown).
 */
object Presence {
    const val MAX_NEIGHBOURS = 16

    /** [neighbours] is null for the old name-only form: unknown, not none. */
    data class Content(val name: String, val neighbours: List<NodeId>?)

    fun payload(displayName: String, neighbours: List<NodeId>): ByteArray {
        val name = Hello.payload(displayName)
        val ids = neighbours.take(MAX_NEIGHBOURS)
        val w = ByteWriter()
        w.u8(name.size.toUByte())
        w.bytes(name)
        w.u8(ids.size.toUByte())
        for (id in ids) w.u64(id.raw)
        return w.toByteArray()
    }

    fun decode(payload: ByteArray): Content =
        decodeWithNeighbours(payload) ?: Content(Hello.decode(payload), null)

    private fun decodeWithNeighbours(payload: ByteArray): Content? {
        val r = ByteReader(payload)
        val nameLen = r.u8()?.toInt() ?: return null
        if (nameLen > Hello.MAX_NAME_BYTES) return null
        val nameBytes = r.bytes(nameLen) ?: return null
        val count = r.u8()?.toInt() ?: return null
        if (r.remaining != count * 8) return null
        val name = Text.decodeUtf8(nameBytes) ?: return null
        return Content(name, List(minOf(count, MAX_NEIGHBOURS)) { NodeId(r.u64()!!) })
    }
}

/**
 * Ack payload: `count(1) · msgId(8, big-endian) × count`, count 1…[MAX_IDS].
 * The acker is the ACK envelope's own senderId.
 */
object Ack {
    const val MAX_IDS = 32

    fun payload(msgIds: List<ULong>): ByteArray {
        require(msgIds.size in 1..MAX_IDS) { "an ACK carries 1…$MAX_IDS msgIds" }
        val w = ByteWriter()
        w.u8(msgIds.size.toUByte())
        for (id in msgIds) w.u64(id)
        return w.toByteArray()
    }

    fun payload(msgId: ULong): ByteArray = payload(listOf(msgId))

    fun decode(payload: ByteArray): List<ULong> {
        val r = ByteReader(payload)
        val count = r.u8()?.toInt() ?: throw PayloadException(PayloadError.MALFORMED)
        if (count !in 1..MAX_IDS || r.remaining != count * 8) throw PayloadException(PayloadError.MALFORMED)
        return List(count) { r.u64()!! }
    }
}

/** Voice clip payload: `codec(1) · frameMs(1) · packetCount(2) · (len(2) · bytes) × count`. */
class VoiceClip(
    val codec: UByte = CODEC_OPUS_16K_MONO,
    val frameMs: UByte = 20u,
    val packets: List<ByteArray>,
) {
    /** Clip duration implied by packet count × packet length. */
    val durationSeconds: Double get() = packets.size.toDouble() * frameMs.toDouble() / 1000

    fun encoded(): ByteArray {
        if (packets.size > 0xFFFF || packets.any { it.size > 0xFFFF }) throw PayloadException(PayloadError.TOO_LONG)
        val w = ByteWriter()
        w.u8(codec)
        w.u8(frameMs)
        w.u16(packets.size.toUShort())
        for (p in packets) {
            w.u16(p.size.toUShort())
            w.bytes(p)
        }
        return w.toByteArray()
    }

    override fun equals(other: Any?) =
        other is VoiceClip && codec == other.codec && frameMs == other.frameMs && packets.size == other.packets.size &&
            packets.indices.all { packets[it].contentEquals(other.packets[it]) }

    override fun hashCode() = packets.fold(codec.hashCode() * 31 + frameMs.hashCode()) { h, p -> h * 31 + p.contentHashCode() }

    override fun toString() = "VoiceClip(codec=$codec, frameMs=$frameMs, packets=${packets.size})"

    companion object {
        const val CODEC_OPUS_16K_MONO: UByte = 1u

        fun decode(payload: ByteArray): VoiceClip {
            val r = ByteReader(payload)
            val codec = r.u8() ?: throw PayloadException(PayloadError.MALFORMED)
            val frameMs = r.u8() ?: throw PayloadException(PayloadError.MALFORMED)
            val count = r.u16()?.toInt() ?: throw PayloadException(PayloadError.MALFORMED)
            // `count` is untrusted: each packet needs ≥ 2 bytes, so never reserve more than the input can hold.
            val packets = ArrayList<ByteArray>(minOf(count, r.remaining / 2))
            repeat(count) {
                val len = r.u16()?.toInt() ?: throw PayloadException(PayloadError.MALFORMED)
                packets += r.bytes(len) ?: throw PayloadException(PayloadError.MALFORMED)
            }
            if (r.remaining != 0) throw PayloadException(PayloadError.MALFORMED)
            return VoiceClip(codec, frameMs, packets)
        }
    }
}
