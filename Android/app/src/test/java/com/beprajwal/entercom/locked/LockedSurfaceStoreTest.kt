package com.beprajwal.entercom.locked

import com.beprajwal.entercom.background.*
import org.junit.Assert.*
import org.junit.Test

class LockedSurfaceStoreTest {
    private val ref=SessionRef(SessionKey("public-one"),1)
    private val newer=SessionRef(SessionKey("public-two"),2)
    private val keys=listOf(LockedKey(0,"STOPPING",false),LockedKey(1,"HAZARD",true),LockedKey(2,"OK",false))
    private val armed=MicEligibility(false,true,true,false,true,true,true,false,true,true)
    @Test fun freshProcessHasNoLoopAndSameGenerationCannotResurrectRetiredState() {
        val store=LockedSurfaceStore();assertNull(store.state.value.session);assertEquals(BackgroundPhase.NoLoop,store.state.value.background.phase)
        assertTrue(store.begin(ref,"RIDE","BLE",keys,1000));assertFalse(store.begin(ref,"RIDE","BLE",keys,1000))
        store.publish(ref,LockedEvent.Link(1,2,4));store.publish(ref,LockedEvent.TalkBegan(1100))
        assertTrue(store.end(ref,null,1200));assertNull(store.state.value.session)
        assertEquals(LockedMode.Ended,store.state.value.content.mode);assertFalse(store.begin(ref,"RIDE","BLE",keys,1300))
        assertTrue(store.begin(newer,"NEW","BLE",keys,1400));assertNull(store.state.value.content.line)
        assertFalse(store.publish(ref,LockedEvent.Ended("OLD",1500)));assertEquals("NEW",store.state.value.loopName)
    }
    @Test fun oldStoppedAfterNewActiveCannotClearCurrentMicrophoneAndNewSilencedDoes() {
        val store=LockedSurfaceStore();store.begin(ref,"RIDE","BLE",keys,1000)
        store.expectCapture(ref,4);store.updateInput(ref,4,armed)
        assertEquals(LockedMic.Standby,store.state.value.content.mic)
        assertTrue(store.expectCapture(ref,5));assertEquals(LockedMic.Off,store.state.value.content.mic)
        assertTrue(store.updateInput(ref,5,armed));assertEquals(LockedMic.Standby,store.state.value.content.mic)
        assertFalse(store.updateInput(ref,4,armed.copy(inputActive=false,micRunning=false)))
        assertFalse(store.expectCapture(ref,4));assertEquals(LockedMic.Standby,store.state.value.content.mic)
        assertTrue(store.updateInput(ref,5,armed.copy(inputSilenced=true)))
        assertEquals(LockedMic.Off,store.state.value.content.mic);assertTrue(store.state.value.eligibility.standbyRequested)
        assertFalse(store.state.value.eligibility.canCutLocked)
        assertTrue(store.updateInput(ref,5,armed));assertEquals(LockedMic.Standby,store.state.value.content.mic)
        assertEquals(LockedMode.NoMembers,store.state.value.content.mode) // Unsilence does not start recording.
    }
    @Test fun configurationAndPressedStateUseAllKeysAndIgnoreOldSessionCallbacks() {
        val store=LockedSurfaceStore();store.begin(ref,"RIDE","BLE",keys,1000)
        assertEquals(3,store.state.value.allKeys.size);assertEquals(2,store.state.value.content.keys.size)
        store.notePressed(ref,1,"SENT ✓1/2",1200)
        assertEquals(4200L,store.state.value.pressed?.untilMillis)
        val changed=keys.map{it.copy(label="${it.label}X")};store.publish(ref,LockedEvent.Keys(changed))
        assertEquals(changed,store.state.value.allKeys)
        store.begin(newer,"NEW","BLE",keys,1500)
        assertFalse(store.updateEligibility(ref,armed));assertFalse(store.notePressed(ref,1,"OLD",1600));assertFalse(store.expectCapture(ref,99))
        assertNull(store.state.value.pressed);assertEquals(LockedMic.Off,store.state.value.content.mic)
    }
    @Test fun permissionRevocationCanClearMicWithoutAnInputCallbackAndCannotOptimisticallyGrantIt() {
        val store=LockedSurfaceStore();store.begin(ref,"RIDE","BLE",keys,1000);store.expectCapture(ref,1);store.updateInput(ref,1,armed)
        store.updateEligibility(ref,armed.copy(permission=false));assertEquals(LockedMic.Off,store.state.value.content.mic)
        assertFalse(store.state.value.eligibility.canCutLocked)
        store.updateEligibility(ref,armed.copy(inputActive=false));assertEquals(LockedMic.Off,store.state.value.content.mic)
    }
    @Test fun nativeClockAndConfigurationCannotBeOverwrittenByRetiredSessionOrRestore() {
        val store=LockedSurfaceStore();store.begin(ref,"OLD","BLE",keys,1000)
        store.updateTalkClock(ref,900);store.begin(newer,"NEW","BLE",keys,1100)
        assertNull(store.state.value.talkStartedAtElapsedMillis)
        assertTrue(store.updateTalkClock(newer,1200));assertFalse(store.updateTalkClock(ref,9999))
        assertEquals(1200L,store.state.value.talkStartedAtElapsedMillis)
        val edited=keys.map{it.copy(label="${it.label}X")}
        assertTrue(store.updateConfiguration(newer,"EDITED",edited));assertFalse(store.updateConfiguration(ref,"STALE",keys))
        assertEquals("EDITED",store.state.value.loopName);assertEquals(edited,store.state.value.allKeys)
        assertFalse(store.updateBackground(null,BackgroundStatus(BackgroundPhase.Restoring)))
        assertTrue(store.end(newer,null,1300));assertNull(store.state.value.talkStartedAtElapsedMillis)
    }

}
