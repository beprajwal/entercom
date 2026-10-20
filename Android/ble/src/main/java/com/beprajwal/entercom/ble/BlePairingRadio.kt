package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.*
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Swift BLEPairingRadio state, confined to executor. The port owns all platform resources. */
class BlePairingRadio(
    private val role: PairingRole,
    private val port: PairingPort,
    private val executor: BleExecutor,
    private val monotonicSeconds: () -> Double,
) : PairingRadio, PairingPortListener {
    private val output = Channel<PairingRadioEvent>(Channel.UNLIMITED)
    override val events: ReceiveChannel<PairingRadioEvent> = output
    private var started = false
    private var stopped = false
    private var powered = false
    private val known = mutableSetOf<String>()
    private val probing = mutableSetOf<String>()
    private val cancelling = mutableSetOf<String>()
    private val probes = ProbeLog<String>()
    private var chosen: String? = null
    private val links = mutableMapOf<LinkId, Link>()
    private class Outgoing(val chunks: List<ByteArray>, val done: CancellableContinuation<Unit>, var next: Int = 0)
    private class Link(val id: LinkId, val address: String, val central: Boolean, val maxChunk: Int) {
        val reassembler = Reassembler()
        val outbox = ArrayDeque<Outgoing>()
        var key: UShort = 0u
        var writing = false
        var waiting = false
        var pumping = false
        var inlineCompletion: Int? = null
    }
    private fun post(action: () -> Unit) {
        if (executor.isCurrentThread) action() else executor.execute { action() }
    }
    private fun callback(action: () -> Unit) = post { if (started && !stopped) action() }
    override fun start() = post {
        if (!started && !stopped) {
            started = true
            port.attach(this)
            port.start(role)
        }
    }
    override fun stop() = post {
        if (!stopped) {
            stopped = true
            links.keys.toList().forEach { drop(it, TransportError.STOPPED, false) }
            chosen = null; known.clear(); probing.clear(); cancelling.clear()
            port.stop(); output.close()
        }
    }
    override fun connect(to: PairingPeer) = callback {
        if (role != PairingRole.Joiner) return@callback
        val address = to.raw
        if (!powered || address !in known) { output.trySend(PairingRadioEvent.ConnectFailed(to)); return@callback }
        val old = chosen
        if (old != null && old != address) {
            chosen = null; drop(centralId(old)); port.disconnect(old)
        }
        chosen = address
        if (address !in cancelling) port.connect(address)
    }
    override fun onDiscovered(address: String) = callback {
        if (role == PairingRole.Joiner && powered && chosen != address && address !in probing && address !in cancelling && probes.shouldProbe(address, monotonicSeconds())) {
            known += address; probing += address; port.probe(address)
        }
    }
    override fun onProbeValue(address: String, value: ByteArray?, status: Int) = callback {
        if (!powered || address !in probing) return@callback
        probing.remove(address)
        if (status == 0 && value != null) output.trySend(PairingRadioEvent.Discovered(PairingPeer(address), value.copyOf()))
        else probes.forget(address)
        if (chosen == address) port.subscribe(address) else {
            cancelling += address
            port.disconnect(address)
        }
    }
    override fun onConnected(address: String) = callback {
        if (powered && role == PairingRole.Joiner && chosen == address && address !in cancelling) port.subscribe(address)
    }
    override fun onSetupFailed(address: String) = callback {
        probing.remove(address); cancelling.remove(address); probes.forget(address)
        if (chosen == address) {
            chosen = null
            if (!drop(centralId(address))) output.trySend(PairingRadioEvent.ConnectFailed(PairingPeer(address)))
        }
    }
    override fun onDisconnected(address: String) = callback {
        if (cancelling.remove(address)) {
            probing.remove(address)
            if (chosen == address && powered) port.connect(address)
        } else {
            val hadLink = drop(centralId(address))
            if (chosen == address) {
                chosen = null
                if (!hadLink) { probes.forget(address); output.trySend(PairingRadioEvent.ConnectFailed(PairingPeer(address))) }
            } else if (probing.remove(address)) probes.forget(address)
        }
    }
    override fun onSubscribed(address: String, mtu: Int) = callback {
        if (powered && role == PairingRole.Joiner && chosen == address && address !in cancelling) {
            probing.remove(address)
            linkUp(Link(centralId(address),address,true,maxChunk(mtu)))
        }
    }
    override fun onPeripheralSubscribed(address: String, mtu: Int) = callback {
        if (powered && role is PairingRole.Inviter) linkUp(Link(peripheralId(address),address,false,maxChunk(mtu)))
    }
    override fun onPeripheralUnsubscribed(address: String) = callback { drop(peripheralId(address)) }
    override fun onPowerChanged(on: Boolean) = callback {
        powered = on
        if (!on) {
            val pending = chosen?.takeIf { centralId(it) !in links }
            links.keys.toList().forEach { drop(it) }
            pending?.let { output.trySend(PairingRadioEvent.ConnectFailed(PairingPeer(it))) }
            known.forEach(probes::forget)
            chosen = null; known.clear(); probing.clear(); cancelling.clear()
        }
    }
    override fun onAdvertRead(address: String, requestId: Int, offset: Int) = callback {
        val bytes = (role as? PairingRole.Inviter)?.advertisement ?: return@callback
        if (offset !in 0..bytes.size) port.respond(address,requestId,BleRadio.ATT_INVALID_OFFSET,null)
        else port.respond(address,requestId,0,bytes.copyOfRange(offset,bytes.size))
    }
    override fun onWriteRequest(address: String, requestId: Int, bytes: ByteArray, responseNeeded: Boolean) {
        val owned = bytes.copyOf()
        callback {
            val id = peripheralId(address)
            if (responseNeeded) port.respond(address,requestId,if (id in links) 0 else BleRadio.ATT_INSUFFICIENT_AUTHORIZATION,null)
            ingest(id,owned)
        }
    }
    override fun onChunk(address: String, bytes: ByteArray) {
        val owned = bytes.copyOf()
        callback { ingest(centralId(address),owned) }
    }
    override fun onChunkWritten(address: String, status: Int) = callback { written(centralId(address),status) }
    override fun onNotificationSent(address: String, status: Int) = callback { written(peripheralId(address),status) }
    override fun onUnavailable() = stop()

    override suspend fun send(frame: ByteArray, to: LinkId): Unit = suspendCancellableCoroutine { done ->
        val owned = frame.copyOf()
        post {
            val link = links[to]
            when {
                stopped -> done.resumeWithException(TransportException(TransportError.STOPPED))
                link == null -> done.resumeWithException(TransportException(TransportError.NO_SUCH_LINK))
                owned.size > 0xFFFF * (link.maxChunk - Chunker.HEADER_SIZE) -> done.resumeWithException(TransportException(TransportError.FRAME_TOO_LARGE))
                !done.isActive -> Unit
                else -> {
                    val chunks = Chunker.split(owned,link.key,link.maxChunk)
                    link.key = (link.key + 1u).toUShort()
                    link.outbox += Outgoing(chunks,done)
                    pump(link)
                }
            }
        }
    }
    private fun pump(link: Link) {
        if (link.pumping || link.writing || link.waiting || links[link.id] !== link) return
        link.pumping = true
        try {
            while (links[link.id] === link) {
                val out = link.outbox.firstOrNull() ?: return
                // A wholly unsent cancelled frame can vanish. An accepted partial frame must drain intact.
                if (out.next == 0 && !out.done.isActive) { link.outbox.removeFirst(); continue }
                link.writing = true
                val status = if (link.central) port.writeChunk(link.address,out.chunks[out.next]) else port.notifyChunk(link.address,out.chunks[out.next])
                if (links[link.id] !== link) return
                when (status) {
                    BleRadio.STATUS_OK -> {
                        out.next++
                        if (out.next == out.chunks.size) { link.outbox.removeFirst(); out.done.resume(Unit) }
                    }
                    BleRadio.STATUS_BUSY -> { link.writing=false; link.waiting=true }
                    else -> { retire(link); return }
                }
                val completion=link.inlineCompletion ?: return
                link.inlineCompletion=null;link.writing=false;link.waiting=false
                if (completion!=BleRadio.STATUS_OK) { retire(link);return }
            }
        } finally { link.pumping=false }
    }
    private fun written(id: LinkId,status: Int) {
        val link=links[id] ?: return
        if (!link.writing && !link.waiting) return
        if (link.pumping) { if(link.inlineCompletion==null)link.inlineCompletion=status;return }
        link.writing=false;link.waiting=false
        if(status!=BleRadio.STATUS_OK)retire(link) else pump(link)
    }
    private fun retire(link: Link) {
        drop(link.id)
        if(link.central) { if(chosen==link.address)chosen=null;port.disconnect(link.address) }
    }
    private fun linkUp(link: Link) {
        drop(link.id)
        links[link.id]=link
        output.trySend(PairingRadioEvent.LinkUp(link.id,PairingPeer(link.address)))
    }
    private fun drop(id: LinkId,error: TransportError=TransportError.LINK_LOST,emit: Boolean=true): Boolean {
        val link=links.remove(id) ?: return false
        if(emit)output.trySend(PairingRadioEvent.LinkDown(id))
        link.outbox.forEach { it.done.resumeWithException(TransportException(error)) };link.outbox.clear()
        return true
    }
    private fun ingest(id: LinkId,bytes: ByteArray) {
        val link=links[id] ?: return
        link.reassembler.ingest(bytes,monotonicSeconds())?.let { output.trySend(PairingRadioEvent.Frame(id,it)) }
    }
    private fun maxChunk(mtu: Int)=minOf(maxOf(mtu,23)-3,512)
    private fun centralId(address: String)=LinkId("ble-pair-c-$address")
    private fun peripheralId(address: String)=LinkId("ble-pair-p-$address")
}
