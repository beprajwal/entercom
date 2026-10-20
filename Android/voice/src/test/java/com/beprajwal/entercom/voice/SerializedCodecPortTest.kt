package com.beprajwal.entercom.voice
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
@OptIn(ExperimentalCoroutinesApi::class)
class SerializedCodecPortTest {
    @Test fun encodeAndDecodeNeverOverlapEvenAcrossSuspensionAndOwnQueuedInputs()=runTest {
        val release=CompletableDeferred<Unit>();val calls=mutableListOf<String>();var active=0;var peak=0
        val codec=SerializedCodecPort(object:CodecPort {
            override suspend fun encode(samples:FloatArray):List<ByteArray> {
                active++;peak=maxOf(peak,active);calls+="encode ${samples.single()}";release.await();active--;return listOf(byteArrayOf(1))
            }
            override suspend fun decode(packets:List<ByteArray>):FloatArray {
                active++;peak=maxOf(peak,active);calls+="decode ${packets.single().single()}";active--;return floatArrayOf(1f)
            }
        },StandardTestDispatcher(testScheduler))
        val samples=floatArrayOf(1f);val packet=byteArrayOf(2)
        val first=async{codec.encode(samples)};val second=async{codec.decode(listOf(packet))};runCurrent()
        samples[0]=9f;packet[0]=9
        assertEquals(listOf("encode 1.0"),calls);release.complete(Unit);first.await();second.await()
        assertEquals(1,peak);assertEquals(listOf("encode 1.0","decode 2"),calls)
    }
    @Test fun cancellationWhileQueuedNeverCallsBackendAndReleasesGate()=runTest {
        val release=CompletableDeferred<Unit>();var decoded=0
        val codec=SerializedCodecPort(object:CodecPort {
            override suspend fun encode(samples:FloatArray):List<ByteArray>{release.await();return emptyList()}
            override suspend fun decode(packets:List<ByteArray>):FloatArray {decoded++;return floatArrayOf()}
        },StandardTestDispatcher(testScheduler))
        val first=launch{codec.encode(floatArrayOf(1f))};val queued=launch{codec.decode(listOf(byteArrayOf(1)))}
        runCurrent();queued.cancelAndJoin();release.complete(Unit);first.join()
        assertEquals(0,decoded);codec.decode(emptyList());assertEquals(1,decoded)
    }
}
