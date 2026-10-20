package com.beprajwal.entercom.app.loop

import androidx.annotation.MainThread
import com.beprajwal.entercom.core.*
import com.beprajwal.entercom.loop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only public presentation data: no root key or unconfirmed invite enters saved UI state. */
data class CodeSession(val code: PairingCode, val issuedAtMillis: Long, val state: State) {
    enum class State { PREPARING, OPEN, USED, LOCKED, EXPIRED }
    val expiresAtMillis: Long get() = issuedAtMillis + PairingInviter.VALIDITY_MILLIS
    val isSpent: Boolean get() = state == State.USED || state == State.LOCKED || state == State.EXPIRED
}
sealed interface JoinPhase {
    data object Idle : JoinPhase
    data object Searching : JoinPhase
    data object Found : JoinPhase
    data object Busy : JoinPhase
    data class Confirm(val preview: LoopPreview) : JoinPhase
    data object Saving : JoinPhase
    data class Failed(val message: String) : JoinPhase
    val isWorking: Boolean get() = this == Searching || this == Found || this == Busy || this == Saving
}
data class VisitJoiner(val node: NodeId, val name: String)
data class PairingState(
    val codeSession: CodeSession? = null,
    val joinPhase: JoinPhase = JoinPhase.Idle,
    val joinedThisVisitByCode: Int = 0,
    val visitJoiners: List<VisitJoiner> = emptyList(),
    val radioError: String? = null,
) {
    val joinedCount: Int get() = maxOf(joinedThisVisitByCode, visitJoiners.size)
}

/** Narrow factories let presentation exercise real protocol sessions or deterministic event sources. */
interface PairingHostSession {
    val events: ReceiveChannel<PairingHost.Event>
    suspend fun run()
}
interface PairingGuestSession {
    val events: ReceiveChannel<PairingGuest.Event>
    suspend fun run()
    suspend fun confirm()
    suspend fun cancel()
}

