package com.beprajwal.entercom.locked

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test

class ControlStateTest {
    private val now=1_800_000_000_000L
    private val keys=listOf(LockedKey(0,"STOPPING",false),LockedKey(1,"HAZARD",true),LockedKey(2,"REGROUP",false))
    @Test fun noLoopAndTalkValuesAndDtoRoundTrip() {
        assertEquals("NO LOOP",ControlState.noLoop.talkValue)
        val state=ControlState("SUNDAY RIDE",true,now+10_000,keys,ControlState.Pressed(1,"SENT ✓1/3",now+3000))
        assertEquals("SUNDAY RIDE",state.talkValue);assertEquals(3_000L,ControlState.PRESSED_FOR_MILLIS)
        val gson=Gson();assertEquals(state,gson.fromJson(gson.toJson(state),ControlState::class.java))
    }
    @Test fun presetControlResolvesCurrentLabelAndFallsBackToUrgentInsteadOfOldIndex() {
        val state=ControlState(loopName="SUNDAY RIDE",keys=keys)
        var d=state.presetDisplay(null,now);assertEquals("HAZARD",d.label);assertEquals("SUNDAY RIDE",d.value);assertEquals(1,d.sends?.index)
        d=state.presetDisplay(KeyRef("REGROUP",false),now);assertEquals("REGROUP",d.label);assertEquals(2,d.sends?.index);assertFalse(d.urgent)
        d=state.presetDisplay(KeyRef("PUNCTURE",false),now);assertEquals("HAZARD",d.label);assertEquals("PUNCTURE GONE",d.value);assertEquals(1,d.sends?.index)
        d=ControlState.noLoop.presetDisplay(KeyRef("REGROUP",false),now);assertEquals("REGROUP",d.label);assertEquals("NO LOOP",d.value);assertNull(d.sends)
        assertEquals("STOPPING",ControlState.defaultKey(keys.map{it.copy(urgent=false)})?.label)
        assertNull(ControlState.defaultKey(emptyList()))
    }
    @Test fun pressedValueLastsStrictlyThreeSecondsAndOnlyForItsKey() {
        val state=ControlState(loopName="SUNDAY RIDE",keys=keys,pressed=ControlState.Pressed(2,"SENT ✓1/3",now+3000))
        val ref=KeyRef("REGROUP",false)
        assertEquals("SENT ✓1/3",state.presetDisplay(ref,now).value);assertTrue(state.presetDisplay(ref,now).pressed)
        assertEquals("SUNDAY RIDE",state.presetDisplay(null,now).value)
        assertEquals("SENT ✓1/3",state.presetDisplay(ref,now+2999).value)
        assertEquals("SUNDAY RIDE",state.presetDisplay(ref,now+3000).value);assertFalse(state.presetDisplay(ref,now+3000).pressed)
    }
    @Test fun exactNotificationKeyRefusesMissingLabelWhileConfiguredControlMayFallBack() {
        assertEquals(LockedKeyChoice.Exact(keys[2]),LockedKeyChoice.resolve(KeyRef("REGROUP",false),keys,false))
        assertEquals(LockedKeyChoice.None,LockedKeyChoice.resolve(KeyRef("GONE",false),keys,false))
        assertEquals(LockedKeyChoice.FellBack("GONE",keys[1]),LockedKeyChoice.resolve(KeyRef("GONE",false),keys,true))
        for(ref in listOf(null,KeyRef("",false))) assertEquals(LockedKeyChoice.Exact(keys[1]),LockedKeyChoice.resolve(ref,keys,false))
        assertEquals(LockedKeyChoice.None,LockedKeyChoice.resolve(KeyRef("GONE",false),emptyList(),true))
    }
    @Test fun matchingIncludesUrgencyAndEditedIndexNeverChangesReferenceMeaning() {
        assertEquals(LockedKeyChoice.None,LockedKeyChoice.resolve(KeyRef("HAZARD",false),keys,false))
        val twins=listOf(LockedKey(0,"OK",true),LockedKey(1,"OK",false))
        assertEquals(LockedKeyChoice.Exact(twins[1]),LockedKeyChoice.resolve(KeyRef("OK",false),twins,false))
        assertEquals(LockedKeyChoice.Exact(twins[0]),LockedKeyChoice.resolve(KeyRef("OK",true),twins,false))
        val edited=keys.map{it.copy(index=it.index+3)}
        assertEquals(LockedKeyChoice.Exact(edited[2]),LockedKeyChoice.resolve(KeyRef("REGROUP",false),edited,false))
    }
    @Test fun keyIdsKeepWholeLabelAndUrgencyAndRejectInvalidPrefixesOrEmptyLabels() {
        val ref=KeyRef("HAZARD · 2",true)
        assertEquals("U:HAZARD · 2",ControlState.keyId(ref));assertEquals(ref,ControlState.parseKeyRef(ControlState.keyId(ref)))
        assertEquals(KeyRef("OK",false),ControlState.parseKeyRef("N:OK"))
        for(id in listOf("3","X:OK","U:","N:")) assertNull(ControlState.parseKeyRef(id))
        val special=KeyRef("A:/?% 🏔️",false);assertEquals(special,ControlState.parseKeyRef(ControlState.keyId(special)))
    }
    @Test fun sentValueStripsOnlyExactOwnLabelAndKeepsFailureAndNoMembersWords() {
        val cases=mapOf("YOU · HAZARD · ✓1/3" to "SENT ✓1/3","YOU · HAZARD" to "SENT",
            "YOU · HAZARD · NOT DELIVERED" to "NOT DELIVERED","YOU · HAZARD · NO MEMBERS" to "NO MEMBERS",
            "MARA · HAZARD" to "SENT","YOU · HAZARD NOW · ✓1/1" to "SENT")
        for((line,expected) in cases) assertEquals(expected,ControlState.sentValue(LockedLine(line,atMillis=now),"HAZARD"))
        assertEquals("SENT",ControlState.sentValue(null,"HAZARD"))
    }
}
