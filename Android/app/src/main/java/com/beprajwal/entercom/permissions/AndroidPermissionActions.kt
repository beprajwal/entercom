package com.beprajwal.entercom.permissions

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import android.provider.Settings
import com.beprajwal.entercom.Permissions
import java.util.Locale

/** Only request history is durable. Grants, notification/channel state and battery exemptions never are. */
class AndroidPermissionHistory(context: Context) : PermissionRequestHistory {
    private val preferences = context.getSharedPreferences("entercom", Context.MODE_PRIVATE)
    private fun key(permission: RuntimePermission) = "asked.${permission.name.lowercase(Locale.ROOT)}"
    override fun wasAsked(permission: RuntimePermission) = preferences.getBoolean(key(permission), false)
    @SuppressLint("UseKtx") // Preserve the Boolean result so a persistence error is not presented as a saved fact.
    override fun markAsked(permission: RuntimePermission) {
        if (!wasAsked(permission)) check(preferences.edit().putBoolean(key(permission), true).commit()) { "Could not save permission request history" }
    }
}

/** Register Activity result launchers once before STARTED, then inject their launch methods here. */
class AndroidPermissionActions(
    context: Context,
    private val launchIntent: (Intent) -> Unit,
    private val requestPermissions: (List<String>) -> Unit,
    private val monitor: PermissionMonitor,
    private val history: PermissionRequestHistory = AndroidPermissionHistory(context),
    private val onGuidance: (String) -> Unit = {},
    private val requestState: PermissionRequestState = PermissionRequestState(),
) : AutoCloseable {
    private val packageName = context.packageName
    private var closed = false
    private val owner = ++requestState.ownerSequence
    private val inherited=requestState.pending
    private val adoptionRoute:Long
    init {
        requestState.owner = owner
        requestState.routeGeneration++
        adoptionRoute=requestState.routeGeneration
        requestState.pending?.onFinished = null
    }
    val inFlight: PermissionTicket? get() = requestState.pending?.ticket
    private fun currentOwner() = !closed && requestState.owner == owner

    /** A recreated Activity may bind a new continuation only to its inherited, still-visible action.
     * This does not launch, mark history, change the physical prompt ID or retain the former Activity. */
    fun rebindPending(expectedAction:RecoveryAction,onFinished:(PermissionSnapshot)->Unit):Boolean {
        if(!currentOwner()||requestState.routeGeneration!=adoptionRoute)return false
        val pending=requestState.pending?:return false
        if(pending!==inherited||pending.ticket.action!=expectedAction)return false
        requestState.pending=PermissionRequestState.Pending(pending.ticket.copy(routeGeneration=adoptionRoute),pending.runtime,onFinished)
        return true
    }

    fun canRequestAgain(permission: RuntimePermission, shouldShowRationale: Boolean): Boolean =
        PermissionPolicy.canRequestAgain(history.wasAsked(permission), shouldShowRationale)

    fun launch(action: RecoveryAction, onFinished: (PermissionSnapshot) -> Unit = {}): PermissionTicket? {
        if (!currentOwner() || requestState.pending != null) return null
        val route = requestState.routeGeneration
        val measured = monitor.refresh()
        if (!currentOwner() || route != requestState.routeGeneration) return null
        if (action == RecoveryAction.NONE || ((action == RecoveryAction.ENABLE_BLUETOOTH || action == RecoveryAction.REQUEST_BLUETOOTH) && !measured.bluetoothSupported)) {
            onGuidance("BLUETOOTH LE UNAVAILABLE")
            return null
        }
        val permission = runtimePermission(action)
        val satisfied = when (action) {
            RecoveryAction.REQUEST_BLUETOOTH -> measured.bluetoothGranted
            RecoveryAction.REQUEST_MIC -> measured.microphoneGranted
            RecoveryAction.REQUEST_NOTIFICATIONS -> measured.notificationsGranted
            RecoveryAction.REQUEST_CAMERA -> measured.cameraGranted
            RecoveryAction.ENABLE_BLUETOOTH -> measured.canUseBluetooth
            RecoveryAction.REQUEST_BATTERY_EXEMPTION -> measured.batteryExempt
            else -> false
        }
        if (satisfied) { onFinished(measured); return null }
        val ticket = PermissionTicket(++requestState.sequence, action, route)
        val pending = PermissionRequestState.Pending(ticket, permission != null, onFinished)
        requestState.pending = pending
        try {
            if (permission != null) {
                requestPermissions(permissionNames(permission))
                try { history.markAsked(permission) } catch (_: IllegalStateException) { onGuidance("COULDN'T SAVE PERMISSION REQUEST") }
            } else launchIntent(intent(action))
        } catch (_: ActivityNotFoundException) {
            if (!fallback(pending)) return null
        } catch (_: SecurityException) {
            if (!fallback(pending)) return null
        }
        return ticket
    }

    /** Runtime results always reread the OS; a stale route cannot run an old navigation callback. */
    fun onResult(id: Long): Boolean {
        if (!currentOwner()) return false
        val pending = requestState.pending ?: return false
        if (pending.ticket.id != id) return false
        requestState.pending = null
        val measured = monitor.refresh()
        val completion = pending.onFinished
        if (!currentOwner() || pending.ticket.routeGeneration != requestState.routeGeneration || completion == null) return false
        completion(measured)
        return true
    }
    fun onResume() {
        if (!currentOwner()) return
        val pending = requestState.pending
        // Resume can precede an OS permission result; only external-settings intents complete here.
        if (pending != null && !pending.runtime) onResult(pending.ticket.id) else monitor.refresh()
    }
    fun leaveRoute() {
        if (!currentOwner()) return
        requestState.routeGeneration++
        requestState.pending?.onFinished = null // Preserve the physical OS prompt until its real result.
    }
    override fun close() {
        if (closed) return
        leaveRoute()
        closed = true
    }

    private fun fallback(pending: PermissionRequestState.Pending): Boolean {
        val alternatives = when (pending.ticket.action) {
            RecoveryAction.REQUEST_BATTERY_EXEMPTION -> listOf(RecoveryAction.BATTERY_SETTINGS, RecoveryAction.APP_SETTINGS)
            RecoveryAction.APP_SETTINGS -> emptyList()
            else -> listOf(RecoveryAction.APP_SETTINGS)
        }
        for (action in alternatives) try {
            launchIntent(intent(action))
            pending.runtime = false
            return true
        } catch (_: ActivityNotFoundException) { } catch (_: SecurityException) { }
        if (requestState.pending === pending) requestState.pending = null
        onGuidance("OPEN ENTERCOM IN APP SETTINGS · PERMISSION ACTION UNAVAILABLE")
        return false
    }
    // Offline BLE messaging/relay cannot use FCM: its on-air execution is the core function.
    // This explicit user action follows P1-b; see the Doze guide's acceptable chat/technical-dependency case.
    @SuppressLint("BatteryLife")
    private fun intent(action: RecoveryAction): Intent = when (action) {
        RecoveryAction.APP_SETTINGS -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())
        RecoveryAction.NOTIFICATION_SETTINGS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        RecoveryAction.BATTERY_SETTINGS -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        RecoveryAction.REQUEST_BATTERY_EXEMPTION -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri())
        RecoveryAction.ENABLE_BLUETOOTH -> Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
        else -> error("Runtime permission action has no settings intent")
    }
    private fun runtimePermission(action: RecoveryAction): RuntimePermission? = when (action) {
        RecoveryAction.REQUEST_BLUETOOTH -> RuntimePermission.BLUETOOTH
        RecoveryAction.REQUEST_MIC -> RuntimePermission.MICROPHONE
        RecoveryAction.REQUEST_NOTIFICATIONS -> RuntimePermission.NOTIFICATIONS
        RecoveryAction.REQUEST_CAMERA -> RuntimePermission.CAMERA
        else -> null
    }
    private fun permissionNames(permission: RuntimePermission): List<String> = when (permission) {
        RuntimePermission.BLUETOOTH -> Permissions.required
        RuntimePermission.MICROPHONE -> listOf(Manifest.permission.RECORD_AUDIO)
        RuntimePermission.NOTIFICATIONS -> listOf(Manifest.permission.POST_NOTIFICATIONS)
        RuntimePermission.CAMERA -> listOf(Manifest.permission.CAMERA)
    }
}

/** Remembers an explanation, never a permission or an exemption. */
class AndroidBatteryExplanationStore(context: Context) : BatteryExplanationStore {
    private val preferences = context.getSharedPreferences("entercom", Context.MODE_PRIVATE)
    override fun wasExplained() = preferences.getBoolean("battery-explained", false)
    @SuppressLint("UseKtx") // Check durable completion before opening Android's exemption dialog.
    override fun markExplained() {
        // A failed commit may still update SharedPreferences memory. Retry the disk write even if
        // that in-memory bit is already true; only successful completion may precede the dialog.
        check(preferences.edit().putBoolean("battery-explained", true).commit()) { "Could not save battery explanation" }
    }
}
