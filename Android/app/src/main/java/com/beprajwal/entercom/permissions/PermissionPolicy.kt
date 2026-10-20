package com.beprajwal.entercom.permissions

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
