package com.beprajwal.entercom.permissions

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.provider.Settings
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class BatteryExplanationTest {
    private class Store(var explained: Boolean = false) : BatteryExplanationStore {
        var writes = 0
        var fail = false
        override fun wasExplained() = explained
        override fun markExplained() { if (fail) error("disk unavailable"); writes++; explained = true }
    }
    private val context: Context = RuntimeEnvironment.getApplication()
    @Before fun clear() { context.getSharedPreferences("entercom", 0).edit().clear().commit() }
    @Test fun firstOnAirExplainsBeforeAnyExplicitRequestAndPersistsBeforeLaunch() {
        val store = Store(); val controller = BatteryExplanationController(store, { false }); var launches = 0
        assertEquals(BatteryPrompt.NOT_SHOWN, controller.state.value.prompt)
        assertEquals(BatteryPrompt.EXPLANATION, controller.beforeFirstOnAir())
        assertEquals(BatteryPrompt.EXPLANATION, controller.beforeFirstOnAir())
        assertEquals(0, store.writes)
        assertTrue(controller.request { assertTrue(store.explained); assertEquals(BatteryPrompt.REQUESTING, controller.state.value.prompt); launches++ })
        assertFalse(controller.request { launches++ })
        assertEquals(1, launches); assertEquals(1, store.writes)
    }
    @Test fun refusalAndContinueFinishWithoutInventingExemptionAndNeverBlockOrdinaryLoop() {
        val store = Store(); var exempt = false
        val controller = BatteryExplanationController(store, { exempt })
        controller.beforeFirstOnAir(); controller.request {}
        controller.returnedFromSystem()
        assertEquals(BatteryPrompt.FINISHED, controller.state.value.prompt)
        assertFalse(exempt)
        assertEquals(BatteryPrompt.FINISHED, controller.beforeFirstOnAir())
        val skipped = Store(); val other = BatteryExplanationController(skipped, { false })
        other.beforeFirstOnAir(); assertTrue(other.continueWithoutExemption())
        assertTrue(skipped.explained); assertEquals(BatteryPrompt.FINISHED, other.state.value.prompt)
        assertFalse(other.continueWithoutExemption()); assertEquals(1, skipped.writes)
    }
    @Test fun alreadyExemptOrExplainedSkipsAndRecreationDoesNotRelaunchSystemPrompt() {
        for ((exempt, explained) in listOf(true to false, false to true)) {
            val store = Store(explained); val controller = BatteryExplanationController(store, { exempt })
            assertEquals(BatteryPrompt.FINISHED, controller.beforeFirstOnAir())
            assertFalse(controller.request { fail("unexpected OS request") }); assertEquals(0, store.writes)
        }
        val restored = BatteryExplanationController(Store(true), { false }, BatteryPrompt.REQUESTING)
        assertEquals(BatteryPrompt.REQUESTING, restored.beforeFirstOnAir())
        assertFalse(restored.request { fail("duplicate OS request") })
        restored.returnedFromSystem(); assertEquals(BatteryPrompt.FINISHED, restored.state.value.prompt)
    }
    @Test fun actualExemptionChangedBeforeTapSkipsRequestAndSaveFailureDoesNotLaunch() {
        var exempt = false; val store = Store(); val controller = BatteryExplanationController(store, { exempt })
        controller.beforeFirstOnAir(); exempt = true
        assertFalse(controller.request { fail("already exempt") }); assertEquals(BatteryPrompt.FINISHED, controller.state.value.prompt)
        val broken = Store().apply { this.fail = true }; val retry = BatteryExplanationController(broken, { false })
        retry.beforeFirstOnAir(); assertFalse(retry.request { fail("unsaved explanation") })
        assertEquals(BatteryPrompt.EXPLANATION, retry.state.value.prompt); assertNotNull(retry.state.value.error)
        broken.fail = false; assertTrue(retry.request {}); assertNull(retry.state.value.error)
    }
    @Test fun failedDurableWriteCannotBecomeSuccessFromSharedPreferencesMemoryOnRetry() {
        val real=context.getSharedPreferences("entercom",0); var commits=0
        val preferences=object: SharedPreferences by real {
            override fun edit():SharedPreferences.Editor {
                val editor=real.edit()
                return object:SharedPreferences.Editor by editor {
                    override fun putBoolean(key:String?,value:Boolean):SharedPreferences.Editor { editor.putBoolean(key,value); return this }
                    override fun commit():Boolean { commits++; editor.commit(); return false }
                }
            }
        }
        val wrapped=object:ContextWrapper(context) {
            override fun getSharedPreferences(name:String?,mode:Int)=preferences
        }
        val store=AndroidBatteryExplanationStore(wrapped)
        assertThrows(IllegalStateException::class.java) { store.markExplained() }
        assertTrue(real.getBoolean("battery-explained",false)) // Android updates memory even when disk completion reports failure.
        assertThrows(IllegalStateException::class.java) { store.markExplained() }
        assertEquals(2,commits)
    }
    @Test fun durableAdapterStoresExplanationOnlyAndExplicitIntentFallsBackToBatterySettings() {
        val store = AndroidBatteryExplanationStore(context)
        assertFalse(store.wasExplained()); store.markExplained(); store.markExplained()
        assertTrue(AndroidBatteryExplanationStore(context).wasExplained())
        assertEquals(mapOf("battery-explained" to true), context.getSharedPreferences("entercom", 0).all)
        val facts = object : PermissionFacts {
            override fun read() = PermissionSnapshot(true, true, true, true, true, false)
            override fun subscribeBluetooth(onChange: () -> Unit) = AutoCloseable {}
        }
        val monitor = PermissionMonitor(facts); val attempted = mutableListOf<android.content.Intent>()
        val actions = AndroidPermissionActions(context, { attempted += it; if(attempted.size == 1) throw ActivityNotFoundException() }, {}, monitor)
        try {
            actions.launch(RecoveryAction.REQUEST_BATTERY_EXEMPTION)
            assertEquals(listOf(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), attempted.map { it.action })
            assertEquals("package:${context.packageName}", attempted.first().dataString)
            assertNull(attempted.last().data)
            actions.onResume(); assertFalse(monitor.state.value.batteryExempt)
        } finally { actions.close(); monitor.close() }
    }
    @Test fun retirementDoesNotWriteOrTreatAnUnacknowledgedExplanationAsSaved() {
        val store=Store();val controller=BatteryExplanationController(store,{false})
        controller.beforeFirstOnAir();controller.retire()
        assertEquals(BatteryPrompt.NOT_SHOWN,controller.state.value.prompt)
        assertEquals(0,store.writes);assertFalse(store.explained)
        assertEquals(BatteryPrompt.EXPLANATION,controller.beforeFirstOnAir())
        controller.request{};controller.retire();controller.returnedFromSystem()
        assertEquals(BatteryPrompt.NOT_SHOWN,controller.state.value.prompt)
        assertEquals(1,store.writes)
        assertEquals(BatteryPrompt.FINISHED,controller.beforeFirstOnAir())
    }

}
