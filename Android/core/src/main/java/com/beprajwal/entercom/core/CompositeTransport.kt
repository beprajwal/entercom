package com.beprajwal.entercom.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext

/**
 * Several radios presented as one [Transport] with **one logical link per
 * neighbouring node**, ported from `CompositeTransport.swift`. A neighbour is
 * up while *any* radio reaches it, so the messenger sees a link drop only
 * when the last radio to that node goes.
 *
 * - Logical link IDs are `node-<hex node id>` ([link]); the node comes from
 *   [LinkInfo.peer]. An underlying link that doesn't name its peer is never
 *   surfaced (its frames are dropped).
 * - Sends go to the live underlying link of the highest priority (ties: the
 *   one up longest). If that send throws, the frame is tried once on the next
 *   live link before the error is rethrown.
 * - Frames from every underlying link are forwarded as frames on the logical
 *   link; the messenger's dedup absorbs doubles.
 * - The logical `LinkUp` carries the capabilities of the underlying link that
 *   raised it.
 * - A member can be **suspended** ([suspend]): its links stop counting at once
 *   and its frames are dropped. A [SuspendableTransport] member is also
 *   paused and its links forgotten (it raises them again itself after
 *   [resume]); a plain member's links still up are re-raised on [resume].
 *
 * Concurrency: one pump coroutine per member (on [pumpContext]) consumes its
 * events; all state is read and written only under [lock], and logical events
 * are sent under it (`trySend` on an unlimited channel never blocks), so the
 * ordering contract holds across members. Member sends run outside the lock.
 */
