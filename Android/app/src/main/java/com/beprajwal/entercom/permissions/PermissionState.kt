package com.beprajwal.entercom.permissions

/** Requested settings are separate: these are measured OS capabilities only. */
data class PermissionSnapshot(
    val bluetoothOn: Boolean,
    val bluetoothGranted: Boolean,
    val microphoneGranted: Boolean,
    val notificationsGranted: Boolean,
    val cameraGranted: Boolean,
    val batteryExempt: Boolean,
    val bluetoothSupported: Boolean = true,
    val notificationsEnabled: Boolean = notificationsGranted,
    val channelEnabled: Boolean = true,
) {
    val canUseBluetooth: Boolean get() = bluetoothSupported && bluetoothGranted && bluetoothOn
    val notificationsAvailable: Boolean get() = notificationsGranted && notificationsEnabled && channelEnabled
}
enum class NoticeKind { BLUETOOTH_OFF, BLUETOOTH_DENIED, MIC_DENIED, NOTIFICATIONS_DENIED, CAMERA_DENIED, BATTERY_OPTIMIZED, BLUETOOTH_UNAVAILABLE }
enum class RecoveryAction { ENABLE_BLUETOOTH, REQUEST_BLUETOOTH, REQUEST_MIC, REQUEST_NOTIFICATIONS, REQUEST_CAMERA, APP_SETTINGS, NOTIFICATION_SETTINGS, BATTERY_SETTINGS, REQUEST_BATTERY_EXEMPTION, NONE }
data class PermissionNotice(val kind: NoticeKind, val action: RecoveryAction)
enum class RuntimePermission { BLUETOOTH, MICROPHONE, NOTIFICATIONS, CAMERA }
interface PermissionRequestHistory {
    fun wasAsked(permission: RuntimePermission): Boolean
    fun markAsked(permission: RuntimePermission)
}
data class PermissionTicket(val id: Long, val action: RecoveryAction, val routeGeneration: Long)

/** Retain with the Activity's state owner: never stores an Activity, launcher or granted Boolean. */
class PermissionRequestState {
    internal class Pending(val ticket: PermissionTicket, var runtime: Boolean,
        var onFinished: ((PermissionSnapshot) -> Unit)?)
    internal var sequence = 0L
    internal var routeGeneration = 0L
    internal var ownerSequence = 0L
    internal var owner = 0L
    internal var pending: Pending? = null
}

/** Explanation/request progress, never an assertion that the OS granted an exemption. */
enum class BatteryPrompt { NOT_SHOWN, EXPLANATION, REQUESTING, FINISHED }
data class BatteryExplanationState(val prompt: BatteryPrompt, val error: String? = null)
interface BatteryExplanationStore {
    fun wasExplained(): Boolean
    fun markExplained()
}
