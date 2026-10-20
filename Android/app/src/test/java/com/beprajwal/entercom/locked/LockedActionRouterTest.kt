package com.beprajwal.entercom.locked

import com.beprajwal.entercom.background.MicEligibility
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LockedActionRouterTest {
    private val first=SessionRef(SessionKey("first"),1)
    private val second=SessionRef(SessionKey("second"),2)
    private val keys=listOf(LockedKey(0,"STOPPING",false),LockedKey(1,"HAZARD",true))
    private val armed=MicEligibility(false,true,true,false,true,true,true,false,true,true)
    private class Voice:LockedVoicePort {
        override var recording=false
        override var encoding=false
        override var micRunning=true
        var starts=0;var stops=0;var cancels=0;var startAllowed=true
        var onStart:()->Unit={}
        override fun start(epoch:Long):Boolean { starts++;onStart();if(startAllowed)recording=true;return startAllowed }
        override fun stopAndSend(epoch:Long){stops++;recording=false;encoding=true}
        override fun cancel(){cancels++;recording=false}
    }
    private inner class Harness {
        var context=LockedActionContext(first,true,keys,1,true,armed)
        val voice=Voice();val events=mutableListOf<Pair<SessionRef,LockedEvent>>();val sent=mutableListOf<Pair<SessionRef,LockedKey>>()
        var prepare:suspend(SessionRef)->Boolean={true}
        var send:suspend(SessionRef,LockedKey)->ActionResult={ref,key->sent+=ref to key;ActionResult.Sent}
        val router=LockedActionRouter({context},voice,{prepare(it)},{ref,key->send(ref,key)},{ref,event->events+=ref to event},{1000L})
        fun request(action:LockedAction=LockedAction.ToggleTalk,session:SessionRef=first)=ActionRequest(session,action,ActionSource.Notification)
    }
    @Test fun toggleUsesOneRecorderAndExplicitStopCannotStartAfterCap()=runTest {
        val h=Harness();assertEquals(ActionResult.Talking,h.router.perform(h.request()));assertEquals(1,h.voice.starts)
        assertEquals(ActionResult.Sending,h.router.perform(h.request()));assertEquals(1,h.voice.stops)
        assertEquals(ActionResult.Busy,h.router.perform(h.request(LockedAction.StopTalk)));assertEquals(1,h.voice.starts);assertEquals(1,h.voice.stops)
        assertTrue(h.events.isEmpty()) // Actual recording/sent state belongs to the A5 observer, not button intent arrival.
    }
    @Test fun stopBypassesSlowPresetAndReadinessEvenAfterMembersDrop()=runTest {
        val h=Harness();val gate=CompletableDeferred<ActionResult>();h.send={_,_->gate.await()}
        val pending=async{h.router.perform(h.request(LockedAction.Urgent))};runCurrent()
        h.voice.recording=true;h.context=h.context.copy(ready=false,directMembers=0)
        h.prepare={error("STOP must not prepare")}
        assertEquals(ActionResult.Sending,h.router.perform(h.request(LockedAction.StopTalk)));assertEquals(1,h.voice.stops)
        gate.complete(ActionResult.Sent);assertEquals(ActionResult.Sent,pending.await())
    }
    @Test fun noLoopStaleSessionAndEncodingNeverStartOrSend()=runTest {
        val h=Harness();h.context=h.context.copy(session=null)
        assertEquals(ActionResult.NoLoop,h.router.perform(h.request()))
        h.context=h.context.copy(session=second);assertEquals(ActionResult.Stale,h.router.perform(h.request()))
        h.context=h.context.copy(session=first);h.voice.encoding=true
        assertEquals(ActionResult.Busy,h.router.perform(h.request()));assertEquals(0,h.voice.starts);assertTrue(h.sent.isEmpty())
    }
    @Test fun unarmedSilencedOrRevokedLockedMicOnlyAsksToOpenAppAndPresetsRemainAvailable()=runTest {
        for(facts in listOf(armed.copy(permission=false),armed.copy(inputSilenced=true),armed.copy(inputActive=false),armed.copy(sameCaptureEpoch=false))) {
            val h=Harness();h.context=h.context.copy(eligibility=facts)
            assertEquals(ActionResult.NeedsForeground,h.router.perform(h.request()));assertEquals(0,h.voice.starts)
            assertEquals(first,h.events.single().first);assertTrue(h.events.single().second is LockedEvent.NeedsUnlock)
            assertEquals(ActionResult.Sent,h.router.perform(h.request(LockedAction.Urgent)))
        }
        val h=Harness();h.voice.micRunning=false
        assertEquals(ActionResult.NeedsForeground,h.router.perform(h.request()));assertEquals(0,h.voice.starts)
    }
    @Test fun visibleExplicitActionMayRetryInputAndFailedStartIsNotTalking()=runTest {
        val h=Harness();h.context=h.context.copy(eligibility=armed.copy(visible=true,micRunning=false,inputActive=false,micTypeEstablished=false))
        h.voice.micRunning=false
        assertEquals(ActionResult.Talking,h.router.perform(h.request()));assertEquals(1,h.voice.starts)
        val failed=Harness();failed.voice.startAllowed=false
        assertEquals(ActionResult.MicUnavailable,failed.router.perform(failed.request()))
        assertEquals(LockedEvent.Refused(LockedRefusal.MicError,1000),failed.events.single().second)
    }
    @Test fun noMembersAndMissingEncoderHaveDistinctTruthfulGuidance()=runTest {
        val h=Harness();h.context=h.context.copy(directMembers=0)
        assertEquals(ActionResult.NoMembers,h.router.perform(h.request()));assertEquals(LockedEvent.Refused(LockedRefusal.NoMembers,1000),h.events.single().second)
        val unsupported=Harness();unsupported.context=unsupported.context.copy(encoderAvailable=false)
        assertEquals(ActionResult.MicUnavailable,unsupported.router.perform(unsupported.request()))
        assertEquals(LockedEvent.Refused(LockedRefusal.CodecUnavailable,1000),unsupported.events.single().second)
        assertEquals(0,unsupported.voice.starts)
    }
    @Test fun currentLabelAndUrgencyAreResolvedAfterReadinessWait()=runTest {
        val h=Harness();val gate=CompletableDeferred<Boolean>();h.prepare={gate.await()}
        val pending=async{h.router.perform(h.request(LockedAction.Preset(KeyRef("HAZARD",true))))};runCurrent()
        h.context=h.context.copy(keys=listOf(LockedKey(4,"HAZARD",true),LockedKey(1,"NEW",false)))
        gate.complete(true);assertEquals(ActionResult.Sent,pending.await());assertEquals(4,h.sent.single().second.index)
        assertEquals(ActionResult.NoSuchKey,h.router.perform(h.request(LockedAction.Preset(KeyRef("GONE",false)))))
        assertEquals(ActionResult.NoSuchKey,h.router.perform(h.request(LockedAction.Preset(KeyRef("HAZARD",false)))))
    }
    @Test fun urgentAlwaysUsesNewestUrgentAndNeverFallsBackToCalmKey()=runTest {
        val h=Harness();h.context=h.context.copy(keys=listOf(LockedKey(3,"HELP",true),LockedKey(1,"HAZARD",false)))
        assertEquals(ActionResult.Sent,h.router.perform(h.request(LockedAction.Urgent)));assertEquals("HELP",h.sent.single().second.label)
        h.context=h.context.copy(keys=keys.map{it.copy(urgent=false)})
        assertEquals(ActionResult.NoSuchKey,h.router.perform(h.request(LockedAction.Urgent)));assertEquals(1,h.sent.size)
    }
    @Test fun oldReadyAfterSwitchLeaveOrDestroyCannotStartOrPublish()=runTest {
        for(mode in 0..2) {
            val h=Harness();val gate=CompletableDeferred<Boolean>();h.prepare={gate.await()}
            val pending=async{h.router.perform(h.request())};runCurrent()
            when(mode){0->h.context=h.context.copy(session=second);1->h.context=h.context.copy(session=null);else->h.router.close()}
            gate.complete(true);assertEquals(ActionResult.Stale,pending.await());assertEquals(0,h.voice.starts);assertTrue(h.events.isEmpty())
        }
    }
    @Test fun oldPresetCompletionCannotClearNewSessionLeaseOrPublishIntoIt()=runTest {
        val h=Harness();val old=CompletableDeferred<ActionResult>();val fresh=CompletableDeferred<ActionResult>()
        h.send={ref,_->if(ref==first)old.await() else fresh.await()}
        val pending=async{h.router.perform(h.request(LockedAction.Urgent))};runCurrent()
        assertEquals(ActionResult.Busy,h.router.perform(h.request(LockedAction.Urgent)))
        h.context=h.context.copy(session=second)
        val next=async{h.router.perform(h.request(LockedAction.Urgent,second))};runCurrent()
        old.complete(ActionResult.Sent);assertEquals(ActionResult.Stale,pending.await())
        assertEquals(ActionResult.Busy,h.router.perform(h.request(LockedAction.Urgent,second)))
        fresh.complete(ActionResult.Sent);assertEquals(ActionResult.Sent,next.await());assertTrue(h.events.isEmpty())
    }
    @Test fun failedReadinessAndCancelledPreparationDoNotLeavePresetBusyForever()=runTest {
        val h=Harness();h.prepare={false}
        assertEquals(ActionResult.NotReady,h.router.perform(h.request(LockedAction.Urgent)))
        h.prepare={CompletableDeferred<Boolean>().await()}
        val task=launch{h.router.perform(h.request(LockedAction.Urgent))};runCurrent();task.cancel();task.join()
        h.prepare={true};assertEquals(ActionResult.Sent,h.router.perform(h.request(LockedAction.Urgent)))
    }
    @Test fun reentrantStartReplacementDoesNotEmitOldTalkingOrCancelNewRecorder()=runTest {
        val h=Harness();h.voice.onStart={h.context=h.context.copy(session=second)}
        assertEquals(ActionResult.Stale,h.router.perform(h.request()));assertTrue(h.events.isEmpty());assertEquals(0,h.voice.cancels)
    }
    @Test fun stopDuringPreparationRetiresPendingStartWithoutWaitingForReadiness()=runTest {
        val h=Harness();val gate=CompletableDeferred<Boolean>();h.prepare={gate.await()}
        val pending=async{h.router.perform(h.request())};runCurrent()
        assertEquals(ActionResult.NotReady,h.router.perform(h.request(LockedAction.StopTalk)))
        gate.complete(true);assertEquals(ActionResult.Stale,pending.await());assertEquals(0,h.voice.starts);assertTrue(h.events.isEmpty())
    }
    @Test fun secondToggleDuringPreparationCancelsRatherThanStartingLater()=runTest {
        val h=Harness();val gate=CompletableDeferred<Boolean>();h.prepare={gate.await()}
        val pending=async{h.router.perform(h.request())};runCurrent()
        val next=async{h.router.perform(h.request())};runCurrent()
        try {
            assertTrue("Second toggle must retire a pending start without waiting",next.isCompleted)
            assertEquals(ActionResult.NotReady,next.await())
            gate.complete(true);assertEquals(ActionResult.Stale,pending.await());assertEquals(0,h.voice.starts);assertEquals(0,h.voice.stops)
        } finally { gate.complete(true);pending.cancel();next.cancel() }
    }
    @Test fun retiredStartCompletionCannotRemoveNewStartLeaseForSameSession()=runTest {
        val h=Harness();val old=CompletableDeferred<Boolean>();val fresh=CompletableDeferred<Boolean>();var prepares=0
        h.prepare={if(prepares++==0)old.await() else fresh.await()}
        val pending=async{h.router.perform(h.request())};runCurrent()
        h.router.perform(h.request(LockedAction.StopTalk))
        val next=async{h.router.perform(h.request())};runCurrent()
        old.complete(true);assertEquals(ActionResult.Stale,pending.await());assertEquals(0,h.voice.starts)
        fresh.complete(true);assertEquals(ActionResult.Talking,next.await());assertEquals(1,h.voice.starts)
    }

}
