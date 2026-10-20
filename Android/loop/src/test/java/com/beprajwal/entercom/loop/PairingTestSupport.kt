package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.*
import kotlinx.coroutines.channels.Channel

/** Deterministic air; tests and radio consumers share a scheduler lane. */
internal class FakePairingAir {
    data class Sent(val from: PairingPeer, val frame: ByteArray)
    private val radios = mutableListOf<FakePairingRadio>()
    val sent = mutableListOf<Sent>()
    fun radio(role: PairingRole): FakePairingRadio =
        FakePairingRadio(role, PairingPeer("dev-${radios.size + 1}"), this).also { radios += it }

    fun start(radio: FakePairingRadio) {
        if (radio.started || radio.stopped) return
        radio.started = true
        for (other in radios) {
            if (other === radio || !other.started || other.stopped) continue
            val ownRole = radio.role
            val otherRole = other.role
            if (ownRole is PairingRole.Inviter && otherRole == PairingRole.Joiner)
                other.emit(PairingRadioEvent.Discovered(radio.peer, ownRole.advertisement.copyOf()))
            if (otherRole is PairingRole.Inviter && ownRole == PairingRole.Joiner)
                radio.emit(PairingRadioEvent.Discovered(other.peer, otherRole.advertisement.copyOf()))
        }
    }
    fun connect(radio: FakePairingRadio, peer: PairingPeer) {
        if (!radio.started || radio.stopped || radio.links.containsKey(peer)) return
        val other = radios.firstOrNull { it.peer == peer && it.started && !it.stopped } ?: return
        radio.links[peer] = other
        other.links[radio.peer] = radio
        radio.emit(PairingRadioEvent.LinkUp(LinkId(peer.raw), peer))
        other.emit(PairingRadioEvent.LinkUp(LinkId(radio.peer.raw), radio.peer))
    }
    fun send(radio: FakePairingRadio, frame: ByteArray, link: LinkId) {
        if (radio.stopped) throw TransportException(TransportError.STOPPED)
        val other = radio.links[PairingPeer(link.raw)] ?: throw TransportException(TransportError.NO_SUCH_LINK)
        sent += Sent(radio.peer, frame.copyOf())
        other.emit(PairingRadioEvent.Frame(LinkId(radio.peer.raw), frame.copyOf()))
    }
    fun stop(radio: FakePairingRadio) {
        if (radio.stopped) return
        radio.stopped = true
        for ((peer, other) in radio.links.toMap()) {
            other.links.remove(radio.peer)
            other.emit(PairingRadioEvent.LinkDown(LinkId(radio.peer.raw)))
            radio.emit(PairingRadioEvent.LinkDown(LinkId(peer.raw)))
        }
        radio.links.clear()
        radio.events.close()
    }
}

internal class FakePairingRadio(val role: PairingRole, val peer: PairingPeer, private val air: FakePairingAir) : PairingRadio {
    override val events = Channel<PairingRadioEvent>(Channel.UNLIMITED)
    var started = false
    var stopped = false
    val links = linkedMapOf<PairingPeer, FakePairingRadio>()
    val connects = mutableListOf<PairingPeer>()
    fun emit(event: PairingRadioEvent) { events.trySend(event) }
    override fun start() = air.start(this)
    override fun stop() = air.stop(this)
    override fun connect(to: PairingPeer) { connects += to; air.connect(this, to) }
    override suspend fun send(frame: ByteArray, to: LinkId) = air.send(this, frame, to)
}

internal class PairingTestClock(var now: Long = 1_760_000_000_000L)
