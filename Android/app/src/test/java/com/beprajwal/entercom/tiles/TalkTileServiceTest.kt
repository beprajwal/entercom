package com.beprajwal.entercom.tiles
import com.beprajwal.entercom.locked.*
import com.beprajwal.entercom.background.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[TileLifecycleShadow::class])
@OptIn(ExperimentalCoroutinesApi::class)
class TalkTileServiceTest {
    private val ref=SessionRef(SessionKey("random"),1)
    private fun ready():LockedSurfaceState {
        val store=LockedSurfaceStore();store.begin(ref,"NORTH","BLE",listOf(LockedKey(5,"HAZARD",true)),1000)
        store.publish(ref,LockedEvent.Link(1,1,4));store.updateEligibility(ref,MicEligibility(permission=true,standbyRequested=true,micTypeEstablished=true,micRunning=true,inputActive=true,sameCaptureEpoch=true,sameGeneration=true))
        return store.state.value
    }
    @Test fun listeningObservesOnlyAndEachClickDispatchesOneCurrentCommand()=runTest {
        val controller=Robolectric.buildService(TalkTileService::class.java).create();val service=controller.get()
        val state=MutableStateFlow(ready());val commands=mutableListOf<ActionRequest>();val renders=mutableListOf<TileModel>()
        service.environment=TileEnvironment(state,{2000},commands::add,{},renders::add,StandardTestDispatcher(testScheduler))
        try {
            service.onStartListening();runCurrent();assertTrue(commands.isEmpty());assertEquals("NORTH",renders.last().subtitle)
            service.onClick();assertEquals(listOf(ActionRequest(ref,LockedAction.ToggleTalk,ActionSource.Tile)),commands)
            state.value=state.value.copy(content=state.value.content.copy(mode=LockedMode.Talking,controls=LockedControls.StopOnly))
            runCurrent();service.onClick();assertEquals(2,commands.size)
            service.onStopListening();val count=renders.size;state.value=LockedSurfaceState();runCurrent();assertEquals(count,renders.size)
            assertEquals(2,commands.size)
        }finally{controller.destroy();runCurrent()}
    }
    @Test fun unarmedOpensAppOnceAndUnavailableDoesNothingWithoutPermissionPrompt()=runTest {
        val controller=Robolectric.buildService(TalkTileService::class.java).create();val service=controller.get()
        val state=MutableStateFlow(ready().copy(eligibility=MicEligibility()));var opened=0;val commands=mutableListOf<ActionRequest>()
        service.environment=TileEnvironment(state,{2000},commands::add,{opened++},{},StandardTestDispatcher(testScheduler))
        try {
            service.onClick();assertEquals(1,opened);assertTrue(commands.isEmpty())
            state.value=LockedSurfaceState();service.onClick();assertEquals(1,opened);assertTrue(commands.isEmpty())
        }finally{controller.destroy();runCurrent()}
    }
}
