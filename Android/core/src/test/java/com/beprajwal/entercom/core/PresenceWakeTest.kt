package com.beprajwal.entercom.core

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locked phone: while the phone sleeps between radio wakes the presence timer
 * sleeps too; `tickPresenceIfDue` (and every transport event, with the timer
 * on) keeps our presence on the neighbours' cadence, at most once per
 * interval however many wakes.
 */
class PresenceWakeTest {
    private val link = LinkId("L1")

    private suspend fun TestScope.rig(clock: ManualClock, timer: Boolean): Pair<ScriptedTransport, Messenger> {
        val t = ScriptedTransport()
        val m = Messenger(
            NodeId(1u), "Alice", t, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
            relayDelay = { 0 }, linkUpPresenceDelay = 0, runsPresenceTimer = timer, helloRetry = null,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        EventRecorder(mesh(), m.events)
        mesh().launch { m.run() }
        onTeardown { t.stop() }
        t.emit(TransportEvent.LinkUp(LinkInfo(link, MessengerTest.caps, NodeId(2u))))
        // The timer (when on) never lets the clock go idle.
        quiet(m) { t.emittedFrames }
        return t to m
    }

    private fun presences(t: ScriptedTransport): Int = t.sent.count { typeOf(it.second) == MessageType.PRESENCE }

    @Test
    fun atMostOnePresencePerIntervalHoweverManyWakes() = runMeshTest {
        val clock = ManualClock()
        val (t, m) = rig(clock, timer = false)
        val before = presences(t)
        // The interval started when the messenger did: not due yet.
        assertFalse(m.tickPresenceIfDue())
        clock.advance(3.0)
        repeat(5) { assertFalse(m.tickPresenceIfDue()) }
        clock.advance(7.0)
        assertTrue(m.tickPresenceIfDue())
        repeat(5) { assertFalse(m.tickPresenceIfDue()) }
        assertEquals(before + 1, presences(t))
        // A long sleep (phone locked, no wakes): one presence on the next wake.
        clock.advance(300.0)
        assertTrue(m.tickPresenceIfDue())
        assertFalse(m.tickPresenceIfDue())
        assertEquals(before + 2, presences(t))
    }

    @Test
    fun aRegularTickResetsTheInterval() = runMeshTest {
        val clock = ManualClock()
        val (_, m) = rig(clock, timer = false)
        clock.advance(9.0)
        m.tickPresence()
        clock.advance(9.0)
        assertFalse(m.tickPresenceIfDue())
        clock.advance(1.0)
        assertTrue(m.tickPresenceIfDue())
    }

    @Test
    fun aWallClockGoingBackIsDue() = runMeshTest {
        val clock = ManualClock()
        val (_, m) = rig(clock, timer = false)
        clock.advance(20.0)
        m.tickPresence()
        clock.advance(-15.0)
        assertTrue(m.tickPresenceIfDue())
    }

    /** With the timer on (the app), any inbound frame is a wake: the first one after the interval sends a presence, the rest don't. */
    @Test
    fun inboundFramesAreWakesWhenTheTimerRuns() = runMeshTest {
        val clock = ManualClock()
        val (t, m) = rig(clock, timer = true)
        val before = presences(t)
        t.emit(TransportEvent.Frame(link, MessengerTest.frame(msgId = 900u, sender = 2u)))
        testScheduler.runCurrent()
        assertEquals(t.emittedFrames, m.framesHandled)
        assertEquals(before, presences(t))
        clock.advance(11.0)
        for (id in 901uL..905uL) t.emit(TransportEvent.Frame(link, MessengerTest.frame(msgId = id, sender = 2u)))
        // runCurrent, never advanceUntilIdle: the timer is on.
        testScheduler.runCurrent()
        assertEquals(t.emittedFrames, m.framesHandled)
        assertEquals(before + 1, presences(t))
        testScheduler.advanceTimeBy(50)
        assertEquals(before + 1, presences(t))
    }
}