class CompositeTransport(
    private val members: List<Member>,
    private val pumpContext: CoroutineContext = Dispatchers.Default,
) : Transport {
    /** A radio and its send priority (higher wins). */
    data class Member(val transport: Transport, val priority: Int)

    /** One underlying link: which member, and that member's link ID. */
    private data class Key(val member: Int, val link: LinkId)

    /** [since]: order of coming up, for the priority tie-break. */
    private class Route(val key: Key, val priority: Int, val since: Long)

    private val lock = ReentrantLock()
    private val out = Channel<TransportEvent>(Channel.UNLIMITED)
    override val events: ReceiveChannel<TransportEvent> get() = out

    private val routes = HashMap<NodeId, MutableList<Route>>()
    private val nodeOf = HashMap<Key, NodeId>()

    /** The node behind each live logical link, for routing sends. */
    private val logicalNodes = HashMap<LinkId, NodeId>()
    private var upCount = 0L

    /** Every underlying link a member reports up, suspended or not, so [resume] can re-raise the ones that lived through it. */
    private val memberLinks = LinkedHashMap<Key, LinkInfo>()

    /** Members whose links don't count. */
    private val suspended = HashSet<Int>()
    private var started = false
    private var stopped = false
    private var pumps: CoroutineScope? = null

    /** Live underlying links to [node] (0 when not a neighbour). */
    fun linkCount(to: NodeId): Int = lock.withLock { routes[to]?.size ?: 0 }

    /** Live underlying links to [to] through members other than the one at [excludingMember]. */
    fun linkCount(to: NodeId, excludingMember: Int): Int = lock.withLock { routes[to]?.count { it.key.member != excludingMember } ?: 0 }

    /**
     * Starts every member, entirely under [lock], so a concurrent [stop]
     * happens either before (nothing starts) or after (everything started is
     * stopped). Members' `start()` must not call back into the composite
     * synchronously, and must not block on another thread that calls into it
     * ([linkCount], [send], [suspend] …): that thread would wait for [lock],
     * which `start()` holds, and the two would deadlock.
     */
    override fun start() {
        lock.withLock {
            if (started || stopped) return
            started = true
            val handler = CoroutineExceptionHandler { _, e -> EntercomLog.lifecycle.notice("composite: uncaught in a pump: $e") }
            val scope = CoroutineScope(SupervisorJob() + pumpContext + handler).also { pumps = it }
            members.forEachIndexed { index, member ->
                val channel = member.transport.events
                scope.launch { for (event in channel) handle(event, index) }
                member.transport.start()
            }
        }
    }

    override fun stop() {
        val scope = lock.withLock {
            if (stopped) return
            stopped = true
            routes.clear()
            nodeOf.clear()
            logicalNodes.clear()
            memberLinks.clear()
            out.close()
            pumps.also { pumps = null }
        }
        members.forEach { it.transport.stop() }
        scope?.cancel()
    }

    /**
     * Takes the member at [member] (in constructor order) out of use now: its
     * links stop counting (logical `LinkDown` only for nodes no other radio
     * reaches), its frames are dropped, and a [SuspendableTransport] is
     * paused. Idempotent; a no-op after [stop].
     */
    fun suspend(member: Int) {
        val radio = lock.withLock {
            if (member !in members.indices || stopped || !suspended.add(member)) return
            for (key in nodeOf.keys.filter { it.member == member }) {
                removeRouteLocked(key)?.let { downIfEmptyLocked(it) }
            }
            // A pausable radio tears its links down itself and raises them again
            // on resume: forget them, so resume can't re-raise a link whose
            // LinkDown is still queued in its channel.
            if (members[member].transport is SuspendableTransport) memberLinks.keys.removeAll { it.member == member }
            members[member].transport
        }
        EntercomLog.lifecycle.notice("composite: member $member suspended")
        (radio as? SuspendableTransport)?.pause()
    }

    /**
     * Puts a suspended member back: a [SuspendableTransport] is resumed, and
     * any of its links still up are raised again. Idempotent.
     */
    fun resume(member: Int) {
        val radio = lock.withLock {
            if (stopped || !suspended.remove(member)) return
            for ((key, info) in memberLinks.entries.filter { it.key.member == member }) upLocked(key, info)
            members[member].transport
        }
        EntercomLog.lifecycle.notice("composite: member $member resumed")
        (radio as? SuspendableTransport)?.resume()
    }

    /** The links the member at [member] reports up, suspended or not (tests). */
    internal fun reportedLinks(member: Int): Set<LinkId> = lock.withLock { memberLinks.keys.filter { it.member == member }.map { it.link }.toSet() }

    /** Whether the member at [member] is suspended. */
    fun isSuspended(member: Int): Boolean = lock.withLock { member in suspended }

    override suspend fun send(frame: ByteArray, to: LinkId) {
        val first = preferred(to, null)
        try {
            members[first.member].transport.send(frame, first.link)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Once, on whatever else is live now (the failure may already have
            // taken the first link down).
            val next = try {
                preferred(to, first)
            } catch (_: TransportException) {
                throw e
            }
            members[next.member].transport.send(frame, next.link)
        }
    }

    /** The best live underlying link behind logical [link], other than [excluded]. */
    private fun preferred(link: LinkId, excluded: Key?): Key = lock.withLock {
        if (stopped) throw TransportException(TransportError.STOPPED)
        val node = logicalNodes[link] ?: throw TransportException(TransportError.NO_SUCH_LINK)
        val best = routes[node]?.filter { it.key != excluded }
            ?.maxWithOrNull(compareBy<Route> { it.priority }.thenByDescending { it.since })
            ?: throw TransportException(TransportError.NO_SUCH_LINK)
        best.key
    }

    private fun handle(event: TransportEvent, member: Int) {
        lock.withLock {
            if (stopped) return
            when (event) {
                is TransportEvent.LinkUp -> {
                    val key = Key(member, event.info.id)
                    if (member in suspended) {
                        // A paused radio raising a link is a stale event; a plain
                        // member's link is remembered for `resume`.
                        if (members[member].transport !is SuspendableTransport) memberLinks[key] = event.info
                        return
                    }
                    memberLinks[key] = event.info
                    upLocked(key, event.info)
                }
                is TransportEvent.LinkDown -> {
                    val key = Key(member, event.id)
                    memberLinks.remove(key)
                    removeRouteLocked(key)?.let { downIfEmptyLocked(it) }
                }
                is TransportEvent.Frame -> {
                    val node = nodeOf[Key(member, event.link)] ?: return
                    out.trySend(TransportEvent.Frame(link(node), event.bytes))
                }
            }
        }
    }

    /** Routes the underlying link [key] (just up, or resumed) to its node, raising the logical link if no other radio reached the node yet. */
    private fun upLocked(key: Key, info: LinkInfo) {
        // A member re-raising a link it already had: replace the route, without
        // a logical flap if it still reaches the same node.
        val previous = removeRouteLocked(key)
        val node = info.peer
        if (node == null) {
            previous?.let { downIfEmptyLocked(it) }
            return
        }
        val wasReachable = !routes[node].isNullOrEmpty()
        upCount += 1
        routes.getOrPut(node) { mutableListOf() } += Route(key, members[key.member].priority, upCount)
        nodeOf[key] = node
        if (previous != null && previous != node) downIfEmptyLocked(previous)
        if (!wasReachable) {
            logicalNodes[link(node)] = node
            out.trySend(TransportEvent.LinkUp(LinkInfo(link(node), info.capabilities, node)))
        }
    }

    /** Forgets the underlying link [key]; returns the node it reached. */
    private fun removeRouteLocked(key: Key): NodeId? {
        val node = nodeOf.remove(key) ?: return null
        routes[node]?.removeAll { it.key == key }
        return node
    }

    /** Emits the logical `LinkDown` once no radio reaches [node] any more. */
    private fun downIfEmptyLocked(node: NodeId) {
        if (!routes[node].isNullOrEmpty()) return
        routes.remove(node)
        logicalNodes.remove(link(node))
        out.trySend(TransportEvent.LinkDown(link(node)))
    }

    companion object {
        /** The logical link to [node]: `node-` and its 16 hex digits, as on iOS. */
        fun link(node: NodeId) = LinkId("node-$node")
    }
}
