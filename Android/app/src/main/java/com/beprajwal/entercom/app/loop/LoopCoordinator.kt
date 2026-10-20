package com.beprajwal.entercom.app.loop

import com.beprajwal.entercom.core.BroadcastResult
import com.beprajwal.entercom.core.MessageType
import com.beprajwal.entercom.core.MessengerEvent
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.Text
import com.beprajwal.entercom.loop.Crypto
import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.loop.LoopConfig
import com.beprajwal.entercom.loop.LoopConfigMessage
import com.beprajwal.entercom.loop.LoopConfigRejectionException
import com.beprajwal.entercom.loop.LoopDecodeException
import com.beprajwal.entercom.loop.LoopEndMessage
import com.beprajwal.entercom.loop.LoopEndRejectionException
import com.beprajwal.entercom.loop.LoopId
import com.beprajwal.entercom.loop.LoopLibrary
import com.beprajwal.entercom.loop.LoopLibraryException
import com.beprajwal.entercom.loop.LoopStore
import com.beprajwal.entercom.loop.LoopTemplate
import com.beprajwal.entercom.loop.PastReason
import com.beprajwal.entercom.loop.applying
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The existing service/stack implements this; the coordinator never builds another transport. */
interface LoopRuntime {
    fun start(loop: Loop, callSign: String)
    fun stop()
    suspend fun broadcast(type: MessageType, payload: ByteArray): BroadcastResult
    fun clearTraffic()
}

