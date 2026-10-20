package com.beprajwal.entercom.background

import com.beprajwal.entercom.locked.LockedMic

/** Requested standby is not a grant, an active recording configuration or an unsilenced input. */
data class MicEligibility(
    val visible: Boolean = false,
    val permission: Boolean = false,
    val standbyRequested: Boolean = false,
    val wakeActive: Boolean = false,
    val micTypeEstablished: Boolean = false,
    val micRunning: Boolean = false,
    val inputActive: Boolean = false,
    val inputSilenced: Boolean = false,
    val sameCaptureEpoch: Boolean = false,
    val sameGeneration: Boolean = false,
) {
    val canStartVisible: Boolean get() = visible && permission && sameGeneration
    val canCutLocked: Boolean get() = permission && sameGeneration && micTypeEstablished && micRunning &&
        inputActive && !inputSilenced && sameCaptureEpoch && (standbyRequested || wakeActive)
    val lockedMic: LockedMic get() = if (!canCutLocked) LockedMic.Off else if (wakeActive) LockedMic.Wake else LockedMic.Standby
}
