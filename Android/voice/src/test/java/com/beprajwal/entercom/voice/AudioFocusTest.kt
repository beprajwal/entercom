package com.beprajwal.entercom.voice
import org.junit.Assert.*
import org.junit.Test
class AudioFocusTest {
    private class Backend:FocusBackend {
        val callbacks=mutableListOf<(FocusChange)->Unit>();var requests=0;var abandoned=0;var granted=true
        var duringRequest:((FocusChange)->Unit)->Unit={}
        override fun request(onChange:(FocusChange)->Unit):Boolean {requests++;callbacks+=onChange;duringRequest(onChange);return granted}
        override fun abandon(){abandoned++}
    }
    @Test fun queueAndEarconLeasesShareOneRequestUntilLastRelease() {
        val b=Backend();val focus=AudioFocus(b);val queue=focus.acquire()!!;val cue=focus.acquire()!!
        assertEquals(1,b.requests);assertTrue(queue.canPlay);assertTrue(cue.canPlay)
        cue.close();assertEquals(0,b.abandoned);queue.close();assertEquals(1,b.abandoned)
        queue.close();cue.close();assertEquals(1,b.abandoned)
    }
    @Test fun staleReleaseCannotAbandonNewRun() {
        val b=Backend();val focus=AudioFocus(b);val old=focus.acquire()!!;old.close()
        val fresh=focus.acquire()!!;old.close();assertTrue(fresh.canPlay);assertEquals(1,b.abandoned)
        fresh.close();assertEquals(2,b.abandoned)
    }
    @Test fun deniedFocusHasNoLeaseAndNextSoundCanRetry() {
        val b=Backend();b.granted=false;val focus=AudioFocus(b)
        assertNull(focus.acquire());assertEquals(1,b.requests);assertEquals(1,b.abandoned)
        b.granted=true;assertNotNull(focus.acquire());assertEquals(2,b.requests)
    }
    @Test fun transientAndDuckPauseOnceAndGainResumesOnlyOnce() {
        for(loss in listOf(FocusChange.LossTransient,FocusChange.LossCanDuck)) {
            val b=Backend();val changes=mutableListOf<FocusChange>();val focus=AudioFocus(b,changes::add);val lease=focus.acquire()!!
            b.callbacks.single()(loss);b.callbacks.single()(loss)
            assertTrue(focus.isSuspended);assertFalse(lease.canPlay);assertTrue(lease.isValid)
            assertNull(focus.acquire());assertEquals(1,b.requests);assertEquals(0,b.abandoned)
            b.callbacks.single()(FocusChange.Gain);b.callbacks.single()(FocusChange.Gain)
            assertTrue(lease.canPlay);assertEquals(listOf(loss,FocusChange.Gain),changes)
            lease.close();assertEquals(1,b.abandoned)
        }
    }
    @Test fun permanentLossInvalidatesAllLeasesBeforeCallbackAndIgnoresOldGain() {
        val b=Backend();lateinit var lease:AudioFocus.Lease;var validAtCallback=true
        val changes=mutableListOf<FocusChange>()
        val focus=AudioFocus(b){changes+=it;validAtCallback=lease.isValid}
        lease=focus.acquire()!!;val old=b.callbacks.single();old(FocusChange.LossPermanent)
        assertFalse(validAtCallback);assertFalse(lease.canPlay);assertEquals(1,b.abandoned)
        val fresh=focus.acquire()!!;old(FocusChange.Gain);lease.close();assertTrue(fresh.canPlay);assertEquals(1,b.abandoned)
        assertEquals(listOf(FocusChange.LossPermanent),changes)
    }
    @Test fun closeIsIdempotentAndLateCallbacksAndNewRequestsAreIgnored() {
        val b=Backend();val changes=mutableListOf<FocusChange>();val focus=AudioFocus(b,changes::add);val lease=focus.acquire()!!
        focus.close();focus.close();lease.close();b.callbacks.single()(FocusChange.LossTransient)
        assertEquals(1,b.abandoned);assertFalse(lease.isValid);assertTrue(changes.isEmpty());assertNull(focus.acquire())
    }
    @Test fun inlineLossDuringRequestCannotStartSoundOrLeakTheRequest() {
        val b=Backend();b.duringRequest={it(FocusChange.LossTransient)}
        val focus=AudioFocus(b);assertNull(focus.acquire());assertEquals(1,b.abandoned)
    }
    @Test fun oldCallbackAfterIdleCannotSuspendNewFocus() {
        val b=Backend();val focus=AudioFocus(b);val first=focus.acquire()!!;val old=b.callbacks.single();first.close()
        val fresh=focus.acquire()!!;old(FocusChange.LossTransient);assertFalse(focus.isSuspended);assertTrue(fresh.canPlay)
    }
    @Test fun backendFailureIsDeniedAndCanBeRetriedWithoutLeaking() {
        var abandoned=0
        val focus=AudioFocus(object:FocusBackend{override fun request(onChange:(FocusChange)->Unit):Boolean=error("request");override fun abandon(){abandoned++}})
        assertNull(focus.acquire());focus.close();assertEquals(1,abandoned)
    }
    @Test fun transientReleaseAndCloseDoNotResumeOrAbandonTwice() {
        val b=Backend();val changes=mutableListOf<FocusChange>();val focus=AudioFocus(b,changes::add);val lease=focus.acquire()!!
        b.callbacks.single()(FocusChange.LossTransient);lease.close();focus.close();b.callbacks.single()(FocusChange.Gain)
        assertEquals(listOf(FocusChange.LossTransient),changes);assertEquals(1,b.abandoned)
    }
}
