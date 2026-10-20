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
    private val closePairing: () -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    private val mutable = MutableStateFlow(LoopState())
    val state: StateFlow<LoopState> = mutable.asStateFlow()
    private val commands = Mutex()
    private var runtimeRunning = false
    private var runningLoopId: LoopId? = null
    private val namesByNode = linkedMapOf<NodeId, String>()
    private var unsaved = false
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
        val past = like?.let { id -> mutable.value.library.past.firstOrNull { it.loopId == id } }
        val draft = past?.template?.let { StartDraft(past.name, it) }
        mutable.value = mutable.value.copy(route = LoopRoute.Start, error = null, startDraft = draft)
    }

    suspend fun navigate(route: LoopRoute) = command { mutable.value = mutable.value.copy(route = route, error = null) }

    suspend fun removePast(id: LoopId): Boolean = command {
        commit(mutable.value.library.removePast(id), "COULDN'T REMOVE HISTORY · STORAGE ERROR")
    }

    /** Save first; pairing confirms only after true, then calls finishJoin to replace the old runtime. */
    suspend fun saveJoined(loop: Loop): Boolean = command {
        if (mutable.value.load != LoopLoad.Ready) return@command false
        val next = try { mutable.value.library.add(loop.withoutSigningKey, wallClockMillis()) }
        catch (_: LoopLibraryException) {
            mutable.value = mutable.value.copy(error = "THIS LOOP HAS ENDED")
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
        catch (_: Exception) { mutable.value = mutable.value.copy(error = "KEYS SAVED · SEND FAILED") }
        true
    }

    suspend fun onEvent(event: MessengerEvent, runtimeGeneration: Long) = command {
        if (runtimeGeneration != generation || !runtimeRunning) return@command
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
        if (!persist(next)) mutable.value = mutable.value.copy(error = "STORAGE ERROR · CHANGES NOT SAVED")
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
            mutable.value = mutable.value.copy(error = failureMessage)
            return false
        }
        mutable.value = mutable.value.copy(library = next)
        return true
    }

    private suspend fun persist(next: LoopLibrary): Boolean = try {
        withContext(ioDispatcher) { store.save(next) }
        unsaved = false
        mutable.value = mutable.value.copy(error = null)
        true
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { unsaved = true; false }

    private fun replaceRuntime() { stopRuntime(); startSelected() }
    private fun stopRuntime() {
        closePairing()
        if (runtimeRunning) runtime.stop()
        runtimeRunning = false
        runningLoopId = null
        namesByNode.clear()
        generation++
        runtime.clearTraffic()
    }
    private fun startSelected() {
        val loop = mutable.value.library.active?.loop ?: return
        if (!canStart()) { mutable.value = mutable.value.copy(error = "BLUETOOTH PERMISSION OR POWER REQUIRED"); return }
        generation++
        try {
            runtime.start(loop, callSign())
            runningLoopId = loop.loopId
            runtimeRunning = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { mutable.value = mutable.value.copy(error = "ON AIR UNAVAILABLE · TRY AGAIN") }
    }
    private fun copyLoop(loop: Loop, config: LoopConfig) = Loop(loop.loopId, loop.keyData, config, loop.starter, loop.signingKey)
}
