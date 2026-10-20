package com.beprajwal.entercom.app.navigation

import android.app.Application
import android.content.ComponentName
import android.content.ServiceConnection
import com.beprajwal.entercom.*
import com.beprajwal.entercom.app.loop.*
import com.beprajwal.entercom.ble.BleExecutor
import com.beprajwal.entercom.core.*
import com.beprajwal.entercom.loop.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LoopNavigationTest {
    private val node=NodeId(7u)
    private fun loop(name:String="RIDE")=Loop.create(name,LoopTemplate.RIDE,node,"AARAB",1_760_000_000_000L)
    private class Store(var library:LoopLibrary):LoopStore {
        var saves=0;var fail=false;var loadHook:()->Unit={};var saveHook:()->Unit={}
        override fun load():LoopLibrary {loadHook();return library}
        override fun peek()=library
        override fun save(library:LoopLibrary){saveHook();if(fail)throw IOException("full");saves++;this.library=library}
    }
    private class Executor:BleExecutor,AutoCloseable{
        var closed=false
        override val isCurrentThread=true
        override fun execute(command:Runnable)=command.run()
        override fun executeAfter(delayMillis:Long,task:Runnable)=Unit
        override fun cancel(task:Runnable)=Unit
        override fun close(){closed=true}
    }
    private class Access{
        var missing=emptyList<String>();var power=true;var camera=false;var radioStarts=0
        var connection:ServiceConnection?=null;var unbinds=0
    }
    private data class Rig(val model:EntercomViewModel,val service:OnAirService,val store:Store,val access:Access,val destroy:()->Unit)
    private fun TestScope.rig(library:LoopLibrary=LoopLibrary(),connect:Boolean=true):Rig{
        val app:Application=RuntimeEnvironment.getApplication();val d=StandardTestDispatcher(testScheduler)
        val store=Store(library);val access=Access();val controller=Robolectric.buildService(OnAirService::class.java).create()
        val service=controller.get()
        service.dependencies=OnAirDependencies(dispatcher=d,mainDispatcher=d,ioDispatcher=d,
            executorFactory={Executor()},radioFactory={_,_->FakeBleRadio()},
            pairingDerive={c,n->PairingSecret(c,n,1)},pairingRadioFactory={_,_,_,_->object:PairingRadio{
                override val events=kotlinx.coroutines.channels.Channel<PairingRadioEvent>(kotlinx.coroutines.channels.Channel.UNLIMITED)
                override fun start(){access.radioStarts++};override fun stop(){events.close()};override fun connect(to:PairingPeer)=Unit
                override suspend fun send(frame:ByteArray,to:LinkId)=Unit}},
            speechFactory={object:PresetSpeech{override fun speak(text:String)=Unit;override fun shutdown()=Unit}},
            loopStoreFactory={store},hasBluetoothPermissions={access.missing.isEmpty()},canStartLoops={access.missing.isEmpty()&&access.power},
            monotonicSeconds={testScheduler.currentTime/1000.0},wallClockMillis={1_760_000_000_000L+testScheduler.currentTime})
        val model=EntercomViewModel(app,AppEnvironment(main=d,bind={access.connection=it;true},unbind={access.unbinds++},
            missingPermissions={access.missing},bluetoothEnabled={access.power},cameraGranted={access.camera}))
        if(connect)access.connection!!.onServiceConnected(ComponentName(app,OnAirService::class.java),service.onBind(null))
        return Rig(model,service,store,access,{model.close();controller.destroy()})
    }
    @Test fun deepLinkOffersPreviewWithoutPermissionsPersistenceOrRuntimeAndNewIntentReplacesOffer()=runTest{
        val rig=rig();runCurrent();val first=loop();rig.model.acceptInvite(LoopInvite.url(first));runCurrent()
        assertEquals(LoopRoute.Join,rig.model.state.value.loop.route)
        assertEquals(JoinPhase.Confirm(first.preview),rig.model.state.value.pairing.joinPhase)
        assertEquals(0,rig.store.saves);assertNull(rig.service.activeStack);assertNull(rig.model.state.value.permissionRequest)
        val second=loop("OTHER");rig.model.acceptInvite(LoopInvite.url(second));runCurrent()
        assertEquals(JoinPhase.Confirm(second.preview),rig.model.state.value.pairing.joinPhase)
        rig.model.back();runCurrent();assertEquals(LoopRoute.NoLoop,rig.model.state.value.loop.route)
        assertEquals(0,rig.store.saves);rig.destroy()
    }
    @Test fun explicitConfirmWaitsForBothBindingAndPermissionRegardlessOfOrder()=runTest{
        for(permissionFirst in listOf(true,false)){
            val rig=rig(connect=false);rig.access.missing=listOf("nearby")
            rig.model.startLoop("RIDE",LoopTemplate.RIDE);runCurrent()
            assertNotNull(rig.model.state.value.permissionRequest);assertEquals(0,rig.store.saves)
            if(!permissionFirst){rig.access.connection!!.onServiceConnected(ComponentName("test","service"),rig.service.onBind(null));runCurrent()}
            rig.access.missing=emptyList();rig.model.bluetoothPermissionResult();runCurrent()
            if(permissionFirst){assertEquals(0,rig.store.saves);rig.access.connection!!.onServiceConnected(ComponentName("test","service"),rig.service.onBind(null));runCurrent()}
            assertEquals(1,rig.store.saves);assertEquals("RIDE",rig.service.coordinator().state.value.library.active!!.loop.name)
            rig.destroy();runCurrent()
        }
    }
    @Test fun permissionDenialCancelsPendingActionAndLaterGrantNeverStartsSpontaneously()=runTest{
        val rig=rig();runCurrent();rig.access.missing=listOf("nearby")
        rig.model.startLoop("RIDE",LoopTemplate.RIDE);runCurrent();rig.model.bluetoothPermissionResult();runCurrent()
        assertEquals(0,rig.store.saves);assertEquals("PERMISSION DENIED",rig.model.state.value.error)
        rig.access.missing=emptyList();rig.model.bluetoothPermissionResult();runCurrent()
        assertEquals(0,rig.store.saves);assertNull(rig.service.activeStack);rig.destroy()
    }
    @Test fun bluetoothOffDoesNotSaveAndRequiresAnotherExplicitAction()=runTest{
        val rig=rig();runCurrent();rig.access.power=false;rig.model.startLoop("RIDE",LoopTemplate.RIDE);runCurrent()
        assertEquals(0,rig.store.saves);assertEquals("BLUETOOTH OFF",rig.model.state.value.error)
        rig.access.power=true;rig.model.bluetoothPermissionResult();runCurrent();assertEquals(0,rig.store.saves)
        rig.model.startLoop("RIDE",LoopTemplate.RIDE);runCurrent();assertEquals(1,rig.store.saves);rig.destroy()
    }
    @Test fun talkLoopsDetailAndEditBackUseServiceOwnedOriginsAndCancelDiscardsDraft()=runTest{
        val active=loop();val rig=rig(LoopLibrary().add(active,1000));runCurrent()
        rig.model.openMyLoops();runCurrent();assertEquals(LoopRoute.MyLoops,rig.model.state.value.loop.route)
        rig.model.talk();runCurrent();assertEquals(LoopRoute.Talk,rig.model.state.value.loop.route)
        rig.model.openDetail();runCurrent();assertEquals(LoopRoute.LoopDetail(active.loopId),rig.model.state.value.loop.route)
        rig.model.editKeys();runCurrent();rig.model.changeDraft(KeyDraft());rig.model.back();runCurrent()
        assertEquals(LoopRoute.LoopDetail(active.loopId),rig.model.state.value.loop.route)
        assertEquals(0,rig.store.saves);assertEquals(active.template,rig.store.library.active!!.loop.template)
        rig.model.back();runCurrent();assertEquals(LoopRoute.Talk,rig.model.state.value.loop.route);rig.destroy()
    }
    @Test fun failedSwitchKeepsOldRuntimeAndSuccessSelectsSavedLoop()=runTest{
        val a=loop();val b=loop("B");val rig=rig(LoopLibrary().add(b,1000).add(a,2000));runCurrent()
        val old=rig.service.activeStack;rig.store.fail=true;rig.model.switchLoop(b.loopId);runCurrent()
        assertSame(old,rig.service.activeStack);assertEquals(a.loopId,rig.store.library.activeId)
        rig.store.fail=false;rig.model.switchLoop(b.loopId);runCurrent()
        assertEquals(b.loopId,rig.store.library.activeId);assertNotSame(old,rig.service.activeStack);rig.destroy()
    }
    @Test fun starterEndKeepAndLeaveCancellationSendNothingAndPastRemovalNeedsConfirmation()=runTest{
        val active=loop();val pastLoop=loop("PAST")
        val library=LoopLibrary().add(pastLoop,1000).retire(pastLoop.loopId,PastReason.Left,2000).add(active,3000)
        val rig=rig(library);runCurrent();rig.model.openDetail();runCurrent();rig.model.askEnd();runCurrent()
        assertEquals(LoopRoute.EndConfirm,rig.model.state.value.loop.route);rig.model.back();runCurrent()
        assertEquals(LoopRoute.LoopDetail(active.loopId),rig.model.state.value.loop.route)
        rig.model.askLeave();runCurrent();rig.model.back();runCurrent();assertEquals(0,rig.store.saves)
        rig.model.openPast(pastLoop.loopId);runCurrent();rig.model.askRemovePast(pastLoop.loopId);runCurrent()
        assertEquals(LoopRoute.RemovePast(pastLoop.loopId),rig.model.state.value.loop.route)
        rig.model.back();runCurrent();assertEquals(1,rig.store.library.past.size)
        rig.model.askRemovePast(pastLoop.loopId);runCurrent();rig.model.removePast(pastLoop.loopId);runCurrent()
        assertTrue(rig.store.library.past.isEmpty());assertEquals(LoopRoute.MyLoops,rig.model.state.value.loop.route);rig.destroy()
    }
    @Test fun memberCannotOpenEndAndPastPrefillAndStaleIdsAreSafe()=runTest{
        val active=loop().withoutSigningKey;val pastLoop=loop("OLD")
        val rig=rig(LoopLibrary().add(pastLoop,1000).retire(pastLoop.loopId,PastReason.Left,2000).add(active,3000));runCurrent()
        rig.model.askEnd();runCurrent();assertNotEquals(LoopRoute.EndConfirm,rig.model.state.value.loop.route)
        rig.model.startLike(pastLoop.loopId);runCurrent();assertEquals("OLD",rig.model.state.value.name)
        assertEquals(LoopRoute.Start,rig.model.state.value.loop.route)
        rig.model.openPast(LoopId.random());runCurrent();assertEquals(LoopRoute.MyLoops,rig.model.state.value.loop.route)
        rig.model.openRoute(LoopRoute.LoopDetail(LoopId.random()));runCurrent();assertEquals(LoopRoute.MyLoops,rig.model.state.value.loop.route)
        rig.destroy()
    }
    @Test fun cameraRequiresExplicitActionAndGrantCannotEnableCameraAfterLeavingJoin()=runTest{
        val rig=rig();runCurrent();rig.model.openJoin();runCurrent()
        assertFalse(rig.model.state.value.cameraEnabled);assertNull(rig.model.state.value.permissionRequest)
        rig.model.turnOnCamera();runCurrent();assertEquals(PermissionKind.CAMERA,rig.model.state.value.permissionRequest!!.kind)
        rig.model.back();runCurrent();rig.access.camera=true;rig.model.cameraPermissionResult(true,false);runCurrent()
        assertFalse(rig.model.state.value.cameraEnabled);rig.destroy()
    }
    @Test fun routeStringsCarryOnlyIdsAndRejectMalformedOrMissingSelections() {
        val loop=loop();val library=LoopLibrary().add(loop,1000)
        assertEquals("loop/${loop.loopId.hex}",LoopRoutes.encode(LoopRoute.LoopDetail(loop.loopId)))
        assertEquals(LoopRoute.LoopDetail(loop.loopId),LoopRoutes.decode("loop/${loop.loopId.hex}",library))
        assertEquals(LoopRoute.MyLoops,LoopRoutes.decode("past/${loop.loopId.hex}",library))
        assertEquals(LoopRoute.MyLoops,LoopRoutes.decode("loop/entercom://join/secret",library))
        assertFalse(LoopRoutes.encode(LoopRoute.LoopDetail(loop.loopId)).contains(LoopInvite.url(loop)))
    }
    @Test fun closingViewModelUnbindsButDoesNotStopStartedLoop()=runTest{
        val rig=rig(LoopLibrary().add(loop(),1000));runCurrent();val stack=rig.service.activeStack
        rig.model.close();runCurrent();assertEquals(1,rig.access.unbinds);assertSame(stack,rig.service.activeStack)
        rig.destroy()
    }
    @Test fun newDeepLinkInvalidatesOldPermissionActionWaitingForStorageLoad()=runTest {
        val rig=rig(connect=false);val offered=loop("NEW INVITE")
        rig.model.startLoop("OLD REQUEST",LoopTemplate.RIDE)
        rig.store.loadHook={rig.model.acceptInvite(LoopInvite.url(offered))}
        rig.access.connection!!.onServiceConnected(ComponentName("test","service"),rig.service.onBind(null));runCurrent()
        try {
            assertEquals(0,rig.store.saves);assertNull(rig.service.activeStack)
            assertEquals(JoinPhase.Confirm(offered.preview),rig.model.state.value.pairing.joinPhase)
        } finally { rig.destroy();runCurrent() }
    }

    @Test fun cancelledKeyDraftCannotReappearInAnotherEditorOrNewLoop()=runTest {
        val active=loop();val rig=rig(LoopLibrary().add(active,1000));runCurrent()
        try {
            rig.model.openDetail();runCurrent();rig.model.editKeys();runCurrent()
            rig.model.changeDraft(KeyDraft().withLabel(0,"DISCARDED"));rig.model.back();runCurrent()
            rig.model.editKeys();runCurrent();rig.model.changeTemplate(TemplateId.CUSTOM)
            assertEquals(KeyDraft().labels,rig.model.state.value.draft.labels)
            rig.model.changeDraft(KeyDraft().withLabel(0,"SECOND"));rig.model.back();runCurrent()
            rig.model.openStart();runCurrent();rig.model.changeTemplate(TemplateId.CUSTOM)
            assertEquals(KeyDraft().labels,rig.model.state.value.draft.labels)
        }finally{rig.destroy();runCurrent()}
    }
    @Test fun startingTalkFromInviteImmediatelyClearsCurrentCodeSession()=runTest {
        val rig=rig(LoopLibrary().add(loop(),1000));runCurrent()
        try {
            rig.model.openInvite();runCurrent();assertNotNull(rig.service.pairing().state.value.codeSession)
            rig.model.talk();runCurrent()
            assertEquals(LoopRoute.Talk,rig.model.state.value.loop.route)
            assertNull(rig.service.pairing().state.value.codeSession)
        }finally{rig.destroy();runCurrent()}
    }

    @Test fun navigationDuringCreateSaveCannotReopenOldInviteOrStartCode()=runTest {
        for(externalInvite in listOf(false,true)) {
            val rig=rig();runCurrent();val offered=loop("NEW INVITE")
            val sessions=mutableListOf<CodeSession>()
            val observing=backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)){rig.service.pairing().state.collect{it.codeSession?.let(sessions::add)}}
            try {
                rig.model.openStart();runCurrent()
                rig.store.saveHook={
                    if(externalInvite)rig.model.acceptInvite(LoopInvite.url(offered)) else rig.model.back()
                }
                rig.model.startLoop("CREATED",LoopTemplate.RIDE);runCurrent()
                assertEquals(1,rig.store.saves)
                assertEquals("CREATED",rig.store.library.active!!.loop.name)
                assertNull(rig.service.pairing().state.value.codeSession)
                assertTrue("stale create opened a code session",sessions.isEmpty())
                assertEquals(0,rig.access.radioStarts)
                if(externalInvite) {
                    assertEquals(LoopRoute.Join,rig.model.state.value.loop.route)
                    assertEquals(JoinPhase.Confirm(offered.preview),rig.model.state.value.pairing.joinPhase)
                } else assertNotEquals(LoopRoute.Invite,rig.model.state.value.loop.route)
            }finally{observing.cancel();rig.destroy();runCurrent()}
        }
    }

}
