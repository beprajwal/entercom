package com.beprajwal.entercom.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.random.Random

/**
 * A neighbour as the message layer sees it. [nodeId] comes from the link
 * itself when the transport names its peer ([LinkInfo.peer]), else from the
 * peer's hello; [name] always comes from hello. Both null until known. In a
 * sealed loop a peer is listed only once its hello has verified the link (see
 * [Messenger], "Verified links"), so both are always set there.
 */
data class Peer(val link: LinkId, val nodeId: NodeId? = null, val name: String? = null)

sealed interface MessengerEvent {
    /** Full current peer list (direct links only; sealed: verified ones), in link-up order (sealed: verification order). */
    data class PeersChanged(val peers: List<Peer>) : MessengerEvent

    /**
     * A voice clip, preset, loop config or loop end, deduplicated. [from] is
     * the direct link it arrived on — for a relayed message that is the
     * relay, not the originator; `envelope.senderId` names the originator.
     */
    data class Received(val envelope: Envelope, val from: Peer) : MessengerEvent

    /**
     * Everyone heard across the mesh, nearest first. Emitted when membership,
     * a name, hops or a signal-age segment count changes — not on every
     * refresh of `lastHeard`.
     */
    data class RosterChanged(val entries: List<RosterEntry>) : MessengerEvent

    /**
     * Delivery of one of our own reliable messages ([msgId] from its
     * [BroadcastResult]): emitted once at send with [acked] 0, then on each
     * member's first ACK. [expected] is the members heard within the last
     * minute when it was sent, plus any other member that has since acked —
     * a member who acks was a recipient, so [acked] never exceeds [expected].
     */
    data class Delivery(val msgId: ULong, val acked: Int, val expected: Int) : MessengerEvent
}

data class BroadcastResult(
    /** The new envelope's ID: matches later `Delivery` events for it. */
    val msgId: ULong,
    /** Live links it was handed to. */
    val attempted: Int,
    /** Links whose transport took it (not an end-to-end ACK). */
    val delivered: Int,
)

/**
 * Flood-relay message layer, ported function for function from
 * `Messenger.swift` (the reference for every rule below): sends to every live
 * link, deduplicates inbound, exchanges link-local hellos, relays everything
 * else while ttl lasts, floods presence, keeps the roster, and hands typed
 * messages up.
 *
 * **Relay rule.** A new message (not a hello) with ttl > 1 is relayed at most
 * once, with ttl − 1, after a random wait in the relay delay range:
 * - every copy that arrives is remembered with its link (duplicates too), and
 *   no link a copy came in on is sent to — that neighbour has it. The hold is
 *   what makes this prune: duplicates arriving during it mark more links as
 *   served, and targets are chosen only when it ends;
 * - the link to the originator itself (a direct peer with that node ID) is
 *   never sent to;
 * - **neighbour coverage**: if the first copy arrived from neighbour U (live,
 *   not a replay), links to nodes U lists as its own neighbours (and that list
 *   U back) are skipped. Each node learns its direct neighbours' neighbour
 *   lists from their presence, forgets a list when that neighbour's link
 *   drops, and ignores one older than [Roster.MAX_AGE]. A target whose node is
 *   unknown, or an upstream whose list is unknown, is never skipped. A
 *   replayed first copy went to one link only, so it covers nobody. Each node
 *   also floods a presence shortly after losing a link.
 *
 * There is deliberately no count-based cancellation: a node with four or more
 * neighbours can hear N duplicates while one neighbour is reachable only
 * through it.
 *
 * **Forward compatibility.** Frames are decoded header-first, so a message
 * type from a newer build is still deduplicated, refreshes its sender in the
 * roster and is relayed by the same rule — it just isn't delivered.
 *
 * **Reliable tier.** Reliable types (presets, loop configs, loop ends) are
 * acknowledged: a node that delivers one for the first time sends an ACK —
 * over the direct link with ttl 1 when the originator is a direct peer, else
 * flooded with ttl = hops the message travelled + 1 — batching ACKs made
 * within the ACK window into envelopes of up to [Ack.MAX_IDS]. The original
 * sender counts distinct ackers and reports them as `Delivery` events. No
 * retries.
 *
 * **Store-and-forward.** Every node keeps each reliable envelope it
 * originates or delivers for [RELIABLE_RETENTION_SECONDS] (at most
 * [RELIABLE_CAPACITY]), and when a new link's peer says hello it replays
 * them, newest first and the replay pacing apart, to that link only — all but
 * those the peer is known to hold. A replay stops once its link drops or
 * comes back up (a per-link generation). Replayed frames are relays
 * (ttl − 1), carry [Envelope.REPLAYED_FLAG], and neither they nor frames older
 * than the live window refresh the roster.
 *
 * **Sealing.** Given a [PayloadSealer], every payload we originate is sealed
 * against its final header, and every inbound frame is opened before anything
 * else looks at it. A frame that doesn't open is dropped and counted in
 * [sealFailures]; it never reaches dedup. Relays and replays forward the
 * sealed bytes untouched but for ttl, CRC and the replayed flag.
 *
 * **Verified links (sealed).** The node a radio names for a link is a claim.
 * A sealed messenger keeps a new link out of `peers` until that node's hello,
 * addressed to us, opens on it, and reads nothing but hellos from it
 * meanwhile ([unverifiedFrames]); a hello addressed elsewhere or from another
 * node is counted in [rejectedHellos].
 *
 * **Hello retry.** Each link with a named peer (or, unnamed, once it
 * verifies) runs one retry task: a round of [HELLO_ATTEMPTS] hellos in all,
 * the retry interval apart, then back-off resends capped at
 * [HELLO_BACKOFF_CAP_MS] while the total stays within [HELLO_GIVE_UP_MS]. It
 * resends while the link is unverified — and, on back-off resends only, while
 * it is verified but its peer hasn't sent us anything but hellos. A hello on
 * a link already verified for that node is answered (at most once per
 * [HELLO_ANSWER_INTERVAL_SECONDS]); answers and back-off resends undo the
 * replay claims made for that peer and the catch-up runs again behind them.
 * While our retry task runs on an unconfirmed link, an answer only undoes
 * claims and marks a catch-up due (see `deferCatchUps`).
 *
 * **Freshness.** Dedup remembers a msgId [DEDUP_RETENTION_SECONDS] (longer
 * than a sealed frame stays openable); sealed non-reliable frames older than
 * the live window are dropped; a presence counts only if it is newer than the
 * last one heard from its sender. Every frame dropped for its age is counted
 * in [staleFrames].
 *
 * **Threading.** State is confined to one dispatcher (one thread at a time):
 * every public suspend entry point is `withContext(dispatcher)`, every
 * fire-and-forget task is launched on a `SupervisorJob() + dispatcher` scope,
 * and `run()` ending (the transport stopped) cancels that scope. Counters are
 * written on the dispatcher and readable from any thread; [isSolePath] and
 * [isVerified] read a lock-guarded copy ([ReachabilityView]).
 */
