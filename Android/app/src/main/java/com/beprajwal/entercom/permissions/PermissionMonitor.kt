package com.beprajwal.entercom.permissions

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.PowerManager
import com.beprajwal.entercom.Permissions
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface PermissionFacts {
    fun read(): PermissionSnapshot
    fun subscribeBluetooth(onChange: () -> Unit): AutoCloseable
}

/** Activity-owned lifecycle; refresh on resume/result, start/stop with visibility, close on disposal. */
class PermissionMonitor(private val source: PermissionFacts, private val onMicRevoked: () -> Unit = {}) : AutoCloseable {
    constructor(context: Context, onMicRevoked: () -> Unit = {}) : this(AndroidPermissionFacts(context), onMicRevoked)
    private val mutable = MutableStateFlow(source.read())
    val state: StateFlow<PermissionSnapshot> = mutable.asStateFlow()
    private var registration: AutoCloseable? = null
    private var started = false
    private var closed = false
    private var generation = 0L

    fun refresh(): PermissionSnapshot {
        if (closed) return mutable.value
        val prior = mutable.value
        val next = source.read()
        mutable.value = next
        if (prior.microphoneGranted && !next.microphoneGranted) onMicRevoked()
        return mutable.value
    }
    fun start() {
        if (closed || started) return
        started = true
        val token = ++generation
        val added = source.subscribeBluetooth { if (!closed && started && generation == token) refresh() }
        if (closed || !started || generation != token) added.close() else registration = added
        refresh()
    }
    fun stop() {
        if (!started) return
        started = false
        generation++
        val old = registration; registration = null
        old?.close()
    }
    override fun close() { if (!closed) { closed = true; stop() } }
}

/** Application context only; no service retains an Activity or assumes a launcher result is truth. */
class AndroidPermissionFacts(context: Context, private val channelId: String = "on-air") : PermissionFacts {
    private val app = context.applicationContext
    private fun granted(permission: String) = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // Every adapter enabled read is gated by the current CONNECT grant; revocation is caught.
    override fun read(): PermissionSnapshot {
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        val supported = adapter != null && app.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        var bluetoothGranted = Permissions.required.all(::granted)
        val enabled = if (supported && granted(Manifest.permission.BLUETOOTH_CONNECT)) try { adapter.isEnabled }
            catch (_: SecurityException) { bluetoothGranted = Permissions.required.all(::granted); false } else false
        val notifications = app.getSystemService(NotificationManager::class.java)
        val appNotifications = try { notifications?.areNotificationsEnabled() == true } catch (_: SecurityException) { false }
        val channelEnabled = try { notifications?.getNotificationChannel(channelId)?.importance != NotificationManager.IMPORTANCE_NONE }
            catch (_: SecurityException) { false }
        val exempt = try { app.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(app.packageName) == true }
            catch (_: SecurityException) { false }
        return PermissionSnapshot(enabled, bluetoothGranted, granted(Manifest.permission.RECORD_AUDIO),
            granted(Manifest.permission.POST_NOTIFICATIONS), granted(Manifest.permission.CAMERA), exempt,
            supported, appNotifications, channelEnabled)
    }

    override fun subscribeBluetooth(onChange: () -> Unit): AutoCloseable {
        val closed = AtomicBoolean()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!closed.get() && intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) onChange()
            }
        }
        // Bluetooth broadcasts can originate at a privileged non-system UID. This is a protected system action.
        app.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), Context.RECEIVER_EXPORTED)
        return AutoCloseable { if (closed.compareAndSet(false, true)) app.unregisterReceiver(receiver) }
    }
}
