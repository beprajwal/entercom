package com.beprajwal.entercom

import com.beprajwal.entercom.app.loop.CodeSession
import com.beprajwal.entercom.ble.BleExecutor
import com.beprajwal.entercom.core.*
import com.beprajwal.entercom.loop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class OnAirPairingServiceTest {
    private class Executor:BleExecutor,AutoCloseable {
        var closed=false
        override val isCurrentThread=true
        override fun execute(command:Runnable)=command.run()
        override fun executeAfter(delayMillis:Long,task:Runnable)=Unit
        override fun cancel(task:Runnable)=Unit
        override fun close(){closed=true}
    }
    private class Radio(val unavailable:()->Unit):PairingRadio {
        override val events=Channel<PairingRadioEvent>(Channel.UNLIMITED)
        var starts=0;var stops=0
        override fun start(){starts++}
        override fun stop(){stops++;events.close()}
        override fun connect(to:PairingPeer)=Unit
        override suspend fun send(frame:ByteArray,to:LinkId)=Unit
    }
    @Test fun oldAvailabilityHopCannotStopRegeneratedCodeAndDestroyClosesPairingBeforeExecutor()=runTest {
        val d=StandardTestDispatcher(testScheduler);val executors=mutableListOf<Executor>();val radios=mutableListOf<Radio>()
        val controller=Robolectric.buildService(OnAirService::class.java).create();val service=controller.get()
        val loop=Loop.create("RIDE",LoopTemplate.RIDE,NodeId(7u),"AARAB",1_760_000_000_000L)
        service.dependencies=OnAirDependencies(dispatcher=d,mainDispatcher=d,ioDispatcher=d,
            executorFactory={Executor().also{executors+=it}},radioFactory={_,_->FakeBleRadio()},
            speechFactory={object:PresetSpeech{override fun speak(text:String)=Unit;override fun shutdown()=Unit}},
            loopStoreFactory={InMemoryLoopStore(LoopLibrary().add(loop,1000))},hasBluetoothPermissions={true},canStartLoops={true},
            pairingDerive={code,nonce->PairingSecret(code,nonce,1)},
            pairingRadioFactory={_,_,_,failure->Radio(failure).also{radios+=it}},
            monotonicSeconds={testScheduler.currentTime/1000.0},wallClockMillis={1_760_000_000_000L+testScheduler.currentTime})
        service.coordinator().load();service.pairing().openCode();runCurrent()
        assertEquals(1,radios.single().starts);val original=radios.single()
        withContext(d){original.unavailable();service.pairing().newCode()};runCurrent()
        assertEquals(1,original.stops);assertEquals(0,radios.last().stops)
        assertEquals(CodeSession.State.OPEN,service.pairing().state.value.codeSession!!.state)
        assertNull(service.pairing().state.value.radioError)
        assertNotNull(service.activeStack)
        controller.destroy();runCurrent()
        assertEquals(1,radios.last().stops);assertTrue(executors.all{it.closed})
    }
    @Test fun singleMessengerCollectorFeedsVerifiedRosterTalkAndInviteJoinCount()=runTest {
        val d=StandardTestDispatcher(testScheduler);val ble=FakeBleRadio()
        val controller=Robolectric.buildService(OnAirService::class.java).create();val service=controller.get()
        service.dependencies=OnAirDependencies(dispatcher=d,mainDispatcher=d,ioDispatcher=d,
            executorFactory={Executor()},radioFactory={_,_->ble},
            speechFactory={object:PresetSpeech{override fun speak(text:String)=Unit;override fun shutdown()=Unit}},
            loopStoreFactory={InMemoryLoopStore(LoopLibrary().add(goldenLoop(),NOW))},hasBluetoothPermissions={true},canStartLoops={true},
            pairingDerive={code,nonce->PairingSecret(code,nonce,1)},pairingRadioFactory={_,_,_,failure->Radio(failure)},
            monotonicSeconds={testScheduler.currentTime/1000.0},wallClockMillis={NOW})
        try {
            service.coordinator().load();service.pairing().openCode();runCurrent()
            val stack=service.activeStack!!;peripheral(ble,stack.tags.advertised(NOW)!!);runCurrent()
            assertTrue(service.peers.value.isEmpty());assertTrue(service.roster.value.isEmpty())
            assertEquals(0,service.pairing().state.value.joinedCount)
            injectHello(ble,stack.cipher,stack.messenger.nodeId);runCurrent()
            assertEquals("ANA",service.peers.value.single().name)
            assertEquals("ANA",service.roster.value.single().name)
            assertEquals("ANA",service.talkState.value.members.single().name)
            assertEquals(1,service.pairing().state.value.joinedCount)
            assertEquals("ANA",service.pairing().state.value.visitJoiners.single().name)
        }finally{controller.destroy();runCurrent()}
    }

}
