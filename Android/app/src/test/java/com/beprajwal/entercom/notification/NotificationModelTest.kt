package com.beprajwal.entercom.notification

import com.beprajwal.entercom.locked.*
import org.junit.Assert.*
import org.junit.Test

class NotificationModelTest {
    private fun ready()=LockedTalkState().apply {
        apply(LockedEvent.OnAir("BLE",listOf(LockedKey(0,"WAIT",false),LockedKey(5,"HAZARD",true)),1000))
        apply(LockedEvent.Link(1,3,4));apply(LockedEvent.Announced)
    }
    @Test fun idleMembersBarsMicAndKeyActionsComeFromActualContent() {
        val state=ready();state.apply(LockedEvent.Mic(LockedMic.Standby))
        val m=NotificationModel.from("NORTH LOOP",state.content)
        assertEquals("NORTH LOOP",m.title);assertEquals("3 MEMBERS",m.members);assertEquals(4,m.bars)
        assertEquals("MIC STANDBY",m.micTag);assertEquals(listOf("TALK","HAZARD","WAIT"),m.actions.map{it.label})
        assertEquals(LockedAction.ToggleTalk,m.actions.first().action)
    }
    @Test fun talkingHasOnlyExplicitStopAndNoMicTag() {
        val state=ready();state.apply(LockedEvent.TalkBegan(2000))
        val m=NotificationModel.from("NORTH",state.content)
        assertEquals(listOf(LockedAction.StopTalk),m.actions.map{it.action});assertEquals("STOP",m.actions.single().label)
        assertNull(m.micTag);assertTrue(m.subtitle.contains("10 S"))
    }
    @Test fun sendingAndNoMembersHaveNoExecutableActions() {
        val state=ready();state.apply(LockedEvent.Link(0,0,0))
        val noMembers=NotificationModel.from("NORTH",state.content)
        assertEquals("NO MEMBERS",noMembers.lcd);assertTrue(noMembers.actions.isEmpty())
        val sending=ready().content.copy(mode=LockedMode.Sending,controls=LockedControls.Dimmed,sendingSeconds=2.1)
        val m=NotificationModel.from("NORTH",sending)
        assertEquals("SENDING · 2.1 S CLIP",m.lcd);assertTrue(m.actions.isEmpty())
    }
    @Test fun needsUnlockOpensActivityButKeepsLinkedPresetCommands() {
        val state=ready();state.apply(LockedEvent.NeedsUnlock(2000))
        val m=NotificationModel.from("NORTH",state.content)
        assertTrue(m.actions.first().opensActivity);assertNull(m.actions.first().action)
        assertEquals(2,m.actions.count{it.action is LockedAction.Preset})
    }
    @Test fun endedAndLeftHaveNoActionsOrOngoingState() {
        for(by in listOf(null,"ALICE")){
            val state=ready();state.apply(LockedEvent.Ended(by,2000))
            val m=NotificationModel.from("NORTH",state.content,formatClock={"12:04"})
            assertEquals(if(by==null)"YOU LEFT NORTH" else "NORTH HAS ENDED",m.title)
            assertFalse(m.ongoing);assertTrue(m.actions.isEmpty());assertTrue(m.lcd.contains("12:04"))
        }
    }
    @Test fun staleObservationRemovesBarsAndActionsWithoutInventingFreshness() {
        val state=ready();val original=state.content
        val m=NotificationModel.from("NORTH",original,StaleObservation(1000,32000),formatClock={"12:04"})
        assertEquals("ENTERCOM ASLEEP · OPEN TO RESUME",m.lcd);assertEquals(0,m.bars);assertTrue(m.actions.isEmpty())
        assertEquals(original,state.content)
        assertEquals(4,NotificationModel.from("NORTH",original,StaleObservation(1000,2000)).bars)
    }
    @Test fun urgentCaughtUpAndDeliveryMeaningAreAccessibleAndNotRedacted() {
        val state=ready();state.apply(LockedEvent.ReceivedPreset("ALICE","HAZARD",true,true,2000))
        val m=NotificationModel.from("NORTH",state.content,formatClock={"12:04"})
        assertTrue(m.lcd.contains("ALICE"));assertTrue(m.lcd.contains("CAUGHT UP"));assertTrue(m.lcdDescription.contains("Urgent"))
        state.apply(LockedEvent.PresetSent(1u,"WAIT",false,3,3,3000));state.apply(LockedEvent.Delivery(1u,1,3))
        assertTrue(NotificationModel.from("NORTH",state.content).lcdDescription.contains("1 of 3"))
    }
    @Test fun zeroVerifiedMembersCannotOfferStartEvenWhileAnUnverifiedPeerRemainsLinked() {
        val state=ready();state.apply(LockedEvent.Link(1,0,4))
        assertTrue(NotificationModel.from("NORTH",state.content).actions.isEmpty())
        state.apply(LockedEvent.TalkBegan(2000))
        assertEquals(listOf(LockedAction.StopTalk),NotificationModel.from("NORTH",state.content).actions.map{it.action})
    }

}
