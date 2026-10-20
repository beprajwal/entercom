package com.beprajwal.entercom.media

import com.beprajwal.entercom.locked.LockedAction
import org.junit.Assert.*
import org.junit.Test

/** Synthetic integer key codes exercise policy; real Android mapping is adapter-tested separately. */
class MediaButtonPolicyTest {
    private val policy=MediaButtonPolicy(MediaButtonKeys(1,2,3,4,5))
    private fun event(key:Int,active:Boolean=false,action:Int=0,repeat:Int=0,down:Long=10,event:Long=11)=policy.event(key,action,repeat,down,event,active)
    @Test fun onlyHandledFreshDownDispatchesAndHandledUpsAreConsumed() {
        assertEquals(LockedAction.ToggleTalk,event(1).action)
        assertTrue(event(1,action=1).consumed)
        assertNull(event(2,action=1).action);assertNull(event(2,repeat=1).action)
        assertNull(event(2,action=2).action)
        assertFalse(event(99).consumed)
        assertEquals(LockedAction.ToggleTalk,event(2).action)
    }
    @Test fun duplicatePhysicalGestureAndRepeatedTransportNeverDispatchTwice() {
        assertNotNull(event(1).action);assertNull(event(1,event=12).action)
        assertNotNull(event(1,down=20,event=21).action)
        assertNull(event(1,down=30,event=21).action)
        policy.clear();assertNotNull(event(1).action)
    }
    @Test fun playNeverStopsAndPauseStopNeverStart() {
        assertNull(event(3,active=true).action)
        assertEquals(LockedAction.ToggleTalk,event(3,down=20,event=21).action)
        assertNull(event(4).action);assertNull(event(5).action)
        assertEquals(LockedAction.StopTalk,event(4,active=true,down=20,event=21).action)
        assertEquals(LockedAction.StopTalk,event(5,active=true,down=20,event=21).action)
        assertEquals(LockedAction.ToggleTalk,event(2,active=true).action)
    }
    @Test fun dedupStorageIsBoundedAndInvalidClockCannotDispatch() {
        repeat(1000){event(1,down=it.toLong()+100,event=it.toLong()+101)}
        assertTrue(policy.retainedGestures<=64)
        assertNull(event(1,down=100,event=90).action)
    }
}
