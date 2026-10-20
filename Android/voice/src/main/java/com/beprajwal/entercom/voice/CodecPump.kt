package com.beprajwal.entercom.voice

import com.beprajwal.entercom.core.Envelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream

/** Platform owns buffer acquisition/release; all returned bytes are detached snapshots. */
interface CodecBackend {
    fun configureEncode()
    fun configureDecode()
    fun start()
    fun offerInput(bytes: ByteArray, ptsUs: Long, eos: Boolean): Boolean
    fun pollOutput(): CodecEvent
    fun stop()
    fun close()
}
sealed interface CodecEvent {
    data object TryAgain: CodecEvent
    data class Format(val sampleRate: Int,val channels: Int,val pcmBits: Int): CodecEvent
    data class Buffer(val bytes: ByteArray,val codecConfig: Boolean,val eos: Boolean): CodecEvent
}
enum class CodecPhase { Encode, Decode }
class CodecFailure(val phase: CodecPhase,val reason: String,cause: Throwable?=null): Exception("${phase.name}: $reason",cause)

/** Bounded per-call pump. Coroutine cancellation and lack of progress both retire the backend. */
class CodecPump(
    private val factory: () -> CodecBackend,
    private val monotonicMillis: () -> Long = {System.nanoTime()/1_000_000},
    private val idle: suspend () -> Unit = {delay(1)},
    private val maxPayload: Int = Envelope.MAX_PAYLOAD-28,
): CodecPort {
    override suspend fun encode(samples: FloatArray): List<ByteArray> {
        if(samples.isEmpty())return emptyList()
        val owned=samples.copyOf()
        return operation(CodecPhase.Encode) { backend ->
            if(owned.size>160000)throw CodecFailure(CodecPhase.Encode,"CLIP TOO LONG")
            val count=(owned.size-1)/320+1
            val packets=mutableListOf<ByteArray>();var payload=4
            pump(backend,CodecPhase.Encode,count,true,{index->
                val frame=FloatArray(320);owned.copyInto(frame,0,index*320,minOf(owned.size,index*320+320));Pcm16.encode(frame)
            },{event->
                when(event) {
                    is CodecEvent.Format -> Unit
                    is CodecEvent.Buffer -> if(event.bytes.isNotEmpty() && !event.codecConfig) {
                        if(!OpusToc.isTwentyMsSingleFrame(event.bytes[0]))throw CodecFailure(CodecPhase.Encode,"UNSUPPORTED OPUS PACKET")
                        if(packets.size>=502 || event.bytes.size>65535 || event.bytes.size>maxPayload-payload-2)throw CodecFailure(CodecPhase.Encode,"VOICE PAYLOAD TOO LARGE")
                        payload+=2+event.bytes.size;packets+=event.bytes.copyOf()
                    }
                    CodecEvent.TryAgain -> Unit
                }
            })
            if(packets.isEmpty())throw CodecFailure(CodecPhase.Encode,"NO OPUS PACKETS")
            packets
        }
    }
    override suspend fun decode(packets: List<ByteArray>): FloatArray {
        if(packets.isEmpty())return floatArrayOf()
        val owned=packets.map{it.copyOf()}
        return operation(CodecPhase.Decode) { backend ->
            if(owned.size>502 || owned.any{it.isEmpty() || !OpusToc.isTwentyMsSingleFrame(it[0])})throw CodecFailure(CodecPhase.Decode,"UNSUPPORTED OPUS PACKET")
            var payload=4
            owned.forEach {if(it.size>65535 || it.size>maxPayload-payload-2)throw CodecFailure(CodecPhase.Decode,"VOICE PAYLOAD TOO LARGE");payload+=it.size+2}
            var rate=16000
            val pcm=ByteArrayOutputStream()
            val limit=(owned.size+2)*960*2
            pump(backend,CodecPhase.Decode,owned.size,false,{owned[it]},{event->
                when(event) {
                    is CodecEvent.Format -> {
                        if(event.sampleRate !in listOf(16000,48000) || event.channels!=1 || event.pcmBits!=16 || pcm.size()>0 && rate!=event.sampleRate)
                            throw CodecFailure(CodecPhase.Decode,"UNSUPPORTED PCM FORMAT")
                        rate=event.sampleRate
                    }
                    is CodecEvent.Buffer -> if(!event.codecConfig && event.bytes.isNotEmpty()) {
                        if(event.bytes.size>limit-pcm.size())throw CodecFailure(CodecPhase.Decode,"DECODED CLIP TOO LARGE")
                        pcm.write(event.bytes)
                    }
                    CodecEvent.TryAgain -> Unit
                }
            })
            val result=Pcm16.decode(pcm.toByteArray())
            val normalized=if(rate==48000)Decimate3.apply(result)else result
            if(normalized.size>(owned.size+2)*320)throw CodecFailure(CodecPhase.Decode,"DECODED CLIP TOO LARGE")
            normalized
        }
    }
    private suspend fun <T> operation(phase: CodecPhase, action: suspend (CodecBackend)->T): T {
        var backend:CodecBackend?=null;var started=false
        try {
            currentCoroutineContext().ensureActive()
            backend=factory()
            if(phase==CodecPhase.Encode)backend.configureEncode()else backend.configureDecode()
            backend.start();started=true
            return action(backend)
        } catch(cancelled:CancellationException){throw cancelled}
        catch(failure:CodecFailure){throw failure}
        catch(failure:Exception){throw CodecFailure(phase,"CODEC OPERATION FAILED",failure)}
        finally {
            if(started)try{backend?.stop()}catch(_:Exception){}
            try{backend?.close()}catch(_:Exception){}
        }
    }
    private suspend fun pump(backend:CodecBackend,phase:CodecPhase,count:Int,eosOnLast:Boolean,
        input:(Int)->ByteArray,output:(CodecEvent)->Unit) {
        var next=0;var eosSent=false;var produced=0L;var decodedBytes=0L;var bytesPerFrame=640
        var lastProgress=monotonicMillis()
        var pending:ByteArray?=null
        while(true) {
            currentCoroutineContext().ensureActive()
            var progressed=false
            if(!eosSent && (next.toLong()-produced).coerceAtLeast(0)<4) {
                if(pending==null)pending=if(next<count)input(next)else byteArrayOf()
                val hasData=next<count
                val eos=!hasData || eosOnLast && next==count-1
                if(backend.offerInput(requireNotNull(pending),next*20000L,eos)) {
                    pending=null;if(hasData)next++;eosSent=eos;progressed=true
                }
            }
            val event=backend.pollOutput()
            if(event!=CodecEvent.TryAgain) {
                output(event)
                progressed=true
                if(event is CodecEvent.Format && phase==CodecPhase.Decode)bytesPerFrame=event.sampleRate/50*2
                if(event is CodecEvent.Buffer) {
                    if(!event.codecConfig && event.bytes.isNotEmpty()) {
                        if(phase==CodecPhase.Encode)produced++
                        else {decodedBytes+=event.bytes.size;produced=decodedBytes/bytesPerFrame}
                    }
                    if(event.eos) {
                        if(!eosSent)throw CodecFailure(phase,"PREMATURE OUTPUT EOS")
                        return
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if(progressed)lastProgress=monotonicMillis()
            else {
                if(monotonicMillis()-lastProgress>=2000)throw CodecFailure(phase,"CODEC STALLED")
                idle()
            }
        }
    }
}
