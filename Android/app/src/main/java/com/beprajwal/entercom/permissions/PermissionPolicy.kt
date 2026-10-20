package com.beprajwal.entercom.permissions

import com.beprajwal.entercom.Strings
import kotlinx.coroutines.flow.asStateFlow

object PermissionPolicy {
    /** Rationale=false is also the untouched state; it is never sufficient evidence of permanent denial. */
    fun canRequestAgain(askedBefore: Boolean, shouldShowRationale: Boolean): Boolean = !askedBefore || shouldShowRationale

    fun notice(kind: NoticeKind, canRequestAgain: Boolean): PermissionNotice = PermissionNotice(kind, when (kind) {
        NoticeKind.BLUETOOTH_OFF -> RecoveryAction.ENABLE_BLUETOOTH
        NoticeKind.BLUETOOTH_DENIED -> if (canRequestAgain) RecoveryAction.REQUEST_BLUETOOTH else RecoveryAction.APP_SETTINGS
        NoticeKind.MIC_DENIED -> if (canRequestAgain) RecoveryAction.REQUEST_MIC else RecoveryAction.APP_SETTINGS
        NoticeKind.CAMERA_DENIED -> if (canRequestAgain) RecoveryAction.REQUEST_CAMERA else RecoveryAction.APP_SETTINGS
        NoticeKind.NOTIFICATIONS_DENIED -> if (canRequestAgain) RecoveryAction.REQUEST_NOTIFICATIONS else RecoveryAction.NOTIFICATION_SETTINGS
        NoticeKind.BATTERY_OPTIMIZED -> RecoveryAction.BATTERY_SETTINGS
        NoticeKind.BLUETOOTH_UNAVAILABLE -> RecoveryAction.NONE
    })

    fun notices(snapshot: PermissionSnapshot, canRequestAgain: (NoticeKind) -> Boolean): List<PermissionNotice> = buildList {
        when {
            !snapshot.bluetoothSupported -> add(notice(NoticeKind.BLUETOOTH_UNAVAILABLE, false))
            !snapshot.bluetoothGranted -> add(notice(NoticeKind.BLUETOOTH_DENIED, canRequestAgain(NoticeKind.BLUETOOTH_DENIED)))
            !snapshot.bluetoothOn -> add(notice(NoticeKind.BLUETOOTH_OFF, false))
        }
        if (!snapshot.microphoneGranted) add(notice(NoticeKind.MIC_DENIED, canRequestAgain(NoticeKind.MIC_DENIED)))
        if (!snapshot.notificationsAvailable) add(notice(NoticeKind.NOTIFICATIONS_DENIED,
            !snapshot.notificationsGranted && canRequestAgain(NoticeKind.NOTIFICATIONS_DENIED)))
        if (!snapshot.cameraGranted) add(notice(NoticeKind.CAMERA_DENIED, canRequestAgain(NoticeKind.CAMERA_DENIED)))
        if (!snapshot.batteryExempt) add(notice(NoticeKind.BATTERY_OPTIMIZED, false))
    }
}

/** Retain with the route owner, or restore only [BatteryPrompt]; no loop keys belong in saved state. */
class BatteryExplanationController(
    private val store: BatteryExplanationStore,
    private val readExempt: () -> Boolean,
    restoredPrompt: BatteryPrompt = BatteryPrompt.NOT_SHOWN,
) {
    private val mutable = kotlinx.coroutines.flow.MutableStateFlow(BatteryExplanationState(restoredPrompt))
    val state: kotlinx.coroutines.flow.StateFlow<BatteryExplanationState> = mutable.asStateFlow()

    fun beforeFirstOnAir(): BatteryPrompt {
        if (mutable.value.prompt == BatteryPrompt.NOT_SHOWN) {
            mutable.value = BatteryExplanationState(if (readExempt() || store.wasExplained()) BatteryPrompt.FINISHED else BatteryPrompt.EXPLANATION)
        }
        return mutable.value.prompt
    }
    fun request(launch: () -> Unit): Boolean {
        if (mutable.value.prompt != BatteryPrompt.EXPLANATION) return false
        if (readExempt()) { mutable.value = BatteryExplanationState(BatteryPrompt.FINISHED); return false }
        if (!saveExplanation()) return false
        mutable.value = BatteryExplanationState(BatteryPrompt.REQUESTING)
        launch()
        return true
    }
    fun continueWithoutExemption(): Boolean {
        if (mutable.value.prompt != BatteryPrompt.EXPLANATION || !saveExplanation()) return false
        mutable.value = BatteryExplanationState(BatteryPrompt.FINISHED)
        return true
    }
    /** Retire only this route; the next attempt rereads the durable explanation and OS exemption. */
    fun retire() { mutable.value = BatteryExplanationState(BatteryPrompt.NOT_SHOWN) }
    fun returnedFromSystem() {
        if (mutable.value.prompt == BatteryPrompt.REQUESTING) mutable.value = BatteryExplanationState(BatteryPrompt.FINISHED)
    }
    private fun saveExplanation(): Boolean = try {
        store.markExplained()
        true
    } catch (_: IllegalStateException) {
        mutable.value = BatteryExplanationState(BatteryPrompt.EXPLANATION, Strings.BATTERY_SAVE_FAILED)
        false
    }
}
