package com.beprajwal.entercom.permissions

import org.junit.Assert.*
import org.junit.Test

class PermissionPolicyTest {
    @Test fun firstRequestAndOneDenialRemainRequestableButKnownPermanentDenialUsesSettings() {
        assertTrue(PermissionPolicy.canRequestAgain(askedBefore = false, shouldShowRationale = false))
        assertTrue(PermissionPolicy.canRequestAgain(askedBefore = true, shouldShowRationale = true))
        assertFalse(PermissionPolicy.canRequestAgain(askedBefore = true, shouldShowRationale = false))
        for ((kind, request) in listOf(NoticeKind.BLUETOOTH_DENIED to RecoveryAction.REQUEST_BLUETOOTH,
            NoticeKind.MIC_DENIED to RecoveryAction.REQUEST_MIC, NoticeKind.CAMERA_DENIED to RecoveryAction.REQUEST_CAMERA,
            NoticeKind.NOTIFICATIONS_DENIED to RecoveryAction.REQUEST_NOTIFICATIONS)) {
            assertEquals(request, PermissionPolicy.notice(kind, true).action)
            assertEquals(if (kind == NoticeKind.NOTIFICATIONS_DENIED) RecoveryAction.NOTIFICATION_SETTINGS else RecoveryAction.APP_SETTINGS,
                PermissionPolicy.notice(kind, false).action)
        }
    }
    @Test fun independentCapabilitiesNeverTurnNotificationMicOrCameraDenialIntoBluetoothDenial() {
        val snapshot = PermissionSnapshot(true, true, false, false, false, false)
        assertTrue(snapshot.canUseBluetooth)
        val notices = PermissionPolicy.notices(snapshot) { true }
        assertFalse(notices.any { it.kind == NoticeKind.BLUETOOTH_DENIED || it.kind == NoticeKind.BLUETOOTH_OFF })
        assertEquals(setOf(NoticeKind.MIC_DENIED, NoticeKind.CAMERA_DENIED, NoticeKind.NOTIFICATIONS_DENIED, NoticeKind.BATTERY_OPTIMIZED), notices.map { it.kind }.toSet())
    }
    @Test fun missingHardwareGetsGuidanceAndDeniedBluetoothIsNotMisreportedAsPoweredOff() {
        val missing = PermissionPolicy.notices(PermissionSnapshot(false, false, true, true, true, true, bluetoothSupported = false)) { true }
        assertEquals(listOf(PermissionNotice(NoticeKind.BLUETOOTH_UNAVAILABLE, RecoveryAction.NONE)), missing)
        val denied = PermissionPolicy.notices(PermissionSnapshot(false, false, true, true, true, true)) { true }
        assertEquals(listOf(PermissionNotice(NoticeKind.BLUETOOTH_DENIED, RecoveryAction.REQUEST_BLUETOOTH)), denied)
        assertEquals(RecoveryAction.ENABLE_BLUETOOTH, PermissionPolicy.notice(NoticeKind.BLUETOOTH_OFF, false).action)
        assertEquals(RecoveryAction.BATTERY_SETTINGS, PermissionPolicy.notice(NoticeKind.BATTERY_OPTIMIZED, false).action)
    }
    @Test fun blockedAppOrChannelNeedsSettingsEvenWithNotificationRuntimeGrant() {
        val ready = PermissionSnapshot(true, true, true, true, true, true)
        assertTrue(PermissionPolicy.notices(ready) { true }.isEmpty())
        for (blocked in listOf(ready.copy(notificationsEnabled = false), ready.copy(channelEnabled = false))) {
            assertTrue(blocked.canUseBluetooth)
            assertEquals(listOf(PermissionNotice(NoticeKind.NOTIFICATIONS_DENIED, RecoveryAction.NOTIFICATION_SETTINGS)), PermissionPolicy.notices(blocked) { true })
        }
    }
}
