package com.beprajwal.entercom.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/*
 * Virtual-time rules every messenger test follows:
 * - Everything runs inside `runTest`; every messenger, transport, pump and
 *   recorder uses `StandardTestDispatcher(testScheduler)`. Never
 *   `Dispatchers.Default` in a `runTest` body.
 * - `runCurrent()` = "let the mesh take everything delivered so far, without
 *   moving time". `advanceUntilIdle()` = Swift `idle()`: runs every wait to its
 *   end (hello retries included, up to 120 s virtual). Tests with the presence
 *   timer on must stop the transport before `advanceUntilIdle()`, or the timer
 *   reschedules itself forever (use `quiet` instead while it runs).
 * - `until { … }` = Swift `eventually` / `settle` / `EventRecorder.wait`: step
 *   virtual time 1 ms at a time until the condition holds, bounded by a
 *   virtual budget.
 * - Recorders and `run()` loops are launched in a [mesh] scope, not in
 *   `backgroundScope`: `advanceUntilIdle()` ignores background work, so a
 *   frame delivered to a run loop in `backgroundScope` would sit unhandled
 *   through it. The mesh scope is foreground work on the test scheduler but
 *   not a child of the test, so `runTest` doesn't wait for it to end.
 * - Ties at one virtual instant fire in scheduling order (FIFO); the Swift
 *   simulator fired them by node number. No ported assertion depends on it.
 */

/**
 * Monotonic seconds that move only when a test says so, so presence ticks and
 * signal age never depend on real time; wall-clock milliseconds move with
 * them, from the real time the clock was made.
 */
class ManualClock {
    @Volatile
    var now = 0.0
        private set

    val wallBaseMillis: Long = wallNowMillis()
    val wallMillis: Long get() = wallBaseMillis + (now * 1000).toLong()

    fun advance(seconds: Double) {
        now += seconds
    }
}

private val teardowns = java.util.IdentityHashMap<TestScope, MutableList<() -> Unit>>()

/** Runs [action] when this [runMeshTest] body ends, however it ends (e.g. stop a transport). */
fun TestScope.onTeardown(action: () -> Unit) {
    synchronized(teardowns) { teardowns.getOrPut(this) { mutableListOf() } += action }
}

/**
 * `runTest` for meshes: after the body, every [onTeardown] action runs (the
 * helpers that build messengers register their transports' `stop`), so run
 * loops end and their messengers' scopes are cancelled. `runTest` itself
 * runs the scheduler until idle once the body ends, which would never return
 * while a presence timer still ticks.
 */
fun runMeshTest(body: suspend TestScope.() -> Unit) = runTest {
    try {
        body()
    } finally {
        synchronized(teardowns) { teardowns.remove(this) }?.forEach { it() }
    }
}

/**
 * A scope for the run loops, recorders and pumps of one test: on the test
 * scheduler, counted by `advanceUntilIdle()` (unlike `backgroundScope`), and
 * not a child of the test body, so a run loop still waiting on its transport
 * when the body ends doesn't hold `runTest` up.
 */
fun TestScope.mesh(): CoroutineScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))

/** Records every event from a single-consumer channel so tests can wait for a condition without racing the consumer. */
class EventRecorder<E>(scope: CoroutineScope, channel: ReceiveChannel<E>) {
    /** Read only on the test thread (everything runs on the test scheduler). */
    val events = mutableListOf<E>()

    init {
        scope.launch { for (e in channel) events += e }
    }
}

/**
 * Swift `eventually` / `EventRecorder.wait`: run what is due, test, step 1 ms,
 * repeat, for at most [budgetMs] of virtual time. The condition may suspend
 * (a messenger query dispatches onto the test scheduler): its continuation is
 * a current-time task, so stepping never moves the clock past a wait that
 * hasn't come due.
 */
suspend fun TestScope.until(budgetMs: Long = 300_000, condition: suspend () -> Boolean): Boolean {
    repeat(budgetMs.toInt()) {
        testScheduler.runCurrent()
        if (condition()) return true
        testScheduler.advanceTimeBy(1)
    }
    testScheduler.runCurrent()
    return condition()
}

/**
 * Transport whose events are driven by the test. Records every send;
 * [failSends] makes every send throw; [hold] parks sends to one link until
 * [release].
 */
