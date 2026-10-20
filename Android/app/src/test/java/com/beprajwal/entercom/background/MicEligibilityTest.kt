package com.beprajwal.entercom.background

import com.beprajwal.entercom.locked.LockedMic
import org.junit.Assert.*
import org.junit.Test

class MicEligibilityTest {
    private val armed=MicEligibility(false,true,true,false,true,true,true,false,true,true)
    @Test fun lockedCaptureRequiresEveryMeasuredInputFactAndCurrentEpoch() {
        assertTrue(armed.canCutLocked);assertEquals(LockedMic.Standby,armed.lockedMic)
        val blocked=listOf(armed.copy(permission=false),armed.copy(standbyRequested=false),armed.copy(micTypeEstablished=false),
            armed.copy(micRunning=false),armed.copy(inputActive=false),armed.copy(inputSilenced=true),
            armed.copy(sameCaptureEpoch=false),armed.copy(sameGeneration=false))
        for(facts in blocked) { assertFalse(facts.toString(),facts.canCutLocked);assertEquals(LockedMic.Off,facts.lockedMic) }
    }
    @Test fun wakeNeedsActualPipelineAndRequestedSettingsAloneNeverLookArmed() {
        val wake=armed.copy(standbyRequested=false,wakeActive=true)
        assertTrue(wake.canCutLocked);assertEquals(LockedMic.Wake,wake.lockedMic)
        assertEquals(LockedMic.Off,wake.copy(inputSilenced=true).lockedMic)
        assertEquals(LockedMic.Off,armed.copy(inputActive=false).lockedMic)
    }
    @Test fun visibleRetryRequiresPermissionAndGenerationButMayRecoverStoppedInput() {
        val visible=armed.copy(visible=true,micRunning=false,inputActive=false,micTypeEstablished=false,sameCaptureEpoch=false)
        assertTrue(visible.canStartVisible);assertFalse(visible.canCutLocked)
        assertFalse(visible.copy(visible=false).canStartVisible);assertFalse(visible.copy(permission=false).canStartVisible)
        assertFalse(visible.copy(sameGeneration=false).canStartVisible)
    }
    @Test fun runningReadAndGrantedPermissionDoNotProveUnsilencedActiveConfiguration() {
        assertFalse(armed.copy(inputActive=false).canCutLocked)
        assertFalse(armed.copy(inputSilenced=true).canCutLocked)
        assertFalse(armed.copy(permission=false,micRunning=true).canCutLocked)
    }
}
