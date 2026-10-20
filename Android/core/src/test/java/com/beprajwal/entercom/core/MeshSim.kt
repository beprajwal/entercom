package com.beprajwal.entercom.core

import com.beprajwal.entercom.loop.LoopCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The simulated air between nodes: an undirected set of links between node
 * numbers. Adjacency and every transport's channel are touched only under
 * [lock], and link events are sent under it too (`trySend` never blocks), so
 * the [Transport] ordering contract holds.
 *
 * [linkDelay] gives each directed link an airtime: a frame lands that long
 * after it was sent, and never before the previous frame on the same link
 * (each link stays FIFO while different links overlap). The landing is a
 * coroutine delayed on the test scheduler's virtual time, and `send` returns
 * as soon as the frame is on the air: a link that drops meanwhile loses it
 * silently. A zero delay delivers at once.
 */
class SimRadio(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val linkDelay: (from: Int, to: Int) -> Long = { _, _ -> 0 },
) {
    /** One delivered frame, in global delivery order. */
    class Transmission(val from: Int, val to: Int, val frame: ByteArray)

    private data class Directed(val from: Int, val to: Int)

    private data class Link(val low: Int, val high: Int) {
        fun other(node: Int) = if (node == low) high else low

        fun contains(node: Int) = low == node || high == node

        companion object {
            fun of(a: Int, b: Int) = Link(minOf(a, b), maxOf(a, b))
        }
    }

    private val lock = ReentrantLock()
    private val tailDeadlines = HashMap<Directed, Long>()
    private var eventsYieldedLocked = 0
    private var inFlightLocked = 0
    private val transmissionsLocked = mutableListOf<Transmission>()
    private var dropFilter: ((from: Int, to: Int, frame: ByteArray) -> Boolean)? = null
    private val transports = HashMap<Int, SimTransport>()
    private val links = LinkedHashSet<Link>()

    /** Frames for which [filter] returns true are lost on the air (never delivered, not counted as transmissions). */
    fun dropFrames(filter: (from: Int, to: Int, frame: ByteArray) -> Boolean) {
        lock.withLock { dropFilter = filter }
    }

    /** Transport events (link changes and frames) handed to nodes so far. */
    val eventsYielded: Int get() = lock.withLock { eventsYieldedLocked }

    /** Every frame delivered so far, across all links, in delivery order. */
    val transmissions: List<Transmission> get() = lock.withLock { transmissionsLocked.toList() }

    /** Frames accepted by `send` but still waiting out their link delay. */
    val inFlight: Int get() = lock.withLock { inFlightLocked }

    private fun yieldLocked(event: TransportEvent, transport: SimTransport?) {
        if (transport == null) return
        eventsYieldedLocked += 1
        transport.channel.trySend(event)
    }

    fun makeTransport(node: Int): SimTransport {
        val transport = SimTransport(node, this)
        lock.withLock { transports[node] = transport }
        return transport
    }

    /** Raises a link between [a] and [b] on both nodes. No-op if already up or if either node has stopped. */
    fun connect(a: Int, b: Int) {
        lock.withLock {
            val link = Link.of(a, b)
            val ta = transports[a] ?: return
            val tb = transports[b] ?: return
            if (a == b || link in links || ta.stopped || tb.stopped) return
            links += link
            // Node i is NodeId(i) in MeshSim, so links name their peer as a real radio would.
            yieldLocked(TransportEvent.LinkUp(LinkInfo(SimTransport.link(b), CAPABILITIES, NodeId(b.toULong()))), ta)
            yieldLocked(TransportEvent.LinkUp(LinkInfo(SimTransport.link(a), CAPABILITIES, NodeId(a.toULong()))), tb)
        }
    }

    /** Drops the link between [a] and [b] on both nodes. */
    fun disconnect(a: Int, b: Int) {
        lock.withLock { dropLocked(Link.of(a, b)) }
    }

    /** Direct neighbours of [node], ascending. */
    fun neighbours(node: Int): List<Int> = lock.withLock { links.filter { it.contains(node) }.map { it.other(node) }.sorted() }

    internal fun send(frame: ByteArray, node: Int, link: LinkId) {
        val target = SimTransport.node(link) ?: throw TransportException(TransportError.NO_SUCH_LINK)
        val delay = linkDelay(node, target)
        if (delay == 0L) {
            lock.withLock { deliverLocked(frame, node, target) }
            return
        }
        lock.withLock {
            checkLocked(node, target)
            val key = Directed(node, target)
            val lands = maxOf(now() + delay, tailDeadlines[key] ?: 0L)
            tailDeadlines[key] = lands
            inFlightLocked += 1
            scope.launch {
                delay(lands - now())
                lock.withLock {
                    inFlightLocked -= 1
                    try {
                        deliverLocked(frame, node, target)
                    } catch (_: TransportException) {
                        // The link dropped while the frame was on the air.
                    }
                }
            }
        }
    }

    private fun checkLocked(node: Int, target: Int) {
        val source = transports[node]
        if (source == null || source.stopped) throw TransportException(TransportError.STOPPED)
        if (Link.of(node, target) !in links || transports[target] == null) throw TransportException(TransportError.NO_SUCH_LINK)
    }

    private fun deliverLocked(frame: ByteArray, node: Int, target: Int) {
        checkLocked(node, target)
        val destination = transports[target] ?: throw TransportException(TransportError.NO_SUCH_LINK)
        if (dropFilter?.invoke(node, target, frame) == true) return
        destination.receivedLocked += frame
        transmissionsLocked += Transmission(node, target, frame)
        yieldLocked(TransportEvent.Frame(SimTransport.link(node), frame), destination)
    }

    internal fun stop(node: Int) {
        lock.withLock {
            val transport = transports[node] ?: return
            if (transport.stopped) return
            for (link in links.filter { it.contains(node) }) dropLocked(link)
            transport.stopped = true
            transport.channel.close()
        }
    }

    internal fun receivedFrames(node: Int): List<ByteArray> = lock.withLock { transports[node]?.receivedLocked?.toList() ?: emptyList() }

    private fun dropLocked(link: Link) {
        if (!links.remove(link)) return
        yieldLocked(TransportEvent.LinkDown(SimTransport.link(link.high)), transports[link.low])
        yieldLocked(TransportEvent.LinkDown(SimTransport.link(link.low)), transports[link.high])
    }

    companion object {
        val CAPABILITIES = LinkCapabilities(maxFrameBytes = 1 shl 20, approxKbps = 1_000, reliable = true)
    }
}

