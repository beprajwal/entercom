package com.beprajwal.entercom.voice
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
@OptIn(ExperimentalCoroutinesApi::class)
class CodecPumpTest {
    private class Backend: CodecBackend {
        data class Input(val bytes:ByteArray,val pts:Long,val eos:Boolean)
        val inputs=mutableListOf<Input>();val events=ArrayDeque<CodecEvent>()
        var stopped=0;var closed=0;var configureFailure=false;var stopFailure=false;var rejectInput=false
        var auto=true;var output=byteArrayOf(0x48,1);var format:CodecEvent.Format?=null
        override fun configureEncode(){if(configureFailure)error("configure")}
        override fun configureDecode(){if(configureFailure)error("configure")}
        override fun start()=Unit
        override fun offerInput(bytes:ByteArray,ptsUs:Long,eos:Boolean):Boolean {
            if(rejectInput)return false
            inputs+=Input(bytes.copyOf(),ptsUs,eos)
            if(auto) {format?.let{events+=it;format=null};events+=CodecEvent.Buffer(if(bytes.isEmpty())byteArrayOf()else output.copyOf(),false,eos)}
            return true
        }
        override fun pollOutput():CodecEvent=events.removeFirstOrNull()?:CodecEvent.TryAgain
        override fun stop(){stopped++;if(stopFailure)error("stop")}
        override fun close(){closed++}
    }
    private fun TestScope.pump(b:Backend, payload:Int=65000)=CodecPump({b},{testScheduler.currentTime}, {delay(1)},payload)
    @Test fun zeroInputDoesNotConstructCodec()=runTest {
        val p=CodecPump({error("must not allocate")})
        assertTrue(p.encode(floatArrayOf()).isEmpty());assertTrue(p.decode(emptyList()).isEmpty())
    }
    @Test fun encoderPadsTailAndKeepsExactPtsAndDataBearingEos()=runTest {
        val b=Backend();val output=pump(b).encode(FloatArray(641){1f})
        assertEquals(3,output.size);assertEquals(listOf(0L,20000L,40000L),b.inputs.map{it.pts})
        assertEquals(listOf(false,false,true),b.inputs.map{it.eos});assertEquals(640,b.inputs.last().bytes.size)
        assertEquals(0,b.inputs.last().bytes.drop(2).sumOf{it.toInt()});assertEquals(1,b.stopped);assertEquals(1,b.closed)
    }
    @Test fun configPacketsAreDroppedButDataOnEosIsKept()=runTest {
        val b=Backend();b.auto=false;b.events+=CodecEvent.Buffer(byteArrayOf(0),true,false);b.events+=CodecEvent.Buffer(byteArrayOf(0x48,2),false,true)
        val result=pump(b).encode(FloatArray(320));assertEquals(1,result.size);assertArrayEquals(byteArrayOf(0x48,2),result.single())
    }
    @Test fun malformedEncoderTocIsTypedFailureAndCloses()=runTest {
        val b=Backend();b.output=byteArrayOf(0)
        try{pump(b).encode(FloatArray(320));fail()}catch(e:CodecFailure){assertEquals(CodecPhase.Encode,e.phase)}
        assertEquals(1,b.stopped);assertEquals(1,b.closed)
    }
    @Test fun emptyEncoderPacketIsRejected()=runTest {
        val b=Backend();b.output=byteArrayOf()
        try{pump(b).encode(FloatArray(320));fail()}catch(_:CodecFailure){}
    }
    @Test fun decoderSendsOneSeparateEmptyEosAndAcceptsPcm16()=runTest {
        val b=Backend();b.format=CodecEvent.Format(16000,1,16);b.output=byteArrayOf(0,64)
        assertArrayEquals(floatArrayOf(0.5f),pump(b).decode(listOf(byteArrayOf(0x48,1))),0f)
        assertEquals(2,b.inputs.size);assertFalse(b.inputs[0].eos);assertTrue(b.inputs[1].eos);assertTrue(b.inputs[1].bytes.isEmpty())
    }
    @Test fun decoderRejectsInvalidOutputFormat()=runTest {
        for(format in listOf(CodecEvent.Format(44100,1,16),CodecEvent.Format(16000,2,16),CodecEvent.Format(16000,1,32))) {
            val b=Backend();b.format=format
            try{pump(b).decode(listOf(byteArrayOf(0x48,1)));fail()}catch(_:CodecFailure){}
            assertEquals(1,b.closed)
        }
    }
    @Test fun noProgressTimesOutWithoutBusyLoopOrResourceLeak()=runTest {
        val b=Backend();b.auto=false;b.rejectInput=true
        try{pump(b).encode(FloatArray(320));fail()}catch(_:CodecFailure){}
        assertTrue(testScheduler.currentTime>=2000);assertEquals(1,b.stopped);assertEquals(1,b.closed)
    }
    @Test fun cancellationStopsAndClosesEvenWhenStopThrows()=runTest {
        val b=Backend();b.auto=false;b.stopFailure=true
        val job=launch{pump(b).encode(FloatArray(160000))};runCurrent();job.cancelAndJoin()
        assertEquals(1,b.stopped);assertEquals(1,b.closed);assertTrue(b.inputs.size<=4)
    }
    @Test fun configureFailureStillClosesWithoutStarting()=runTest {
        val b=Backend();b.configureFailure=true
        try{pump(b).encode(FloatArray(320));fail()}catch(_:CodecFailure){}
        assertEquals(1,b.closed);assertEquals(0,b.stopped)
    }
    @Test fun wirePayloadBudgetIsCheckedBeforeReturningPackets()=runTest {
        val b=Backend()
        try{pump(b,5).encode(FloatArray(320));fail()}catch(_:CodecFailure){}
    }
    @Test fun excessivePacketCountAndDecodedMemoryFailBeforeGrowingUnbounded()=runTest {
        val encoder=Backend();encoder.auto=false
        repeat(503){encoder.events+=CodecEvent.Buffer(byteArrayOf(0x48,1),false,it==502)}
        try{pump(encoder).encode(FloatArray(320));fail()}catch(_:CodecFailure){}
        val decoder=Backend();decoder.auto=false;decoder.events+=CodecEvent.Buffer(ByteArray(5762),false,false)
        try{pump(decoder).decode(listOf(byteArrayOf(0x48,1)));fail()}catch(_:CodecFailure){}
        assertEquals(1,encoder.closed);assertEquals(1,decoder.closed)
    }
    @Test fun resamplingHappensAfterConcatenatingAllDecoderBuffers()=runTest {
        val samples=FloatArray(960){kotlin.math.sin(it*0.12).toFloat()}
        val bytes=Pcm16.encode(samples);val b=Backend();b.auto=false
        b.events+=CodecEvent.Format(48000,1,16)
        b.events+=CodecEvent.Buffer(bytes.copyOfRange(0,650),false,false)
        b.events+=CodecEvent.Buffer(bytes.copyOfRange(650,bytes.size),false,true)
        assertArrayEquals(Decimate3.apply(Pcm16.decode(bytes)),pump(b).decode(listOf(byteArrayOf(0x48,1))),0f)
    }
    @Test fun decoderRejectsPartialPcmSampleAndMalformedWirePacket()=runTest {
        val b=Backend();b.output=byteArrayOf(1)
        try{pump(b).decode(listOf(byteArrayOf(0x48,1)));fail()}catch(_:CodecFailure){}
        for(packet in listOf(byteArrayOf(),byteArrayOf(0)))try{pump(Backend()).decode(listOf(packet));fail()}catch(_:CodecFailure){}
    }
    @Test fun drainStallTimesOutAndCancellationDuringDrainRetiresResources()=runTest {
        val stalled=Backend();stalled.auto=false
        try{pump(stalled).encode(FloatArray(320));fail()}catch(_:CodecFailure){}
        assertTrue(stalled.inputs.single().eos);assertEquals(1,stalled.closed)
        val b=Backend();b.auto=false
        val job=launch{pump(b).encode(FloatArray(320))};runCurrent();job.cancelAndJoin()
        assertEquals(1,b.inputs.size);assertEquals(1,b.stopped);assertEquals(1,b.closed)
    }

