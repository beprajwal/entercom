package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BlePairingRadioTest {
    private class Executor : BleExecutor {
        override val isCurrentThread = true
        override fun execute(command: Runnable) = command.run()
        override fun executeAfter(delayMillis: Long, task: Runnable) = Unit
        override fun cancel(task: Runnable) = Unit
    }
    private val advert = ByteArray(12) { it.toByte() }
    private val port = FakePairingPort()
    private var now = 0.0
    private fun radio(role: PairingRole = PairingRole.Joiner) = BlePairingRadio(role,port,Executor(),{now}).also { it.start() }
    private fun events(radio: BlePairingRadio): List<PairingRadioEvent> = buildList {
        while (true) add(radio.events.tryReceive().getOrNull() ?: break)
    }
    private fun choose(radio: BlePairingRadio, address: String = "A", mtu: Int = 23): LinkId {
        port.listener.onDiscovered(address); port.listener.onProbeValue(address,advert,0)
        radio.connect(PairingPeer(address)); if (port.calls.last() == "disconnect $address") port.listener.onDisconnected(address)
        port.listener.onConnected(address); port.listener.onSubscribed(address,mtu)
        return LinkId("ble-pair-c-$address")
    }
    @Test fun fixedGattUuidsAndCharacteristics() {
        assertEquals("e5c0de02-0101-4b45-9e10-ea75c0de0002",PairingGatt.SERVICE.toString())
        assertEquals("e5c0de02-0102-4b45-9e10-ea75c0de0002",PairingGatt.ADVERT.toString())
        assertEquals("e5c0de02-0103-4b45-9e10-ea75c0de0002",PairingGatt.TX.toString())
        assertEquals("e5c0de02-0104-4b45-9e10-ea75c0de0002",PairingGatt.RX.toString())
    }
    @Test fun inviterAdvertReadSupportsOffsetAndRejectsOutOfRange() {
        radio(PairingRole.Inviter(advert))
        for (offset in listOf(0,5,12,-1,13)) port.listener.onAdvertRead("A",offset,offset)
        assertArrayEquals(advert,port.responses[0].bytes)
        assertArrayEquals(advert.copyOfRange(5,12),port.responses[1].bytes)
        assertArrayEquals(byteArrayOf(),port.responses[2].bytes)
        assertEquals(listOf(BleRadio.ATT_INVALID_OFFSET,BleRadio.ATT_INVALID_OFFSET),port.responses.takeLast(2).map { it.status })
    }
    @Test fun inviterSubscriptionIsLinkAndChunksBecomeOneFrame() {
        val r=radio(PairingRole.Inviter(advert));port.listener.onPeripheralSubscribed("A",23)
        assertEquals(listOf(PairingRadioEvent.LinkUp(LinkId("ble-pair-p-A"),PairingPeer("A"))),events(r))
        val frame=ByteArray(100){it.toByte()};val chunks=Chunker.split(frame,0u,20)
        chunks.forEachIndexed { i,chunk -> port.listener.onWriteRequest("A",i,chunk,i%2==0) }
        assertEquals(listOf(PairingRadioEvent.Frame(LinkId("ble-pair-p-A"),frame)),events(r))
        assertEquals(4,port.responses.size)
        port.listener.onPeripheralUnsubscribed("A");assertEquals(listOf(PairingRadioEvent.LinkDown(LinkId("ble-pair-p-A"))),events(r))
        chunks.forEach { port.listener.onWriteRequest("A",1,it,false) };assertTrue(events(r).isEmpty())
    }
    @Test fun repeatedSubscriptionReplacesLinkThroughLinkDown() {
        val r=radio(PairingRole.Inviter(advert));port.listener.onPeripheralSubscribed("A",23);events(r)
        port.listener.onPeripheralSubscribed("A",517)
        assertEquals(listOf(PairingRadioEvent.LinkDown(LinkId("ble-pair-p-A")),PairingRadioEvent.LinkUp(LinkId("ble-pair-p-A"),PairingPeer("A"))),events(r))
    }
    @Test fun probesEmitAdvertisementButNeverLinkUpAndThrottleFifteenSeconds() {
        val r=radio();port.listener.onDiscovered("A");port.listener.onDiscovered("A")
        assertEquals(1,port.calls.count { it=="probe A" })
        port.listener.onProbeValue("A",advert,0)
        assertEquals(listOf(PairingRadioEvent.Discovered(PairingPeer("A"),advert)),events(r))
        assertEquals("disconnect A",port.calls.last());port.listener.onDisconnected("A")
        now=14.999;port.listener.onDiscovered("A");assertEquals(1,port.calls.count { it=="probe A" })
        now=15.0;port.listener.onDiscovered("A");assertEquals(2,port.calls.count { it=="probe A" })
    }
    @Test fun chosenDuringProbeDisconnectReconnectsOnceAfterDisconnect() {
        val r=radio();port.listener.onDiscovered("A");port.listener.onProbeValue("A",advert,0)
        r.connect(PairingPeer("A"));assertFalse(port.calls.contains("connect A"))
        port.listener.onDisconnected("A");assertEquals(1,port.calls.count { it=="connect A" })
        port.listener.onConnected("A");assertTrue(events(r).none { it is PairingRadioEvent.LinkUp })
        assertEquals("subscribe A",port.calls.last());port.listener.onSubscribed("A",517)
        assertEquals(listOf(PairingRadioEvent.LinkUp(LinkId("ble-pair-c-A"),PairingPeer("A"))),events(r))
    }
    @Test fun failedProbeForgetsImmediatelyAndUnknownPeerFails() {
        val r=radio();r.connect(PairingPeer("unknown"))
        assertEquals(listOf(PairingRadioEvent.ConnectFailed(PairingPeer("unknown"))),events(r))
        port.listener.onDiscovered("A");port.listener.onSetupFailed("A");port.listener.onDiscovered("A")
        assertEquals(2,port.calls.count { it=="probe A" })
        port.listener.onProbeValue("A",null,1);port.listener.onDisconnected("A");port.listener.onDiscovered("A")
        assertEquals(3,port.calls.count { it=="probe A" })
    }
    @Test fun setupFailureOfChosenEmitsConnectFailedExactlyOnceAndCanRetry() {
        val r=radio();port.listener.onDiscovered("A");r.connect(PairingPeer("A"))
        port.listener.onSetupFailed("A");port.listener.onDisconnected("A")
        assertEquals(listOf(PairingRadioEvent.ConnectFailed(PairingPeer("A"))),events(r))
        port.listener.onDiscovered("A");assertEquals(2,port.calls.count { it=="probe A" })
    }
    @Test fun chosenDisconnectBeforeSubscriptionFailsButAfterLinkUpEmitsLinkDown() {
        val r=radio();port.listener.onDiscovered("A");r.connect(PairingPeer("A"));port.listener.onDisconnected("A")
        assertEquals(listOf(PairingRadioEvent.ConnectFailed(PairingPeer("A"))),events(r))
        val id=choose(r);events(r);port.listener.onDisconnected("A")
        assertEquals(listOf(PairingRadioEvent.LinkDown(id)),events(r))
    }
    @Test fun centralChunkRequiresLiveSubscribedLinkAndUsesWholeFrameReassembly() {
        val r=radio();val frame=ByteArray(120){it.toByte()};val chunks=Chunker.split(frame,8u,20)
        chunks.forEach { port.listener.onChunk("A",it) };assertTrue(events(r).isEmpty())
        val id=choose(r);events(r);chunks.reversed().forEach { port.listener.onChunk("A",it) }
        assertEquals(listOf(PairingRadioEvent.Frame(id,frame)),events(r))
        port.listener.onDisconnected("A");events(r);chunks.forEach { port.listener.onChunk("A",it) };assertTrue(events(r).isEmpty())
    }
    @Test fun powerOffDropsLinksAndPendingChosenWithoutAcceptingLateCallbacks() {
        val r=radio();val id=choose(r);events(r);port.listener.onPowerChanged(false)
        assertEquals(listOf(PairingRadioEvent.LinkDown(id)),events(r))
        port.listener.onSubscribed("A",23);port.listener.onDiscovered("B");assertTrue(events(r).isEmpty())
        port.listener.onPowerChanged(true);port.listener.onDiscovered("B");r.connect(PairingPeer("B"));port.listener.onPowerChanged(false)
        assertEquals(listOf(PairingRadioEvent.ConnectFailed(PairingPeer("B"))),events(r))
    }
    @Test fun stopIsIdempotentAndClosesChannelIgnoringLateCallbacks() {
        val r=radio();choose(r);events(r);r.stop();r.stop();r.start()
        assertEquals(1,port.calls.count { it=="stop" });assertTrue(r.events.isClosedForReceive)
        port.listener.onSubscribed("A",23);port.listener.onPowerChanged(true);assertTrue(events(r).isEmpty())
    }
    @Test fun mtuTwentyThreeAndFiveSeventeenBoundChunkSizesAndPaceAcceptedWrites() = runTest {
        for (mtu in listOf(23,517)) {
            val r=radio();val id=choose(r,mtu=mtu);events(r);port.chunks.clear()
            val frame=ByteArray(1500){it.toByte()};val send=async(start=CoroutineStart.UNDISPATCHED){r.send(frame,id)}
            assertEquals(1,port.chunks.size)
            while (!send.isCompleted) {port.listener.onChunkWritten("A",0);runCurrent()}
            assertTrue(port.chunks.all { it.size<=minOf(mtu-3,512) })
            val reassembler=Reassembler();var decoded:ByteArray?=null
            port.chunks.forEach { reassembler.ingest(it,now)?.let { bytes->decoded=bytes } }
            assertArrayEquals(frame,decoded);r.stop()
        }
    }
    @Test fun peripheralNotificationsRespectFifoBusyResumeAndCompletionStatus() = runTest {
        val r=radio(PairingRole.Inviter(advert));port.listener.onPeripheralSubscribed("A",23)
        val id=LinkId("ble-pair-p-A");events(r);port.results+=BleRadio.STATUS_BUSY
        val first=async(start=CoroutineStart.UNDISPATCHED){r.send(ByteArray(30){1},id)}
        val second=async(start=CoroutineStart.UNDISPATCHED){r.send(byteArrayOf(2),id)}
        assertTrue(port.chunks.isEmpty());port.listener.onNotificationSent("A",0)
        assertEquals(1,port.chunks.size);port.listener.onNotificationSent("A",0)
        port.listener.onNotificationSent("A",0);port.listener.onNotificationSent("A",0);runCurrent()
        assertTrue(first.isCompleted);assertTrue(second.isCompleted)
        val decoded=mutableListOf<ByteArray>();val reassembler=Reassembler()
        port.chunks.forEach { reassembler.ingest(it,now)?.let(decoded::add) }
        assertArrayEquals(ByteArray(30){1},decoded[0]);assertArrayEquals(byteArrayOf(2),decoded[1])
    }
    @Test fun sendCancellationOmitsUnsentQueuedFramesButDrainsAcceptedPartialFrame() = runTest {
        val r=radio();val id=choose(r);events(r)
        val first=launch(start=CoroutineStart.UNDISPATCHED){r.send(ByteArray(40){1},id)}
        val queued=launch(start=CoroutineStart.UNDISPATCHED){r.send(ByteArray(40){2},id)}
        first.cancel();queued.cancel();runCurrent()
        repeat(5){port.listener.onChunkWritten("A",0)}
        assertEquals(3,port.chunks.size)
        val reassembler=Reassembler();val decoded=port.chunks.mapNotNull { reassembler.ingest(it,now) }
        assertEquals(1,decoded.size);assertArrayEquals(ByteArray(40){1},decoded.single())
    }
    @Test fun busyBeforeFirstAcceptanceThenCancellationDoesNotSendAnyChunk() = runTest {
        val r=radio();val id=choose(r);port.results+=BleRadio.STATUS_BUSY
        val send=launch(start=CoroutineStart.UNDISPATCHED){r.send(ByteArray(40),id)};send.cancel();runCurrent()
        port.listener.onChunkWritten("A",0);assertTrue(port.chunks.isEmpty())
    }
    @Test fun stopLinkLossAndUnknownSendReturnTypedErrorsExactlyOnce() = runTest {
        val r=radio();val id=choose(r);events(r);val errors=mutableListOf<TransportError>()
        suspend fun send(target:LinkId=id) {try{r.send(ByteArray(40),target)}catch(e:TransportException){errors+=e.error}}
        send(LinkId("missing"))
        val lost=launch(start=CoroutineStart.UNDISPATCHED){send()};port.listener.onDisconnected("A");lost.join()
        val second=choose(r);val stopped=launch(start=CoroutineStart.UNDISPATCHED){send(second)};r.stop();stopped.join()
        send();assertEquals(listOf(TransportError.NO_SUCH_LINK,TransportError.LINK_LOST,TransportError.STOPPED,TransportError.STOPPED),errors)
    }
    @Test fun synchronousCallbacksCannotReenterPumpAndInputIsCopied() = runTest {
        val r=radio();val id=choose(r);val original=ByteArray(100){it.toByte()};val input=original.copyOf()
        val send=async(start=CoroutineStart.UNDISPATCHED){r.send(input,id)};input.fill(0)
        port.onChunk={port.listener.onChunkWritten("A",0)}
        port.listener.onChunkWritten("A",0);send.await()
        val reassembler=Reassembler();var frame:ByteArray?=null
        port.chunks.forEach { reassembler.ingest(it,now)?.let { value->frame=value } };assertArrayEquals(original,frame)
    }
    @Test fun fatalAcceptanceAndCompletionLoseLinkAndFailWaiters() = runTest {
        val r=radio();val id=choose(r);events(r);port.results+=BleRadio.STATUS_FAILED
        val send=async(start=CoroutineStart.UNDISPATCHED){runCatching{r.send(ByteArray(40),id)}.exceptionOrNull()}
        assertEquals(TransportError.LINK_LOST,(send.await() as TransportException).error)
        assertEquals(listOf(PairingRadioEvent.LinkDown(id)),events(r));assertEquals("disconnect A",port.calls.last())
        val next=choose(r);events(r)
        val again=async(start=CoroutineStart.UNDISPATCHED){runCatching{r.send(ByteArray(40),next)}.exceptionOrNull()}
        port.listener.onChunkWritten("A",BleRadio.STATUS_FAILED)
        assertEquals(TransportError.LINK_LOST,(again.await() as TransportException).error)
    }
    @Test fun frameKeyWrapsUnsignedShortWithoutChangingChunkWireFormat() = runTest {
        val r=radio();val id=choose(r);port.onChunk={port.listener.onChunkWritten("A",0)}
        repeat(65_537){r.send(byteArrayOf(),id)}
        val last=port.chunks.last();val before=port.chunks[65_535]
        assertEquals(0,last[0].toInt());assertEquals(0,last[1].toInt())
        assertEquals(255,before[0].toInt() and 255);assertEquals(255,before[1].toInt() and 255)
    }
    @Test fun incomingRoleAndOutgoingRoleRemainIsolatedAtSameAddress() {
        val inviter=radio(PairingRole.Inviter(advert));port.listener.onSubscribed("A",23)
        assertTrue(events(inviter).isEmpty());inviter.connect(PairingPeer("A"));assertFalse(port.calls.contains("connect A"))
        port.listener.onPeripheralSubscribed("A",23);assertEquals(1,events(inviter).size);inviter.stop()
        val joiner=radio();port.listener.onPeripheralSubscribed("A",23);assertTrue(events(joiner).isEmpty())
    }
    @Test fun availabilityStopsOnlyThisPairingPortAndRejectsLateCallbacks() {
        val r=radio();choose(r);events(r);port.listener.onUnavailable()
        assertEquals(1,port.calls.count{it=="stop"});assertTrue(r.events.isClosedForReceive)
        port.listener.onSubscribed("A",23);assertTrue(events(r).isEmpty())
    }

    @Test fun unknownPeerWhilePoweredOffFailsInsteadOfSilentlyHangingGuest() {
        val r=radio();port.listener.onPowerChanged(false);r.connect(PairingPeer("unknown"))
        assertEquals(listOf(PairingRadioEvent.ConnectFailed(PairingPeer("unknown"))),events(r))
    }
    @Test fun oversizedFrameReturnsTypedErrorWithoutThrowingOnExecutor() = runTest {
        val r=radio();val id=choose(r)
        val failure=runCatching { r.send(ByteArray(1_000_000),id) }.exceptionOrNull()
        assertTrue(failure is TransportException)
        assertEquals(TransportError.FRAME_TOO_LARGE,(failure as TransportException).error)
        assertTrue(port.chunks.isEmpty())
    }

}