/** Serialized loop commands, with every blocking store operation on the IO lane. */
class LoopCoordinator(
    private val store: LoopStore,
    private val nodeId: () -> NodeId,
    private val callSign: () -> String,
    private val runtime: LoopRuntime,
    private val mainDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    private val scope: CoroutineScope,
    private val wallClockMillis: () -> Long,
    private val monotonicMillis: () -> Long,
    private val canStart: () -> Boolean = { true },
    private val isUnlocked: () -> Boolean = { true },
    private val closePairing: () -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    private val mutable = MutableStateFlow(LoopState())
    val state: StateFlow<LoopState> = mutable.asStateFlow()
    private val commands = Mutex()
    private val origins = ArrayDeque<LoopRoute>()
    private var runtimeRunning = false
    private var runningLoopId: LoopId? = null
    private val namesByNode = linkedMapOf<NodeId, String>()
    private var unsaved = false
    private var endDeletionPending = false
    private var graceJob: Job? = null
    private var endSendJob: Job? = null
    private var retryJob: Job? = null
    private val pendingDeliveries = linkedMapOf<ULong, Int>()
    val canSend: Boolean get() = runtimeRunning && mutable.value.library.activeId == runningLoopId &&
        mutable.value.library.activeId != null && mutable.value.endingUntilMillis == null
    var generation: Long = 0
        private set

    private suspend fun <T> command(block: suspend () -> T): T = withContext(mainDispatcher) { commands.withLock { block() } }

    suspend fun load(): Boolean = command {
        if (mutable.value.load == LoopLoad.Ready) return@command true
        mutable.value = mutable.value.copy(load = LoopLoad.Loading)
        val loaded = try { withContext(ioDispatcher) { store.load() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            mutable.value = mutable.value.copy(load = LoopLoad.Failed("STORAGE ERROR"))
            return@command false
        }
        mutable.value = LoopState(loaded, LoopLoad.Ready, if (loaded.active != null) LoopRoute.Talk else LoopRoute.NoLoop)
        if (loaded.active != null) startSelected()
        true
    }

    suspend fun create(name: String, template: LoopTemplate): Boolean = command {
        if (mutable.value.load != LoopLoad.Ready) return@command false
        val fitted = LoopConfig.fittingName(Text.uppercased(name.trim(Text::isWhitespace)))
        val loop = Loop.create(fitted, template, nodeId(), Text.uppercased(callSign()), wallClockMillis())
        val next = mutable.value.library.add(loop, wallClockMillis())
        if (!commit(next, "COULDN'T SAVE THE LOOP · STORAGE ERROR")) return@command false
        replaceRuntime()
        mutable.value = mutable.value.copy(route = LoopRoute.Invite, startDraft = null)
        log("LOOP ${loop.name} STARTED")
        true
    }

    suspend fun switchTo(id: LoopId): Boolean = command {
        val library = mutable.value.library
        if (library.saved(id) == null) return@command false
        if (library.activeId == id) {
            mutable.value = mutable.value.copy(route = LoopRoute.Talk)
            return@command true
        }
        if (!commit(library.activate(id, wallClockMillis()), "COULDN'T SWITCH · STORAGE ERROR")) return@command false
        replaceRuntime()
        mutable.value = mutable.value.copy(route = LoopRoute.Talk)
        true
    }

    suspend fun leave(): Boolean = command {
        val library = mutable.value.library
        val id = library.activeId ?: return@command false
        val next = library.retire(id, PastReason.Left, wallClockMillis())
        if (!commit(next, "COULDN'T LEAVE · STORAGE ERROR")) return@command false
        stopRuntime()
        mutable.value = mutable.value.copy(route = if (next.saved.isNotEmpty() || next.past.isNotEmpty()) LoopRoute.MyLoops else LoopRoute.NoLoop)
        true
    }

    suspend fun openStart(like: LoopId? = null) = command {
        if (mutable.value.route != LoopRoute.Start) origins.addLast(mutable.value.route)
        val past = like?.let { id -> mutable.value.library.past.firstOrNull { it.loopId == id } }
        val draft = past?.template?.let { StartDraft(past.name, it) }
        mutable.value = mutable.value.copy(route = LoopRoute.Start, error = uiError(null), startDraft = draft)
    }

    suspend fun navigate(route: LoopRoute) = command { mutable.value = mutable.value.copy(route = route, error = uiError(null)) }

    /** UI history stays with the service, never a Bundle or a secret-bearing navigation argument. */
    suspend fun openRoute(route: LoopRoute) = command {
        val next = route.validated(mutable.value.library)
        if (next != mutable.value.route) origins.addLast(mutable.value.route)
        mutable.value = mutable.value.copy(route = next, error = uiError(null))
    }
    suspend fun back() = command {
        val current = mutable.value.route
        var next: LoopRoute? = null
        while (origins.isNotEmpty() && next == null) {
            val candidate = origins.removeLast()
            if (candidate != current && candidate.validated(mutable.value.library) == candidate) next = candidate
        }
        mutable.value = mutable.value.copy(route = next ?: if (mutable.value.library.active != null) LoopRoute.Talk else LoopRoute.NoLoop,
            error = uiError(null), startDraft = null)
    }

    suspend fun removePast(id: LoopId): Boolean = command {
        commit(mutable.value.library.removePast(id), "COULDN'T REMOVE HISTORY · STORAGE ERROR")
    }

    /** Save first; pairing confirms only after true, then calls finishJoin to replace the old runtime. */
    suspend fun saveJoined(loop: Loop): Boolean = command {
        if (mutable.value.load != LoopLoad.Ready) return@command false
        val next = try { mutable.value.library.add(loop.withoutSigningKey, wallClockMillis()) }
        catch (_: LoopLibraryException) {
            mutable.value = mutable.value.copy(error = uiError("THIS LOOP HAS ENDED"))
            return@command false
        }
        commit(next, "COULDN'T SAVE THE LOOP · STORAGE ERROR")
    }

    suspend fun finishJoin() = command {
        replaceRuntime()
        mutable.value = mutable.value.copy(route = LoopRoute.Talk)
    }

    suspend fun editKeys(name: String, template: LoopTemplate): Boolean = command {
        val loop = mutable.value.library.active?.loop ?: return@command false
        val fitted = LoopConfig.fittingName(Text.uppercased(name.trim(Text::isWhitespace)))
        if (fitted == loop.name && template == loop.template) return@command true
        val config = loop.config.edited(nodeId(), name = fitted, template = template)
        val edited = copyLoop(loop, config)
        if (!commit(mutable.value.library.update(edited), "COULDN'T SAVE KEYS · STORAGE ERROR")) return@command false
        try { runtime.broadcast(MessageType.LOOP_CONFIG, LoopConfigMessage.payload(config)) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { mutable.value = mutable.value.copy(error = uiError("KEYS SAVED · SEND FAILED")) }
        true
    }

    suspend fun onEvent(event: MessengerEvent, runtimeGeneration: Long) = command {
        if (runtimeGeneration != generation || !runtimeRunning) return@command
        if (event is MessengerEvent.Delivery) {
            noteEndDelivery(event)
            return@command
        }
        val library = mutable.value.library
        val loop = library.active?.loop ?: return@command
        // saveJoined commits the next selection before PAIR3 and runtime replacement.
        // Old authenticated traffic still belongs exclusively to its original loop.
        if (loop.loopId != runningLoopId) return@command
        when (event) {
            is MessengerEvent.RosterChanged -> {
                namesByNode.clear()
                event.entries.forEach { entry -> entry.name?.let { namesByNode[entry.nodeId] = Text.uppercased(it) } }
            }
            is MessengerEvent.PeersChanged -> event.peers.forEach { peer ->
                val node = peer.nodeId
                val name = peer.name
                if (node != null && name != null) namesByNode[node] = Text.uppercased(name)
            }
            else -> Unit
        }
        while (namesByNode.size > 256) namesByNode.remove(namesByNode.keys.first())
        val next = when (event) {
            is MessengerEvent.Received -> {
                if (event.envelope.type == MessageType.LOOP_END) {
                    receivedEnd(loop, event.envelope.payload)
                    return@command
                }
                if (event.envelope.type != MessageType.LOOP_CONFIG) return@command
                val config = try { loop.config.applying(LoopConfigMessage.decode(event.envelope.payload), event.envelope.senderId) }
                catch (_: LoopDecodeException) { return@command }
                catch (_: LoopConfigRejectionException) { return@command }
                if (config == null) return@command
                val senderName = namesByNode[event.envelope.senderId]
                    ?: event.from.name?.takeIf { event.from.nodeId == event.envelope.senderId }
                    ?: "MEMBER"
                log("KEYS UPDATED BY ${Text.uppercased(senderName)}")
                library.update(copyLoop(loop, config))
            }
            is MessengerEvent.RosterChanged -> library
                .noteMembers(event.entries.mapNotNull { it.name }.map(Text::uppercased), loop.loopId)
                .noteNodes(event.entries.map { it.nodeId }, loop.loopId)
            is MessengerEvent.PeersChanged -> library
                .noteMembers(event.peers.mapNotNull { it.name }.map(Text::uppercased), loop.loopId)
                .noteNodes(event.peers.mapNotNull { it.nodeId }, loop.loopId)
            is MessengerEvent.Delivery -> return@command
        }
        if (next == library) return@command
        // Authenticated remote config/history stays correct in memory if disk is temporarily unavailable.
        mutable.value = mutable.value.copy(library = next)
        if (!persist(next)) mutable.value = mutable.value.copy(error = uiError("STORAGE ERROR · CHANGES NOT SAVED"))
    }

    /** The durable tombstone and secret deletion commit before any signed end is sent. */
    suspend fun end(): Boolean = command {
        val library = mutable.value.library
        val loop = library.active?.loop ?: return@command false
        if (!runtimeRunning || runningLoopId != loop.loopId || !loop.isStarter || !isUnlocked()) return@command false
        val endedAt = wallClockMillis()
        val payload = LoopEndMessage.payload(loop, endedAt)
        val next = library.retire(loop.loopId, PastReason.EndedBy(loop.starter?.name ?: Text.uppercased(callSign())), endedAt)
        if (!commit(next, "COULDN'T END THE LOOP · STORAGE ERROR")) return@command false
        closePairing()
        runtime.clearTraffic()
        val token = generation
        val until = holdOnAir()
        mutable.value = mutable.value.copy(route = LoopRoute.MyLoops, endReport = EndReport(loop.name, untilMillis = until))
        endSendJob = scope.launch(mainDispatcher) {
            val current = command { generation == token && runningLoopId == loop.loopId && mutable.value.endReport?.untilMillis == until }
            if (!current) return@launch
            val result = try { runtime.broadcast(MessageType.LOOP_END, payload) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                command { if (generation == token && mutable.value.endReport?.untilMillis == until)
                    mutable.value = mutable.value.copy(error = uiError("END SAVED · SEND FAILED")) }
                return@launch
            }
            command {
                val report = mutable.value.endReport
                if (generation == token && report?.untilMillis == until) {
                    val heard = pendingDeliveries.remove(result.msgId) ?: 0
                    mutable.value = mutable.value.copy(endReport = report.copy(msgId = result.msgId, heard = heard))
                }
            }
        }
        true
    }

    private suspend fun receivedEnd(loop: Loop, payload: ByteArray) {
        val next = try { mutable.value.library.applyEnd(payload, loop.loopId) }
        catch (_: LoopEndRejectionException) {
            mutable.value = mutable.value.copy(rejectedEnds = mutable.value.rejectedEnds + 1)
            log("END IGNORED · NOT FROM THE STARTER")
            return
        }
        mutable.value = mutable.value.copy(library = next, route = LoopRoute.Ended(loop.loopId), endReport = null)
        closePairing()
        runtime.clearTraffic()
        holdOnAir()
        if (!persist(next)) {
            endDeletionPending = true
            mutable.value = mutable.value.copy(error = "KEY NOT DELETED YET · STORAGE ERROR")
            scheduleEndSaveRetry()
        }
    }

    private fun holdOnAir(): Long {
        val token = generation
        val id = runningLoopId
        val until = wallClockMillis() + END_GRACE_MILLIS
        val untilMonotonic = monotonicMillis() + END_GRACE_MILLIS
        pendingDeliveries.clear()
        graceJob?.cancel()
        mutable.value = mutable.value.copy(endingUntilMillis = until)
        graceJob = scope.launch(mainDispatcher) {
            delay(maxOf(0, untilMonotonic - monotonicMillis()))
            command {
                if (generation == token && runningLoopId == id) {
                    stopRuntime(closePairingSession = false)
                }
            }
        }
        return until
    }

    private fun noteEndDelivery(event: MessengerEvent.Delivery) {
        val report = mutable.value.endReport ?: return
        if (report.msgId == event.msgId) {
            if (event.acked > report.heard) mutable.value = mutable.value.copy(endReport = report.copy(heard = event.acked))
        } else if (report.msgId == null) {
            pendingDeliveries[event.msgId] = maxOf(event.acked, pendingDeliveries[event.msgId] ?: 0)
            while (pendingDeliveries.size > 64) pendingDeliveries.remove(pendingDeliveries.keys.first())
        }
    }

    private fun scheduleEndSaveRetry() {
        retryJob?.cancel()
        retryJob = scope.launch(mainDispatcher) {
            for (attempt in 0 until 6) {
                delay(1000L shl attempt)
                val complete = command {
                    if (!unsaved) true else {
                        val saved = persist(mutable.value.library)
                        if (!saved) mutable.value = mutable.value.copy(error = "KEY NOT DELETED YET · STORAGE ERROR")
                        saved
                    }
                }
                if (complete) return@launch
            }
        }
    }

    suspend fun resume() {
        command {
            if (unsaved) persist(mutable.value.library)
            if (!runtimeRunning && mutable.value.load == LoopLoad.Ready && mutable.value.library.active != null) startSelected()
        }
        reloadSigningKeys()
    }

    suspend fun reloadSigningKeys() {
        val shouldRead = command { mutable.value.load == LoopLoad.Ready && !unsaved && mutable.value.library.saved.any { !it.loop.isStarter && it.loop.starter?.nodeId == nodeId() } }
        if (!shouldRead) return
        val fresh = try { withContext(ioDispatcher) { store.peek() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return }
        command {
            if (unsaved) return@command
            var next = mutable.value.library
            for (entry in fresh.saved) {
                val seed = entry.loop.signingKey ?: continue
                val mine = next.saved(entry.loop.loopId)?.loop ?: continue
                val starter = mine.starter ?: continue
                if (mine.isStarter || !Crypto.constantTimeEquals(mine.keyData, entry.loop.keyData) ||
                    !Crypto.constantTimeEquals(Loop.publicKeyFor(seed), starter.publicKey)) continue
                next = next.update(Loop(mine.loopId, mine.keyData, mine.config, starter, seed))
            }
            if (next != mutable.value.library) mutable.value = mutable.value.copy(library = next)
        }
    }

    private suspend fun commit(next: LoopLibrary, failureMessage: String): Boolean {
        if (!persist(next)) {
            mutable.value = mutable.value.copy(error = uiError(failureMessage))
            return false
        }
        mutable.value = mutable.value.copy(library = next)
        return true
    }

    private suspend fun persist(next: LoopLibrary): Boolean = try {
        withContext(ioDispatcher) { store.save(next) }
        unsaved = false
        endDeletionPending = false
        val retry = retryJob
        retryJob = null
        if (retry != currentCoroutineContext()[Job]) retry?.cancel()
        mutable.value = mutable.value.copy(error = null)
        true
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { unsaved = true; false }

    private fun replaceRuntime() {
        stopRuntime()
        mutable.value = mutable.value.copy(endingUntilMillis = null, endReport = null)
        startSelected()
    }
    private fun stopRuntime(closePairingSession: Boolean = true) {
        endSendJob?.cancel()
        endSendJob = null
        graceJob?.cancel()
        graceJob = null
        pendingDeliveries.clear()
        mutable.value = mutable.value.copy(endingUntilMillis = null)
        if (closePairingSession) closePairing()
        if (runtimeRunning) runtime.stop()
        runtimeRunning = false
        runningLoopId = null
        namesByNode.clear()
        generation++
        runtime.clearTraffic()
    }
    private fun startSelected() {
        val loop = mutable.value.library.active?.loop ?: return
        if (!canStart()) { mutable.value = mutable.value.copy(error = uiError("BLUETOOTH PERMISSION OR POWER REQUIRED")); return }
        generation++
        try {
            runtime.start(loop, callSign())
            runningLoopId = loop.loopId
            runtimeRunning = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { mutable.value = mutable.value.copy(error = uiError("ON AIR UNAVAILABLE · TRY AGAIN")) }
    }
    private fun uiError(proposed: String?): String? = if (endDeletionPending) "KEY NOT DELETED YET · STORAGE ERROR" else proposed
    private companion object { const val END_GRACE_MILLIS = 30_000L }
    private fun copyLoop(loop: Loop, config: LoopConfig) = Loop(loop.loopId, loop.keyData, config, loop.starter, loop.signingKey)
}