class Messenger(
    val nodeId: NodeId,
    private var displayName: String,
    private val transport: Transport,
    /** Clock for dedup ageing and the roster's signal age. */
    private val monotonicSeconds: () -> Double = { System.nanoTime() / 1e9 },
    private val wallClockMillis: () -> Long = { System.currentTimeMillis() },
    /** Wait before each relay, ms. */
    private val relayDelay: () -> Long = { randomRelayDelay() },
    /** Period of the presence timer `run()` drives, ms. */
    private val presenceInterval: Long = PRESENCE_INTERVAL_MS,
    /** How long after a link comes up the coalesced presence goes out, ms. */
    private val linkUpPresenceDelay: Long = DEFAULT_LINK_UP_PRESENCE_DELAY_MS,
    /** Whether `run()` floods presence every [presenceInterval]. Tests turn it off and call [tickPresence]. */
    private val runsPresenceTimer: Boolean = true,
    private val replayPacing: Long = DEFAULT_REPLAY_PACING_MS,
    /** How long ACKs to one destination are gathered into one envelope, ms. */
    private val ackWindow: Long = DEFAULT_ACK_WINDOW_MS,
    private val ackJitter: () -> Long = { randomAckJitter() },
    /** Seals every payload we send and opens every one we get; null sends and accepts plaintext. */
    private val sealer: PayloadSealer? = null,
    liveMaxOriginAge: Double = LIVE_MAX_ORIGIN_AGE_SECONDS,
    /** Gap between hello resends on an unverified link, ms; null sends one hello only. */
    private val helloRetry: Long? = HELLO_RETRY_INTERVAL_MS,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(
        job + dispatcher + CoroutineExceptionHandler { _, e -> EntercomLog.messenger.notice("uncaught in a messenger task: $e") },
    )
    private val out = Channel<MessengerEvent>(Channel.UNLIMITED)

    /** Single consumer; closed once `run()` ends. */
    val events: ReceiveChannel<MessengerEvent> get() = out

    /** Largest payload [broadcast] accepts: the envelope's limit less the sealer's overhead. */
    val maxPayload: Int = Envelope.MAX_PAYLOAD - (sealer?.overhead ?: 0)

    private val liveWindow = liveMaxOriginAge

    /** Verified links only (every link, without a sealer). */
    private val peers = HashMap<LinkId, Peer>()
    private val order = mutableListOf<LinkId>()

    /** Sealed: links that are up but not yet verified, with the node their radio claims (null if none). */
    private val unverified = HashMap<LinkId, NodeId?>()

    /** Bumped (from one counter, so never reused) each time a link comes up. */
    private val linkGenerations = HashMap<LinkId, ULong>()
    private var lastGeneration = 0uL

    /** When we last answered a hello on a verified link (rate limit). */
    private val helloAnswers = HashMap<LinkId, Double>()

    /** msgIds sent on each link and counted as held by its peer before it showed it verified us. */
    private val replayClaims = HashMap<LinkId, MutableSet<ULong>>()

    /** Links whose peer has sent us something other than a hello. */
    private val peerConfirmed = HashSet<LinkId>()

    /** `run()` ended (transport stopped): retries stop. */
    private var stopped = false
    private val dedup = DedupCache(DEDUP_CAPACITY, DEDUP_RETENTION_SECONDS)

    /** Reliable msgIds only, kept longer than any reliable message lives. */
    private val reliableDedup = DedupCache(RELIABLE_DEDUP_CAPACITY, RELIABLE_DEDUP_RETENTION_SECONDS)

    /** Links each recent message arrived on, so relays skip them. */
    private val arrivals = ArrivalLinks()

    /** Sealed: msgIds whose first copy arrived with ttl 1 from a relay (true until a copy with ttl to spare is relayed). */
    private val lowTTLFirstCopies = ExpiringStore<Waiting>(LOW_TTL_CAPACITY, LOW_TTL_MAX_AGE_SECONDS)

    private class Waiting(var value: Boolean)

    /** Each direct neighbour's own neighbours, from its latest presence, when heard, and the presence's origin timestamp. */
    private class Coverage(val nodes: Set<NodeId>, val heardAt: Double, val sentMillis: ULong)

    private val coverage = HashMap<NodeId, Coverage>()
    private val reachability = ReachabilityView(monotonicSeconds)

    /** A link-up presence is scheduled; further link-ups share it. */
    private var linkUpPresencePending = false
    private val roster = Roster(nodeId)

    /** What the last `RosterChanged` showed, to suppress no-op events. */
    private var publishedRoster: List<RosterSignature> = emptyList()

    /** Reliable envelopes to replay, by msgId, with who is known to hold them. Aged by origin timestamp. */
    private val replayStore = ExpiringStore<StoredFrame>(RELIABLE_CAPACITY, RELIABLE_MAX_ORIGIN_AGE_SECONDS)

    /** Each link's hello retry task, cancelled on linkDown, a new linkUp, or stop. */
    private val helloRetryTasks = HashMap<LinkId, Job>()

    /** Links whose retry task runs and whose peer hasn't confirmed them, by generation. */
    private val deferCatchUps = HashMap<LinkId, ULong>()

    /** Links whose retry task is still in its 1 s round, by generation. */
    private val inHelloRound = HashMap<LinkId, ULong>()

    /** Authentic hellos heard on each link. */
    private val peerHellos = HashMap<LinkId, Int>()

    /** A hello was answered while catch-ups were deferred: one is due when the deferral ends, by generation. */
    private val catchUpDue = HashMap<LinkId, ULong>()

    /** The link generation each running catch-up replay serves. */
    private val replaying = HashMap<LinkId, ULong>()

    /** A hello was answered during that link's running catch-up: it runs again when it ends, for this generation. */
    private val replayAgain = HashMap<LinkId, ULong>()

    /** Our hello on each link, so that link's replay can follow it. */
    private val hellos = HashMap<LinkId, Job>()

    /** Our ACKs not yet sent, by destination. */
    private val pendingAcks = HashMap<AckRoute, AckBatch>()

    /** Our own reliable messages awaiting ACKs, by msgId. */
    private val sentReliable = ExpiringStore<DeliveryTracking>(RELIABLE_CAPACITY, RELIABLE_RETENTION_SECONDS)

    /** Set by the first `run()`: `transport.events` is single-consumer. */
    private var running = false

    /** Wall-clock time of the last presence period, for [tickPresenceIfDue]. */
    private var lastPresenceTickMillis: Long? = null

    /** Origin timestamp of the newest presence heard from each node. */
    private val presenceMillis = HashMap<NodeId, ULong>()

    /** Frames dropped for failing envelope or payload decoding. */
    @Volatile var droppedFrames = 0
        private set

    /** Sealed hellos that opened but didn't verify their link. */
    @Volatile var rejectedHellos = 0
        private set

    /** Hellos resent by a link's retry task. */
    @Volatile var helloRetries = 0
        private set

    /** Catch-up replays started (each link's first, and re-runs). */
    @Volatile internal var catchUpsStarted = 0
        private set

    /** Hellos sent back for a hello on an already-verified link. */
    @Volatile var helloAnswersSent = 0
        private set

    /** Frames other than hello that arrived on a not-yet-verified link and were ignored. */
    @Volatile var unverifiedFrames = 0
        private set

    /** Authentic frames dropped for their origin timestamp. */
    @Volatile var staleFrames = 0
        private set

    /** Frames whose payload didn't open, by reason (sealed messengers only). Replaced, never mutated in place. */
    @Volatile var sealFailures: Map<PayloadSealError, Int> = emptyMap()
        private set

    /** Frames taken off the transport so far. */
    @Volatile var framesHandled = 0
        private set

    /** Transport events (link changes and frames) taken off so far. */
    @Volatile var eventsHandled = 0
        private set

    private val pending = AtomicInteger()

    /** Relay, hello, presence, ACK and replay tasks spawned but not yet finished, plus broadcasts in progress. */
    val pendingTasks: Int get() = pending.get()

    /** `run()` returned and the messenger's own scope is cancelled: nothing of it keeps running. */
    internal val isStopped: Boolean get() = job.isCancelled

    /** msgIds currently claimed for [link]'s peer (see `replayClaims`). */
    internal suspend fun replayClaimCount(link: LinkId): Int = withContext(dispatcher) { replayClaims[link]?.size ?: 0 }

    /**
     * Whether [node] would be cut off from us if our direct link to it were
     * the one to go: true unless [node] is a direct neighbour or in the
     * roster, *and* another direct neighbour's fresh presence lists it.
     * Lock-backed, so a radio can ask from its own thread. Errs towards true.
     */
    fun isSolePath(node: NodeId): Boolean = reachability.isSolePath(node)

    /** Whether we hold a verified direct link to [node]. Lock-backed like [isSolePath]. */
    fun isVerified(node: NodeId): Boolean = reachability.isLinked(node)

    /**
     * Consumes transport events until the transport stops, then closes
     * [events]. Also drives the presence timer for exactly that long. Call
     * once, from a long-lived coroutine.
     *
     * To end it, stop the transport; never cancel the coroutine running
     * `run()`. Stopping lets the loop drain what the radio already delivered
     * and close [events]; cancelling it skips that, the way an iOS app never
     * cancels `Messenger.run()` either.
     */
    suspend fun run() {
        withContext(dispatcher) {
            if (running) return@withContext
            running = true
            // The timer's first period starts now: no presence on the very first event.
            if (lastPresenceTickMillis == null) lastPresenceTickMillis = wallClockMillis()
            val timer = if (runsPresenceTimer) {
                scope.launch {
                    while (true) {
                        delay(presenceInterval)
                        // Skips a period only if a wake (`handle`) ran one in the
                        // last half of it, so the gap stays under 1.5 periods.
                        tickPresenceIfDue(presenceInterval / 2)
                    }
                }
            } else {
                null
            }
            try {
                var drained = 0
                for (event in transport.events) {
                    handle(event)
                    // A long burst of buffered events (a catch-up arriving) must
                    // not starve the relays and ACKs it spawns: let them in
                    // every so often, as Swift's actor hop on each event does.
                    if (++drained % EVENTS_PER_YIELD == 0) yield()
                }
            } finally {
                stopped = true
                timer?.cancel()
                helloRetryTasks.values.forEach { it.cancel() }
                helloRetryTasks.clear()
                out.close()
                job.cancel()
            }
        }
    }

    suspend fun currentPeers(): List<Peer> = withContext(dispatcher) { currentPeersNow() }

    private fun currentPeersNow(): List<Peer> = order.mapNotNull { peers[it] }

    /** The roster as of now (same content `RosterChanged` would carry). */
    suspend fun currentRoster(): List<RosterEntry> = withContext(dispatcher) { roster.entries(monotonicSeconds()) }

    /** Apply a committed operator name on the same actor without changing identity or transport. */
    suspend fun updateDisplayName(name:String):Boolean = withContext(dispatcher) {
        if(stopped||displayName==name)return@withContext false
        displayName=name
        if(running)broadcastPresence()
        true
    }

    /**
     * One presence period: sweeps the roster (publishing ageing bars and
     * losses), then floods our presence. `run()` calls it every presence
     * interval; tests call it directly.
     */
    suspend fun tickPresence() {
        withContext(dispatcher) {
            lastPresenceTickMillis = wallClockMillis()
            roster.sweep(monotonicSeconds())
            publishRosterIfChanged()
            broadcastPresence()
        }
    }

    /**
     * Runs a presence period unless one ran within the last presence
     * interval; returns whether it did. With the timer running, `run()` does
     * this on every transport event (a wake), so a phone suspended between
     * radio events keeps the neighbours' cadence.
     */
    suspend fun tickPresenceIfDue(): Boolean = tickPresenceIfDue(presenceInterval)

    private suspend fun tickPresenceIfDue(within: Long): Boolean = withContext(dispatcher) {
        if (!presenceDue(within)) return@withContext false
        tickPresence()
        true
    }

    /** No presence period ran in the last [within] ms (or the clock went back). */
    private fun presenceDue(within: Long): Boolean {
        val last = lastPresenceTickMillis ?: return true
        val now = wallClockMillis()
        if (now < last) return true
        return now - last >= within
    }

    /**
     * Sends one message, with [DEFAULT_TTL], to every live link. A reliable
     * type is tracked for ACKs before it goes out, so no ACK can arrive ahead
     * of its tracking entry. Throws [EnvelopeEncodeException] for a payload
     * over [maxPayload].
     */
    suspend fun broadcast(type: MessageType, payload: ByteArray): BroadcastResult =
        // NonCancellable: a caller cancelled mid-send (a ViewModel going away)
        // must not cut a frame off on the air or skip the holder bookkeeping;
        // Swift's broadcast never cancels its sends either. (Not `scope.async`:
        // once `run()` has ended that scope runs nothing, and a broadcast racing
        // the stop would fail with a cancellation instead of "not delivered".)
        withContext(dispatcher + NonCancellable) {
        // Counted like a spawned task while it sends.
        pending.incrementAndGet()
        try {
            if (payload.size > maxPayload) {
                throw EnvelopeEncodeException(Envelope.EncodeError.PayloadTooLarge(payload.size))
            }
            val envelope = sealed(
                Envelope(
                    type = type, ttl = DEFAULT_TTL, msgId = randomMsgId(), senderId = nodeId,
                    timestampMillis = wallClockMillis().toULong(), payload = payload,
                ),
            )
            val frame = envelope.encoded()
            val now = monotonicSeconds()
            dedup.insertIfNew(envelope.msgId, now)
            if (type.isReliable) {
                reliableDedup.insertIfNew(envelope.msgId, now)
                track(envelope.msgId, now)
                // Stored sealed, exactly as sent: replays forward these bytes.
                store(envelope, mutableSetOf(nodeId), now, age = 0.0)
            }
            val targets = order.toList()
            // A failed link is reported via the count, never retried.
            val delivered = send(frame, targets)
            if (type.isReliable) addHolders(envelope.msgId, delivered, sent = true)
            BroadcastResult(envelope.msgId, targets.size, delivered.size)
        } finally {
            pending.decrementAndGet()
        }
    }

    /** [envelope] as it goes on the air: its payload sealed against its own final header when we have a sealer. */
    private fun sealed(envelope: Envelope): RawEnvelope {
        val raw = RawEnvelope(envelope)
        val sealer = sealer ?: return raw
        val header = raw.header(envelope.payload.size + sealer.overhead)
        return raw.copy(payload = sealer.seal(envelope.payload, header))
    }

    /** Sends [frame] to every link in [links] at once; returns the links that took it. */
    private suspend fun send(frame: ByteArray, links: List<LinkId>): List<LinkId> = coroutineScope {
        links.map { link -> async { if (attempt { transport.send(frame, link) }) link else null } }
            .awaitAll()
            .filterNotNull()
    }

    // Inbound

    private fun handle(event: TransportEvent) {
        eventsHandled += 1
        // A wake (see `tickPresenceIfDue`): off the event path, so a slow send
        // can't hold up the frames behind it.
        if (runsPresenceTimer && !stopped && presenceDue(presenceInterval)) {
            lastPresenceTickMillis = wallClockMillis()
            counted { tickPresence() }
        }
        when (event) {
            is TransportEvent.LinkUp -> linkUp(event.info)
            is TransportEvent.LinkDown -> linkDown(event.id)
            is TransportEvent.Frame -> {
                framesHandled += 1
                receive(event.bytes, event.link)
            }
        }
    }

    private fun linkUp(info: LinkInfo) {
        lastGeneration += 1u
        linkGenerations[info.id] = lastGeneration
        replayClaims.remove(info.id)
        peerConfirmed.remove(info.id)
        helloRetryTasks.remove(info.id)?.cancel()
        replayAgain.remove(info.id)
        deferCatchUps.remove(info.id)
        catchUpDue.remove(info.id)
        inHelloRound.remove(info.id)
        peerHellos.remove(info.id)
        if (sealer != null) {
            // Sealed: the radio's name for the peer is only a claim. The link
            // joins `peers` when that node's hello opens on it.
            if (peers.remove(info.id) != null) {
                order.removeAll { it == info.id }
                publishPeers()
                syncReachability()
            }
            unverified[info.id] = info.peer
        } else {
            if (peers[info.id] == null) order += info.id
            // Known at link-up when the radio names its peer, so ACK routing,
            // originator skip and holder tracking work before any hello.
            peers[info.id] = Peer(info.id, nodeId = info.peer)
            publishPeers()
            syncReachability()
            scheduleTopologyPresence()
        }
        // Fire-and-forget: awaiting it inline would stall every inbound frame
        // behind this link's backpressure. A sealed hello is addressed to the
        // radio's peer; with none named we can't address one yet.
        if (sealer == null || info.peer != null) {
            hellos[info.id] = counted { sendHello(info.id, info.peer) }
        }
        EntercomLog.messenger.notice("linkUp ${info.id} peer ${info.peer?.toString() ?: "?"}")
        val helloRetry = helloRetry
        if (sealer != null && helloRetry != null && info.peer != null) {
            startHelloRetry(info.id, info.peer, helloRetry)
        }
    }

    private fun linkDown(id: LinkId) {
        EntercomLog.messenger.notice("linkDown $id")
        helloAnswers.remove(id)
        replayClaims.remove(id)
        peerConfirmed.remove(id)
        helloRetryTasks.remove(id)?.cancel()
        replayAgain.remove(id)
        replaying.remove(id)
        deferCatchUps.remove(id)
        catchUpDue.remove(id)
        inHelloRound.remove(id)
        peerHellos.remove(id)
        if (unverified.containsKey(id)) {
            unverified.remove(id)
            linkGenerations.remove(id)
            hellos.remove(id)
            return
        }
        val peer = peers.remove(id) ?: return
        linkGenerations.remove(id)
        hellos.remove(id)
        order.removeAll { it == id }
        // What that neighbour said about its links may be stale by the time it
        // is back; wait for its next presence.
        val node = peer.nodeId
        if (node != null && peers.values.none { it.nodeId == node }) coverage.remove(node)
        publishPeers()
        syncReachability()
        // Our neighbours may be skipping that node on our behalf: tell them.
        scheduleTopologyPresence()
    }

    private fun receive(data: ByteArray, link: LinkId) {
        // Header-only decode, so types added by newer builds still relay.
        val raw = try {
            Envelope.decodeHeader(data)
        } catch (_: EnvelopeDecodeException) {
            droppedFrames += 1
            return
        }
        // A frame on a link that isn't up is ignored before the dedup insert,
        // so it can't suppress a later valid copy, and isn't a decode failure.
        val pendingLink = unverified.containsKey(link)
        if (peers[link] == null && !pendingLink) return
        if (raw.senderId == nodeId) return
        // An unverified link may only say hello: anything else on it is
        // ignored before it is opened or deduplicated.
        if (pendingLink && raw.rawType != MessageType.HELLO.raw) {
            unverifiedFrames += 1
            return
        }
        // Opened before anything else sees it: a frame that fails touches
        // neither dedup nor arrivals nor the roster, and is never relayed.
        // `raw` keeps the sealed bytes for relaying and storing.
        val sealer = sealer
        val payload = if (sealer != null) {
            try {
                sealer.open(raw.payload, data.copyOf(Envelope.HEADER_SIZE), wallClockMillis())
            } catch (e: PayloadSealException) {
                sealFailures = sealFailures + (e.error to (sealFailures[e.error] ?: 0) + 1)
                if (e.error == PayloadSealError.STALE) staleFrames += 1
                return
            }
        } else {
            raw.payload
        }
        // Authentic and not a hello: the peer has verified this link.
        if (raw.rawType != MessageType.HELLO.raw && peerConfirmed.add(link)) {
            stopDeferringCatchUps(link)
        }
        val now = monotonicSeconds()
        val reliable = MessageType.fromRaw(raw.rawType)?.isReliable == true
        val originAge = originAge(raw)
        // A dead reliable message is dropped outright. Sealed, a non-reliable
        // frame past the live window is a replay (or from a clock far off).
        // Unsealed, timestamps prove nothing, so M2 behaviour stays.
        if (if (reliable) originAge > RELIABLE_MAX_ORIGIN_AGE_SECONDS else sealer != null && originAge > liveWindow) {
            staleFrames += 1
            return
        }
        // Replayed or long-carried copies say nothing about where (or whether)
        // their sender is now: the roster ignores them.
        val live = !raw.isReplayed && originAge <= liveWindow
        val hops = hops(raw)
        // Every copy, duplicates included, marks its link as already served.
        arrivals.record(raw.msgId, link, now)
        // Dedup is also what stops relay loops: each node relays a msgId once.
        if (!isNew(raw, reliable, now)) {
            // A duplicate may have come a shorter way; the roster keeps the minimum.
            if (live) heard(raw.senderId, null, hops, now)
            // Whoever sent us a copy holds it.
            if (reliable) addHolders(raw.msgId, listOf(link))
            // Our first copy came with ttl 1 from someone other than its
            // originator — possibly lowered on purpose to stop us relaying:
            // the first copy with ttl to spare is relayed after all (once).
            if (raw.ttl > 1u &&
                lowTTLFirstCopies.modify(raw.msgId, now) { waiting -> waiting.value.also { waiting.value = false } } == true
            ) {
                replayStore.modify(raw.msgId, now) { it.envelope = it.envelope.copy(ttl = maxOf(it.envelope.ttl, raw.ttl)) }
                relay(raw, link)
            }
            return
        }
        // Sealed: ttl isn't authenticated, so anyone holding a copy could hand
        // it to us with ttl 1 before the genuine one arrives. Remember such a
        // first copy, unless its originator is the verified peer on this link
        // (direct ACKs go out with ttl 1). Hellos are never relayed.
        if (sealer != null && raw.ttl <= 1u && peers[link]?.nodeId != raw.senderId &&
            raw.rawType != MessageType.HELLO.raw
        ) {
            lowTTLFirstCopies.insert(raw.msgId, Waiting(true), now)
        }

        // Unsealed, `payload` is `raw`'s own array, which is stored and relayed:
        // hand the app a copy it can't change them through.
        val envelope = Envelope.from(raw.copy(payload = if (sealer == null) payload.copyOf() else payload))
        if (envelope == null) {
            // A type from a newer build: heard and relayed, never delivered,
            // and not a decode failure.
            if (live) heard(raw.senderId, null, hops, now)
            relay(raw, link)
            return
        }

        when (envelope.type) {
            MessageType.HELLO -> {
                receiveHello(envelope, link, now)
                return // never forwarded
            }
            MessageType.PRESENCE -> {
                val presence = try {
                    Presence.decode(envelope.payload)
                } catch (_: PayloadException) {
                    droppedFrames += 1
                    return
                }
                // Presences can arrive out of order, or be authentic ones
                // replayed later: only one at least as new as the newest heard
                // from its sender says anything. It is still relayed.
                val sender = envelope.senderId
                if (envelope.timestampMillis >= (presenceMillis[sender] ?: 0uL)) {
                    notePresence(sender, envelope.timestampMillis)
                    if (live) heard(sender, presence.name, hops, now)
                    // Only a direct neighbour's list matters: copies arrive from neighbours.
                    if (peers.values.any { it.nodeId == sender } &&
                        envelope.timestampMillis >= (coverage[sender]?.sentMillis ?: 0uL)
                    ) {
                        val neighbours = presence.neighbours
                        if (neighbours == null) {
                            coverage.remove(sender)
                        } else {
                            coverage[sender] = Coverage(neighbours.toSet(), now, envelope.timestampMillis)
                        }
                        syncReachability()
                    }
                }
            }
            MessageType.VOICE_CLIP, MessageType.PRESET, MessageType.LOOP_CONFIG, MessageType.LOOP_END -> {
                if (live) heard(envelope.senderId, null, hops, now)
                val from = peers[link] ?: Peer(link, nodeId = envelope.senderId)
                out.trySend(MessengerEvent.Received(envelope, from))
                if (envelope.type.isReliable) {
                    val holders = mutableSetOf(raw.senderId)
                    peers[link]?.nodeId?.let { holders += it }
                    store(raw, holders, now, originAge)
                    queueAck(raw)
                }
            }
            MessageType.ACK -> {
                val acked = try {
                    Ack.decode(envelope.payload)
                } catch (_: PayloadException) {
                    droppedFrames += 1
                    return
                }
                if (live) heard(envelope.senderId, null, hops, now)
                for (msgId in acked) {
                    // A no-op for msgIds that aren't ours.
                    recordAck(msgId, envelope.senderId, now)
                    // Whoever acks a message has it: no need to replay it there.
                    replayStore.modify(msgId, now) { it.holders += envelope.senderId }
                }
            }
        }
        relay(raw, link)
    }

    /** The hello branch of `receive`. */
    private fun receiveHello(envelope: Envelope, link: LinkId, now: Double) {
        val node: NodeId
        val name: String
        var answered = false // a hello on a link already verified for its node
        if (sealer != null) {
            val hello = try {
                Hello.decodeBound(envelope.payload)
            } catch (_: PayloadException) {
                droppedFrames += 1
                return
            }
            // Authentic (it opened) and fresh (freshness, dedup) — and it must
            // be addressed to us, from the node the link claims.
            val claimed = if (unverified.containsKey(link)) unverified[link] else peers[link]?.nodeId
            if (hello.recipient != nodeId || (claimed != null && claimed != envelope.senderId)) {
                rejectedHellos += 1
                return
            }
            node = envelope.senderId
            name = hello.name
            peerHellos[link] = (peerHellos[link] ?: 0) + 1
            answered = peers[link]?.nodeId == node && !unverified.containsKey(link)
            if (answered) answerHello(link, node, now)
            if (unverified.containsKey(link)) {
                val radioNamed = unverified.remove(link)
                EntercomLog.messenger.notice("verified $link node $node")
                order += link
                if (radioNamed == null) {
                    // We couldn't address our hello at link-up; now we can.
                    hellos[link] = counted { sendHello(link, node) }
                    // And resend it (back-off) until the peer confirms.
                    helloRetry?.let { startHelloRetry(link, node, it) }
                }
                scheduleTopologyPresence()
            }
            peers[link] = Peer(link, nodeId = node, name = name)
        } else {
            val decoded = try {
                Hello.decode(envelope.payload)
            } catch (_: PayloadException) {
                null
            }
            val peer = peers[link]
            if (decoded == null || peer == null) {
                droppedFrames += 1
                return
            }
            // The radio's own handshake outranks a claim inside a frame: a link
            // the transport identified keeps that identity.
            node = peer.nodeId ?: envelope.senderId
            name = decoded
            peers[link] = peer.copy(nodeId = node, name = name)
        }
        publishPeers()
        syncReachability()
        // Link-local by definition (sent with ttl 1), so always one hop.
        roster.heard(envelope.senderId, name, 1, now)
        publishRosterIfChanged()
        // Answered while deferring: `answerHello` marked the catch-up due.
        val deferring = deferCatchUps[link]?.let { it == linkGenerations[link] } ?: false
        if (!(answered && deferring)) startReplay(link, node, now)
    }

    /**
     * Raises [node]'s presence high-water mark. Bounded: past a few times the
     * roster's size, marks of nodes no longer in the roster go.
     */
    private fun notePresence(node: NodeId, millis: ULong) {
        presenceMillis[node] = millis
        if (presenceMillis.size <= 4 * Roster.MAX_ENTRIES) return
        val current = roster.entries(monotonicSeconds()).map { it.nodeId }.toSet()
        presenceMillis.keys.retainAll { it in current || it == node }
    }

    private fun heard(node: NodeId, name: String?, hops: Int, now: Double) {
        roster.heard(node, name, hops, now)
        publishRosterIfChanged()
    }

    /**
     * First sighting of [raw]'s msgId? Reliable messages must also be new to
     * `reliableDedup` and not already in the replay store: the shared dedup
     * can forget a msgId while we still hold it.
     */
    private fun isNew(raw: RawEnvelope, reliable: Boolean, now: Double): Boolean {
        val shared = dedup.insertIfNew(raw.msgId, now)
        if (!reliable) return shared
        val longLived = reliableDedup.insertIfNew(raw.msgId, now)
        return shared && longLived && !replayStore.contains(raw.msgId, now)
    }

    /** Seconds since [raw] was sent, by its origin timestamp and our wall clock; 0 for a timestamp ahead of ours. */
    private fun originAge(raw: RawEnvelope): Double {
        val wallNow = wallClockMillis().toULong()
        if (wallNow <= raw.timestampMillis) return 0.0
        return (wallNow - raw.timestampMillis).toDouble() / 1000
    }

    /** Hops [raw] travelled: 1 if its sender is one of our direct peers, else from its remaining ttl. */
    private fun hops(raw: RawEnvelope): Int {
        if (peers.values.any { it.nodeId == raw.senderId }) return 1
        return hops(raw.ttl)
    }

    // Relay

    /**
     * Schedules the relay of a new [envelope], whose first copy came in on
     * [link], unchanged but for ttl − 1, by the rule in the class doc.
     */
    private fun relay(envelope: RawEnvelope, link: LinkId) {
        if (envelope.ttl <= 1u) return
        val frame = try {
            relayCopy(envelope).encoded()
        } catch (_: EnvelopeEncodeException) {
            return
        }
        val msgId = envelope.msgId
        val sender = envelope.senderId
        // A replay was sent to us alone: its sender covered no one else.
        val upstream = if (envelope.isReplayed) null else peers[link]?.nodeId
        val delay = relayDelay()
        // Fire-and-forget: inbound handling must not wait on any link's backpressure.
        counted {
            if (delay > 0) delay(delay)
            finishRelay(msgId, sender, upstream, frame)
        }
    }

    /**
     * After the relay wait: sends to the live links that still lack the
     * message. Targets (and the upstream's coverage) are read now.
     */
    private suspend fun finishRelay(msgId: ULong, sender: NodeId, upstream: NodeId?, frame: ByteArray) {
        val served = arrivals.links(msgId)
        // Symmetric: a node counts as covered by the upstream only if its own
        // fresh list names the upstream too.
        val covered = upstream?.let { up -> coverage(of = up).filter { up in coverage(of = it) }.toSet() } ?: emptySet()
        val targets = order.filter { link ->
            if (link in served) return@filter false
            val node = peers[link]?.nodeId ?: return@filter true // unknown: never skipped
            node != sender && node !in covered
        }
        // Best-effort: a failed hop is neither retried nor reported.
        val delivered = send(frame, targets)
        addHolders(msgId, delivered, sent = true)
    }

    /** The nodes [of] is known to relay to, if its list is fresh. */
    private fun coverage(of: NodeId): Set<NodeId> {
        val entry = coverage[of] ?: return emptySet()
        if (monotonicSeconds() - entry.heardAt > Roster.MAX_AGE) return emptySet()
        return entry.nodes
    }

    /** Swift's `pendingTasks += 1; Task { …; taskFinished() }`: counted until the task completes, however it ends. */
    private fun counted(block: suspend CoroutineScope.() -> Unit): Job {
        pending.incrementAndGet()
        // `invokeOnCompletion`, not `finally`: a task launched on a cancelled
        // scope never runs its body, but still completes.
        return scope.launch(block = block).also { task -> task.invokeOnCompletion { pending.decrementAndGet() } }
    }

    // Reliable delivery

    /** Who should and who did confirm one of our reliable messages. */
    private class DeliveryTracking(val expected: MutableSet<NodeId>, val acked: MutableSet<NodeId> = mutableSetOf())

    /** Starts tracking our reliable message [msgId], expecting every member heard within the last minute. */
    private fun track(msgId: ULong, now: Double) {
        val expected = roster.entries(now).filter { it.segments(now) >= EXPECTED_MIN_SEGMENTS }.map { it.nodeId }.toMutableSet()
        sentReliable.insert(msgId, DeliveryTracking(expected), now)
        out.trySend(MessengerEvent.Delivery(msgId, 0, expected.size))
    }

    /** Counts [acker]'s ACK of [msgId] if that is our tracked message and this member hasn't acked it before. */
    private fun recordAck(msgId: ULong, acker: NodeId, now: Double) {
        val counts = sentReliable.modify(msgId, now) { tracking ->
            if (!tracking.acked.add(acker)) return@modify null
            tracking.expected += acker
            tracking.acked.size to tracking.expected.size
        } ?: return
        out.trySend(MessengerEvent.Delivery(msgId, counts.first, counts.second))
    }

    /** A stored reliable envelope and the nodes known to hold it. */
    private class StoredFrame(var envelope: RawEnvelope, val holders: MutableSet<NodeId>)

    /** Keeps a reliable envelope for replay, as it arrived (first copy wins), [age] seconds old already. */
    private fun store(envelope: RawEnvelope, holders: MutableSet<NodeId>, now: Double, age: Double) {
        replayStore.insert(envelope.msgId, StoredFrame(envelope, holders), now, age)
    }

    /**
     * Records that the peers on [links] hold stored message [msgId]; a no-op
     * for anything not stored. [sent]: we sent it there. A peer that hasn't
     * shown it verified us may have dropped it, so the claim is remembered in
     * `replayClaims` for `answerHello` to undo.
     */
    private fun addHolders(msgId: ULong, links: List<LinkId>, sent: Boolean = false) {
        val nodes = links.mapNotNull { peers[it]?.nodeId }
        if (nodes.isEmpty()) return
        val stored = replayStore.modify(msgId, monotonicSeconds()) { it.holders.addAll(nodes) } != null
        if (sent && stored) {
            for (link in links) {
                if (link !in peerConfirmed && peers[link] != null) claim(msgId, link)
            }
        }
    }

    /**
     * [peer]'s hello arrived on [link]: replays to it every stored message it
     * isn't known to hold.
     */
    private fun startReplay(link: LinkId, peer: NodeId, now: Double) {
        val generation = linkGenerations[link] ?: return
        if (isReplaying(link)) return
        // Snapshot now, newest first: the catch-up is what we held when the peer said hello.
        val msgIds = replayStore.newestFirst(now).filter { peer !in it.holders }.map { it.envelope.msgId }
        if (msgIds.isEmpty()) return
        val hello = hellos[link]
        replaying[link] = generation
        replayAgain.remove(link) // this catch-up covers any queued or due one
        catchUpDue.remove(link)
        catchUpsStarted += 1
        counted {
            hello?.join() // our hello goes first: the peer learns who we are before the catch-up
            replay(msgIds, link, peer, generation)
            catchUpEnded(link, peer, generation)
        }
    }

    /** A catch-up to [link] ended: if a hello was answered meanwhile, run it again for what the peer still lacks. */
    private fun catchUpEnded(link: LinkId, peer: NodeId, generation: ULong) {
        if (replaying[link] == generation) replaying.remove(link)
        if (replayAgain.remove(link) != generation || linkGenerations[link] != generation || peers[link]?.nodeId != peer) return
        startReplay(link, peer, monotonicSeconds())
    }

    /** A catch-up replay to this incarnation of [link] is still running. */
    private fun isReplaying(link: LinkId): Boolean {
        val generation = replaying[link] ?: return false
        return generation == linkGenerations[link]
    }

    /**
     * Sends the stored messages [msgIds] to [link] alone, the replay pacing
     * apart, as relays flagged as replayed, skipping those whose ttl would
     * reach 0, that have expired or that [peer] has since been found to hold.
     * Stops once this incarnation of the link ([generation]) is gone.
     */
    private suspend fun replay(msgIds: List<ULong>, link: LinkId, peer: NodeId, generation: ULong) {
        var sentAny = false
        for (msgId in msgIds) {
            if (linkGenerations[link] != generation) return
            // Claim it for `peer` before sending (the send suspends), so
            // nothing else replays it there meanwhile.
            val envelope = replayStore.modify(msgId, monotonicSeconds()) { stored ->
                if (stored.envelope.ttl > 1u && stored.holders.add(peer)) stored.envelope else null
            }
            if (envelope == null || originAge(envelope) > RELIABLE_MAX_ORIGIN_AGE_SECONDS) continue
            claim(msgId, link)
            val frame = try {
                replayCopy(envelope).encoded()
            } catch (_: EnvelopeEncodeException) {
                continue
            }
            if (sentAny && replayPacing > 0) {
                delay(replayPacing)
                if (linkGenerations[link] != generation) {
                    replayStore.modify(msgId, monotonicSeconds()) { it.holders.remove(peer) }
                    replayClaims[link]?.remove(msgId)
                    return
                }
            }
            sentAny = true
            if (!attempt { transport.send(frame, link) }) {
                // Not delivered: let a later hello from this peer try again.
                replayStore.modify(msgId, monotonicSeconds()) { it.holders.remove(peer) }
                replayClaims[link]?.remove(msgId)
            }
        }
    }

    /** Where one of our ACKs goes: straight to the acked message's originator when it is a direct peer, else into the flood. */
    private sealed interface AckRoute {
        data class Direct(val link: LinkId) : AckRoute

        data object Flood : AckRoute
    }

    /** [ttl]: the flood ttl, the largest any member needs (for a direct batch, used only if the link is gone). */
    private class AckBatch(val msgIds: MutableList<ULong>, var ttl: UByte)

    /**
     * Queues our ACK of the reliable message [raw]. A direct peer gets it
     * over its own link with ttl 1; otherwise it floods with ttl = hops the
     * message travelled + 1 (capped at [DEFAULT_TTL]). ACKs to one
     * destination within the window (+ jitter) of the first share envelopes.
     */
    private fun queueAck(raw: RawEnvelope) {
        val route: AckRoute = order.firstOrNull { peers[it]?.nodeId == raw.senderId }?.let { AckRoute.Direct(it) } ?: AckRoute.Flood
        val ttl = minOf(hops(raw.ttl) + 1, DEFAULT_TTL.toInt()).toUByte()
        val batch = pendingAcks[route]
        if (batch != null) {
            batch.msgIds += raw.msgId
            batch.ttl = maxOf(batch.ttl, ttl)
            return
        }
        pendingAcks[route] = AckBatch(mutableListOf(raw.msgId), ttl)
        val wait = ackWindow + ackJitter()
        // Fire-and-forget, like relays.
        counted {
            if (wait > 0) delay(wait)
            flushAcks(route)
        }
    }

    private suspend fun flushAcks(route: AckRoute) {
        val batch = pendingAcks.remove(route) ?: return
        var targets = order.toList()
        var ttl = batch.ttl
        if (route is AckRoute.Direct && peers[route.link] != null) {
            targets = listOf(route.link)
            ttl = 1u
        }
        for (chunk in batch.msgIds.chunked(Ack.MAX_IDS)) {
            val envelope: RawEnvelope
            val frame: ByteArray
            try {
                envelope = sealed(
                    Envelope(
                        type = MessageType.ACK, ttl = ttl, msgId = randomMsgId(), senderId = nodeId,
                        timestampMillis = wallClockMillis().toULong(), payload = Ack.payload(chunk),
                    ),
                )
                frame = envelope.encoded()
            } catch (_: Exception) {
                continue
            }
            dedup.insertIfNew(envelope.msgId, monotonicSeconds())
            send(frame, targets)
        }
    }

    // Hello, presence, roster

    /**
     * Resends our hello on [link] (this incarnation) by [helloRetryWaits]
     * while it is unverified, or verified but not confirmed by its peer
     * (back-off waits only). The loop ends once the messenger stopped, the
     * task is cancelled, or a resend says it is done.
     */
    private fun startHelloRetry(link: LinkId, recipient: NodeId, interval: Long) {
        val generation = linkGenerations[link] ?: return
        val waits = helloRetryWaits(interval)
        helloRetryTasks[link]?.cancel()
        deferCatchUps[link] = generation
        inHelloRound[link] = generation
        helloRetryTasks[link] = counted {
            var elapsed = 0L
            for ((index, wait) in waits.withIndex()) {
                delay(wait) // cancellation throws here
                elapsed += wait
                if (!resendHello(link, recipient, generation, backoff = index >= HELLO_ATTEMPTS - 1)) return@counted
            }
            helloRetriesEnded(link, elapsed, generation)
        }
    }

    /** [link]'s retry task sent its last resend, [elapsed] ms after it started. */
    private fun helloRetriesEnded(link: LinkId, elapsed: Long, generation: ULong) {
        EntercomLog.messenger.notice("hello gave up $link after ${elapsed / 1000.0} seconds")
        if (linkGenerations[link] == generation) {
            helloRetryTasks.remove(link)
            stopDeferringCatchUps(link)
        }
    }

    /**
     * One retry: false once the link is gone, we stopped, or it is verified
     * and its peer has shown it verified us. A verified but unconfirmed link
     * gets our hello only on back-off waits.
     */
    private suspend fun resendHello(link: LinkId, recipient: NodeId, generation: ULong, backoff: Boolean): Boolean {
        if (stopped || linkGenerations[link] != generation) return false
        if (backoff) inHelloRound.remove(link)
        val verified = !unverified.containsKey(link)
        if (verified) {
            if (peers[link] == null || link in peerConfirmed) {
                helloRetryTasks.remove(link) // confirmed: this task is done
                stopDeferringCatchUps(link)
                return false
            }
            if (!backoff) return true
        }
        helloRetries += 1
        val node = peers[link]?.nodeId
        if (!verified || node == null) {
            sendHello(link, recipient)
            return true
        }
        // Verified but unconfirmed this long: the peer hasn't verified us, so it
        // dropped what we sent. As for an answer: undo its claims, and the
        // catch-up follows this hello (or re-runs after the current one).
        val now = monotonicSeconds()
        peerDroppedOurFrames(link, node, now)
        val previous = hellos[link]
        // Counted like every other hello task, so a retry task cancelled while
        // it waits here can't leave an uncounted send behind.
        val hello = counted {
            previous?.join()
            sendHello(link, recipient)
            if (linkGenerations[link] == generation) sendLinkPresence(link)
        }
        hellos[link] = hello
        startReplay(link, node, now)
        hello.join()
        return true
    }

    /**
     * [link]'s peer confirmed it, or its retry task ended: a catch-up
     * deferred meanwhile starts now, unless one is running (that one re-runs
     * when it ends).
     */
    private fun stopDeferringCatchUps(link: LinkId) {
        if (deferCatchUps.remove(link) == null) return
        val generation = linkGenerations[link] ?: return
        if (catchUpDue.remove(link) != generation) return
        val node = peers[link]?.nodeId ?: return
        if (isReplaying(link)) {
            replayAgain[link] = generation
        } else {
            startReplay(link, node, monotonicSeconds())
        }
    }

    /**
     * Records that [msgId], sent on [link], is claimed as held by its
     * unconfirmed peer. Only stored messages are claimed, so once the set
     * outgrows the store it is pruned to those still stored.
     */
    private fun claim(msgId: ULong, link: LinkId) {
        val claims = replayClaims.getOrPut(link) { HashSet() }
        claims += msgId
        if (claims.size <= RELIABLE_CAPACITY) return
        val now = monotonicSeconds()
        replayClaims[link] = claims.filterTo(HashSet()) { replayStore.contains(it, now) }
    }

    /**
     * The peer on verified [link] said hello again: it hasn't verified us.
     * Answer, at most once per [HELLO_ANSWER_INTERVAL_SECONDS]. It also
     * dropped what we replayed to it: those claims are undone, and the
     * catch-up that follows this hello sends them again — after our answer.
     */
    private fun answerHello(link: LinkId, node: NodeId, now: Double) {
        val last = helloAnswers[link]
        if (last != null && now - last < HELLO_ANSWER_INTERVAL_SECONDS) return
        helloAnswers[link] = now
        helloAnswersSent += 1
        val generation = linkGenerations[link]
        if (generation != null && deferCatchUps[link] == generation) {
            // Our retry task's next back-off resend, the peer confirming or the
            // task ending starts the catch-up (see `deferCatchUps`).
            peerDroppedOurFrames(link, node, now, rerun = false)
            catchUpDue[link] = generation
            if (inHelloRound[link] == generation) checkPeerGoesQuiet(link, generation)
        } else {
            peerDroppedOurFrames(link, node, now)
        }
        val previous = hellos[link]
        hellos[link] = counted {
            previous?.join()
            sendHello(link, node)
            if (linkGenerations[link] == generation) sendLinkPresence(link)
        }
    }

    /** After [HELLO_QUIET_INTERVAL_MS]: if [link]'s peer has said no hello since now, it has verified us. */
    private fun checkPeerGoesQuiet(link: LinkId, generation: ULong) {
        val heard = peerHellos[link] ?: 0
        counted {
            delay(HELLO_QUIET_INTERVAL_MS)
            peerWentQuiet(link, generation, heard)
        }
    }

    private fun peerWentQuiet(link: LinkId, generation: ULong, heard: Int) {
        if (linkGenerations[link] != generation || (peerHellos[link] ?: 0) != heard || catchUpDue[link] != generation) return
        val node = peers[link]?.nodeId ?: return
        catchUpDue.remove(link)
        if (isReplaying(link)) {
            replayAgain[link] = generation
        } else {
            startReplay(link, node, monotonicSeconds())
        }
    }

    /**
     * [node], on verified [link], hasn't verified us: it dropped what we sent
     * there. Its claims are undone; a catch-up still running carries on and
     * runs again once it ends.
     */
    private fun peerDroppedOurFrames(link: LinkId, node: NodeId, now: Double, rerun: Boolean = true) {
        for (msgId in replayClaims.remove(link) ?: emptySet<ULong>()) {
            replayStore.modify(msgId, now) { it.holders.remove(node) }
        }
        if (rerun && isReplaying(link)) {
            // Replaying means the link has this generation.
            replayAgain[link] = linkGenerations.getValue(link)
        }
    }

    /** Our presence with ttl 1 on [link] alone: right after a hello there, it lets a peer that hello verifies confirm the link at once. */
    private suspend fun sendLinkPresence(link: LinkId) {
        val neighbours = neighbourList()
        val envelope: RawEnvelope
        val frame: ByteArray
        try {
            envelope = sealed(
                Envelope(
                    type = MessageType.PRESENCE, ttl = 1u, msgId = randomMsgId(), senderId = nodeId,
                    timestampMillis = wallClockMillis().toULong(),
                    payload = Presence.payload(displayName, neighbours),
                ),
            )
            frame = envelope.encoded()
        } catch (_: Exception) {
            return
        }
        dedup.insertIfNew(envelope.msgId, monotonicSeconds())
        attempt { transport.send(frame, link) }
    }

    /** Sealed, the hello is addressed to [recipient]. */
    private suspend fun sendHello(link: LinkId, recipient: NodeId?) {
        val payload = if (sealer != null && recipient != null) {
            Hello.payload(displayName, recipient)
        } else {
            Hello.payload(displayName)
        }
        val frame = try {
            sealed(
                Envelope(
                    type = MessageType.HELLO, ttl = 1u, msgId = randomMsgId(), senderId = nodeId,
                    timestampMillis = wallClockMillis().toULong(), payload = payload,
                ),
            ).encoded()
        } catch (_: Exception) {
            return
        }
        try {
            transport.send(frame, link)
            EntercomLog.messenger.notice("hello sent $link")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            EntercomLog.messenger.notice("hello failed $link: $e")
        }
    }

    /**
     * Presence after a link comes up or goes down goes out once, the link-up
     * presence delay later, however many links changed meanwhile.
     */
    private fun scheduleTopologyPresence() {
        if (linkUpPresencePending) return
        linkUpPresencePending = true
        val delay = linkUpPresenceDelay
        counted {
            if (delay > 0) delay(delay)
            linkUpPresencePending = false
            broadcastPresence()
        }
    }

    /** Our direct (verified) neighbours, once each, in link order. */
    private fun neighbourList(): List<NodeId> {
        val neighbours = mutableListOf<NodeId>()
        for (link in order) {
            val node = peers[link]?.nodeId
            if (node != null && node !in neighbours) neighbours += node
        }
        return neighbours
    }

    private suspend fun broadcastPresence() {
        val neighbours = neighbourList()
        try {
            broadcast(MessageType.PRESENCE, Presence.payload(displayName, neighbours))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun publishPeers() {
        out.trySend(MessengerEvent.PeersChanged(currentPeersNow()))
    }

    /** The parts of an entry the UI shows. `lastHeard` alone changes on every presence. */
    private data class RosterSignature(val nodeId: NodeId, val name: String?, val hops: Int, val segments: Int)

    private fun publishRosterIfChanged() {
        val now = monotonicSeconds()
        val entries = roster.entries(now)
        val signature = entries.map { RosterSignature(it.nodeId, it.name, it.hops, it.segments(now)) }
        if (signature == publishedRoster) return
        publishedRoster = signature
        out.trySend(MessengerEvent.RosterChanged(entries))
        syncReachability()
    }

    private fun syncReachability() {
        val linked = peers.values.mapNotNull { it.nodeId }.toSet()
        reachability.update(
            known = publishedRoster.map { it.nodeId }.toSet() + linked,
            linked = linked,
            lists = coverage.mapValues { (_, c) -> c.nodes to c.heardAt },
        )
    }

    companion object {
        /** TTL on our own broadcasts; also the radius of the mesh in hops. */
        val DEFAULT_TTL: UByte = 8u

        /** How often presence is flooded (and the roster swept) by `run()`. */
        const val PRESENCE_INTERVAL_MS = 10_000L

        /** Bounds of the random wait before relaying a new message. */
        const val RELAY_DELAY_MIN_MS = 20L
        const val RELAY_DELAY_MAX_MS = 150L

        /** Wait between a link coming up and the (single, coalesced) presence it triggers. */
        const val DEFAULT_LINK_UP_PRESENCE_DELAY_MS = 1500L

        /** Gap between frames replayed to a newly linked neighbour. */
        const val DEFAULT_REPLAY_PACING_MS = 10L

        /** Gap between hello resends on an unverified link. */
        const val HELLO_RETRY_INTERVAL_MS = 1000L

        /** Hellos sent on an unverified link in all, the first included. */
        const val HELLO_ATTEMPTS = 10

        /** Longest back-off between hello resends once the 1 s round is over. */
        const val HELLO_BACKOFF_CAP_MS = 30_000L

        /** No hello resends on a link this long after it came up. */
        const val HELLO_GIVE_UP_MS = 120_000L

        /**
         * A peer silent this long after we answered its hello (in our 1 s
         * round) has verified us: longer than its 1 s retry gap and its first
         * back-off gap (2 s).
         */
        const val HELLO_QUIET_INTERVAL_MS = 2500L

        /** Least time between answers to hellos on one verified link. */
        const val HELLO_ANSWER_INTERVAL_SECONDS = 2.0

        /** How long ACKs are gathered (per destination) before going out together in one envelope. */
        const val DEFAULT_ACK_WINDOW_MS = 300L

        /** Upper bound of the random extra wait added to each ACK batch (lower bound 0). */
        const val ACK_JITTER_MAX_MS = 300L

        /** How long reliable messages are tracked for ACKs. */
        const val RELIABLE_RETENTION_SECONDS = 10.0 * 60

        /** Most reliable messages tracked at once; the oldest is dropped first. */
        const val RELIABLE_CAPACITY = 200

        /** How far apart two members' wall clocks may be before a reliable message's origin timestamp is held against it. */
        const val CLOCK_SKEW_ALLOWANCE_SECONDS = 30.0

        /** A reliable message older than this by its origin timestamp is dead. */
        const val RELIABLE_MAX_ORIGIN_AGE_SECONDS = RELIABLE_RETENTION_SECONDS + CLOCK_SKEW_ALLOWANCE_SECONDS

        /** The live window, by origin timestamp (default; injectable). */
        const val LIVE_MAX_ORIGIN_AGE_SECONDS = 2.0 * 60

        /** How long the shared dedup remembers a msgId: longer than a sealed frame stays openable. */
        const val DEDUP_RETENTION_SECONDS = 17.0 * 60

        /** Most msgIds the shared dedup holds. */
        const val DEDUP_CAPACITY = 16_384

        /** The reliable-only dedup: outlives every reliable message and the sealing window. */
        const val RELIABLE_DEDUP_RETENTION_SECONDS = 17.0 * 60
        const val RELIABLE_DEDUP_CAPACITY = 2048

        /** Members whose roster entry shows at least this many signal-age bars are expected to ACK. */
        const val EXPECTED_MIN_SEGMENTS = 2

        /** Sealed: ttl-1 first copies remembered, and for how long. */
        const val LOW_TTL_CAPACITY = 256
        const val LOW_TTL_MAX_AGE_SECONDS = 60.0

        /** Transport events `run()` handles back to back before it lets spawned tasks run. */
        internal const val EVENTS_PER_YIELD = 32

        private val rng = SecureRandom()

        private fun randomMsgId(): ULong = rng.nextLong().toULong()

        /** A uniformly random relay delay, ms. */
        fun randomRelayDelay(): Long = Random.nextLong(RELAY_DELAY_MIN_MS, RELAY_DELAY_MAX_MS + 1)

        /** A uniformly random ACK jitter, ms. */
        fun randomAckJitter(): Long = Random.nextLong(0, ACK_JITTER_MAX_MS + 1)

        /** Hops an envelope has travelled, from its remaining ttl: 1 = direct neighbour. Clamped to 1…[DEFAULT_TTL]. */
        fun hops(ttl: UByte): Int {
            val maxTTL = DEFAULT_TTL.toInt()
            return minOf(maxOf(maxTTL - ttl.toInt() + 1, 1), maxTTL)
        }

        /**
         * The waits between hello resends on one link: [HELLO_ATTEMPTS] − 1 of
         * [interval], then back-off from twice [interval], doubling up to
         * [HELLO_BACKOFF_CAP_MS], while the total stays within [HELLO_GIVE_UP_MS].
         */
        internal fun helloRetryWaits(interval: Long): List<Long> {
            val waits = MutableList(HELLO_ATTEMPTS - 1) { interval }
            var elapsed = interval * (HELLO_ATTEMPTS - 1)
            var wait = interval * 2
            while (wait > 0 && elapsed + wait <= HELLO_GIVE_UP_MS) {
                waits += wait
                elapsed += wait
                wait = minOf(wait * 2, maxOf(HELLO_BACKOFF_CAP_MS, interval))
            }
            return waits
        }

        /** The relayed copy of [raw]: ttl − 1 from a ttl capped at [DEFAULT_TTL]; nothing else changes. Needs ttl ≥ 1. */
        internal fun relayCopy(raw: RawEnvelope): RawEnvelope = raw.copy(ttl = (minOf(raw.ttl, DEFAULT_TTL) - 1u).toUByte())

        /** The replayed copy of a stored [raw]: a relay copy with [Envelope.REPLAYED_FLAG] set. */
        internal fun replayCopy(raw: RawEnvelope): RawEnvelope =
            relayCopy(raw).let { it.copy(flags = it.flags or Envelope.REPLAYED_FLAG) }

        /** Runs [send]; false if it threw (cancellation is rethrown, never swallowed). */
        private inline fun attempt(send: () -> Unit): Boolean = try {
            send()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * The part of a messenger's state that [Messenger.isSolePath] reads, copied
 * under a lock on every change so it can be read from any thread.
 */
internal class ReachabilityView(private val now: () -> Double) {
    private val lock = ReentrantLock()
    private var known: Set<NodeId> = emptySet()
    private var linked: Set<NodeId> = emptySet()
    private var lists: Map<NodeId, Pair<Set<NodeId>, Double>> = emptyMap()

    /**
     * [known]: nodes in the roster or directly linked. [lists]: each direct
     * neighbour's own neighbours, and when heard. [linked]: nodes behind our
     * direct (in a sealed loop: verified) links.
     */
    fun update(known: Set<NodeId>, linked: Set<NodeId>, lists: Map<NodeId, Pair<Set<NodeId>, Double>>) {
        lock.withLock {
            this.known = known
            this.linked = linked
            this.lists = lists
        }
    }

    fun isLinked(node: NodeId): Boolean = lock.withLock { node in linked }

    fun isSolePath(node: NodeId): Boolean {
        val now = now()
        return lock.withLock {
            if (node !in known) return@withLock true
            lists.none { (neighbour, list) -> neighbour != node && now - list.second <= Roster.MAX_AGE && node in list.first }
        }
    }
}
