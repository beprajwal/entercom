package com.beprajwal.entercom.core

import kotlinx.coroutines.channels.ReceiveChannel

/** Opaque per-transport link handle. Unique within one transport instance. */
@JvmInline
value class LinkId(val raw: String) {
    override fun toString(): String = raw
}

/**
 * What a link can carry. Transports chunk internally, so [maxFrameBytes] is
 * the largest whole envelope accepted by [Transport.send], not a radio MTU.
 */
data class LinkCapabilities(val maxFrameBytes: Int, val approxKbps: Int, val reliable: Boolean)

/**
 * A link as it comes up. [peer] is the node at the other end when the
 * transport learns it while raising the link (BLE: the CTRL handshake), so
 * the message layer knows who a link reaches before any hello, and
 * [CompositeTransport] can merge links from several radios into one per
 * node. Null when the transport can't tell.
 */
data class LinkInfo(val id: LinkId, val capabilities: LinkCapabilities, val peer: NodeId? = null)

sealed interface TransportEvent {
    data class LinkUp(val info: LinkInfo) : TransportEvent

    data class LinkDown(val id: LinkId) : TransportEvent

    /** One whole envelope, already reassembled by the transport. Equal by content. */
    class Frame(val link: LinkId, val bytes: ByteArray) : TransportEvent {
        override fun equals(other: Any?): Boolean = other is Frame && link == other.link && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = link.hashCode() * 31 + bytes.contentHashCode()

        override fun toString(): String = "Frame($link, ${bytes.size} B)"
    }
}

enum class TransportError { NO_SUCH_LINK, FRAME_TOO_LARGE, LINK_LOST, STOPPED }

class TransportException(val error: TransportError) : Exception(error.name)

/**
 * The swap boundary between the message layer and a radio.
 *
 * Lifecycle is one-shot: [start] once, [stop] once, then discard and build a
 * fresh instance. [events] is a single-consumer channel closed after [stop].
 *
 * Ordering guarantee: `LinkUp(id)` is emitted before any `Frame(id, _)` on
 * that link, and no `Frame(id, _)` follows `LinkDown(id)`.
 */
interface Transport {
    val events: ReceiveChannel<TransportEvent>

    fun start()

    fun stop()

    /**
     * Delivers one whole envelope to the peer on [to]. Returns once the
     * transport has handed every byte to the radio (not an end-to-end ack).
     * Throws [TransportException].
     *
     * Cancellation must never leave a partial frame on the air: a transport
     * whose send is cancelled part-way either finishes the frame or resets
     * the link (so the peer's reassembly starts clean), and only then throws.
     */
    suspend fun send(frame: ByteArray, to: LinkId)
}

/**
 * A radio that can go quiet without being torn down (locked phone): [pause]
 * drops every link it holds (with `LinkDown`s) and stops looking for peers;
 * [resume] looks again. Unlike [Transport.stop] both may be called any number
 * of times, in any order, before or after [Transport.start].
 */
interface SuspendableTransport : Transport {
    fun pause()

    fun resume()
}
