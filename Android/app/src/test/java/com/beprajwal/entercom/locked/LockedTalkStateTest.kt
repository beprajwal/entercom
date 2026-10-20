package com.beprajwal.entercom.locked

import com.google.gson.Gson
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

/** Swift LockedTalkStateTests parity; all timestamps are explicit Unix milliseconds. */
class LockedTalkStateTest {
    private val t0=1_800_000_000_000L
    private fun at(seconds:Double)=t0+(seconds*1000).toLong()
    private val keys=listOf(LockedKey(0,"STOPPING",false),LockedKey(1,"REGROUP",false),LockedKey(2,"HAZARD",true),LockedKey(3,"FUEL",false),LockedKey(4,"POLICE",true),LockedKey(5,"OK",false))
    private fun onAir()=LockedTalkState().apply { apply(LockedEvent.OnAir("AUTO",keys,t0)); apply(LockedEvent.Link(1,2,4)) }
    @Test fun cardKeysAreUrgentThenFirstOtherOrFirstTwoCalmKeys() {
        assertEquals(listOf("HAZARD","STOPPING"),LockedTalkState.cardKeys(keys).map{it.label})
        assertEquals(listOf("STOPPING","REGROUP"),LockedTalkState.cardKeys(keys.map{it.copy(urgent=false)}).map{it.label})
        assertEquals(listOf(keys[2]),LockedTalkState.cardKeys(listOf(keys[2])))
        assertTrue(LockedTalkState.cardKeys(emptyList()).isEmpty())
    }
    @Test fun idleFieldsAndInitialNoMembersAreTruthful() {
        val state=onAir(); val c=state.content
        assertEquals(LockedMode.Idle,c.mode);assertEquals(LockedControls.All,c.controls)
        assertEquals(2,c.members);assertEquals(4,c.bars);assertEquals("AUTO",c.radio);assertEquals(LockedMic.Off,c.mic)
        assertEquals(listOf(2,0),c.keys.map{it.index});assertNull(c.line)
        val lonely=LockedTalkState();lonely.apply(LockedEvent.OnAir("BLE",keys,t0))
        assertEquals(LockedMode.NoMembers,lonely.content.mode);assertEquals(LockedControls.Dimmed,lonely.content.controls)
        lonely.apply(LockedEvent.Link(1,1,3));assertEquals(LockedMode.Idle,lonely.content.mode)
        lonely.apply(LockedEvent.Link(0,1,1));assertEquals(LockedMode.NoMembers,lonely.content.mode);assertEquals(1,lonely.content.members)
    }
    @Test fun barsAndCountsClamp() {
        val s=onAir();s.apply(LockedEvent.Link(2,-1,9));assertEquals(4,s.content.bars);assertEquals(0,s.content.members)
        s.apply(LockedEvent.Link(-1,1,-3));assertEquals(0,s.content.bars);assertEquals(LockedMode.NoMembers,s.content.mode)
    }
    @Test fun talkingSendingAndSuccessfulClipUseTenSecondCap() {
        val s=onAir();s.apply(LockedEvent.Mic(LockedMic.Standby));s.apply(LockedEvent.TalkBegan(at(1.0)))
        assertEquals(LockedMode.Talking,s.content.mode);assertEquals(LockedControls.StopOnly,s.content.controls)
        assertEquals(at(1.0),s.content.talkSinceMillis);assertEquals(at(11.0),s.content.talkUntilMillis)
        s.apply(LockedEvent.TalkEnded(at(5.2)));assertEquals(LockedMode.Sending,s.content.mode);assertEquals(LockedControls.Dimmed,s.content.controls)
        assertEquals(4.2,s.content.sendingSeconds!!,0.001);assertNull(s.content.talkSinceMillis)
        s.apply(LockedEvent.ClipSent(4.2,2,2,at(6.0)));assertEquals(LockedMode.Idle,s.content.mode)
        assertEquals(LockedLine("YOU · 4.2 S CLIP",atMillis=at(6.0)),s.content.line)
    }
    @Test fun strayStopIgnoredAndSendingDurationClampsBothEnds() {
        val s=onAir();s.apply(LockedEvent.TalkEnded(at(3.0)));assertEquals(LockedMode.Idle,s.content.mode)
        s.apply(LockedEvent.TalkBegan(t0));s.apply(LockedEvent.TalkEnded(at(12.0)));assertEquals(10.0,s.content.sendingSeconds!!,0.0)
        s.apply(LockedEvent.TalkBegan(at(4.0)));s.apply(LockedEvent.TalkEnded(at(3.0)));assertEquals(0.0,s.content.sendingSeconds!!,0.0)
    }
    @Test fun partialAndFailedClipsHaveExactLCDAndTone() {
        val s=onAir();s.apply(LockedEvent.ClipSent(2.0,1,2,at(1.0)));assertEquals("YOU · 2.0 S CLIP · 1/2",s.content.line?.text)
        assertEquals(LockedTone.Normal,s.content.line?.tone)
        s.apply(LockedEvent.ClipSent(2.0,0,2,at(2.0)));assertEquals(LockedLine("YOU · CLIP NOT DELIVERED",LockedTone.Error,at(2.0)),s.content.line)
        assertEquals(LockedMode.Idle,s.content.mode)
    }
    @Test fun discardedShortTapReturnsIdleWithoutInventingLine() {
        val s=onAir();s.apply(LockedEvent.TalkBegan(t0));s.apply(LockedEvent.TalkEnded(at(0.1)));s.apply(LockedEvent.TalkDiscarded)
        assertEquals(LockedMode.Idle,s.content.mode);assertNull(s.content.line)
    }
    @Test fun receivingClipPresetAndIdlePreserveTrafficLine() {
        val s=onAir();s.apply(LockedEvent.ReceivedClip("MARA",3.1,at(1.0)))
        assertEquals(LockedMode.Receiving,s.content.mode);assertEquals(LockedControls.All,s.content.controls);assertEquals("MARA",s.content.speaker)
        assertFalse(s.content.speakerUrgent);assertEquals("MARA · 3.1 S CLIP",s.content.line?.text)
        s.apply(LockedEvent.ReceivedPreset("MARA","HAZARD",true,false,at(2.0)))
        assertTrue(s.content.speakerUrgent);assertEquals(LockedLine("MARA · HAZARD",LockedTone.Urgent,at(2.0)),s.content.line)
        s.apply(LockedEvent.PlaybackIdle);assertEquals(LockedMode.Idle,s.content.mode);assertNull(s.content.speaker)
        assertEquals("MARA · HAZARD",s.content.line?.text)
    }
    @Test fun caughtUpAndSpeakerKeyAreClearedByNextClip() {
        val s=onAir();s.apply(LockedEvent.ReceivedPreset("DAWA","HAZARD",true,true,at(1.0)))
        assertEquals("DAWA · CAUGHT UP · HAZARD",s.content.line?.text);assertEquals("HAZARD",s.content.speakerKey)
        s.apply(LockedEvent.ReceivedClip("MARA",2.0,at(2.0)));assertNull(s.content.speakerKey);assertFalse(s.content.speakerUrgent)
    }
    @Test fun acknowledgementsPreserveSentTimeAndIgnoreUnrelatedMessage() {
        val s=onAir();s.apply(LockedEvent.PresetSent(7uL,"HAZARD",true,1,1,at(1.0)))
        assertEquals(LockedLine("YOU · HAZARD",LockedTone.Urgent,at(1.0)),s.content.line)
        s.apply(LockedEvent.Delivery(7uL,1,3));assertEquals("YOU · HAZARD · ✓1/3",s.content.line?.text)
        s.apply(LockedEvent.Delivery(99uL,3,3));assertEquals("YOU · HAZARD · ✓1/3",s.content.line?.text)
        s.apply(LockedEvent.Delivery(7uL,3,3));assertEquals("YOU · HAZARD · ✓3/3",s.content.line?.text);assertEquals(at(1.0),s.content.line?.atMillis)
        s.apply(LockedEvent.PresetSent(8uL,"OK",false,1,1,at(2.0)));s.apply(LockedEvent.Delivery(8uL,0,0))
        assertEquals(LockedLine("YOU · OK · NO MEMBERS",atMillis=at(2.0)),s.content.line)
    }
    @Test fun earlyAcknowledgementAndReplacedLineAreStable() {
        val s=onAir();s.apply(LockedEvent.Delivery(ULong.MAX_VALUE,2,3));s.apply(LockedEvent.PresetSent(ULong.MAX_VALUE,"REGROUP",false,2,2,at(1.0)))
        assertEquals("YOU · REGROUP · ✓2/3",s.content.line?.text)
        s.apply(LockedEvent.ReceivedClip("MARA",1.0,at(2.0)));s.apply(LockedEvent.Delivery(ULong.MAX_VALUE,3,3))
        assertEquals("MARA · 1.0 S CLIP",s.content.line?.text)
    }
    @Test fun earlyDeliveryMapIsBoundedAndUpdatingExistingDoesNotChangeInsertionOrder() {
        val s=onAir();for(id in 0uL..15uL)s.apply(LockedEvent.Delivery(id,1,2))
        s.apply(LockedEvent.Delivery(0uL,2,2));s.apply(LockedEvent.Delivery(16uL,1,1))
        s.apply(LockedEvent.PresetSent(0uL,"OLD",false,1,1,t0));assertEquals("YOU · OLD",s.content.line?.text)
        s.apply(LockedEvent.PresetSent(1uL,"FIRST",false,1,1,t0));assertEquals("YOU · FIRST · ✓1/2",s.content.line?.text)
        s.apply(LockedEvent.PresetSent(16uL,"NEW",false,1,1,t0));assertEquals("YOU · NEW · ✓1/1",s.content.line?.text)
    }
    @Test fun failedPresetCannotBeMadeDeliveredByLateAckAndPartialKeepsCounts() {
        val s=onAir();s.apply(LockedEvent.Delivery(7uL,1,1));s.apply(LockedEvent.PresetSent(7uL,"HAZARD",true,0,2,at(1.0)))
        assertEquals(LockedLine("YOU · HAZARD · NOT DELIVERED",LockedTone.Error,at(1.0)),s.content.line)
        s.apply(LockedEvent.Delivery(7uL,1,1));assertEquals("YOU · HAZARD · NOT DELIVERED",s.content.line?.text)
        s.apply(LockedEvent.PresetSent(8uL,"OK",false,1,2,at(2.0)));assertEquals("YOU · OK · 1/2",s.content.line?.text)
    }
    @Test fun microphoneTagsAndUnlockInstructionReflectActualEvents() {
        val s=onAir();s.apply(LockedEvent.NeedsUnlock(at(1.0)));assertEquals(LockedMode.NeedsUnlock,s.content.mode)
        assertEquals(LockedControls.TalkOpensApp,s.content.controls)
        assertEquals(LockedLine("UNLOCK TO TALK · OPEN ENTERCOM",atMillis=at(1.0),stamped=false),s.content.line)
        s.apply(LockedEvent.Unlocked);assertEquals(LockedMode.Idle,s.content.mode)
        s.apply(LockedEvent.NeedsUnlock(at(2.0)));s.apply(LockedEvent.Mic(LockedMic.Standby));assertEquals(LockedMode.Idle,s.content.mode)
        s.apply(LockedEvent.Mic(LockedMic.Wake));assertEquals(LockedMic.Wake,s.content.mic)
        s.apply(LockedEvent.NeedsUnlock(at(3.0)));s.apply(LockedEvent.TalkBegan(at(4.0)));assertEquals(LockedMode.Talking,s.content.mode)
    }
    @Test fun modePrecedenceTalkingSendingUnlockNoMembersReceivingIdle() {
        val s=onAir();s.apply(LockedEvent.ReceivedClip("MARA",1.0,t0));s.apply(LockedEvent.NeedsUnlock(t0));assertEquals(LockedMode.NeedsUnlock,s.content.mode)
        s.apply(LockedEvent.Link(0,0,0));assertEquals(LockedMode.NeedsUnlock,s.content.mode)
        s.apply(LockedEvent.Unlocked);assertEquals(LockedMode.NoMembers,s.content.mode)
        s.apply(LockedEvent.TalkBegan(t0));assertEquals(LockedMode.Talking,s.content.mode)
        s.apply(LockedEvent.TalkEnded(at(1.0)));assertEquals(LockedMode.Sending,s.content.mode)
        s.apply(LockedEvent.TalkDiscarded);s.apply(LockedEvent.Link(1,1,3));assertEquals(LockedMode.Receiving,s.content.mode)
    }
    @Test fun refusalWordsAreExactAndDoNotChangeUnderlyingMode() {
        val s=onAir()
        for((reason,text) in listOf(LockedRefusal.NoMembers to "NO MEMBERS",LockedRefusal.MicError to "MIC ERROR",LockedRefusal.LoopNotReady to "LOOP NOT READY · OPEN ENTERCOM")) {
            s.apply(LockedEvent.Refused(reason,t0));assertEquals(LockedLine(text,LockedTone.Error,t0),s.content.line);assertEquals(LockedMode.Idle,s.content.mode)
        }
    }
    @Test fun keysAndRadioFollowCurrentConfiguration() {
        val s=onAir();s.apply(LockedEvent.Keys(listOf(LockedKey(0,"WAIT",false),LockedKey(1,"SOS",true))))
        assertEquals(listOf("SOS","WAIT"),s.content.keys.map{it.label});s.apply(LockedEvent.Radio("BLE"));assertEquals("BLE",s.content.radio)
    }
    @Test fun endedIsFinalEvenWhenOnAirIsAppliedAgainAndLeavingHasOwnWords() {
        val s=onAir();s.apply(LockedEvent.MemberNames(listOf("MARA")));s.apply(LockedEvent.TalkBegan(t0));s.apply(LockedEvent.Ended("ANA",at(2.0)))
        val c=s.content;assertTrue(s.isEnded);assertEquals(LockedMode.Ended,c.mode);assertEquals(LockedControls.None,c.controls)
        assertTrue(c.keys.isEmpty());assertTrue(c.names.isEmpty());assertNull(c.speaker);assertNull(c.talkSinceMillis);assertFalse(c.announce)
        assertEquals("ANA",c.endedBy);assertEquals(at(2.0),c.endedAtMillis);assertEquals("ENDED BY ANA",c.line?.text)
        s.apply(LockedEvent.ReceivedClip("MARA",1.0,at(3.0)));s.apply(LockedEvent.OnAir("BLE",keys,at(4.0)));assertEquals(c,s.content)
        val left=onAir();left.apply(LockedEvent.Ended(null,at(5.0)));assertNull(left.content.endedBy);assertEquals("YOU LEFT",left.content.line?.text)
    }
    @Test fun newOnAirBeforeEndResetsPriorTrafficAndAnnouncesOnlyOnce() {
        val s=onAir();assertTrue(s.content.announce);assertEquals(t0,s.content.announceAtMillis)
        s.apply(LockedEvent.Announced);assertFalse(s.content.announce)
        s.apply(LockedEvent.ReceivedClip("MARA",1.0,t0));s.apply(LockedEvent.Mic(LockedMic.Wake));s.apply(LockedEvent.OnAir("BLE",keys,at(2.0)))
        assertEquals(LockedMode.NoMembers,s.content.mode);assertNull(s.content.line);assertEquals(LockedMic.Off,s.content.mic);assertTrue(s.content.announce)
    }
    @Test fun namesUseFourSwiftCharactersNotUtf16UnitsAndEndedClearsThem() {
        val s=onAir();val family="👩‍👩‍👧‍👦";val name="Á".repeat(9)+family+"EXTRA"
        s.apply(LockedEvent.MemberNames(listOf("MARA","JO","DAWA",name,"EXTRA")))
        assertEquals(listOf("MARA","JO","DAWA","Á".repeat(9)+family),s.content.names)
        s.apply(LockedEvent.Ended(null,t0));assertTrue(s.content.names.isEmpty())
    }
    @Test fun contentDtoRoundTripsBelowFourKiBAndContainsNoSecretIdentity() {
        val info=OnAirInfo("random-public-session","W".repeat(32),"RIDE");val label="M".repeat(16);val s=LockedTalkState()
        s.apply(LockedEvent.OnAir("AUTO",(0..5).map{LockedKey(it,label,it==5)},t0));s.apply(LockedEvent.Link(8,32,4));s.apply(LockedEvent.Mic(LockedMic.Standby))
        s.apply(LockedEvent.MemberNames(List(32){"N".repeat(32)}));s.apply(LockedEvent.ReceivedPreset("Q".repeat(32),label,true,true,t0));s.apply(LockedEvent.TalkBegan(t0));s.apply(LockedEvent.TalkEnded(at(9.99)))
        val gson=Gson();val encoded=gson.toJson(info)+gson.toJson(s.content)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size<4096);assertTrue(encoded.toByteArray(Charsets.UTF_8).size<1024)
        assertEquals(s.content,gson.fromJson(gson.toJson(s.content),OnAirContent::class.java))
        assertFalse(encoded.contains("loopId",ignoreCase=true));assertFalse(encoded.contains("seed",ignoreCase=true))
    }
    @Test fun secondsUseRootLocaleAndAndroidNotificationNeverExpiresAtIosActivityLifetime() {
        val prior=Locale.getDefault()
        try { Locale.setDefault(Locale.GERMANY);val s=onAir();s.apply(LockedEvent.ReceivedClip("MARA",1.2,at(9*3600.0)))
            assertEquals("MARA · 1.2 S CLIP",s.content.line?.text);assertEquals(LockedMode.Receiving,s.content.mode);assertFalse(s.isEnded)
        } finally { Locale.setDefault(prior) }
    }
}
