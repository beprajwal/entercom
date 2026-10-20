package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.EntercomLog
import com.beprajwal.entercom.core.Envelope
import com.beprajwal.entercom.core.LinkCapabilities
import com.beprajwal.entercom.core.LinkId
import com.beprajwal.entercom.core.LinkInfo
import com.beprajwal.entercom.core.LoopTags
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.Transport
import com.beprajwal.entercom.core.TransportError
import com.beprajwal.entercom.core.TransportEvent
import com.beprajwal.entercom.core.TransportException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** BLE policy and framing, confined to [executor]; the radio owns platform calls only. */
class BleTransport(
    private val nodeId: NodeId,
    private val loopTags: LoopTags?,
    private val selector: LinkSelector<String> = LinkSelector(),
    private val radio: BleRadio,
    private val executor: BleExecutor,
    private val now: () -> Double,
    private val wallClockMillis: () -> Long = System::currentTimeMillis,
) : Transport, BleRadioListener {
    override val events = Channel<TransportEvent>(Channel.UNLIMITED)
    private var started = false
    private var stopped = false
    private var scanning = false
    private var scanAttemptId = 0L
    private var powered = false
    private var servicePublished = false
    private var radioStartedAt = 0.0
    private var lowPower = false
    private val scanStarts = ArrayDeque<Double>()
    private val scanSamples = mutableMapOf<String, Double>()
    private val operationAt = mutableMapOf<String, Double>()
    private val rssiPending = mutableSetOf<String>()
    private val evaluationTask = object : Runnable {
        override fun run() {
            if (!started || stopped) return
            evaluateLinks()
            if (!stopped) executor.executeAfter(evaluationPeriodMillis, this)
        }
    }
    private val connecting = mutableMapOf<String, Double>()
    private val connectedAt = mutableMapOf<String, Double>()
    private enum class Stage { CONNECT, MTU, SERVICES, READ_CTRL, WRITE_CTRL, SUBSCRIBE }
    private val stages = mutableMapOf<String, Stage>()
    private val maxChunks = mutableMapOf<String, Int>()
    private val ignored = mutableSetOf<String>()
    private val foreign = ForeignPeers<String>(loopTags?.advertised(wallClockMillis()))
    private val discovered = mutableMapOf<String, Double>()
    private val peripheralNodes = mutableMapOf<String, NodeId>()
    private val centralNodes = mutableMapOf<String, NodeId>()
    private val centralMtus = mutableMapOf<String, Int>()
    private val centrals = mutableSetOf<String>()
    private var isSolePath: ((NodeId) -> Boolean)? = null
    private var isVerified: ((NodeId) -> Boolean)? = null
    private class Outgoing(val chunks: List<ByteArray>, val done: CancellableContinuation<Unit>, var next: Int = 0)
    private class Link(val id: LinkId, val address: String, val central: Boolean, val peer: NodeId, val maxChunk: Int) {
        val reassembler = Reassembler()
        val outbox = ArrayDeque<Outgoing>()
        var nextFrameKey: UShort = 0u
        var writing = false
        var waitingForCallback = false
        var pumping = false
        var inlineCompletion: Int? = null
    }
    private val links = mutableMapOf<LinkId, Link>()

    private fun post(action: () -> Unit) = executor.execute { action() }
    private fun callback(action: () -> Unit) {
        // A shared physical hub validates a session while handing it to this lane. Do not add
        // another unchecked queue hop: it could land after a same-address replacement session.
        val deliver = { if (started && !stopped) action() }
        if (executor.isCurrentThread) deliver() else executor.execute { deliver() }
    }
    private fun peripheralCallback(action: () -> Unit) = callback { if (powered) action() }
    private fun handshake(address: String, stage: Stage, action: () -> Unit) = callback {
        if (stages[address] == stage) action()
    }

    fun setSolePathCheck(check: (NodeId) -> Boolean) = post { isSolePath = check }
    fun setVerifiedCheck(check: (NodeId) -> Boolean) = post { isVerified = check }
    /** Host tests may drive the same periodic policy with their monotonic clock. */
    fun tick() = callback { evaluateLinks() }
    fun rescan() = callback { startScan() }

    private val evaluationPeriodMillis get() = (selector.evaluationInterval * 500).toLong().coerceAtLeast(1)
    private fun centralPeers(): Set<String> = connecting.keys + links.values.filter { it.central }.map { it.address }
    private fun connectDiscovered(address: String) {
        if (stopped || !powered || address !in discovered || address in centralPeers()) return
        if (foreign.contains(address, now())) return
        connecting[address] = now()
        stages[address] = Stage.CONNECT
        radio.connect(address)
    }
    private fun cancelIfDroppable(address: String): Boolean {
        val node = peripheralNodes[address]
        if (node != null && isSolePath?.invoke(node) == true) return false
        abandon(address)
        return true
    }
    private fun evaluateLinks() {
        if (stopped || !powered) return
        val time = now()
        foreign.note(loopTags?.advertised(wallClockMillis()))
        val pending = connecting.mapValues { (address, start) -> BleConnectRules.PendingConnect(start, address in connectedAt) }
        val stale = BleConnectRules.staleConnects(pending, time).toSet()
        val frozen = operationAt.filterValues { time - it > 5 }.keys.toSet()
        for (address in stale + frozen) {
            EntercomLog.ble.notice("connect timed out $address")
            val link = links.values.firstOrNull { it.address == address }
            if (link != null && !link.central) {
                // A local drop leaves the remote central believing it is still
                // subscribed. Forget the session before cancelling the server
                // connection so even an inline callback cannot revive it.
                centrals.remove(address)
                centralNodes.remove(address)
                centralMtus.remove(address)
                drop(link.id)
                radio.disconnectCentral(address)
            } else abandon(address)
        }
        for (link in links.values.toList()) {
            if (link.central && !link.writing && !link.waitingForCallback && link.address !in rssiPending) {
                rssiPending += link.address
                operationAt[link.address] = time
                radio.readRssi(link.address)
            }
        }
        val held = centralPeers()
        for ((address, seen) in discovered.toMap()) {
            if (address !in held && time - seen > 3 * selector.evaluationInterval) {
                discovered.remove(address); scanSamples.remove(address); selector.forget(address)
            }
        }
        val linkedNodes = links.values.map { it.peer }.toSet()
        val candidates = discovered.keys.filterTo(mutableSetOf()) {
            it !in held && peripheralNodes[it] !in linkedNodes && !foreign.contains(it, time)
        }
        val pinned = links.values.filter { it.central && isSolePath?.invoke(it.peer) == true }.map { it.address }.toSet()
        val sole = candidates.filterTo(mutableSetOf()) { address ->
            peripheralNodes[address]?.let { isSolePath?.invoke(it) == true && !hasVerifiedLink(it) } == true
        }
        if (stopped) return
        when (val decision = selector.evaluate(time, held, candidates, pinned, sole)) {
            is LinkSelector.Decision.Connect -> connectDiscovered(decision.id)
            is LinkSelector.Decision.Swap -> if (cancelIfDroppable(decision.drop)) connectDiscovered(decision.connect)
            is LinkSelector.Decision.Disconnect -> cancelIfDroppable(decision.id)
            null -> Unit
        }
        if (!lowPower && time - radioStartedAt >= 30) {
            lowPower = true
            if (scanning) { radio.stopScan(); scanning = false }
            startScan()
            radio.stopAdvertising()
            advertise()
        } else if (!scanning) startScan()
    }

    override fun start() = post {
        if (!started && !stopped) {
            started = true
            radio.attach(this)
            executor.executeAfter(evaluationPeriodMillis, evaluationTask)
            powered = radio.isPoweredOn
            radioStartedAt = now()
            if (powered) {
                radio.publishService()
                startScan()
            }
        }
    }

    private fun startScan() {
        if (!stopped && powered && !scanning) {
            while (scanStarts.firstOrNull()?.let { now() - it >= 30 } == true) scanStarts.removeFirst()
            if (scanStarts.size >= 4) return // Android allows five starts per thirty seconds; keep one in reserve.
            scanStarts.addLast(now())
            scanning = true // set before radio call: a fake/platform may call back inline
            radio.startScan(lowPower = lowPower, attemptId = ++scanAttemptId)
        }
    }

    override fun stop() {
        val stop = {
            if (!stopped) {
                stopped = true
                executor.cancel(evaluationTask)
                radio.stopScan()
                radio.stopAdvertising()
                radio.removeService()
                val addresses = connecting.keys + links.values.filter { it.central }.map { it.address }
                for (address in addresses.toSet()) radio.disconnect(address)
                for (link in links.values.toList()) drop(link.id, TransportError.STOPPED, emit = false)
                connecting.clear()
                connectedAt.clear()
                stages.clear()
                discovered.clear()
                centralNodes.clear()
                centrals.clear()
                radio.close()
                events.close()
            }
        }
        if (executor.isCurrentThread) stop() else executor.execute { stop() }
    }

    override suspend fun send(frame: ByteArray, to: LinkId) {
        if (frame.size > CAPABILITIES.maxFrameBytes) throw TransportException(TransportError.FRAME_TOO_LARGE)
        return suspendCancellableCoroutine { done ->
            val owned = frame.copyOf()
            post {
                val error = when {
                    stopped -> TransportError.STOPPED
                    !links.containsKey(to) -> TransportError.NO_SUCH_LINK
                    else -> null
                }
                if (error != null) done.resumeWithException(TransportException(error)) else {
                    val link = links.getValue(to)
                    val chunks = Chunker.split(owned, link.nextFrameKey, link.maxChunk)
                    link.nextFrameKey = (link.nextFrameKey + 1u).toUShort()
                    // Cancellation releases the caller immediately, but never tears an accepted peer frame.
                    link.outbox.addLast(Outgoing(chunks, done))
                    pump(link)
                }
            }
        }
    }

    private fun pump(link: Link) {
        if (link.pumping || link.writing || link.waitingForCallback || link.address in rssiPending || links[link.id] !== link) return
        link.pumping = true
        try {
            while (links[link.id] === link) {
                val out = link.outbox.firstOrNull() ?: return
                // Mark before calling the radio: it may invoke completion synchronously.
                operationAt[link.address] = now()
                link.writing = true
                val status = if (link.central) radio.writeChunk(link.address, out.chunks[out.next])
                    else radio.notifyChunk(link.address, out.chunks[out.next])
                if (links[link.id] !== link) return
                when (status) {
                    BleRadio.STATUS_OK -> {
                        out.next++
                        if (out.next == out.chunks.size) {
                            link.outbox.removeFirst()
                            out.done.resume(Unit)
                        }
                    }
                    BleRadio.STATUS_BUSY -> {
                        link.writing = false
                        link.waitingForCallback = true
                    }
                    else -> { retire(link); return }
                }
                val completion = link.inlineCompletion ?: return
                link.inlineCompletion = null
                operationAt.remove(link.address)
                link.writing = false
                link.waitingForCallback = false
                if (completion != BleRadio.STATUS_OK) { retire(link); return }
            }
        } finally {
            link.pumping = false
        }
    }

    private fun written(id: LinkId, status: Int) {
        val link = links[id] ?: return
        if (!link.writing && !link.waitingForCallback) return
        if (link.pumping) {
            // One completion belongs to this radio invocation; defer it until acceptance is known.
            if (link.inlineCompletion == null) link.inlineCompletion = status
            return
        }
        operationAt.remove(link.address)
        link.writing = false
        link.waitingForCallback = false
        if (status != BleRadio.STATUS_OK) { retire(link); return }
        pump(link)
    }

    private fun ctrlValue() = BleCtrl.encode(nodeId, loopTags?.advertised(wallClockMillis()))
    private fun hasVerifiedLink(node: NodeId) = links.values.any { it.peer == node } && (isVerified?.invoke(node) ?: true)

    private fun linkUp(link: Link) {
        drop(link.id)
        val others = links.values.filter { it.peer == link.peer }
        val keepCentral = BleLinkRules.keepsOurCentralLink(nodeId, link.peer)
        if (link.central != keepCentral && others.any { it.central == keepCentral }) {
            retire(link)
            return
        }
        links[link.id] = link
        EntercomLog.ble.notice("linkUp ${link.id} node ${link.peer}")
        events.trySend(TransportEvent.LinkUp(LinkInfo(link.id, CAPABILITIES, link.peer)))
        for (other in others) retire(other)
    }

    private fun retire(link: Link) {
        if (link.central) abandon(link.address) else drop(link.id)
    }

    private fun drop(id: LinkId, error: TransportError = TransportError.LINK_LOST, emit: Boolean = true) {
        val link = links.remove(id) ?: return
        operationAt.remove(link.address)
        rssiPending.remove(link.address)
        EntercomLog.ble.notice("linkDown $id")
        val pending = link.outbox.toList()
        link.outbox.clear()
        if (emit) events.trySend(TransportEvent.LinkDown(id))
        for (out in pending) out.done.resumeWithException(TransportException(error))
    }

    private fun ingest(id: LinkId, chunk: ByteArray) {
        val link = links[id] ?: return
        link.reassembler.ingest(chunk, now())?.let { events.trySend(TransportEvent.Frame(id, it)) }
    }

    private fun clearCentral(address: String) {
        operationAt.remove(address)
        rssiPending.remove(address)
        connecting.remove(address)
        connectedAt.remove(address)
        stages.remove(address)
        maxChunks.remove(address)
        selector.linkDown(address)
        drop(centralLinkId(address))
    }

    private fun abandon(address: String, ignore: Boolean = false) {
        if (ignore) ignored += address
        clearCentral(address)
        radio.disconnect(address)
    }

    private fun markForeign(address: String, value: ByteArray? = null) {
        foreign.insert(address, BleCtrl.decode(value)?.node, now())
        discovered.remove(address)
        selector.forget(address)
    }

    override fun onPowerChanged(on: Boolean) = callback {
        if (powered == on) return@callback
        powered = on
        servicePublished = false
        if (on) { radioStartedAt = now(); lowPower = false; radio.publishService(); startScan() } else {
            radio.stopScan()
            radio.stopAdvertising()
            radio.removeService()
            scanning = false
            for (address in connecting.keys.toList()) clearCentral(address)
            for (link in links.values.toList()) { if (link.central) selector.linkDown(link.address); drop(link.id) }
            centrals.clear()
            centralNodes.clear()
            centralMtus.clear()
            maxChunks.clear()
            peripheralNodes.clear()
        }
    }

    override fun onScanFailed(attemptId: Long) = callback {
        // Retry only on the normal evaluation tick, under the existing rolling start limit.
        if (powered && scanning && attemptId == scanAttemptId) scanning = false
    }

    override fun onScanResult(address: String, rssi: Int) = callback {
        if (!powered) return@callback
        foreign.note(loopTags?.advertised(wallClockMillis()))
        if (foreign.contains(address, now())) return@callback
        if (rssi != BleRadio.RSSI_UNAVAILABLE && (scanSamples[address]?.let { now() - it >= 1 } != false)) {
            scanSamples[address] = now()
            selector.observe(address, rssi, LinkSelector.Source.SCAN)
        }
        discovered[address] = now()
        val held = centralPeers()
        if (address !in ignored && address !in held && selector.admits(held.size)) {
            connectDiscovered(address)
        }
    }

    private fun advertise() {
        if (!stopped && powered && servicePublished) radio.startAdvertising(lowLatency = !lowPower)
    }

    override fun onServicePublished(ok: Boolean) = callback {
        if (ok && powered) { servicePublished = true; advertise() }
    }
    override fun onConnected(address: String) = handshake(address, Stage.CONNECT) {
        connectedAt[address] = now()
        stages[address] = Stage.MTU
        radio.requestMtu(address, BleRadio.REQUESTED_MTU)
    }
    override fun onConnectFailed(address: String) = callback { clearCentral(address) }
    override fun onDisconnected(address: String) = callback { clearCentral(address) }
    override fun onServicesInvalidated(address: String) = callback {
        // Android reports the whole database changed, without affected service UUIDs.
        // Close this outgoing session so discovery and CTRL validation start afresh.
        if (address in connecting || links.containsKey(centralLinkId(address))) abandon(address)
    }
    override fun onMtuChanged(address: String, mtu: Int) = handshake(address, Stage.MTU) {
        if (mtu - 3 <= Chunker.HEADER_SIZE) abandon(address) else {
            maxChunks[address] = minOf(mtu - 3, 512)
            stages[address] = Stage.SERVICES
            radio.discoverServices(address)
        }
    }
    override fun onServicesDiscovered(address: String, found: Boolean) = handshake(address, Stage.SERVICES) {
        if (!found) abandon(address) else { stages[address] = Stage.READ_CTRL; operationAt[address] = now(); radio.readCtrl(address) }
    }
    override fun onCtrlRead(address: String, value: ByteArray?, status: Int) = handshake(address, Stage.READ_CTRL) {
        if (status != 0) { abandon(address); return@handshake }
        val decision = BleLinkRules.onCtrlRead(value, nodeId, loopTags, wallClockMillis(), selector.isLonely(address, now()), ::hasVerifiedLink)
        EntercomLog.ble.notice("ctrl read $address: $decision")
        when (decision) {
            BleLinkRules.CtrlReadDecision.Malformed -> abandon(address)
            BleLinkRules.CtrlReadDecision.ForeignLoop -> { markForeign(address, value); abandon(address) }
            is BleLinkRules.CtrlReadDecision.BackOff -> {
                peripheralNodes[address] = decision.node
                selector.deferToPeer(address, now())
                abandon(address, ignore = true)
            }
            is BleLinkRules.CtrlReadDecision.Proceed -> {
                peripheralNodes[address] = decision.node
                operationAt[address] = now()
                stages[address] = Stage.WRITE_CTRL
                radio.writeCtrl(address, ctrlValue())
            }
        }
    }
    override fun onCtrlWritten(address: String, status: Int) = handshake(address, Stage.WRITE_CTRL) {
        if (status == BleRadio.ATT_INSUFFICIENT_AUTHORIZATION) markForeign(address)
        if (status != 0) abandon(address) else { stages[address] = Stage.SUBSCRIBE; operationAt[address] = now(); radio.subscribe(address) }
    }
    override fun onSubscribed(address: String, ok: Boolean) = handshake(address, Stage.SUBSCRIBE) {
        if (!ok) abandon(address) else {
            operationAt.remove(address)
            val peer = peripheralNodes.getValue(address)
            val chunk = maxChunks.getValue(address)
            connecting.remove(address)
            connectedAt.remove(address)
            stages.remove(address)
            selector.linkUp(address, now())
            linkUp(Link(centralLinkId(address), address, true, peer, chunk))
        }
    }
    override fun onChunkWritten(address: String, status: Int) = callback { written(centralLinkId(address), status) }
    override fun onNotificationSent(address: String, status: Int) = callback { written(peripheralLinkId(address), status) }
    override fun onRssi(address: String, rssi: Int, ok: Boolean) = callback {
        if (!rssiPending.remove(address)) return@callback
        operationAt.remove(address)
        if (ok && rssi != BleRadio.RSSI_UNAVAILABLE && links.containsKey(centralLinkId(address))) {
            selector.observe(address, rssi, LinkSelector.Source.READ)
            discovered[address] = now()
        }
        links[centralLinkId(address)]?.let(::pump)
    }
    override fun onNotification(address: String, chunk: ByteArray) = callback { ingest(centralLinkId(address), chunk) }

    // Some GATT servers also report connections made by our client role.
    override fun onCentralConnected(address: String) = peripheralCallback {
        if (!powered || address in connecting || links.containsKey(centralLinkId(address))) return@peripheralCallback
        centrals += address
        advertise() // Legacy Unisoc stacks stop advertising when a central connects.
    }
    override fun onCentralDisconnected(address: String) = peripheralCallback {
        val known = centrals.remove(address) || centralNodes.containsKey(address) || links.containsKey(peripheralLinkId(address))
        if (!known) return@peripheralCallback
        centralNodes.remove(address)
        centralMtus.remove(address)
        drop(peripheralLinkId(address))
        advertise()
    }
    override fun onCentralMtu(address: String, mtu: Int) = peripheralCallback { centralMtus[address] = mtu }
    override fun onCtrlReadRequest(address: String, requestId: Int, offset: Int) = peripheralCallback {
        val value = ctrlValue()
        if (offset !in 0..value.size) radio.respond(address, requestId, BleRadio.ATT_INVALID_OFFSET, null)
        else radio.respond(address, requestId, 0, value.copyOfRange(offset, value.size))
    }
    override fun onCtrlWriteRequest(address: String, requestId: Int, value: ByteArray, responseNeeded: Boolean) = peripheralCallback {
        val decision = BleLinkRules.onCtrlWrite(value, nodeId, loopTags, wallClockMillis(), ::hasVerifiedLink)
        EntercomLog.ble.notice("ctrl write $address: $decision")
        val status = when (decision) {
            is BleLinkRules.CtrlWriteDecision.Accept -> {
                centralNodes[address] = decision.node
                ForeignPeers.forgetJoined(address, decision.node, foreign, ignored)
                0
            }
            BleLinkRules.CtrlWriteDecision.ForeignLoop -> BleRadio.ATT_INSUFFICIENT_AUTHORIZATION
            BleLinkRules.CtrlWriteDecision.Duplicate -> BleRadio.ATT_UNLIKELY_ERROR
            BleLinkRules.CtrlWriteDecision.Malformed -> BleRadio.ATT_INVALID_ATTRIBUTE_LENGTH
        }
        if (responseNeeded) radio.respond(address, requestId, status, null)
    }
    override fun onCccdWrite(address: String, requestId: Int, enabled: Boolean, responseNeeded: Boolean) = peripheralCallback {
        if (responseNeeded) radio.respond(address, requestId, 0, null)
        val peer = centralNodes[address]
        if (enabled && peer != null) {
            val existing = links[peripheralLinkId(address)]
            if (existing?.peer != peer) {
                linkUp(Link(peripheralLinkId(address), address, false, peer, minOf((centralMtus[address] ?: 23) - 3, 512)))
            }
        }
        else if (!enabled) {
            centralNodes.remove(address)
            centralMtus.remove(address)
            drop(peripheralLinkId(address))
        }
    }
    override fun onTxWrite(address: String, requestId: Int, value: ByteArray, responseNeeded: Boolean) = peripheralCallback {
        ingest(peripheralLinkId(address), value)
        if (responseNeeded) radio.respond(address, requestId, 0, null)
    }

    companion object {
        val CAPABILITIES = LinkCapabilities(Envelope.HEADER_SIZE + Envelope.MAX_PAYLOAD, 150, false)
        fun centralLinkId(address: String) = LinkId("ble-c-$address")
        fun peripheralLinkId(address: String) = LinkId("ble-p-$address")
    }
}