/** Pairing presentation owns leases, never the loop transport or a second Messenger consumer. */
class PairingCoordinator(
    private val loops: LoopCoordinator,
    private val radioFactory: (PairingRole) -> PairingRadio,
    private val main: CoroutineDispatcher,
    private val cpu: CoroutineDispatcher,
    scope: CoroutineScope,
    private val wallClockMillis: () -> Long = System::currentTimeMillis,
    private val freshCode: () -> PairingCode = PairingCode::generate,
    private val freshNonce: () -> ByteArray = PairingSecret::randomNonce,
    private val derive: suspend (PairingCode, ByteArray) -> PairingSecret = { code, nonce -> PairingSecret(code, nonce) },
    private val hostFactory: ((PairingInviter, PairingRadio) -> PairingHostSession)? = null,
    private val guestFactory: ((PairingCode, PairingRadio) -> PairingGuestSession)? = null,
) : AutoCloseable {
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + owner + main)
    private val gate = Mutex()
    private val mutable = MutableStateFlow(PairingState())
    val state: StateFlow<PairingState> = mutable.asStateFlow()
    private var closed = false
    private var codeGeneration = 0L
    private var joinGeneration = 0L
    private var codeOrigin: LoopRoute = LoopRoute.Talk
    private var joinOrigin: LoopRoute = LoopRoute.NoLoop
    private var baseline = emptySet<NodeId>()
    private var inviteLoopId: LoopId? = null
    private var preparing: Job? = null
    private var host: HostLease? = null
    private var guest: GuestLease? = null
    private var deadline: Job? = null
    private var pending: Pending? = null
    private val retiring = mutableSetOf<GuestLease>()
    private data class Pending(val loop: Loop, val viaCode: Boolean)
    private class HostLease(val radio: PairingRadio, val session: PairingHostSession) {
        var run: Job? = null; var events: Job? = null; var expiry: Job? = null; var grace: Job? = null
    }
    private class GuestLease(val radio: TappedRadio, val session: PairingGuestSession) {
        var run: Job? = null; var events: Job? = null; var flush: Job? = null
    }

    init {
        work.launch {
            loops.state.collect {
                command {
                    val current = loops.state.value
                    if (host != null || preparing != null || mutable.value.codeSession != null) {
                        if (current.route != LoopRoute.Invite || current.library.activeId != inviteLoopId) clearCode()
                    }
                    if (current.route != LoopRoute.Join && (guest != null || pending != null)) clearJoin()
                }
            }
        }
    }

    suspend fun openCode(origin: LoopRoute = LoopRoute.Talk, roster: List<RosterEntry> = emptyList(), peers: List<Peer> = emptyList()) = command {
        val active = loops.state.value.library.active ?: return@command
        if (loops.state.value.endingUntilMillis != null) return@command
        clearJoin(); clearCode()
        codeOrigin = origin
        inviteLoopId = active.loop.loopId
        baseline = roster.map { it.nodeId }.toSet() + peers.mapNotNull { it.nodeId } + active.nodesSeen
        mutable.value = mutable.value.copy(joinedThisVisitByCode = 0, visitJoiners = emptyList())
        loops.navigate(LoopRoute.Invite)
        prepareCode(active.loop)
    }

    suspend fun newCode() = command {
        val loop = loops.state.value.library.active?.loop ?: return@command
        if (loops.state.value.route != LoopRoute.Invite || loops.state.value.endingUntilMillis != null) return@command
        clearCode(); inviteLoopId = loop.loopId; prepareCode(loop)
    }

    private fun prepareCode(loop: Loop) {
        val generation = ++codeGeneration
        val code = freshCode()
        val nonce = freshNonce().copyOf()
        val issued = wallClockMillis()
        mutable.value = mutable.value.copy(codeSession = CodeSession(code, issued, CodeSession.State.PREPARING), radioError = null)
        preparing = work.launch {
            val secret = try { withContext(cpu) { derive(code, nonce) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                command { if (generation == codeGeneration) { preparing = null; availabilityFailure() } }
                return@launch
            }
            command {
                if (generation != codeGeneration || loops.state.value.route != LoopRoute.Invite ||
                    loops.state.value.library.activeId != loop.loopId) return@command
                preparing = null
                var allocated: PairingRadio? = null
                try {
                    val inviter = PairingInviter(loop, secret, issued)
                    val radio = radioFactory(PairingRole.Inviter(inviter.advertisement)).also { allocated = it }
                    val session = hostFactory?.invoke(inviter, radio) ?: realHost(inviter, radio)
                    val lease = HostLease(radio, session)
                    host = lease
                    mutable.value = mutable.value.copy(codeSession = CodeSession(code, issued, CodeSession.State.OPEN))
                    lease.events = work.launch { for (event in session.events) command { if (host === lease) hostEvent(event, lease) } }
                    lease.run = work.launch { session.run() }
                    radio.start()
                    lease.expiry = work.launch {
                        delay((issued + PairingInviter.VALIDITY_MILLIS - wallClockMillis()).coerceAtLeast(0))
                        command {
                            if (host === lease && mutable.value.codeSession?.state == CodeSession.State.OPEN) {
                                setCodeState(CodeSession.State.EXPIRED); grace(lease)
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    if (host == null) allocated?.stop() else stopHost()
                    throw cancelled
                } catch (_: Exception) {
                    if (host == null) allocated?.stop()
                    availabilityFailure()
                }
            }
        }
    }

    private fun hostEvent(event: PairingHost.Event, lease: HostLease) {
        when (event) {
            is PairingHost.Event.Handshake -> Unit
            is PairingHost.Event.Joined -> {
                mutable.value = mutable.value.copy(joinedThisVisitByCode = mutable.value.joinedThisVisitByCode + 1)
                setCodeState(CodeSession.State.USED); stopHost()
            }
            is PairingHost.Event.Refused -> if (event.error == PairingError.LOCKED || event.error == PairingError.EXPIRED) {
                if (mutable.value.codeSession?.state == CodeSession.State.OPEN) {
                    setCodeState(if (event.error == PairingError.LOCKED) CodeSession.State.LOCKED else CodeSession.State.EXPIRED)
                    grace(lease)
                }
            }
        }
    }
    private fun setCodeState(state: CodeSession.State) {
        mutable.value = mutable.value.copy(codeSession = mutable.value.codeSession?.copy(state = state))
    }
    private fun grace(lease: HostLease) {
        lease.grace = work.launch { delay(15_000); command { if (host === lease) stopHost() } }
    }
    suspend fun closeCode(next: LoopRoute? = null) = command {
        clearCode()
        if (loops.state.value.route == LoopRoute.Invite) loops.navigate(next ?: codeOrigin)
    }

    /** Feed only authenticated roster/direct peers from the service's existing event collector. */
    suspend fun onMembers(roster: List<RosterEntry>, peers: List<Peer>) = command {
        if (loops.state.value.route != LoopRoute.Invite || inviteLoopId != loops.state.value.library.activeId) return@command
        val names = linkedMapOf<NodeId, String?>()
        for (entry in roster) names[entry.nodeId] = entry.name
        for (peer in peers) peer.nodeId?.let { id -> if (peer.name != null || id !in names) names[id] = peer.name }
        val updated = mutable.value.visitJoiners.toMutableList()
        for ((id, name) in names) {
            if (id in baseline) continue
            val index = updated.indexOfFirst { it.node == id }
            if (index >= 0) {
                if (name != null) updated[index] = VisitJoiner(id, Text.uppercased(name))
            } else updated += VisitJoiner(id, Text.uppercased(name ?: "RIDER"))
        }
        mutable.value = mutable.value.copy(visitJoiners = updated.toList())
    }

    suspend fun openJoin(origin: LoopRoute = loops.state.value.route) = command {
        clearCode(); clearJoin()
        if (origin != LoopRoute.Join && origin != LoopRoute.Start) joinOrigin = origin
        mutable.value = mutable.value.copy(radioError = null)
        loops.navigate(LoopRoute.Join)
    }
    suspend fun join(typed: String) = command {
        if (loops.state.value.route != LoopRoute.Join) return@command
        clearJoin()
        mutable.value = mutable.value.copy(radioError = null)
        val code = PairingCode.parse(typed)
        if (code != null) startGuest(code) else {
            val loop = decode(typed)
            if (loop != null) offer(loop, false) else fail(Strings.CHECK_CODE)
        }
    }
    suspend fun scanned(text: String) = command {
        if (loops.state.value.route != LoopRoute.Join ||
            (mutable.value.joinPhase != JoinPhase.Idle && mutable.value.joinPhase !is JoinPhase.Failed)) return@command
        val loop = decode(text)
        if (loop == null) fail(Strings.NOT_QR) else offer(loop, false)
    }
    private fun decode(text: String): Loop? = try { LoopInvite.decodeText(text) } catch (_: LoopDecodeException) { null }

    private fun startGuest(code: PairingCode) {
        var allocated: PairingRadio? = null
        try {
            val generation = ++joinGeneration
            val radio = TappedRadio(radioFactory(PairingRole.Joiner), work) {
                command {
                    if (generation == joinGeneration && mutable.value.joinPhase == JoinPhase.Found) {
                        mutable.value = mutable.value.copy(joinPhase = JoinPhase.Busy)
                    }
                }
            }
            allocated = radio
            val session = guestFactory?.invoke(code, radio) ?: realGuest(code, radio)
            val lease = GuestLease(radio, session)
            guest = lease
            mutable.value = mutable.value.copy(joinPhase = JoinPhase.Searching)
            lease.events = work.launch {
                for (event in session.events) command {
                    if (guest !== lease) return@command
                    when (event) {
                        is PairingGuest.Event.Found -> {
                            mutable.value = mutable.value.copy(joinPhase = JoinPhase.Found)
                            armDeadline(45_000, Strings.NO_ANSWER, lease)
                        }
                        is PairingGuest.Event.Invite -> offer(event.loop, true)
                        is PairingGuest.Event.Failed -> { stopGuest(); fail(Strings.pairingError(event.error)) }
                        PairingGuest.Event.Joined -> Unit
                    }
                }
            }
            lease.run = work.launch { session.run() }
            radio.start()
            armDeadline(30_000, Strings.NOT_FOUND, lease)
        } catch (cancelled: CancellationException) {
            if (guest == null) allocated?.stop() else stopGuest()
            throw cancelled
        } catch (_: Exception) {
            if (guest == null) allocated?.stop()
            availabilityFailure()
        }
    }
    private fun armDeadline(millis: Long, message: String, lease: GuestLease) {
        deadline?.cancel()
        deadline = work.launch {
            delay(millis)
            command {
                if (guest === lease && mutable.value.joinPhase.isWorking) { stopGuest(); fail(message) }
            }
        }
    }
    private fun offer(loop: Loop, viaCode: Boolean) {
        deadline?.cancel(); deadline = null
        if (loops.state.value.library.hasEnded(loop.loopId)) {
            clearJoin(); fail(Strings.ended(loop.name)); return
        }
        pending = Pending(loop.withoutSigningKey, viaCode)
        mutable.value = mutable.value.copy(joinPhase = JoinPhase.Confirm(loop.preview))
    }

    suspend fun confirmJoin() = command {
        val offer = pending ?: return@command
        val generation = joinGeneration
        mutable.value = mutable.value.copy(joinPhase = JoinPhase.Saving)
        val saved = loops.saveJoined(offer.loop)
        if (closed || generation != joinGeneration || pending !== offer) return@command
        if (!saved) {
            clearJoin()
            fail(if (loops.state.value.library.hasEnded(offer.loop.loopId)) Strings.ended(offer.loop.name) else Strings.SAVE_FAILED)
            return@command
        }
        val lease = guest
        if (offer.viaCode && lease != null) {
            try { lease.session.confirm() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { /* Save is durable; PAIR3 is best effort. */ }
        }
        if (closed || generation != joinGeneration || pending !== offer) return@command
        // Detach before finishJoin: its runtime teardown closes current pairing, but preserves this flush lease.
        guest = null; deadline?.cancel(); deadline = null; pending = null; joinGeneration++
        if (lease != null) {
            lease.events?.cancel()
            retiring += lease
            lease.flush = work.launch { delay(2_000); command { release(lease); retiring.remove(lease) } }
        }
        mutable.value = mutable.value.copy(joinPhase = JoinPhase.Idle)
        loops.finishJoin()
    }
    suspend fun cancelJoin() = command { clearJoin() }
    suspend fun closeJoin() = command { clearJoin(); if (loops.state.value.route == LoopRoute.Join) loops.navigate(joinOrigin) }

    /** Platform availability is presentation state, never a protocol refusal or a reason to hide QR/COPY. */
    suspend fun reportUnavailable() = withContext(main) {
        gate.withLock { if (!closed) availabilityFailure() }
    }
    private fun availabilityFailure() {
        codeGeneration++; preparing?.cancel(); preparing = null; stopHost()
        val joining = loops.state.value.route == LoopRoute.Join
        if (joining) clearJoin()
        mutable.value = mutable.value.copy(radioError = "PAIRING UNAVAILABLE",
            codeSession = mutable.value.codeSession?.copy(state = CodeSession.State.EXPIRED),
            joinPhase = if (joining) JoinPhase.Failed("PAIRING UNAVAILABLE") else mutable.value.joinPhase)
    }

    /** Main-lane runtime replacement hook. Confirmed PAIR3 leases keep their bounded flush time. */
    @MainThread
    fun closeSessions() {
        if (closed) return
        clearCode(); clearJoin()
    }

    /** Service destruction cannot depend on a coroutine that its caller is about to cancel. */
    @MainThread
    override fun close() {
        if (closed) return
        closeSessions(); closed = true
        retiring.toList().forEach(::release); retiring.clear()
        owner.cancel()
    }
    private fun clearCode() {
        codeGeneration++; preparing?.cancel(); preparing = null; stopHost(); inviteLoopId = null
        mutable.value = mutable.value.copy(codeSession = null)
    }
    private fun stopHost() {
        val old = host ?: return
        host = null; old.expiry?.cancel(); old.grace?.cancel(); old.events?.cancel(); old.run?.cancel(); old.radio.stop()
    }
    private fun clearJoin() {
        joinGeneration++; pending = null; stopGuest()
        mutable.value = mutable.value.copy(joinPhase = JoinPhase.Idle)
    }
    private fun stopGuest() {
        deadline?.cancel(); deadline = null
        val old = guest ?: return
        guest = null
        work.launch { old.session.cancel() }
        release(old)
    }
    private fun release(lease: GuestLease) {
        lease.flush?.cancel(); lease.events?.cancel(); lease.run?.cancel(); lease.radio.stop()
    }
    private fun fail(message: String) { mutable.value = mutable.value.copy(joinPhase = JoinPhase.Failed(message)) }
    private suspend fun <T> command(block: suspend () -> T): T = withContext(main) {
        gate.withLock { check(!closed) { "Pairing coordinator closed" }; block() }
    }

    private fun realHost(inviter: PairingInviter, radio: PairingRadio): PairingHostSession {
        val session = PairingHost(inviter, radio, wallClockMillis, main)
        return object : PairingHostSession {
            override val events = session.events
            override suspend fun run() = session.run()
        }
    }
    private fun realGuest(code: PairingCode, radio: PairingRadio): PairingGuestSession {
        val session = PairingGuest(code, radio, main, work, derive = { c, n, _ -> withContext(cpu) { derive(c, n) } })
        return object : PairingGuestSession {
            override val events = session.events
            override suspend fun run() = session.run()
            override suspend fun confirm() { session.confirm() }
            override suspend fun cancel() = session.cancel()
        }
    }

    /** One underlying event consumer; observation never steals a frame from PairingGuest. */
    private class TappedRadio(private val radio: PairingRadio, private val scope: CoroutineScope,
        private val busy: suspend () -> Unit) : PairingRadio {
        private val output = Channel<PairingRadioEvent>(Channel.UNLIMITED)
        override val events: ReceiveChannel<PairingRadioEvent> = output
        private var pump: Job? = null
        private var stopped = false
        override fun start() {
            pump = scope.launch {
                try {
                    for (event in radio.events) {
                        if (event is PairingRadioEvent.Frame) {
                            val frame = try { PairingFrame.decode(event.bytes) } catch (_: PairingException) { null }
                            if (frame is PairingFrame.Refused && frame.error == PairingError.BUSY) busy()
                        }
                        output.send(event)
                    }
                } finally { output.close() }
            }
            radio.start()
        }
        override fun stop() {
            if (stopped) return
            stopped = true; radio.stop(); pump?.cancel(); output.close()
        }
        override fun connect(to: PairingPeer) = radio.connect(to)
        override suspend fun send(frame: ByteArray, to: LinkId) = radio.send(frame, to)
    }
}
