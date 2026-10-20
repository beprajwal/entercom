package com.beprajwal.entercom.tiles
import com.beprajwal.entercom.locked.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[TileLifecycleShadow::class])
@OptIn(ExperimentalCoroutinesApi::class)
class UrgentTileServiceTest {
    @Test fun clickUsesCurrentSessionAndUrgentMeaningAndRemovalNeverStopsLoop()=runTest {
        val ref=SessionRef(SessionKey("new"),3);val store=LockedSurfaceStore()
        store.begin(ref,"NORTH","BLE",listOf(LockedKey(5,"HAZARD",true)),1000);store.publish(ref,LockedEvent.Link(1,1,4))
        val state=MutableStateFlow(store.state.value);val commands=mutableListOf<ActionRequest>();val render=mutableListOf<TileModel>()
        val controller=Robolectric.buildService(UrgentTileService::class.java).create();val service=controller.get()
        service.environment=TileEnvironment(state,{2000},commands::add,{},render::add,StandardTestDispatcher(testScheduler))
        try {
            service.onStartListening();runCurrent()
            store.publish(ref,LockedEvent.Keys(listOf(LockedKey(0,"REGROUP",true))))
            state.value=store.state.value;runCurrent();assertEquals("REGROUP",render.last().label)
            service.onClick();assertEquals(ActionRequest(ref,LockedAction.Urgent,ActionSource.Tile),commands.single())
            service.onTileRemoved();service.onStopListening();assertEquals(ref,store.state.value.session)
        }finally{controller.destroy();runCurrent()}
    }
}