/** One node's view of the simulated radio; holds any number of links. Link IDs name the neighbour ("node-3"). */
class SimTransport internal constructor(val node: Int, private val radio: SimRadio) : Transport {
    internal val channel = Channel<TransportEvent>(Channel.UNLIMITED)
    override val events: ReceiveChannel<TransportEvent> get() = channel

    /** Owned by the radio: touched only under its lock. */
    internal var stopped = false
    internal val receivedLocked = mutableListOf<ByteArray>()

    /** Every frame delivered to this node, in arrival order, including ones its messenger later drops as duplicates. */
    val receivedFrames: List<ByteArray> get() = radio.receivedFrames(node)

    override fun start() {}

    override fun stop() = radio.stop(node)

    override suspend fun send(frame: ByteArray, to: LinkId) = radio.send(frame, node, to)

    companion object {
        fun link(node: Int) = LinkId("node-$node")

        fun node(link: LinkId): Int? = if (link.raw.startsWith("node-")) link.raw.removePrefix("node-").toIntOrNull() else null
    }
}

/**
 * N real messengers on a simulated radio with a shared manual clock, zero
 * relay delay (unless given), a 20 ms link-up presence delay and the
 * presence timer off. Every wait (relay, link-up presence, ACK window, replay
 * pacing, hello retry, link airtime) is a `delay` on the test scheduler's
 * virtual time, which fires the earliest wait only once nothing else is
 * runnable — the Swift `VirtualScheduler` and its driver, for free.
 * Nodes are numbered from 1; node i has `NodeId(i)` and name "Ni".
 *
 * Sealed by default: every node is in one loop and seals every payload with
 * the real [LoopCipher]. [sealer] gives nodes other loops, or none.
 */
