package com.beprajwal.entercom.permissions

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class PermissionMonitorTest {
    private class Facts : PermissionFacts {
        var value = PermissionSnapshot(true, true, true, true, true, false)
        var reads = 0
        var subscriptions = 0
        var unregistered = 0
        val callbacks = mutableListOf<() -> Unit>()
        override fun read(): PermissionSnapshot { reads++; return value }
        override fun subscribeBluetooth(onChange: () -> Unit): AutoCloseable {
            subscriptions++; callbacks += onChange
            return AutoCloseable { unregistered++ }
        }
    }
    @Test fun lifecycleRegistersOnceUnregistersOnceAndIgnoresOldReceiverAfterRestart() {
        val facts = Facts(); val monitor = PermissionMonitor(facts)
        monitor.start(); monitor.start(); assertEquals(1, facts.subscriptions)
        facts.value = facts.value.copy(bluetoothOn = false); facts.callbacks.single()()
        assertFalse(monitor.state.value.bluetoothOn)
        monitor.stop(); monitor.stop(); assertEquals(1, facts.unregistered)
        val reads = facts.reads
        facts.value = facts.value.copy(bluetoothOn = true); facts.callbacks.first()()
        assertEquals(reads, facts.reads); assertFalse(monitor.state.value.bluetoothOn)
        monitor.start(); assertTrue(monitor.state.value.bluetoothOn)
        val restarted = facts.reads
        facts.callbacks.first()(); assertEquals(restarted, facts.reads)
        monitor.close(); monitor.close(); monitor.start()
        assertEquals(2, facts.subscriptions); assertEquals(2, facts.unregistered)
    }
    @Test fun actualRevocationCancelsRecordingOncePerGrantToDeniedEdgeIncludingResume() {
        val facts = Facts(); var cancelled = 0
        val monitor = PermissionMonitor(facts) { cancelled++ }
        try {
            monitor.start(); monitor.stop()
            facts.value = facts.value.copy(microphoneGranted = false)
            monitor.start(); monitor.refresh(); assertEquals(1, cancelled)
            facts.value = facts.value.copy(microphoneGranted = true); monitor.refresh()
            assertEquals(1, cancelled)
            facts.value = facts.value.copy(microphoneGranted = false); monitor.refresh()
            assertEquals(2, cancelled)
        } finally { monitor.close() }
    }
    @Test fun revocationObserverMayCloseMonitorWithoutLeakingRegistration() {
        val facts = Facts(); lateinit var monitor: PermissionMonitor
        monitor = PermissionMonitor(facts) { monitor.close() }
        monitor.start(); facts.value = facts.value.copy(microphoneGranted = false)
        facts.callbacks.single()()
        assertFalse(monitor.state.value.microphoneGranted)
        assertEquals(1, facts.unregistered)
    }
    @Test fun platformFactsCombineRealGrantAppChannelAndBatteryStateWithoutBlockingBluetooth() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("on-air", "On air", NotificationManager.IMPORTANCE_NONE))
        val source = AndroidPermissionFacts(app)
        val blocked = source.read()
        assertTrue(blocked.bluetoothGranted)
        assertTrue(blocked.microphoneGranted); assertTrue(blocked.cameraGranted)
        assertFalse(blocked.notificationsAvailable)
        assertFalse(blocked.channelEnabled)
        val power = app.getSystemService(PowerManager::class.java)
        shadowOf(power).setIgnoringBatteryOptimizations(app.packageName, true)
        assertTrue(source.read().batteryExempt)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        val revoked = source.read()
        assertFalse(revoked.microphoneGranted); assertFalse(revoked.notificationsGranted)
        assertTrue(revoked.bluetoothGranted)
    }
    @Test fun platformReceiverUsesExportedProtectedBluetoothActionAndClosesIdempotently() {
        val app = RuntimeEnvironment.getApplication()
        val before = shadowOf(app).registeredReceivers.size
        var updates = 0
        var flagsSeen = 0
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? {
                flagsSeen = flags
                return super.registerReceiver(receiver, filter, flags)
            }
        }
        val registration = AndroidPermissionFacts(context).subscribeBluetooth { updates++ }
        assertEquals(Context.RECEIVER_EXPORTED, flagsSeen)
        assertEquals(before + 1, shadowOf(app).registeredReceivers.size)
        val receiver = shadowOf(app).registeredReceivers.last()
        assertTrue(receiver.intentFilter.hasAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED))
        app.sendBroadcast(android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, updates)
        registration.close(); registration.close()
        assertEquals(before, shadowOf(app).registeredReceivers.size)
    }
}
