package com.beprajwal.entercom.tiles
import com.beprajwal.entercom.locked.*
import com.beprajwal.entercom.background.*
import org.junit.Assert.*
import org.junit.Test
class TileModelTest {
    private val ref=SessionRef(SessionKey("random"),1)
    private fun ready():LockedSurfaceState {
        val store=LockedSurfaceStore();store.begin(ref,"NORTH","BLE",listOf(LockedKey(0,"WAIT",false),LockedKey(5,"HAZARD",true)),1000)
        store.publish(ref,LockedEvent.Link(1,3,4))
        store.updateEligibility(ref,MicEligibility(permission=true,standbyRequested=true,micTypeEstablished=true,micRunning=true,inputActive=true,sameCaptureEpoch=true,sameGeneration=true))
        return store.state.value
    }
    @Test fun noLoopAndRestoreAreUnavailableWithoutAnyCommand() {
        assertEquals("NO LOOP",TileModel.talk(LockedSurfaceState(),0).subtitle)
        val restoring=LockedSurfaceState(background=BackgroundStatus(phase=BackgroundPhase.Restoring))
        for(m in listOf(TileModel.talk(restoring,0),TileModel.urgent(restoring,0))){assertEquals(SurfaceTileState.Unavailable,m.state);assertNull(m.action)}
    }
    @Test fun talkUsesCurrentEligibilityAndActualRecordingAndEncoding() {
        val ready=ready();val idle=TileModel.talk(ready,1000)
        assertEquals("TALK",idle.label);assertEquals("NORTH",idle.subtitle);assertEquals(LockedAction.ToggleTalk,idle.action)
        val unarmed=TileModel.talk(ready.copy(eligibility=MicEligibility()),1000)
        assertEquals("UNLOCK TO TALK",unarmed.subtitle);assertTrue(unarmed.opensActivity);assertNull(unarmed.action)
        val talking=ready.copy(content=ready.content.copy(mode=LockedMode.Talking,controls=LockedControls.StopOnly,talkUntilMillis=10000))
        val active=TileModel.talk(talking,2000)
        assertEquals(SurfaceTileState.Active,active.state);assertEquals("ON AIR",active.label);assertEquals("8 S LEFT",active.subtitle)
        assertEquals(LockedAction.StopTalk,active.action)
        val encoding=ready.copy(content=ready.content.copy(mode=LockedMode.Sending,controls=LockedControls.Dimmed))
        assertNull(TileModel.talk(encoding,2000).action);assertEquals("SENDING",TileModel.talk(encoding,2000).subtitle)
    }
    @Test fun urgentTracksEditedKeyByMeaningAndThreeSecondResultWithoutIndices() {
        val ready=ready();val m=TileModel.urgent(ready,1000)
        assertEquals("HAZARD",m.label);assertEquals(LockedAction.Urgent,m.action)
        val changed=ready.copy(allKeys=listOf(LockedKey(0,"REGROUP",true)),pressed=ControlState.Pressed(0,"SENT ✓1/3",4000))
        val pressed=TileModel.urgent(changed,3999)
        assertEquals("REGROUP",pressed.label);assertEquals("SENT ✓1/3",pressed.subtitle);assertEquals(SurfaceTileState.Active,pressed.state)
        assertEquals("NORTH",TileModel.urgent(changed,4000).subtitle)
        for(result in listOf("NO MEMBERS","NOT DELIVERED"))assertEquals(result,TileModel.urgent(changed.copy(pressed=ControlState.Pressed(0,result,4000)),2000).subtitle)
    }
    @Test fun noMembersNeverDispatchesAndDoesNotPretendMicCanSend() {
        val ready=ready();val empty=ready.copy(content=ready.content.copy(members=0,mode=LockedMode.NoMembers,controls=LockedControls.Dimmed))
        for(m in listOf(TileModel.talk(empty,1000),TileModel.urgent(empty,1000))){assertEquals("NO MEMBERS",m.subtitle);assertNull(m.action)}
    }    @Test fun actualA5CaptureClockKeepsCountdownStableAcrossWallClockJumps() {
        val ready=ready().copy(talkStartedAtElapsedMillis=2000,
            content=ready().content.copy(mode=LockedMode.Talking,controls=LockedControls.StopOnly,talkUntilMillis=900_010_000))
        for(wall in listOf(900_004_000L,1L,Long.MAX_VALUE/2))
            assertEquals("8 S LEFT",TileModel.talk(ready,wall,nowElapsedMillis=4000).subtitle)
    }

}