class MeshSim(
    private val test: TestScope,
    count: Int,
    relayDelay: (node: Int) -> Long = { 0 },
    linkDelay: (from: Int, to: Int) -> Long = { _, _ -> 0 },
    replayPacing: Long = Messenger.DEFAULT_REPLAY_PACING_MS,
    ackWindow: Long = 0,
    sealer: (node: Int) -> PayloadSealer? = { loopSealer },
) {
    class Node(
        val number: Int,
        val nodeId: NodeId,
        val name: String,
        val transport: SimTransport,
        val messenger: Messenger,
        val events: EventRecorder<MessengerEvent>,
    )

    val clock = ManualClock()
    private val mesh = test.mesh()
    val radio = SimRadio(mesh, { test.testScheduler.currentTime }, linkDelay)
    val nodes: List<Node>

    /** Virtual time since the simulation began, ms (Swift `sim.scheduler.now`). */
    val now: Long get() = test.testScheduler.currentTime

    init {
        val dispatcher = StandardTestDispatcher(test.testScheduler)
        nodes = (1..count).map { i ->
            val transport = radio.makeTransport(i)
            val messenger = Messenger(
                NodeId(i.toULong()), "N$i", transport,
                monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
                relayDelay = { relayDelay(i) },
                // Short link-up presence delay and no timer: tests drive ticks themselves.
                linkUpPresenceDelay = 20, runsPresenceTimer = false,
                replayPacing = replayPacing, ackWindow = ackWindow, ackJitter = { 0 },
                sealer = sealer(i), dispatcher = dispatcher,
            )
            Node(i, NodeId(i.toULong()), "N$i", transport, messenger, EventRecorder(mesh, messenger.events))
        }
        for (node in nodes) mesh.launch { node.messenger.run() }
        test.onTeardown { shutdown() }
    }

    operator fun get(number: Int): Node = nodes[number - 1]

    fun connect(a: Int, b: Int) = radio.connect(a, b)

    fun disconnect(a: Int, b: Int) = radio.disconnect(a, b)

    /** Raises all [pairs] at one instant of virtual time (nothing runs between them). */
    fun link(pairs: List<Pair<Int, Int>>) {
        for ((a, b) in pairs) radio.connect(a, b)
    }

    fun advance(seconds: Double) = clock.advance(seconds)

    /** Waits until every messenger's link list matches the radio's adjacency, so a broadcast reaches all current neighbours. */
    suspend fun settle(): Boolean = test.until {
        nodes.all { n -> n.messenger.currentPeers().mapNotNull { SimTransport.node(it.link) }.sorted() == radio.neighbours(n.number) }
    }

    /**
     * Runs every wait to its end and checks the mesh is quiet: no frame in
     * flight, every messenger has handled every frame its radio delivered and
     * has no task pending. Used before asserting that something did *not* happen.
     */
    fun idle(): Boolean {
        test.testScheduler.advanceUntilIdle()
        return radio.inFlight == 0 &&
            nodes.all { it.messenger.pendingTasks == 0 && it.messenger.framesHandled == it.transport.receivedFrames.size }
    }

    /** Starts [block] at virtual time [atMs] (or now, if that has passed): e.g. a test's own broadcast. */
    fun spawn(atMs: Long, block: suspend () -> Unit): Job = mesh.launch {
        val wait = atMs - now
        if (wait > 0) delay(wait)
        block()
    }

    /** Every delivered frame carrying [msgId]. */
    fun transmissions(msgId: ULong): List<SimRadio.Transmission> = radio.transmissions.filter { msgIdOf(it.frame) == msgId }

    /** Fewest hops from [source] to every node, by BFS over the radio's links. */
    fun shortestHops(source: Int): Map<Int, Int> {
        val distance = mutableMapOf(source to 0)
        val queue = ArrayDeque(listOf(source))
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (next in radio.neighbours(node)) {
                if (next !in distance) {
                    distance[next] = distance.getValue(node) + 1
                    queue.addLast(next)
                }
            }
        }
        return distance
    }

    /** Stops every transport so the messengers' run loops end (and their scopes are cancelled). */
    fun shutdown() {
        for (node in nodes) node.transport.stop()
    }

    fun connectLine() = link((1 until maxOf(nodes.size, 1)).map { it to it + 1 })

    fun connectRing() = link((1 until maxOf(nodes.size, 1)).map { it to it + 1 } + (if (nodes.size > 2) listOf(nodes.size to 1) else emptyList()))

    /** Every node linked to every other. */
    fun connectFullMesh() {
        val n = nodes.size
        if (n < 2) return
        link((1 until n).flatMap { a -> ((a + 1)..n).map { a to it } })
    }

    companion object {
        /** The loop every node is in unless a test says otherwise. */
        val loopKey = ByteArray(32) { 0x5E }
        val loopSealer = LoopCipher(loopKey)

        /** 1 – 2 – … – n */
        fun line(test: TestScope, n: Int) = MeshSim(test, n).also { it.connectLine() }

        /** A line closed back on itself: n – 1. */
        fun ring(test: TestScope, n: Int) = line(test, n).also { if (n > 2) it.connect(n, 1) }

        /** Node 1 as the hub, linked to every other node. */
        fun star(test: TestScope, n: Int) = MeshSim(test, n).also { sim -> for (i in 2..n) sim.connect(1, i) }

        /** Per-node seeded random relay delays within [range]: the same draws on every run. */
        fun seededRelayDelays(seed: ULong, range: IntRange = 20..150): (Int) -> Long {
            val draws = SeededDraws(seed)
            return { node -> draws.next(node, range).toLong() }
        }

        /** A frame from the air with its payload opened (with the default loop's key; a plaintext frame as is), or null if it doesn't decode. */
        fun opened(frame: ByteArray): Envelope? {
            val raw = runCatching { Envelope.decodeHeader(frame) }.getOrNull() ?: return null
            val plain = runCatching { loopSealer.open(raw.payload, frame.copyOf(Envelope.HEADER_SIZE), wallNowMillis()) }.getOrNull()
            return Envelope.from(if (plain != null) raw.copy(payload = plain) else raw)
        }
    }
}

