package com.beprajwal.entercom.settings

import com.beprajwal.entercom.ui.Appearance
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsControllerTest {
    private class Store:SettingsStore {
        override val preferences=MutableStateFlow(OperatorPreferences("AARAB"))
        var writes=0;var fail=false;var before:suspend()->Unit={}
        override suspend fun update(change:(OperatorPreferences)->OperatorPreferences){
            before();val next=change(preferences.value)
            if(next==preferences.value)return
            if(fail)error("SAVE FAILED");writes++;preferences.value=next
        }
    }
    private class Runtime:SettingsRuntime {
        val applied=mutableListOf<OperatorPreferences>()
        override fun apply(preferences:OperatorPreferences){applied+=preferences}
    }
    @Test fun blankNameKeepsCommittedNameAndTrimmedReturnAndBlurCommitOnce()=runTest {
        val store=Store();val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        controller.editName(" \n ");controller.commitName();runCurrent()
        assertEquals("AARAB",controller.state.value.draftName);assertEquals(0,store.writes)
        controller.editName("\u200B\u0085 Mára North \n");controller.commitName();controller.commitName();runCurrent()
        assertEquals("Mára North",store.preferences.value.displayName);assertEquals(1,store.writes);assertEquals(1,runtime.applied.size)
        controller.close()
    }
    @Test fun failedSaveKeepsCommittedStateAndDraftAndDoesNotApplyRuntime()=runTest {
        val store=Store().also{it.fail=true};val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        controller.editName("New Name");controller.commitName();runCurrent()
        assertEquals("AARAB",controller.state.value.preferences.displayName);assertEquals("New Name",controller.state.value.draftName)
        assertEquals("SAVE FAILED",controller.state.value.error);assertTrue(runtime.applied.isEmpty());controller.close()
    }
    @Test fun rapidSwitchesPreserveLastChoiceAndNoopDoesNotReapply()=runTest {
        val store=Store();val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        controller.setAppearance(Appearance.Dark);controller.setAppearance(Appearance.Light);controller.setAppearance(Appearance.System)
        controller.setEarcons(false);controller.setEarcons(false);runCurrent()
        assertEquals(Appearance.System,store.preferences.value.appearance);assertFalse(store.preferences.value.earcons)
        assertEquals(4,store.writes);assertEquals(4,runtime.applied.size);controller.close()
    }
    @Test fun requestedMicrophoneAndWakeStaySeparateFromMeasuredFacts()=runTest {
        val store=Store();val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        controller.setMicStandby(true);controller.setWakeWord(true);controller.setEarbudVoice(true);runCurrent()
        controller.updateFacts(SettingsFacts(microphoneActive=false,notificationsEnabled=false))
        assertTrue(controller.state.value.preferences.micStandby);assertTrue(controller.state.value.preferences.wakeWord)
        assertFalse(controller.state.value.facts.microphoneActive);assertFalse(controller.state.value.facts.notificationsEnabled)
        assertEquals(3,store.writes);controller.close()
    }
    @Test fun newerDraftSurvivesOlderSaveCompletionAndCloseDoesNotStopRuntime()=runTest {
        val store=Store();val runtime=Runtime();val wait=CompletableDeferred<Unit>();store.before={wait.await()}
        val controller=SettingsController(backgroundScope,store,runtime);controller.open(SettingsOrigin.TALK)
        controller.editName("First");controller.commitName();runCurrent();controller.editName("Second")
        wait.complete(Unit);runCurrent()
        assertEquals("First",store.preferences.value.displayName);assertEquals("Second",controller.state.value.draftName)
        assertEquals(SettingsOrigin.TALK,controller.state.value.origin);controller.close();assertEquals(1,runtime.applied.size)
    }
    @Test fun returnAndBlurCaptureSubmittedDraftRatherThanLatestUnsubmittedEdit()=runTest {
        val store=Store();val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        controller.editName("First");controller.commitName();controller.editName("Unsubmitted")
        runCurrent();assertEquals("First",store.preferences.value.displayName);assertEquals("Unsubmitted",controller.state.value.draftName)
        controller.close()
    }
    @Test fun runtimeReceivesOnlyCommittedValuesAfterPersistenceAndFactsNeverBecomePreferences()=runTest {
        val store=Store();val wait=CompletableDeferred<Unit>();store.before={wait.await()}
        val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        controller.setMicStandby(true);runCurrent();assertTrue(runtime.applied.isEmpty());assertFalse(controller.state.value.preferences.micStandby)
        controller.updateFacts(SettingsFacts(microphoneActive=false,notificationsEnabled=false));wait.complete(Unit);runCurrent()
        assertTrue(runtime.applied.single().micStandby);assertFalse(controller.state.value.facts.microphoneActive)
        controller.close()
    }
    @Test fun permissionApplyFailureDoesNotPretendCommittedRequestedChoiceWasUnsaved()=runTest {
        val store=Store();val runtime=object:SettingsRuntime{override fun apply(preferences:OperatorPreferences){throw SecurityException("MIC DENIED")}}
        val controller=SettingsController(backgroundScope,store,runtime)
        controller.setMicStandby(true);runCurrent()
        assertTrue(store.preferences.value.micStandby);assertTrue(controller.state.value.preferences.micStandby)
        assertFalse(controller.state.value.facts.microphoneActive);assertTrue(controller.state.value.error!!.contains("MIC DENIED"))
        controller.close()
    }
    @Test fun externalCommittedPreferenceRefreshKeepsDirtyDraftAndUsesSingleSubscription()=runTest {
        val store=Store();val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime);runCurrent()
        assertEquals(1,store.preferences.subscriptionCount.value)
        controller.editName("Unsaved");store.preferences.value=OperatorPreferences("External",earcons=false);runCurrent()
        assertEquals("External",controller.state.value.preferences.displayName);assertEquals("Unsaved",controller.state.value.draftName)
        assertTrue(runtime.applied.isEmpty());controller.close();runCurrent();assertEquals(0,store.preferences.subscriptionCount.value)
    }
    @Test fun closingControllerCancelsPendingCommandsButNeverStopsOrReappliesRuntime()=runTest {
        val store=Store();val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        controller.setWakeWord(true);controller.close();runCurrent()
        assertEquals(0,store.writes);assertTrue(runtime.applied.isEmpty())
    }

    @Test fun closeOnCommittedStatePublicationDoesNotApplyAfterOwnerCloses()=runTest {
        val store=Store();val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.state.collect { if(!it.saving&&!it.preferences.earcons)controller.close() }
        }
        controller.setEarcons(false);runCurrent()
        assertFalse(store.preferences.value.earcons);assertTrue(runtime.applied.isEmpty())
    }

    @Test fun closeOnSavingPublicationDoesNotBeginPersistenceAfterOwnerCloses()=runTest {
        val store=Store();val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.state.collect { if(it.saving)controller.close() }
        }
        controller.setEarcons(false);runCurrent()
        assertEquals(0,store.writes);assertTrue(runtime.applied.isEmpty())
    }

    @Test fun explicitRetryCallbackRunsOnceAfterSuccessfulNoopWithoutReapplyingOtherSettings()=runTest {
        val store=Store();val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        val completed=mutableListOf<OperatorPreferences>()
        controller.setMicStandby(false){completed+=it};runCurrent()
        assertEquals(listOf(store.preferences.value),completed);assertEquals(0,store.writes);assertTrue(runtime.applied.isEmpty())
        controller.setMicStandby(true){assertFalse(controller.state.value.saving);assertEquals(store.preferences.value,it);completed+=it};runCurrent()
        assertEquals(2,completed.size);assertTrue(completed.last().micStandby);assertEquals(1,store.writes)
        controller.close()
    }
    @Test fun failedPersistenceNeverAdmitsMicrophoneAfterCommitCallback()=runTest {
        val store=Store().also{it.fail=true};val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        var completed=0;controller.setMicStandby(true){completed++};runCurrent()
        assertEquals(0,completed);assertFalse(controller.state.value.preferences.micStandby);controller.close()
    }
    @Test fun runtimeReentrantClosePreventsPendingAdmissionCallback()=runTest {
        val store=Store();lateinit var controller:SettingsController;var completed=0
        val runtime=object:SettingsRuntime{override fun apply(preferences:OperatorPreferences){controller.close()}}
        controller=SettingsController(backgroundScope,store,runtime)
        controller.setMicStandby(true){completed++};runCurrent()
        assertTrue(store.preferences.value.micStandby);assertEquals(0,completed)
    }
    @Test fun admissionFailureKeepsDurableRequestedSettingAndReportsErrorInsteadOfCrashingOwner()=runTest {
        val store=Store();val runtime=Runtime();val controller=SettingsController(backgroundScope,store,runtime)
        controller.setMicStandby(true){throw SecurityException("MIC DENIED")};runCurrent()
        assertTrue(store.preferences.value.micStandby);assertEquals("SETTINGS SAVED · MIC DENIED",controller.state.value.error)
        controller.close()
    }

    @Test fun wakeAdmissionWaitsForPersistenceAndExplicitNoopCanRetry()=runTest {
        val store=Store();val wait=CompletableDeferred<Unit>();store.before={wait.await()}
        val controller=SettingsController(backgroundScope,store,Runtime());val admitted=mutableListOf<Boolean>()
        controller.setWakeWord(true){admitted+=it.wakeWord};runCurrent();assertTrue(admitted.isEmpty())
        wait.complete(Unit);runCurrent();assertEquals(listOf(true),admitted)
        controller.setWakeWord(true){admitted+=it.wakeWord};runCurrent();assertEquals(listOf(true,true),admitted)
        assertEquals(1,store.writes);controller.close()
    }
    @Test fun failedWakePersistenceNeverAdmitsCapture()=runTest {
        val store=Store().also{it.fail=true};val controller=SettingsController(backgroundScope,store,Runtime())
        var admitted=false;controller.setWakeWord(true){admitted=true};runCurrent()
        assertFalse(admitted);assertFalse(store.preferences.value.wakeWord);controller.close()
    }

}