class ScriptedTransport : Transport {
    private val channel = Channel<TransportEvent>(Channel.UNLIMITED)
    override val events: ReceiveChannel<TransportEvent> get() = channel
    private val lock = ReentrantLock()
    private val sentFrames = mutableListOf<Pair<LinkId, ByteArray>>()
    private var frameEvents = 0
    private val held = mutableSetOf<LinkId>()
    private val parked = mutableMapOf<LinkId, MutableList<CompletableDeferred<Unit>>>()

    @Volatile
    var failSends = false

    /** Called at the start of every send, before it parks or records (e.g. to note what the messenger had done by then). */
    @Volatile
    var onSend: ((LinkId) -> Unit)? = null

    /** Every frame handed to `send` (and not failed), in order. */
    val sent: List<Pair<LinkId, ByteArray>> get() = lock.withLock { sentFrames.toList() }

    /** Frame events emitted so far — what the messenger should handle. */
    val emittedFrames: Int get() = lock.withLock { frameEvents }

    /** Sent frames carrying [msgId], by link. */
    fun sent(msgId: ULong): List<LinkId> = sent.filter { msgIdOf(it.second) == msgId }.map { it.first }

    fun emit(event: TransportEvent) {
        lock.withLock {
            if (event is TransportEvent.Frame) frameEvents += 1
            channel.trySend(event)
        }
    }

    /** Sends to [link] park until [release]. */
    fun hold(link: LinkId) {
        lock.withLock { held += link }
    }

    fun release(link: LinkId) {
        val waiting = lock.withLock {
            held -= link
            parked.remove(link) ?: mutableListOf()
        }
        waiting.forEach { it.complete(Unit) }
    }

    override fun start() {}

    override fun stop() {
        channel.close()
    }

    override suspend fun send(frame: ByteArray, to: LinkId) {
        onSend?.invoke(to)
        if (failSends) throw TransportException(TransportError.LINK_LOST)
        val gate = lock.withLock {
            if (to in held) CompletableDeferred<Unit>().also { parked.getOrPut(to) { mutableListOf() } += it } else null
        }
        gate?.await()
        lock.withLock { sentFrames += to to frame }
    }
}

/** The RIDE keys as text presets, for tests that just need some preset. */
object Presets {
    val stopping = TextPreset("STOPPING", false)
    val hazard = TextPreset("HAZARD", true)
    val regroup = TextPreset("REGROUP", false)
    val puncture = TextPreset("PUNCTURE", false)
    val left = TextPreset("LEFT", false)
    val right = TextPreset("RIGHT", false)
}

/** The msgId field of a frame's header (bytes 4–11, big-endian), without decoding the rest. */
fun msgIdOf(frame: ByteArray): ULong? {
    if (frame.size < Envelope.HEADER_SIZE) return null
    var v = 0uL
    for (i in 4 until 12) v = (v shl 8) or (frame[i].toULong() and 0xFFu)
    return v
}

/** The real wall clock in milliseconds: a fresh origin timestamp for frames a test makes by hand. */
fun wallNowMillis(): Long = System.currentTimeMillis()

/**
 * Swift `idle(m) { delivered }` for a messenger without a presence timer:
 * nothing left on the clock, every frame handled, no task pending.
 */
fun TestScope.idle(m: Messenger, delivered: () -> Int): Boolean {
    testScheduler.advanceUntilIdle()
    return m.framesHandled == delivered() && m.pendingTasks == 0
}

/**
 * [idle] for a messenger whose presence timer runs (it never lets the clock
 * go idle): steps virtual time until every frame is handled and no task is
 * pending — only the timer is left.
 */
suspend fun TestScope.quiet(m: Messenger, budgetMs: Long = 300_000, delivered: () -> Int): Boolean =
    until(budgetMs) { m.framesHandled == delivered() && m.pendingTasks == 0 }

/** The message type of [frame] if it decodes as a known envelope (plaintext or sealed: the header says). */
fun typeOf(frame: ByteArray): MessageType? = runCatching { Envelope.decodeHeader(frame) }.getOrNull()?.let { MessageType.fromRaw(it.rawType) }

fun received(events: List<MessengerEvent>): List<Envelope> = events.filterIsInstance<MessengerEvent.Received>().map { it.envelope }
