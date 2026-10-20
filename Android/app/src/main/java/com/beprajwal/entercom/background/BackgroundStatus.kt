package com.beprajwal.entercom.background

enum class BackgroundPhase { NoLoop, Restoring, OnAir, Recoverable }
/** System facts and requested wake are separate from the measured microphone eligibility. */
data class BackgroundStatus(
    val phase: BackgroundPhase = BackgroundPhase.NoLoop,
    val batteryExempt: Boolean = false,
    val notificationsAvailable: Boolean = false,
    val wakeRequested: Boolean = false,
    val reason: String? = null,
)
