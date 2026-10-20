package com.beprajwal.entercom.core

import kotlinx.coroutines.channels.ReceiveChannel

/**
 * A device seen by a pairing radio, opaque to everything above it (a BLE
 * device address, say). Unique within one radio instance.
 */
@JvmInline
value class PairingPeer(val raw: String) {
    override fun toString(): String = raw
}

/** Which side of short-code pairing a radio is on. */
sealed interface PairingRole {
    /** Shows the code: advertises [advertisement] (`nonce · pairingTag`, 12 B) and accepts links. */
    class Inviter(val advertisement: ByteArray) : PairingRole {
        override fun equals(other: Any?): Boolean = other is Inviter && advertisement.contentEquals(other.advertisement)

        override fun hashCode(): Int = advertisement.contentHashCode()
    }

    /** Typed the code: discovers advertisements and connects to the match. */
    data object Joiner : PairingRole
}

sealed interface PairingRadioEvent {
    /** Joiner: a nearby inviter and what it advertises. */
    class Discovered(val peer: PairingPeer, val advertisement: ByteArray) : PairingRadioEvent {
        override fun equals(other: Any?): Boolean =
            other is Discovered && peer == other.peer && advertisement.contentEquals(other.advertisement)

        override fun hashCode(): Int = peer.hashCode() * 31 + advertisement.contentHashCode()
    }

    /** A link is up (inviter: a joiner connected; joiner: `connect` worked). */
    data class LinkUp(val link: LinkId, val peer: PairingPeer?) : PairingRadioEvent

    /** Joiner: `connect(to)` this peer failed before any link came up. */
    data class ConnectFailed(val peer: PairingPeer) : PairingRadioEvent

    data class LinkDown(val link: LinkId) : PairingRadioEvent

    /** One whole pairing frame (`PairingFrame` in `loop`). */
    class Frame(val link: LinkId, val bytes: ByteArray) : PairingRadioEvent {
        override fun equals(other: Any?): Boolean = other is Frame && link == other.link && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = link.hashCode() * 31 + bytes.contentHashCode()
    }
}

/**
 * A radio in pairing mode: carries a handful of short frames between an
 * inviter and a joiner, separate from the loop's own transport, so an
 * inviter can pair while it keeps talking to its loop. The handshake itself
 * lives in `loop`; radios only move bytes.
 *
 * Same lifecycle and ordering contract as [Transport]: [start] once, [stop]
 * once; `LinkUp(id)` before any `Frame(id, _)`; nothing on a link after its
 * `LinkDown`.
 */
interface PairingRadio {
    val events: ReceiveChannel<PairingRadioEvent>

    fun start()

    fun stop()

    /** Joiner: opens a link to a discovered inviter. Ignored by an inviter. */
    fun connect(to: PairingPeer)

    suspend fun send(frame: ByteArray, to: LinkId)
}
