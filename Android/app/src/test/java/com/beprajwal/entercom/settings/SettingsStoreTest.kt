package com.beprajwal.entercom.settings

import android.content.Context
import com.beprajwal.entercom.ui.Appearance
import kotlinx.coroutines.test.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SettingsStoreTest {
    private val context:Context=RuntimeEnvironment.getApplication()
    @Before fun clear(){context.getSharedPreferences("entercom",0).edit().clear().putString("node-id","44e").commit()}
    @Test fun defaultsUseSavedIdentityAndOnlyRequestedPreferencesAreStored()=runTest {
        val store=AndroidSettingsStore(context,StandardTestDispatcher(testScheduler))
        assertEquals(OperatorPreferences("KILO-42"),store.preferences.value)
        store.update{it.copy(appearance=Appearance.Dark,earcons=false,micStandby=true,wakeWord=true,earbudVoice=true)}
        assertEquals(store.preferences.value,AndroidSettingsStore(context,StandardTestDispatcher(testScheduler)).preferences.value)
        assertEquals("44e",context.getSharedPreferences("entercom",0).getString("node-id",null))
    }
    @Test fun invalidAppearanceAndExistingNameRecoverWithoutReplacingIdentity()=runTest {
        context.getSharedPreferences("entercom",0).edit().putString("appearance","corrupt").putString("call-sign","AARAB").commit()
        val store=AndroidSettingsStore(context,StandardTestDispatcher(testScheduler))
        assertEquals(Appearance.System,store.preferences.value.appearance);assertEquals("AARAB",store.preferences.value.displayName)
    }
    @Test fun failedWriteRetainsCommittedStateAndUnchangedEditDoesNoIo()=runTest {
        val original=OperatorPreferences("AARAB");var writes=0
        val persistence=object:SettingsPersistence {
            override fun read()=original
            override fun write(preferences:OperatorPreferences):Boolean{writes++;return false}
        }
        val store=PersistedSettingsStore(persistence,StandardTestDispatcher(testScheduler))
        store.update{it};assertEquals(0,writes)
        var failed=false;try{store.update{it.copy(earcons=false)}}catch(_:IllegalStateException){failed=true}
        assertTrue(failed);assertEquals(original,store.preferences.value);assertEquals(1,writes)
    }
    @Test fun concurrentUpdatesSerializeAndDoNotLoseUnrelatedChoices()=runTest {
        var saved=OperatorPreferences("AARAB");val writes=mutableListOf<OperatorPreferences>()
        val store=PersistedSettingsStore(object:SettingsPersistence{
            override fun read()=saved
            override fun write(preferences:OperatorPreferences):Boolean{saved=preferences;writes+=preferences;return true}
        },StandardTestDispatcher(testScheduler))
        val a=launch{store.update{it.copy(earcons=false)}}
        val b=launch{store.update{it.copy(appearance=Appearance.Dark)}}
        a.join();b.join()
        assertFalse(store.preferences.value.earcons);assertEquals(Appearance.Dark,store.preferences.value.appearance)
        assertEquals(2,writes.size)
    }
    @Test fun writesOnlyPreferencesAndPreservesUnrelatedKeysAndSavedNode()=runTest {
        val prefs=context.getSharedPreferences("entercom",0)
        prefs.edit().putString("call-sign","AARAB").putBoolean("unrelated",true).commit()
        val store=AndroidSettingsStore(context,StandardTestDispatcher(testScheduler))
        store.update{it.copy(earcons=false)}
        assertTrue(prefs.getBoolean("unrelated",false));assertEquals("44e",prefs.getString("node-id",null))
        assertTrue(prefs.all.keys.none{it in setOf("microphoneActive","notificationsEnabled","batteryExempt","encoderAvailable")})
        assertEquals(setOf("node-id","call-sign","unrelated","earcons"),prefs.all.keys)
    }
    @Test fun thrownPersistenceFailureLeavesCommittedSnapshotUntouched()=runTest {
        val initial=OperatorPreferences("AARAB")
        val store=PersistedSettingsStore(object:SettingsPersistence{
            override fun read()=initial
            override fun write(preferences:OperatorPreferences):Boolean=throw java.io.IOException("disk error")
        },StandardTestDispatcher(testScheduler))
        try{store.update{it.copy(wakeWord=true)};fail("must report failure")}catch(_:java.io.IOException){}
        assertEquals(initial,store.preferences.value)
    }

    @Test fun successfulWritePublishesCommittedSnapshotEvenIfCallerCancelsDuringIo()=runTest {
        val initial=OperatorPreferences("AARAB");lateinit var updating:Job
        val store=PersistedSettingsStore(object:SettingsPersistence{
            override fun read()=initial
            override fun write(preferences:OperatorPreferences):Boolean{updating.cancel();return true}
        },StandardTestDispatcher(testScheduler))
        updating=launch{store.update{it.copy(earcons=false)}}
        updating.join();assertFalse(store.preferences.value.earcons)
    }

}