    @Test fun outstandingInputFramesStayBoundedWhenOutputDrainsMoreSlowlyThanInput()=runTest {
        var accepted=0;var produced=0;var polls=0;var peak=0;var eos=false
        val backend=object:CodecBackend {
            override fun configureEncode()=Unit;override fun configureDecode()=Unit;override fun start()=Unit
            override fun stop()=Unit;override fun close()=Unit
            override fun offerInput(bytes:ByteArray,ptsUs:Long,eos:Boolean):Boolean {
                if(bytes.isNotEmpty())accepted++
                peak=maxOf(peak,accepted-produced)
                return true.also{if(eos)markEos()}
            }
            private fun markEos(){eos=true}
            override fun pollOutput():CodecEvent {
                if(++polls%3!=0 || produced==accepted)return CodecEvent.TryAgain
                produced++
                return CodecEvent.Buffer(byteArrayOf(0x48,1),false,eos&&produced==accepted)
            }
        }
        val result=CodecPump({backend},{testScheduler.currentTime},{delay(1)}).encode(FloatArray(320*16))
        assertEquals(16,result.size);assertTrue("Outstanding frames reached $peak",peak<=4)
    }

    @Test fun decoderCreditsSplitAndCoalescedPcmByFramesAtBothRates()=runTest {
        for(rate in listOf(16000,48000))for(split in listOf(false,true)) {
            var accepted=0;var rendered=0;var polls=0;var peak=0;var eos=false;var format=false
            val frame=rate/50
            val backend=object:CodecBackend {
                override fun configureEncode()=Unit;override fun configureDecode()=Unit;override fun start()=Unit
                override fun stop()=Unit;override fun close()=Unit
                override fun offerInput(bytes:ByteArray,ptsUs:Long,eos:Boolean):Boolean {
                    if(bytes.isNotEmpty())accepted++
                    peak=maxOf(peak,accepted-rendered/frame);if(eos)setEos();return true
                }
                private fun setEos(){eos=true}
                override fun pollOutput():CodecEvent {
                    if(!format){format=true;return CodecEvent.Format(rate,1,16)}
                    if(++polls%3!=0)return CodecEvent.TryAgain
                    val available=accepted*frame-rendered
                    val count=if(split)minOf(frame/2,available)else minOf(frame*2,available)
                    if(count==0 || !split && available<frame*2 && !eos)return CodecEvent.TryAgain
                    rendered+=count
                    return CodecEvent.Buffer(ByteArray(count*2),false,eos&&rendered==accepted*frame)
                }
            }
            val result=CodecPump({backend},{testScheduler.currentTime},{delay(1)}).decode(List(8){byteArrayOf(0x48,1)})
            assertEquals(8*320,result.size);assertTrue("$rate split=$split outstanding=$peak",peak<=4)
        }
    }

}
