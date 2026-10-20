package com.beprajwal.entercom.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SystemAudioOutputTest {
    private class Focus : FocusBackend {
        var granted = true
        var requests = 0
        var abandons = 0
        var onRequest: (() -> Unit)? = null
        val callbacks = mutableListOf<(FocusChange) -> Unit>()
        override fun request(onChange: (FocusChange) -> Unit): Boolean {
            requests++; callbacks += onChange
            val action = onRequest; onRequest = null; action?.invoke()
            return granted
        }
        override fun abandon() { abandons++ }
        fun fire(change: FocusChange) = callbacks.last()(change)
    }
    private class Track(val autoRender: Boolean) : TrackDevice {
        var head = 0L
        var closed = 0
        var playing = false
        var error = false
        val written = mutableListOf<Float>()
        override fun write(samples: FloatArray, offset: Int, count: Int): Int {
            if (error) return -6
            written += samples.copyOfRange(offset, offset + count).asIterable()
            if (autoRender) head += count
            return count
        }
        override fun play() { playing = true }
        override fun pause() { playing = false }
        override fun flush() = Unit
        override fun renderedFrames() = head
        override fun close() { closed++ }
    }
    private class Engine : SpeechEngine {
        lateinit var callbacks: SpeechEngine.Listener
        var ready = true
        var stops = 0
        var closes = 0
        val spoken = mutableListOf<Pair<String, String>>()
        override fun setListener(listener: SpeechEngine.Listener) { this.callbacks = listener; if (ready) listener.onInitialized(true) }
        override fun voices() = listOf(SpeechVoice("offline", "en-US", false, true))
        override fun setVoice(name: String) = true
        override fun speak(text: String, id: String): Boolean { spoken += text to id; return true }
        override fun stop() { stops++; spoken.lastOrNull()?.second?.let(callbacks::onStop) }
        override fun close() { closes++ }
    }
    private class Rig(val scope: TestScope, ready: Boolean = true) {
        val focus = Focus()
        val engine = Engine().also { it.ready = ready }
        val tracks = mutableListOf<Track>()
        val changes = mutableListOf<FocusChange>()
        var idles = 0
        var autoRender = true
        var nextWriteFails = false
        var failFactoryAt = -1
        val system = SystemAudioOutput(focus, { _ -> Track(autoRender).also {
            it.error = nextWriteFails || tracks.size == failFactoryAt; nextWriteFails = false; tracks += it
        } }, engine, "en-US", scope, StandardTestDispatcher(scope.testScheduler), changes::add, onPlaybackIdle={idles++})
    }
    private suspend fun TestScope.rig(ready: Boolean = true, block: suspend Rig.() -> Unit) {
        val r = Rig(this, ready)
        try { r.block() } finally { r.system.close(); runCurrent(); r.system.awaitClosed() }
    }

    @Test fun queueKeepsOneLeaseThroughBothRogersAndSilentGaps() = runTest { rig {
        system.queue.enqueueClip(FloatArray(320)); system.queue.enqueueClip(FloatArray(640))
        scope.runCurrent()
        assertEquals(1, focus.requests); assertEquals(0, focus.abandons)
        assertFalse(system.isOwnAudioPlaying.value) // Rendered cue ended; the queue still owns its 50ms gap.
        assertEquals(2, tracks.size); assertEquals(0,idles)
        scope.advanceTimeBy(310); scope.runCurrent()
        assertEquals(4, tracks.size); assertEquals(1, focus.requests); assertEquals(0, focus.abandons)
        scope.advanceTimeBy(310); scope.runCurrent()
        assertTrue(system.queue.isIdle); assertEquals(1, focus.abandons);assertEquals(1,idles)
        assertTrue(tracks.all { it.closed == 1 })
    } }

    @Test fun deniedFocusCreatesNoTracksSpeechOrCueAndQueueStillAdvances() = runTest { rig {
        focus.granted = false
        system.queue.enqueueClip(FloatArray(320)); system.queue.enqueueSpeech("HELP")
        scope.runCurrent()
        assertTrue(tracks.isEmpty()); assertTrue(engine.spoken.isEmpty())
        assertTrue(system.queue.isIdle); assertFalse(system.isOwnAudioPlaying.value)
        assertEquals(focus.requests, focus.abandons);assertEquals(2,idles)
    } }

    @Test fun standaloneCueGetsItsOwnLeaseAndReplacementCannotReleaseNewCue() = runTest { rig {
        autoRender = false
        system.earcons.play(Earcon.Sent); assertFalse(system.isOwnAudioPlaying.value)
        scope.runCurrent(); assertTrue(system.isOwnAudioPlaying.value)
        system.earcons.play(Earcon.Error)
        scope.runCurrent()
        assertEquals(1, focus.requests); assertEquals(0, focus.abandons)
        assertTrue(system.isOwnAudioPlaying.value)
        system.earcons.stop(); assertFalse(system.isOwnAudioPlaying.value)
        assertEquals(0, focus.abandons)
        scope.runCurrent(); assertEquals(1, focus.abandons)
        assertTrue(tracks.all { it.closed == 1 })
    } }

    @Test fun listenOpenStaysInPttOwnAudioButDoesNotSuppressSameBreathSpeech() = runTest { rig {
        autoRender = false
        system.earcons.play(Earcon.ListenOpen); scope.runCurrent()
        assertTrue(system.isOwnAudioPlaying.value)
        assertFalse(system.speechEchoActive.value)
        system.queue.enqueueSpeech("HAZARD");scope.runCurrent()
        engine.callbacks.onStart(engine.spoken.last().second);scope.runCurrent()
        assertTrue(system.speechEchoActive.value)
        system.queue.flush();scope.runCurrent()
        assertFalse(system.speechEchoActive.value)
        system.earcons.play(Earcon.Error);scope.runCurrent()
        assertTrue(system.isOwnAudioPlaying.value);assertTrue(system.speechEchoActive.value)
        system.earcons.stop();scope.runCurrent()
        assertFalse(system.speechEchoActive.value)
    } }

    @Test fun queueIdleCannotReleaseOverlappingStandaloneCueLease() = runTest { rig {
        autoRender = false
        system.queue.enqueueClip(FloatArray(3200)); system.earcons.play(Earcon.ListenOpen)
        scope.runCurrent(); assertEquals(1, focus.requests)
        system.queue.flush(); scope.runCurrent()
        assertEquals(0, focus.abandons); assertTrue(system.isOwnAudioPlaying.value)
        system.earcons.stop(); scope.runCurrent()
        assertEquals(1, focus.abandons); assertFalse(system.isOwnAudioPlaying.value)
    } }

    @Test fun transientFocusParksRenderedCursorAndResumesUrgentBeforeClip() = runTest { rig {
        autoRender = false
        system.earcons.isEnabled = false
        system.queue.enqueueClip(FloatArray(3200) { it.toFloat() / 3200 }); scope.runCurrent()
        tracks.single().head = 41
        focus.fire(FocusChange.LossTransient); system.queue.enqueueSpeech("URGENT", urgent = true)
        scope.runCurrent()
        assertFalse(system.isOwnAudioPlaying.value); assertTrue(engine.spoken.isEmpty())
        assertEquals(0, focus.abandons)
        focus.fire(FocusChange.Gain); scope.runCurrent()
        assertEquals("URGENT", engine.spoken.single().first)
        engine.callbacks.onDone(engine.spoken.single().second); scope.runCurrent()
        assertEquals(41f / 3200, tracks.last().written.first(), 0f)
        assertEquals(3159, tracks.last().written.size)
        assertEquals(1, focus.requests)
    } }

    @Test fun canDuckSuspendsOnceAndGainResumesOnce() = runTest { rig {
        autoRender = false
        system.queue.enqueueClip(FloatArray(3200)); scope.runCurrent()
        focus.fire(FocusChange.LossCanDuck); focus.fire(FocusChange.LossTransient); scope.runCurrent()
        assertEquals(listOf(FocusChange.LossCanDuck), changes)
        assertFalse(system.isOwnAudioPlaying.value)
        focus.fire(FocusChange.Gain); focus.fire(FocusChange.Gain); scope.runCurrent()
        assertEquals(2, tracks.size)
        assertEquals(listOf(FocusChange.LossCanDuck, FocusChange.Gain), changes)
    } }

    @Test fun permanentLossFlushesAndOldGainCannotResumeIntoNewRun() = runTest { rig {
        autoRender = false
        system.queue.enqueueClip(FloatArray(3200)); scope.runCurrent()
        val oldCallback = focus.callbacks.single()
        focus.fire(FocusChange.LossPermanent); scope.runCurrent()
        assertTrue(system.queue.isIdle); assertFalse(system.isOwnAudioPlaying.value)
        assertEquals(1, focus.abandons)
        system.queue.enqueueSpeech("NEW LOOP")
        oldCallback(FocusChange.Gain); scope.runCurrent()
        assertEquals(2, focus.requests)
        assertEquals(listOf("NEW LOOP"), engine.spoken.map { it.first })
        assertEquals(listOf(FocusChange.LossPermanent), changes)
    } }

    @Test fun offAirStopRetiresOldGainAndRemainsReusable() = runTest { rig {
        autoRender = false
        system.queue.enqueueClip(FloatArray(3200)); scope.runCurrent()
        val oldCallback = focus.callbacks.single()
        focus.fire(FocusChange.LossTransient)
        system.stop(); scope.runCurrent()
        oldCallback(FocusChange.Gain); scope.runCurrent()
        assertTrue(system.queue.isIdle); assertEquals(1, tracks.size)
        system.queue.enqueueSpeech("NEW LOOP")
        assertEquals(2, focus.requests); assertEquals("NEW LOOP", engine.spoken.single().first)
    } }

    @Test fun pendingInitializationOwnsNoFocusAndSoundingBeginsAtPlatformStart() = runTest { rig(ready = false) {
        system.queue.enqueueSpeech("HELP")
        assertEquals(0, focus.requests); assertFalse(system.isOwnAudioPlaying.value)
        engine.callbacks.onInitialized(true)
        assertEquals(1, focus.requests); assertFalse(system.isOwnAudioPlaying.value)
        val id = engine.spoken.single().second
        engine.callbacks.onStart(id); assertTrue(system.isOwnAudioPlaying.value)
        engine.callbacks.onError(id, "failure")
        assertFalse(system.isOwnAudioPlaying.value); assertEquals(1, focus.abandons)
        assertTrue(tracks.isEmpty()); assertTrue(system.queue.isIdle)
    } }

    @Test fun speechTimeoutReleasesQueueHoldWithoutRoger() = runTest { rig {
        system.queue.enqueueSpeech("HELP")
        engine.callbacks.onStart(engine.spoken.single().second)
        scope.advanceTimeBy(30000); scope.runCurrent()
        assertFalse(system.isOwnAudioPlaying.value); assertTrue(system.queue.isIdle)
        assertEquals(1, focus.abandons); assertTrue(tracks.isEmpty())
    } }

    @Test fun failedRogerReleasesCueHoldButPreservesQueueLeaseForNextSpeech() = runTest { rig {
        failFactoryAt = 1 // Clip succeeds; its following roger track fails its first write.
        system.queue.enqueueClip(FloatArray(320))
        system.queue.enqueueSpeech("NEXT")
        scope.runCurrent()
        assertEquals(2, tracks.size)
        assertTrue(tracks.all { it.closed == 1 })
        assertEquals("NEXT", engine.spoken.single().first)
        assertEquals(0, scope.testScheduler.currentTime)
        assertEquals(1, focus.requests); assertEquals(0, focus.abandons)
        engine.callbacks.onDone(engine.spoken.single().second)
        assertEquals(1, focus.abandons)
    } }

    @Test fun oldIdleCannotReleaseNewLeaseCreatedBySoundingObserver() = runTest { rig {
        autoRender = false
        var heard = false; var replace = true
        scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
            system.isOwnAudioPlaying.collect { sounding ->
                if (sounding) heard = true
                else if (heard && replace) {
                    replace = false
                    system.playClip(FloatArray(640), 0) {}
                }
            }
        }
        system.playClip(FloatArray(320), 0) {}; scope.runCurrent()
        system.playbackDidBecomeIdle(); scope.runCurrent()
        assertEquals(2, tracks.size)
        assertTrue(system.isOwnAudioPlaying.value)
        assertEquals(1, focus.requests)
        assertEquals("Old idle cannot abandon the replacement's lease", 0, focus.abandons)
        assertEquals("Old idle cannot announce a replacement as idle",0,idles)
        system.playbackDidBecomeIdle(); scope.runCurrent()
        assertEquals(1, focus.abandons)
    } }

    @Test fun reentrantFocusReplacementCannotLoseNewLeaseBeforeIdle() = runTest { rig {
        autoRender = false
        val obsolete = mutableListOf<PlaybackOutcome>()
        focus.onRequest = {
            focus.fire(FocusChange.LossPermanent)
            system.playClip(FloatArray(640), 0) {}
        }
        system.playClip(FloatArray(320), 0, obsolete::add); scope.runCurrent()
        assertEquals(listOf(PlaybackOutcome.Cancelled), obsolete)
        assertEquals(2, focus.requests); assertEquals(1, focus.abandons)
        assertEquals(640, tracks.single().written.size)
        system.playbackDidBecomeIdle(); scope.runCurrent()
        assertEquals("A replaced focus request must not orphan the newer lease", 2, focus.abandons)
    } }

    @Test fun oldFocusPolicyCannotCancelCueOrInterruptLoopStartedBySoundingObserver() = runTest {
        for (change in listOf(FocusChange.LossTransient, FocusChange.LossPermanent)) rig {
            autoRender = false
            var heard = false; var restart = true
            val observing = scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                system.isOwnAudioPlaying.collect { sounding ->
                    if (sounding) heard = true
                    else if (heard && restart) {
                        restart = false
                        system.stop()
                        system.queue.enqueueClip(FloatArray(640))
                        system.earcons.play(Earcon.Sent)
                    }
                }
            }
            try {
                system.queue.enqueueClip(FloatArray(3200)); scope.runCurrent()
                focus.fire(change); scope.runCurrent()
                assertTrue("Old $change must not notify policy for the new loop", changes.isEmpty())
                assertFalse(system.queue.isIdle)
                assertEquals("New clip and standalone cue must both survive", 2, tracks.count { it.playing })
                assertTrue(system.isOwnAudioPlaying.value)
            } finally { observing.cancel() }
        }
    }

    @Test fun closeCancelsBothChannelsAndShutsSpeechDownOnceAfterPhysicalRelease() = runTest { rig {
        autoRender = false
        system.queue.enqueueClip(FloatArray(3200)); system.earcons.play(Earcon.Error); scope.runCurrent()
        system.close(); system.close(); scope.runCurrent(); system.awaitClosed()
        assertTrue(tracks.all { it.closed == 1 }); assertEquals(1, engine.closes)
        assertEquals(1, focus.abandons); assertFalse(system.isOwnAudioPlaying.value)
        val count = tracks.size
        system.queue.enqueueClip(FloatArray(320)); system.earcons.play(Earcon.Sent); scope.runCurrent()
        assertEquals(count, tracks.size)
    } }
}
