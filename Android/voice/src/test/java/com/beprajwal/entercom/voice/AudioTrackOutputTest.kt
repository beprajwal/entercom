package com.beprajwal.entercom.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class AudioTrackOutputTest {
    private open class Device : TrackDevice {
        val writes = mutableListOf<FloatArray>()
        val events = mutableListOf<String>()
        var writeLimit = Int.MAX_VALUE
        var zeroWrites = 0
        var error = 0
        var head = 0L
        var closes = 0
        var marker: (() -> Unit)? = null
        override fun write(samples: FloatArray, offset: Int, count: Int): Int {
            if (zeroWrites-- > 0) return 0
            if (error < 0) return error
            val accepted = minOf(count, writeLimit)
            writes += samples.copyOfRange(offset, offset + accepted)
            events += "write"
            return accepted
        }
        override fun play() { events += "play" }
        override fun pause() { events += "pause" }
        override fun flush() { events += "flush"; head = 0 }
        override fun renderedFrames() = head
        override fun close() { closes++; events += "close" }
        override fun setCompletionMarker(frames: Int, onReached: () -> Unit) { marker = onReached }
    }
    private class Rig(val scope: TestScope) {
        val devices = mutableListOf<Device>()
        val outcomes = mutableListOf<PlaybackOutcome>()
        var next = Device()
        var gate: PlaybackOutcome? = null
        val output = AudioTrackOutput({ rate ->
            assertEquals(16000, rate)
            next.also { devices += it }
        }, scope, StandardTestDispatcher(scope.testScheduler), { gate })
        fun play(samples: FloatArray = FloatArray(320) { .2f }, from: Int = 0) = output.playClip(samples, from) {
            outcomes += it
        }
    }
    private suspend fun TestScope.rig(block: suspend Rig.() -> Unit) {
        val rig = Rig(this)
        try { rig.block() } finally { rig.output.close(); runCurrent(); rig.output.awaitClosed() }
    }

    @Test fun finalWriteIsNotNaturalEndAndPauseUsesRenderedCursorBeforeFlush() = runTest { rig {
        play(FloatArray(1000), 100); scope.runCurrent()
        assertEquals(900, next.writes.sumOf { it.size })
        assertTrue(outcomes.isEmpty())
        next.head = 71
        assertEquals(171, output.pauseClip())
        assertTrue(outcomes.isEmpty())
        scope.runCurrent()
        assertEquals(listOf(PlaybackOutcome.Cancelled), outcomes)
        assertEquals(listOf("pause", "flush", "close"), next.events.takeLast(3))
    } }

    @Test fun partialAndZeroWritesRemainOrderedAndDoNotBusyLoop() = runTest { rig {
        next.writeLimit = 37; next.zeroWrites = 2
        val original = FloatArray(501) { it.toFloat() / 1000 }
        play(original); original.fill(-1f); scope.runCurrent()
        assertTrue(next.writes.isEmpty())
        scope.advanceTimeBy(10); scope.runCurrent()
        assertArrayEquals(FloatArray(501) { it.toFloat() / 1000 }, next.writes.flatMap { it.asIterable() }.toFloatArray(), 0f)
        assertTrue(next.events.indexOf("play") > next.events.indexOf("write"))
        next.head = 501; scope.advanceTimeBy(5); scope.runCurrent()
        assertEquals(listOf(PlaybackOutcome.NaturalEnd), outcomes)
    } }

    @Test fun markerIsOnlyWakeupAndPollingStillHandlesLostCallback() = runTest { rig {
        play(); scope.runCurrent()
        next.head = 319; next.marker!!(); scope.runCurrent()
        assertTrue(outcomes.isEmpty())
        next.head = 320; scope.advanceTimeBy(5); scope.runCurrent()
        assertEquals(listOf(PlaybackOutcome.NaturalEnd), outcomes)
        next.marker!!(); scope.runCurrent()
        assertEquals(1, outcomes.size)
    } }

    @Test fun emptyAtEndAndDeniedFocusDoNotCreateTrack() = runTest { rig {
        play(floatArrayOf()); play(FloatArray(10), 10); play(FloatArray(10), 100)
        assertEquals(List(3) { PlaybackOutcome.NaturalEnd }, outcomes)
        gate = PlaybackOutcome.FocusDenied; play()
        assertEquals(PlaybackOutcome.FocusDenied, outcomes.last())
        assertTrue(devices.isEmpty())
    } }

    @Test fun negativeFromClampsAndNonfiniteInputFailsBeforeTrack() = runTest { rig {
        play(FloatArray(10), -50); scope.runCurrent()
        assertEquals(10, next.writes.sumOf { it.size })
        output.pauseClip(); scope.runCurrent()
        play(floatArrayOf(Float.NaN))
        assertTrue(outcomes.last() is PlaybackOutcome.Failed)
        assertEquals(1, devices.size)
    } }

    @Test fun writeFailureClosesOnceAndAdvancesWithFailedNotNaturalEnd() = runTest { rig {
        next.error = -6
        play(); scope.runCurrent()
        assertTrue(outcomes.single() is PlaybackOutcome.Failed)
        assertEquals(1, next.closes)
        output.close(); scope.runCurrent()
        assertEquals(1, outcomes.size)
        assertFalse(next.events.contains("play"))
    } }

    @Test fun creationFailureIsTerminalAndDoesNotLeavePendingRun() = runTest {
        val outcomes = mutableListOf<PlaybackOutcome>()
        val output = AudioTrackOutput({ error("creation failed") }, this, StandardTestDispatcher(testScheduler))
        try {
            output.playClip(FloatArray(10), 0, outcomes::add); runCurrent()
            assertTrue(outcomes.single() is PlaybackOutcome.Failed)
            assertEquals(0, output.pauseClip())
        } finally { output.close(); runCurrent(); output.awaitClosed() }
    }

    @Test fun unsignedHeadCounterExtendsSignedBoundaryAndWrap() {
        val counter = RenderedFrameCounter()
        assertEquals(0x7fff_ffffL, counter.update(Int.MAX_VALUE))
        assertEquals(0x8000_0000L, counter.update(Int.MIN_VALUE))
        assertEquals(0xffff_ffffL, counter.update(-1))
        assertEquals(0x1_0000_0003L, counter.update(3))
    }

    @Test fun replacementAndOldMarkerCannotFinishNewTrack() = runTest { rig {
        play(); scope.runCurrent(); val old = next
        next = Device(); play(); scope.runCurrent()
        assertEquals(listOf(PlaybackOutcome.Cancelled), outcomes)
        old.head = 320; old.marker!!(); scope.runCurrent()
        assertEquals(1, outcomes.size)
        next.head = 320; scope.advanceTimeBy(5); scope.runCurrent()
        assertEquals(listOf(PlaybackOutcome.Cancelled, PlaybackOutcome.NaturalEnd), outcomes)
    } }

    @Test fun pendingRunsAreBoundedAndEveryReplacementCancelsOnceWithoutTracks() = runTest { rig {
        repeat(50) { play() }
        scope.runCurrent()
        assertEquals(1, devices.size)
        assertEquals(49, outcomes.size)
        assertTrue(outcomes.all { it == PlaybackOutcome.Cancelled })
        output.pauseClip(); scope.runCurrent()
        assertEquals(50, outcomes.size)
    } }

    @Test fun pauseWinningNaturalEndRaceReportsOnlyCancelledAndPreservesFullCursor() = runTest { rig {
        play(); scope.runCurrent(); next.head = 320; next.marker!!()
        assertEquals(320, output.pauseClip())
        scope.runCurrent()
        assertEquals(listOf(PlaybackOutcome.Cancelled), outcomes)
        assertEquals(1, next.closes)
    } }

    @Test fun closingBeforeWorkerStartsReleasesPendingAndRejectsLaterPlay() = runTest { rig {
        play(); output.close(); scope.runCurrent(); output.awaitClosed()
        assertEquals(listOf(PlaybackOutcome.Cancelled), outcomes)
        assertTrue(devices.isEmpty())
        play(); assertTrue(outcomes.last() is PlaybackOutcome.Failed)
    } }

    @Test fun synchronousFocusCallbackCannotReplaceANewerPlaybackRequest() = runTest {
        val devices = mutableListOf<Device>()
        val oldResults = mutableListOf<PlaybackOutcome>()
        val newResults = mutableListOf<PlaybackOutcome>()
        var requests = 0
        lateinit var output: AudioTrackOutput
        output = AudioTrackOutput({ Device().also { devices += it } }, this, StandardTestDispatcher(testScheduler), {
            if (requests++ == 0) output.playClip(FloatArray(640), 0, newResults::add)
            null
        })
        try {
            output.playClip(FloatArray(320), 0, oldResults::add)
            runCurrent()
            assertEquals(listOf(PlaybackOutcome.Cancelled), oldResults)
            assertTrue(newResults.isEmpty())
            assertEquals(640, devices.single().writes.sumOf { it.size })
            devices.single().head = 640
            advanceTimeBy(5); runCurrent()
            assertEquals(listOf(PlaybackOutcome.NaturalEnd), newResults)
        } finally { output.close(); runCurrent(); output.awaitClosed() }
    }

    @Test fun pauseWinsWhileNaturalPhysicalReleaseIsStillPending() = runTest {
        val releasing = CountDownLatch(1); val release = CountDownLatch(1)
        val device = object : Device() {
            override fun close() {
                releasing.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                super.close()
            }
        }
        device.head = 320
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val results = mutableListOf<PlaybackOutcome>()
        val output = AudioTrackOutput({ device }, this, dispatcher)
        try {
            output.playClip(FloatArray(320), 0, results::add)
            withContext(Dispatchers.IO) { assertTrue(releasing.await(3, TimeUnit.SECONDS)) }
            assertEquals(320, output.pauseClip())
            assertTrue(results.isEmpty())
            release.countDown()
            output.close(); output.awaitClosed()
            assertEquals(listOf(PlaybackOutcome.Cancelled), results)
        } finally { release.countDown(); output.close(); output.awaitClosed(); dispatcher.close() }
    }

    @Test fun closingWhileWriteIsBlockedNeverJoinsOwnerAndRetiresAfterWriterExits() = runTest {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val device = object : Device() {
            override fun write(samples: FloatArray, offset: Int, count: Int): Int {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                return count
            }
        }
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val outcomes = mutableListOf<PlaybackOutcome>()
        val output = AudioTrackOutput({ device }, this, dispatcher)
        try {
            output.playClip(FloatArray(320), 0) { assertEquals(1, device.closes); outcomes += it }
            withContext(Dispatchers.IO) { assertTrue(entered.await(3, TimeUnit.SECONDS)) }
            assertEquals(0, output.pauseClip())
            output.close()
            assertEquals(0, device.closes)
            assertTrue(outcomes.isEmpty())
            release.countDown()
            output.awaitClosed()
            assertEquals(listOf(PlaybackOutcome.Cancelled), outcomes)
            assertEquals(1, device.closes)
            assertFalse(device.events.contains("play"))
        } finally { release.countDown(); output.close(); output.awaitClosed(); dispatcher.close() }
    }
}
