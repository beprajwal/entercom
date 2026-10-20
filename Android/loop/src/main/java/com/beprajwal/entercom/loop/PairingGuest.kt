package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.LinkId
import com.beprajwal.entercom.core.PairingPeer
import com.beprajwal.entercom.core.PairingRadio
import com.beprajwal.entercom.core.PairingRadioEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One short-code search. State belongs to the supplied serial dispatcher. */
class PairingGuest(
    private val code: PairingCode,
    private val radio: PairingRadio,
    private val dispatcher: CoroutineDispatcher,
    private val scope: CoroutineScope,
    private val iterations: Int = 600_000,
    private val busyRetryMillis: Long = 2_000,
    private val linkUpTimeoutMillis: Long = 10_000,
    private val pair2TimeoutMillis: Long = 20_000,
    private val overallTimeoutMillis: Long = 600_000,
    private val derive: suspend (PairingCode, ByteArray, Int) -> PairingSecret = { c, nonce, rounds ->
        withContext(Dispatchers.Default) { PairingSecret(c, nonce, rounds) }
    },
) {
    sealed interface Event {
        data class Found(val peer: PairingPeer) : Event
        data class Invite(val loop: Loop) : Event
        data class Failed(val error: PairingError) : Event
        data object Joined : Event
    }
    private data class Advertisement(val peer: PairingPeer, val bytes: ByteArray)
    private data class Candidate(val peer: PairingPeer, val secret: PairingSecret)
    private val output = Channel<Event>(Channel.UNLIMITED)
    val events: ReceiveChannel<Event> = output
    private val secrets = mutableMapOf<List<Byte>, PairingSecret>()
    private val deriving = mutableSetOf<List<Byte>>()
    private val queued = ArrayDeque<List<Byte>>()
    private val advertisers = mutableMapOf<List<Byte>, MutableList<Advertisement>>()
    private val candidates = ArrayDeque<Candidate>()
    private val skipped = mutableSetOf<PairingPeer>()
    private var derivations = 0
    private var target: Candidate? = null
    private var link: LinkId? = null
    private var attempt = 0L
    private var joiner: PairingJoiner? = null
    private var offered: PairingJoiner.Joined? = null
    private var finished = false
    private var running = false
    private var terminated = false
    private var workers: CoroutineScope? = null
    private var workerJob: Job? = null
    private var deadline: Job? = null
    private val searching get() = !finished && !terminated && offered == null

    suspend fun run() = withContext(dispatcher) {
        if (running) return@withContext
        running = true
        val owner = SupervisorJob(currentCoroutineContext()[Job])
        workerJob = owner
        workers = CoroutineScope(scope.coroutineContext + dispatcher + owner)
        try {
            workers!!.launch {
                delay(overallTimeoutMillis)
                if (searching) fail(PairingError.EXPIRED)
            }
            for (event in radio.events) {
                when (event) {
                    is PairingRadioEvent.Discovered -> discovered(event.peer, event.advertisement)
                    is PairingRadioEvent.LinkUp -> linkUp(event.link, event.peer)
                    is PairingRadioEvent.LinkDown -> if (event.link == link) {
                        if (offered != null) link = null else giveUpTarget()
                    }
                    is PairingRadioEvent.ConnectFailed -> if (event.peer == target?.peer && link == null && searching) giveUpTarget()
                    is PairingRadioEvent.Frame -> if (event.link == link && searching) receive(event.bytes)
                }
            }
        } finally {
            terminated = true
            attempt++
            owner.cancel()
            advertisers.clear()
            queued.clear()
            output.close()
        }
    }

    suspend fun confirm(): Loop = withContext(dispatcher) {
        val offer = offered
        if (offer == null || finished) throw PairingException(PairingError.AUTH_FAILED)
        finished = true
        attempt++
        workerJob?.cancel()
        val current = link
        if (current != null) send(PairingFrame.Pair3(offer.pair3), current)
        output.trySend(Event.Joined)
        offer.loop
    }

    suspend fun cancel() = withContext(dispatcher) {
        finished = true
        offered = null
        attempt++
        workerJob?.cancel()
        queued.clear()
        advertisers.clear()
        candidates.clear()
    }

    private fun discovered(peer: PairingPeer, bytes: ByteArray) {
        if (!searching) return
        val parsed = PairingSecret.parseAdvertisement(bytes) ?: return
        val nonce = parsed.nonce.toList()
        secrets[nonce]?.let { consider(peer, it, bytes); return }
        val waiting = advertisers[nonce]
        if (waiting != null) {
            if (waiting.size < MAX_PEERS_PER_NONCE && waiting.none { it.peer == peer })
                waiting += Advertisement(peer, bytes.copyOf())
            return
        }
        if (derivations + queued.size >= MAX_DERIVATIONS) return
        advertisers[nonce] = mutableListOf(Advertisement(peer, bytes.copyOf()))
        queued.addLast(nonce)
        startDerivations()
    }

    private fun startDerivations() {
        while (searching && deriving.size < MAX_CONCURRENT_DERIVATIONS && queued.isNotEmpty()) {
            val nonce = queued.removeFirst()
            deriving += nonce
            derivations++
            workers!!.launch {
                val secret = derive(code, nonce.toByteArray(), iterations)
                if (searching) {
                    deriving.remove(nonce)
                    secrets[nonce] = secret
                    for (advertiser in advertisers.remove(nonce).orEmpty()) consider(advertiser.peer, secret, advertiser.bytes)
                    startDerivations()
                }
            }
        }
    }

    private fun consider(peer: PairingPeer, secret: PairingSecret, advertisement: ByteArray) {
        if (!searching || !secret.matches(advertisement) || peer in skipped || target?.peer == peer || candidates.any { it.peer == peer }) return
        candidates.addLast(Candidate(peer, secret))
        pickNext()
    }

    private fun pickNext() {
        if (target != null || !searching) return
        while (candidates.isNotEmpty()) {
            val next = candidates.removeFirst()
            if (next.peer in skipped) continue
            target = next
            link = null
            joiner = null
            output.trySend(Event.Found(next.peer))
            arm(linkUpTimeoutMillis)
            radio.connect(next.peer)
            return
        }
    }

    private fun giveUpTarget() {
        val current = target ?: return
        skipped += current.peer
        target = null
        link = null
        joiner = null
        attempt++
        deadline?.cancel()
        pickNext()
    }

    private fun arm(timeout: Long) {
        val token = ++attempt
        deadline?.cancel()
        deadline = workers!!.launch {
            delay(timeout)
            if (token == attempt && target != null && searching) giveUpTarget()
        }
    }

    private suspend fun linkUp(id: LinkId, peer: PairingPeer?) {
        if (!searching || target == null || peer != target?.peer || link != null) return
        link = id
        arm(pair2TimeoutMillis)
        sendPair1(id)
    }

    private suspend fun sendPair1(id: LinkId) {
        val current = target ?: return
        if (!searching || link != id) return
        val next = PairingJoiner(current.secret)
        joiner = next
        send(PairingFrame.Pair1(next.pair1), id)
    }

    private suspend fun receive(bytes: ByteArray) {
        val currentLink = link ?: return
        val frame = try { PairingFrame.decode(bytes) } catch (_: PairingException) { return }
        when (frame) {
            is PairingFrame.Pair2 -> {
                val currentJoiner = joiner ?: return
                try {
                    offered = currentJoiner.receivePair2(frame.body)
                    attempt++
                    workerJob?.cancel()
                    output.trySend(Event.Invite(offered!!.loop))
                } catch (_: PairingException) {
                    giveUpTarget()
                }
            }
            is PairingFrame.Refused -> if (frame.error == PairingError.BUSY) {
                arm(pair2TimeoutMillis)
                val token = attempt
                val peer = target?.peer
                workers!!.launch {
                    delay(busyRetryMillis)
                    if (token == attempt && target?.peer == peer && link == currentLink && searching) sendPair1(currentLink)
                }
            } else {
                if (candidates.any { it.peer !in skipped }) giveUpTarget() else fail(frame.error)
            }
            is PairingFrame.Pair1, is PairingFrame.Pair3 -> Unit
        }
    }

    private fun fail(error: PairingError) {
        finished = true
        target = null
        attempt++
        workerJob?.cancel()
        output.trySend(Event.Failed(error))
    }

    private suspend fun send(frame: PairingFrame, to: LinkId) {
        try { radio.send(frame.encoded, to) } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { /* Confirmation is best effort. */ }
    }

    companion object {
        const val MAX_CONCURRENT_DERIVATIONS = 2
        const val MAX_DERIVATIONS = 16
        const val MAX_PEERS_PER_NONCE = 8
    }
}
