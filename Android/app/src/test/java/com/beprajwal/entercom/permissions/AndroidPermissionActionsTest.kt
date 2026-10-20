package com.beprajwal.entercom.permissions

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.bluetooth.BluetoothAdapter
import android.provider.Settings
import com.beprajwal.entercom.Permissions
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AndroidPermissionActionsTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    @Before fun clear() { context.getSharedPreferences("entercom", 0).edit().clear().commit() }
    private class Facts : PermissionFacts {
        var value = PermissionSnapshot(true, true, false, false, false, true)
        override fun read() = value
        override fun subscribeBluetooth(onChange: () -> Unit) = AutoCloseable {}
    }
    private class History : PermissionRequestHistory {
        val asked = mutableSetOf<RuntimePermission>()
        override fun wasAsked(permission: RuntimePermission) = permission in asked
        override fun markAsked(permission: RuntimePermission) { asked += permission }
    }
    @Test fun recoveryIntentsHaveExactSettingsActionPackageAndNotificationExtra() {
        val facts = Facts(); val monitor = PermissionMonitor(facts); val intents = mutableListOf<Intent>()
        val actions = AndroidPermissionActions(context, { intents += it }, {}, monitor)
        try {
            actions.launch(RecoveryAction.APP_SETTINGS)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intents.last().action)
            assertEquals("package:${context.packageName}", intents.last().dataString)
            actions.onResume()
            actions.launch(RecoveryAction.NOTIFICATION_SETTINGS)
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intents.last().action)
            assertEquals(context.packageName, intents.last().getStringExtra(Settings.EXTRA_APP_PACKAGE))
            actions.onResume()
            actions.launch(RecoveryAction.BATTERY_SETTINGS)
            assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, intents.last().action)
            assertNull(intents.last().data)
            actions.onResume()
            facts.value = facts.value.copy(bluetoothOn = false)
            actions.launch(RecoveryAction.ENABLE_BLUETOOTH)
            assertEquals(BluetoothAdapter.ACTION_REQUEST_ENABLE, intents.last().action)
        } finally { actions.close(); monitor.close() }
    }
    @Test fun unavailableOrSecurityRejectedActivityFallsBackByActuallyLaunchingAppDetails() {
        for (failure in listOf(ActivityNotFoundException(), SecurityException())) {
            val monitor = PermissionMonitor(Facts()); val attempted = mutableListOf<Intent>()
            val actions = AndroidPermissionActions(context, { attempted += it; if (attempted.size == 1) throw failure }, {}, monitor)
            try {
                assertNotNull(actions.launch(RecoveryAction.NOTIFICATION_SETTINGS))
                assertEquals(listOf(Settings.ACTION_APP_NOTIFICATION_SETTINGS, Settings.ACTION_APPLICATION_DETAILS_SETTINGS), attempted.map { it.action })
                assertEquals("package:${context.packageName}", attempted.last().dataString)
            } finally { actions.close(); monitor.close() }
        }
    }
    @Test fun unavailableFallbackGivesGuidanceAndNeverPretendsPermissionWasGranted() {
        val facts = Facts(); val monitor = PermissionMonitor(facts); val guidance = mutableListOf<String>()
        val actions = AndroidPermissionActions(context, { throw ActivityNotFoundException() }, {}, monitor, onGuidance = guidance::add)
        try {
            assertNull(actions.launch(RecoveryAction.APP_SETTINGS))
            assertNull(actions.inFlight)
            assertEquals(1, guidance.size)
            assertFalse(monitor.state.value.microphoneGranted)
        } finally { actions.close(); monitor.close() }
    }
    @Test fun runtimeRequestIsDeduplicatedAndResultReadsMeasuredTruthInsteadOfOptimisticGrant() {
        val facts = Facts(); val monitor = PermissionMonitor(facts); val requests = mutableListOf<List<String>>()
        val history = History(); val results = mutableListOf<PermissionSnapshot>()
        val actions = AndroidPermissionActions(context, {}, { requests += it }, monitor, history)
        try {
            val ticket = actions.launch(RecoveryAction.REQUEST_MIC, results::add)!!
            assertNull(actions.launch(RecoveryAction.REQUEST_MIC))
            actions.onResume() // An OS dialog resume may happen before the real result callback.
            assertNull(actions.launch(RecoveryAction.REQUEST_CAMERA))
            assertEquals(listOf(listOf(Manifest.permission.RECORD_AUDIO)), requests)
            assertTrue(history.wasAsked(RuntimePermission.MICROPHONE))
            assertTrue(actions.onResult(ticket.id))
            assertFalse(results.single().microphoneGranted)
            assertFalse(actions.onResult(ticket.id))
            val second = actions.launch(RecoveryAction.REQUEST_MIC, results::add)!!
            facts.value = facts.value.copy(microphoneGranted = true)
            assertTrue(actions.onResult(second.id))
            assertTrue(results.last().microphoneGranted)
        } finally { actions.close(); monitor.close() }
    }
    @Test fun routeExitRetainsPhysicalTicketUntilResultButSuppressesOldNavigation() {
        val facts = Facts(); val monitor = PermissionMonitor(facts); var callbacks = 0; var requests = 0
        val actions = AndroidPermissionActions(context, {}, { requests++ }, monitor)
        try {
            val old = actions.launch(RecoveryAction.REQUEST_MIC) { callbacks++ }!!
            actions.leaveRoute()
            assertNull(actions.launch(RecoveryAction.REQUEST_CAMERA))
            facts.value = facts.value.copy(microphoneGranted = true)
            assertFalse(actions.onResult(old.id))
            assertEquals(0, callbacks); assertTrue(monitor.state.value.microphoneGranted)
            assertNotNull(actions.launch(RecoveryAction.REQUEST_CAMERA))
            assertEquals(2, requests)
        } finally { actions.close(); monitor.close() }
    }
    @Test fun adapterRecreationUsesRetainedTicketWithoutOldActivityCallbackOrDuplicatePrompt() {
        val facts = Facts(); val monitor = PermissionMonitor(facts); val retained = PermissionRequestState()
        var requests = 0; var oldCallback = 0
        val old = AndroidPermissionActions(context, {}, { requests++ }, monitor, requestState = retained)
        val ticket = old.launch(RecoveryAction.REQUEST_MIC) { oldCallback++ }!!
        old.close()
        val replacement = AndroidPermissionActions(context, {}, { requests++ }, monitor, requestState = retained)
        try {
            replacement.onResume()
            assertNull(replacement.launch(RecoveryAction.REQUEST_CAMERA))
            assertEquals(1, requests)
            assertFalse(replacement.onResult(ticket.id))
            assertEquals(0, oldCallback)
            assertNotNull(replacement.launch(RecoveryAction.REQUEST_CAMERA))
            assertEquals(2, requests)
        } finally { replacement.close(); monitor.close() }
    }
    @Test fun bluetoothRequestIsOnlyItsThreePermissionsAndNotificationDenialCannotBlockBle() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(Permissions.missing(context).isEmpty())
        assertEquals(setOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE), Permissions.required.toSet())
        val facts = Facts().apply { value = value.copy(bluetoothGranted = false) }
        val monitor = PermissionMonitor(facts); val requests = mutableListOf<List<String>>()
        val actions = AndroidPermissionActions(context, {}, { requests += it }, monitor)
        try {
            actions.launch(RecoveryAction.REQUEST_BLUETOOTH)
            assertEquals(Permissions.required, requests.single())
            assertFalse(requests.single().any { it.contains("LOCATION") || it == Manifest.permission.POST_NOTIFICATIONS })
        } finally { actions.close(); monitor.close() }
    }
    @Test fun missingBluetoothHardwareOnlyShowsGuidanceAndNeverLaunchesEnable() {
        val facts = Facts().apply { value = value.copy(bluetoothSupported = false) }
        val monitor = PermissionMonitor(facts); var launches = 0; val guidance = mutableListOf<String>()
        val actions = AndroidPermissionActions(context, { launches++ }, {}, monitor, onGuidance = guidance::add)
        try {
            assertNull(actions.launch(RecoveryAction.ENABLE_BLUETOOTH))
            assertEquals(0, launches); assertEquals(1, guidance.size)
        } finally { actions.close(); monitor.close() }
    }
    @Test fun requestHistoryPersistsOnlyAskedBitsAndNeverGrantsOrRuntimeFacts() {
        val first = AndroidPermissionHistory(context)
        assertFalse(first.wasAsked(RuntimePermission.MICROPHONE))
        first.markAsked(RuntimePermission.MICROPHONE)
        assertTrue(AndroidPermissionHistory(context).wasAsked(RuntimePermission.MICROPHONE))
        assertFalse(first.wasAsked(RuntimePermission.CAMERA))
        assertEquals(setOf("asked.microphone"), context.getSharedPreferences("entercom", 0).all.keys)
    }    @Test fun replacementExplicitlyAdoptsOnlyInheritedMatchingPromptWithoutLaunchingAgain() {
        val facts=Facts();val monitor=PermissionMonitor(facts);val retained=PermissionRequestState()
        var launches=0;var oldCalls=0;var newCalls=0
        val old=AndroidPermissionActions(context,{}, {launches++},monitor,requestState=retained)
        val ticket=old.launch(RecoveryAction.REQUEST_MIC){oldCalls++}!!
        old.close()
        val replacement=AndroidPermissionActions(context,{}, {launches++},monitor,requestState=retained)
        try{
            assertFalse(replacement.rebindPending(RecoveryAction.REQUEST_CAMERA){fail("wrong action")})
            assertTrue(replacement.rebindPending(RecoveryAction.REQUEST_MIC){assertTrue(it.microphoneGranted);newCalls++})
            assertEquals(ticket.id,replacement.inFlight?.id)
            assertFalse(replacement.rebindPending(RecoveryAction.REQUEST_MIC){fail("adopted twice")})
            facts.value=facts.value.copy(microphoneGranted=true)
            assertTrue(replacement.onResult(ticket.id));assertFalse(replacement.onResult(ticket.id))
            assertEquals(1,launches);assertEquals(0,oldCalls);assertEquals(1,newCalls)
        }finally{replacement.close();monitor.close()}
    }
    @Test fun leavingReplacementRouteForbidsResurrectingItsInheritedContinuation() {
        val monitor=PermissionMonitor(Facts());val retained=PermissionRequestState()
        val old=AndroidPermissionActions(context,{}, {},monitor,requestState=retained)
        val ticket=old.launch(RecoveryAction.REQUEST_MIC){fail("old owner")}!!
        old.close()
        val replacement=AndroidPermissionActions(context,{}, {},monitor,requestState=retained)
        try{
            replacement.leaveRoute()
            assertFalse(replacement.rebindPending(RecoveryAction.REQUEST_MIC){fail("retired route")})
            assertFalse(replacement.onResult(ticket.id))
        }finally{replacement.close();monitor.close()}
    }
    @Test fun recreatedBatteryRequestReturnsOnceAfterRefusalWithoutOptimisticExemption() {
        val facts=Facts().apply{value=value.copy(batteryExempt=false)}
        val monitor=PermissionMonitor(facts);val retained=PermissionRequestState();var launches=0;var returns=0
        val old=AndroidPermissionActions(context,{launches++}, {},monitor,requestState=retained)
        old.launch(RecoveryAction.REQUEST_BATTERY_EXEMPTION){fail("old Activity callback")};old.close()
        val replacement=AndroidPermissionActions(context,{launches++}, {},monitor,requestState=retained)
        try{
            assertTrue(replacement.rebindPending(RecoveryAction.REQUEST_BATTERY_EXEMPTION){assertFalse(it.batteryExempt);returns++})
            replacement.onResume();replacement.onResume()
            assertEquals(1,launches);assertEquals(1,returns);assertFalse(monitor.state.value.batteryExempt)
        }finally{replacement.close();monitor.close()}
    }

}
