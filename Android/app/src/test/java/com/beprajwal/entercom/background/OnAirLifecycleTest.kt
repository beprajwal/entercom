package com.beprajwal.entercom.background

import com.beprajwal.entercom.locked.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OnAirLifecycleTest {
    @Test fun duplicateStickyRestoreLoadsOnceAndActiveStartsOnce()=runTest {
        val lifecycle=OnAirLifecycle();val gate=CompletableDeferred<RestoreDecision>();var loads=0;var starts=0
        val first=async { lifecycle.restore({loads++;gate.await()}) {starts++} };runCurrent()
        assertNull(lifecycle.restore({loads++;RestoreDecision.Active}) {starts++})
        gate.complete(RestoreDecision.Active);assertEquals(RestoreDecision.Active,first.await())
        assertEquals(1,loads);assertEquals(1,starts);assertEquals(BackgroundPhase.OnAir,lifecycle.phase)
        assertNull(lifecycle.restore({loads++;RestoreDecision.Active}) {starts++});assertEquals(1,loads)
    }
    @Test fun leaveSwitchAndDestroyWhileLoadIsSlowCannotReactivateOrPublishOldLoop()=runTest {
        for(mode in 0..2) {
            val lifecycle=OnAirLifecycle();val gate=CompletableDeferred<RestoreDecision>();var starts=0
            val pending=async{lifecycle.restore({gate.await()}) {starts++}};runCurrent()
            when(mode){0->lifecycle.retire();1->lifecycle.beginSession();else->lifecycle.close()}
            gate.complete(RestoreDecision.Active);assertNull(pending.await());assertEquals(0,starts)
        }
    }
    @Test fun emptyAndStorageFailureDoNotStartOrDestructivelyChangeSavedSelection()=runTest {
        val empty=OnAirLifecycle();var starts=0
        assertEquals(RestoreDecision.Empty,empty.restore({RestoreDecision.Empty}) {starts++})
        assertEquals(BackgroundPhase.NoLoop,empty.phase);assertEquals(0,starts)
        val failed=OnAirLifecycle()
        assertEquals(RestoreDecision.Recoverable("KEY UNAVAILABLE"),failed.restore({RestoreDecision.Recoverable("KEY UNAVAILABLE")}) {starts++})
        assertEquals(BackgroundPhase.Recoverable,failed.phase);assertEquals(0,starts)
        assertEquals(RestoreDecision.Active,failed.restore({RestoreDecision.Active}) {starts++});assertEquals(1,starts)
    }
    @Test fun generationRetiresBeforeCleanupAndReentrantActivationCannotPublishOverNewSession()=runTest {
        val lifecycle=OnAirLifecycle();val old=lifecycle.beginSession()!!
        lifecycle.retire();assertFalse(lifecycle.isCurrent(old))
        val fresh=lifecycle.beginSession()!!;assertTrue(fresh.generation>old.generation);assertTrue(lifecycle.isCurrent(fresh))
        lifecycle.retire()
        val result=lifecycle.restore({RestoreDecision.Active}) {lifecycle.retire();lifecycle.beginSession()}
        assertNull(result);assertEquals(BackgroundPhase.Restoring,lifecycle.phase)
        lifecycle.close();lifecycle.close();assertNull(lifecycle.beginSession());assertFalse(lifecycle.isCurrent(fresh))
    }
    @Test fun recreatedServiceUsesNewProcessGenerationAndOldCleanupCannotRetireReplacement() {
        val store=LockedSurfaceStore()
        val oldService=OnAirLifecycle();val old=oldService.beginSession()!!
        val oldRef=SessionRef(SessionKey("old-service"),old.generation)
        assertTrue(store.begin(oldRef,"OLD","BLE",emptyList(),0))
        val replacement=OnAirLifecycle();val fresh=replacement.beginSession()!!
        assertTrue("surviving surface store must accept the new service generation",fresh.generation>old.generation)
        assertFalse(oldService.isCurrent(old));assertTrue(replacement.isCurrent(fresh))
        val freshRef=SessionRef(SessionKey("replacement"),fresh.generation)
        assertTrue(store.begin(freshRef,"NEW","BLE",emptyList(),1))
        assertFalse(store.publish(oldRef,LockedEvent.TalkBegan(2)))
        assertEquals(freshRef,store.state.value.session)
        oldService.retire();oldService.close()
        assertTrue("old service cleanup must not invalidate its replacement",replacement.isCurrent(fresh))
        replacement.close()
    }

}
