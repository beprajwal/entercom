package com.beprajwal.entercom.voice

import org.junit.Assert.*
import org.junit.Test

class PlaybackQueueTest {
    @Test fun clipsPlayInArrivalOrderWithoutInterrupting() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));queue.enqueueClip(FloatArray(20))
        assertEquals(listOf("clip10@0"),out.log)
        out.finishCurrent();assertEquals(listOf("clip10@0","clip20@0"),out.log)
        out.finishCurrent();assertTrue(queue.isIdle)
    }
    @Test fun normalSpeechQueuesBehindClip() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));queue.enqueueSpeech("Regroup",false)
        assertEquals(listOf("clip10@0"),out.log)
        out.finishCurrent();assertEquals("say:Regroup",out.log.last())
    }
    @Test fun urgentSpeechPreemptsClipThenClipResumesAtRenderedFrame() {
        val out=FakeAudioOutput(reached=4000);val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(16000));queue.enqueueSpeech("Regroup",false);queue.enqueueSpeech("Hazard",true)
        assertEquals(listOf("clip16000@0","pause","say:Hazard"),out.log)
        out.finishCurrent();assertEquals("clip16000@4000",out.log.last())
        out.finishCurrent();assertEquals("say:Regroup",out.log.last())
        out.finishCurrent();assertTrue(queue.isIdle)
    }
    @Test fun urgentDuringSpeechPlaysNext() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueSpeech("Stopping",false);queue.enqueueClip(FloatArray(10));queue.enqueueSpeech("Hazard",true)
        assertEquals(listOf("say:Stopping"),out.log)
        out.finishCurrent();assertEquals("say:Hazard",out.log.last())
        out.finishCurrent();assertEquals("clip10@0",out.log.last())
    }
    @Test fun twoUrgentBehindSpeechKeepArrivalOrder() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueSpeech("Stopping",false);queue.enqueueClip(FloatArray(10))
        queue.enqueueSpeech("Hazard left",true);queue.enqueueSpeech("Hazard right",true)
        out.finishCurrent();assertEquals("say:Hazard left",out.log.last())
        out.finishCurrent();assertEquals("say:Hazard right",out.log.last())
        out.finishCurrent();assertEquals("clip10@0",out.log.last())
    }
    @Test fun idleReportedOnceAfterLastItemOnly() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));queue.enqueueSpeech("Regroup",false)
        out.finishCurrent();assertEquals(listOf("clip10@0","say:Regroup"),out.log)
        out.finishCurrent();out.finishCurrent();assertEquals(1,out.log.count {it=="idle"})
    }
    @Test fun flushStopsCurrentAndDropsEverythingQueued() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));queue.enqueueSpeech("Regroup",false);queue.enqueueSpeech("Hazard",true)
        queue.flush();assertTrue(queue.isIdle)
        assertEquals(listOf("clip10@0","pause","say:Hazard","stopSpeaking","idle"),out.log)
        out.finishCurrent();queue.enqueueClip(FloatArray(5));queue.enqueueSpeech("Left",false)
        assertEquals("clip5@0",out.log.last());out.finishCurrent();assertEquals("say:Left",out.log.last())
    }
    @Test fun flushStopsSpeechAndIgnoresItsLateCompletion() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueSpeech("Hazard",true);queue.enqueueClip(FloatArray(10));val old=out.callbacks.single()
        queue.flush();old(PlaybackOutcome.NaturalEnd)
        assertEquals(listOf("say:Hazard","stopSpeaking","idle"),out.log);assertTrue(queue.isIdle)
    }
    @Test fun flushWhenIdleDoesNothing() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.flush();assertTrue(out.log.isEmpty())
    }
    @Test fun urgentWhenIdlePlaysImmediately() {
        val out=FakeAudioOutput();PlaybackQueue(out).enqueueSpeech("Hazard",true)
        assertEquals(listOf("say:Hazard"),out.log)
    }
    @Test fun immediateSynchronousCompletionsDrainWithoutRecursionOrDuplicateIdle() {
        val out=FakeAudioOutput(synchronous=true);val queue=PlaybackQueue(out,maxPending=2000)
        queue.suspendForFocus();repeat(2000) {queue.enqueueClip(FloatArray(1))}
        assertTrue(out.log.isEmpty());queue.resumeAfterFocus()
        assertTrue(queue.isIdle);assertEquals(2000,out.retiredRuns);assertEquals(1,out.log.count {it=="idle"})
    }
    @Test fun pausedGenerationCannotFinishResumedClip() {
        val out=FakeAudioOutput(reached=4);val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));val old=out.callbacks.single();queue.enqueueSpeech("Hazard",true)
        out.finishCurrent();assertEquals("clip10@4",out.log.last())
        old(PlaybackOutcome.NaturalEnd);old(PlaybackOutcome.Cancelled)
        assertFalse(queue.isIdle);assertEquals("clip10@4",out.log.last())
        out.finishCurrent();assertTrue(queue.isIdle);assertEquals(1,out.log.count {it=="idle"})
    }
    @Test fun urgentArrivingReentrantlyDuringPauseKeepsArrivalOrder() {
        val out=FakeAudioOutput(reached=4);val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10))
        out.onPause={out.onPause=null;queue.enqueueSpeech("Hazard second",true)}
        queue.enqueueSpeech("Hazard first",true)
        assertEquals(listOf("clip10@0","pause","say:Hazard first"),out.log)
        out.finishCurrent();assertEquals("say:Hazard second",out.log.last())
        out.finishCurrent();assertEquals("clip10@4",out.log.last())
    }
    @Test fun twoUrgentDuringClipEndRogerKeepOrderAndResumeOnlyAtEnd() {
        // The wrapper still owns completion during its roger/delay; pause reports the full rendered clip.
        val out=FakeAudioOutput(reached=10);val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));queue.enqueueSpeech("Regroup",false)
        queue.enqueueSpeech("Hazard first",true);queue.enqueueSpeech("Hazard second",true)
        out.finishCurrent();out.finishCurrent()
        assertEquals(listOf("clip10@0","pause","say:Hazard first","say:Hazard second","clip10@10","say:Regroup"),out.log)
    }
    @Test fun focusSuspensionParksClipAndIncomingUrgentWithoutReportingIdle() {
        val out=FakeAudioOutput(reached=4);val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));queue.enqueueSpeech("Regroup",false);queue.suspendForFocus();queue.suspendForFocus()
        queue.enqueueSpeech("Hazard",true)
        assertEquals(listOf("clip10@0","pause"),out.log)
        queue.resumeAfterFocus();queue.resumeAfterFocus();assertEquals("say:Hazard",out.log.last())
        out.finishCurrent();assertEquals("clip10@4",out.log.last())
        out.finishCurrent();assertEquals("say:Regroup",out.log.last());out.finishCurrent()
        assertEquals(1,out.log.count {it=="idle"})
    }
    @Test fun focusSuspensionRestartsWholeSpeechAfterPendingUrgent() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueSpeech("Stopping",false);queue.enqueueClip(FloatArray(10));queue.suspendForFocus()
        queue.enqueueSpeech("Hazard",true);assertEquals(listOf("say:Stopping","stopSpeaking"),out.log)
        queue.resumeAfterFocus();assertEquals("say:Hazard",out.log.last())
        out.finishCurrent();assertEquals("say:Stopping",out.log.last())
        out.finishCurrent();assertEquals("clip10@0",out.log.last())
    }
    @Test fun permanentLossFlushesAndAllowsOnlyFutureWorkToRequestFocus() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));queue.suspendForFocus();queue.enqueueSpeech("old",true)
        queue.permanentFocusLoss();assertTrue(queue.isIdle)
        assertEquals(listOf("clip10@0","pause","idle"),out.log)
        queue.resumeAfterFocus();assertEquals("idle",out.log.last())
        queue.enqueueSpeech("new",false);assertEquals("say:new",out.log.last())
    }
    @Test fun ordinaryFlushPreservesFocusSuspensionAndResumeAfterEmptyFlushIsNoOp() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));queue.suspendForFocus();queue.flush()
        val after=out.log.toList();queue.resumeAfterFocus();assertEquals(after,out.log)
        queue.suspendForFocus();queue.enqueueSpeech("later",false);queue.flush();queue.enqueueSpeech("new",false)
        assertEquals("idle",out.log.last());queue.resumeAfterFocus();assertEquals("say:new",out.log.last())
    }
    @Test fun activeFailuresAndDenialAdvanceOnceAndRemainDiagnostics() {
        val out=FakeAudioOutput();val diagnostics=mutableListOf<PlaybackOutcome>();val queue=PlaybackQueue(out,diagnostics::add)
        queue.enqueueClip(FloatArray(10));queue.enqueueClip(FloatArray(20));queue.enqueueSpeech("Regroup",false)
        val old=out.callbacks.single();out.finishCurrent(PlaybackOutcome.Failed("WRITE ERROR"))
        assertEquals("clip20@0",out.log.last());old(PlaybackOutcome.NaturalEnd)
        out.finishCurrent(PlaybackOutcome.FocusDenied);assertEquals("say:Regroup",out.log.last())
        out.finishCurrent(PlaybackOutcome.Cancelled)
        assertTrue(queue.isIdle)
        assertEquals(listOf(PlaybackOutcome.Failed("WRITE ERROR"),PlaybackOutcome.FocusDenied),diagnostics)
        assertEquals(3,out.retiredRuns);assertEquals(1,out.log.count {it=="idle"})
    }
    @Test fun inputAndOutputBuffersCannotMutatePausedClipSnapshot() {
        val out=FakeAudioOutput(reached=1);val queue=PlaybackQueue(out)
        val samples=floatArrayOf(1f,2f,3f);queue.suspendForFocus();queue.enqueueClip(samples);samples.fill(9f)
        queue.resumeAfterFocus();assertArrayEquals(floatArrayOf(1f,2f,3f),out.playedSamples.last(),0f)
        out.playedSamples.last().fill(8f);queue.enqueueSpeech("Hazard",true);out.finishCurrent()
        assertArrayEquals(floatArrayOf(1f,2f,3f),out.playedSamples.last(),0f)
    }
    @Test fun flushDuringPauseWinsOverTheRetiredUrgentAndPausedClip() {
        val out=FakeAudioOutput();val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));out.onPause={queue.flush()};queue.enqueueSpeech("Hazard",true)
        assertEquals(listOf("clip10@0","pause","idle"),out.log);assertTrue(queue.isIdle)
    }
    @Test fun renderedCursorIsClampedWithoutReplayingAlreadyRenderedFrames() {
        val out=FakeAudioOutput(reached=4);val queue=PlaybackQueue(out)
        queue.enqueueClip(FloatArray(10));queue.enqueueSpeech("first",true);out.finishCurrent()
        out.reached=2;queue.enqueueSpeech("second",true);out.finishCurrent()
        assertEquals("clip10@4",out.log.last())
        out.reached=100;queue.enqueueSpeech("last",true);out.finishCurrent()
        assertEquals(listOf("clip10@10","idle"),out.log.takeLast(2))
    }
    @Test fun pendingOverflowDropsOldestNormalWithoutStoppingCurrentClip() {
        val out=FakeAudioOutput();val errors=mutableListOf<PlaybackOutcome>();val queue=PlaybackQueue(out,errors::add)
        queue.enqueueClip(FloatArray(1));repeat(45){queue.enqueueClip(FloatArray(it+2))}
        assertEquals(listOf("clip1@0"),out.log);out.finishCurrent()
        assertEquals("clip7@0",out.log.last());assertEquals(5,errors.size)
    }
    @Test fun urgentOverflowPreservesPausedClipAndReportsWhenNoNormalItemCanDrop() {
        val out=FakeAudioOutput();val errors=mutableListOf<PlaybackOutcome>();val queue=PlaybackQueue(out,errors::add)
        queue.enqueueClip(FloatArray(1));queue.enqueueSpeech("first",true)
        repeat(45){queue.enqueueSpeech("hazard$it",true)}
        repeat(40){out.finishCurrent()}
        assertEquals("clip1@0",out.log.last());assertTrue(errors.isNotEmpty())
    }

}
