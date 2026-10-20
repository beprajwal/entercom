package com.beprajwal.entercom.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * In-memory transport for tests: two ends wired back to back.
 *
 * [connect] raises a link on both ends; [disconnect] drops it. Frames sent on
 * one end arrive as [TransportEvent.Frame]s on the other. All mutable state
 * (on both ends) is read and written only under one lock shared by both
 * ends; the peer is set once in [pair] before either end is shared.
 *
 * Link-state changes and the events announcing them are sent under that
 * lock (`trySend` on an unlimited channel never blocks), so the [Transport]
 * ordering guarantee holds even when [connect], [send] and [disconnect] race
 * on different threads.
 */
class LoopbackTransport private constructor(
    private val linkId: LinkId,
    /** The node at the other end, reported in `LinkUp` (null if not given). */
    private val peerNode: NodeId?,
    private val lock: ReentrantLock,
) : Transport {
    private val channel = Channel<TransportEvent>(Channel.UNLIMITED)
    override val events: ReceiveChannel<TransportEvent> get() = channel

    private var peer: LoopbackTransport? = null
    private var connected = false
    private var stopped = false
    private val sent = mutableListOf<ByteArray>()

    /** Frames this end has sent, in order — handy for test assertions. */
    val sentFrames: List<ByteArray> get() = lock.withLock { sent.toList() }

    override fun start() {}

    override fun stop() {
        val (wasConnected, peer) = lock.withLock {
            val was = connected
            connected = false
            stopped = true
            was to peer
        }
        if (wasConnected) peer?.markDisconnected()
        channel.close()
    }

    /** Raises the link on both ends. */
    fun connect() {
        val peer = peer ?: return
        lock.withLock {
            if (stopped || peer.stopped) return
            connected = true
            peer.connected = true
            channel.trySend(TransportEvent.LinkUp(LinkInfo(linkId, CAPABILITIES, peerNode)))
            peer.channel.trySend(TransportEvent.LinkUp(LinkInfo(peer.linkId, CAPABILITIES, peer.peerNode)))
        }
    }

    /** Drops the link on both ends. */
    fun disconnect() {
        markDisconnected()
        peer?.markDisconnected()
    }

    private fun markDisconnected() {
        lock.withLock {
            if (connected) channel.trySend(TransportEvent.LinkDown(linkId))
            connected = false
        }
    }

    override suspend fun send(frame: ByteArray, to: LinkId) {
        lock.withLock {
            if (stopped) throw TransportException(TransportError.STOPPED)
            val peer = peer
            if (to != linkId || !connected || peer == null) throw TransportException(TransportError.NO_SUCH_LINK)
            sent += frame
            // Under the lock so the frame can't overtake a racing linkDown.
            peer.channel.trySend(TransportEvent.Frame(peer.linkId, frame))
        }
    }

    /** Test hook: injects raw bytes as if the peer had sent them. */
    fun inject(frame: ByteArray) {
        channel.trySend(TransportEvent.Frame(linkId, frame))
    }

    companion object {
        val CAPABILITIES = LinkCapabilities(maxFrameBytes = 1 shl 20, approxKbps = 1_000_000, reliable = true)

        /**
         * Ends a and b. Each sees the other as link "loop-a" / "loop-b". Given
         * node IDs, each end's `LinkUp` names the other end's node, as a real
         * radio that learns its peer during link setup would.
         */
        fun pair(nodeA: NodeId? = null, nodeB: NodeId? = null): Pair<LoopbackTransport, LoopbackTransport> {
            val lock = ReentrantLock()
            val a = LoopbackTransport(LinkId("loop-b"), nodeB, lock)
            val b = LoopbackTransport(LinkId("loop-a"), nodeA, lock)
            a.peer = b
            b.peer = a
            return a to b
        }
    }
}