/** One seeded generator per node, so each node's draws don't depend on how other nodes' draws interleave with it. */
class SeededDraws(private val seed: ULong) {
    private val generators = HashMap<Int, SplitMix64>()

    @Synchronized
    fun next(node: Int, range: IntRange): Int {
        val g = generators.getOrPut(node) { SplitMix64(seed * 1_000_003uL + node.toULong()) }
        return (g.next() % (range.last - range.first + 1).toULong()).toInt() + range.first
    }
}

/** Small seedable generator so random runs repeat exactly. */
class SplitMix64(private var state: ULong) {
    fun next(): ULong {
        state += 0x9E3779B97F4A7C15uL
        var z = state
        z = (z xor (z shr 30)) * 0xBF58476D1CE4E5B9uL
        z = (z xor (z shr 27)) * 0x94D049BB133111EBuL
        return z xor (z shr 31)
    }

    /** Uniform-ish in [range] (modulo bias is irrelevant here: nothing pins the draws). */
    fun nextInt(range: IntRange): Int = (next() % (range.last - range.first + 1).toULong()).toInt() + range.first
}

/** Swift `EventRecorder.wait(until:)`. */
suspend fun <E> TestScope.waitFor(recorder: EventRecorder<E>, predicate: (List<E>) -> Boolean): Boolean = until { predicate(recorder.events) }
