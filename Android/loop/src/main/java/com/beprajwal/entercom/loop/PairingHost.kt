package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.LinkId
import com.beprajwal.entercom.core.PairingRadio
import com.beprajwal.entercom.core.PairingRadioEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withContext

/** Routes each link's handshake on the caller's serial dispatcher. */
class PairingHost(
    private val inviter: PairingInviter,
    private val radio: PairingRadio,
    private val wallClockMillis: () -> Long,
    private val dispatcher: CoroutineDispatcher,
) {
    sealed interface Event {
        data class Handshake(val link: LinkId) : Event
        data class Joined(val count: Int) : Event
        data class Refused(val error: PairingError) : Event
    }

    private val output = Channel<Event>(Channel.UNLIMITED)
    val events: ReceiveChannel<Event> = output
    private val sessions = mutableMapOf<LinkId, PairingSession>()
    private var running = false

    suspend fun status(): PairingInviter.Status = withContext(dispatcher) { inviter.status(wallClockMillis()) }
    suspend fun joinedCount(): Int = withContext(dispatcher) { inviter.joinedCount }

    /** One consumer for this radio for its entire lifetime, including after stop. */
    suspend fun run() = withContext(dispatcher) {
        if (running) return@withContext
        running = true
        try {
            for (event in radio.events) {
                when (event) {
                    is PairingRadioEvent.Frame -> receive(event.bytes, event.link)
                    is PairingRadioEvent.LinkDown -> sessions.remove(event.link)
                    is PairingRadioEvent.LinkUp, is PairingRadioEvent.Discovered,
                    is PairingRadioEvent.ConnectFailed -> Unit
                }
            }
        } finally {
            sessions.clear()
            output.close()
        }
    }

    private suspend fun receive(bytes: ByteArray, link: LinkId) {
        val reply = try {
            when (val frame = PairingFrame.decode(bytes)) {
                is PairingFrame.Pair1 -> {
                    val response = inviter.receivePair1(frame.body, wallClockMillis())
                    sessions[link] = response.session
                    output.trySend(Event.Handshake(link))
                    PairingFrame.Pair2(response.pair2)
                }
                is PairingFrame.Pair3 -> {
                    val session = sessions.remove(link) ?: throw PairingException(PairingError.AUTH_FAILED)
                    inviter.receivePair3(frame.body, session, wallClockMillis())
                    output.trySend(Event.Joined(inviter.joinedCount))
                    return
                }
                is PairingFrame.Pair2, is PairingFrame.Refused -> throw PairingException(PairingError.MALFORMED)
            }
        } catch (failure: PairingException) {
            output.trySend(Event.Refused(failure.error))
            PairingFrame.Refused(failure.error)
        }
        try {
            radio.send(reply.encoded, link)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Disclosure already happened; a lost radio cannot undo the attempt.
        }
    }
}
