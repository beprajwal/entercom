package com.beprajwal.entercom.voice

import kotlin.math.*
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class StreamingDecimate3Test {
    private fun convert(input:FloatArray,sizes:List<Int>):FloatArray {
        val filter=StreamingDecimate3();val output=mutableListOf<Float>();var at=0;var part=0
        while(at<input.size){val end=minOf(input.size,at+sizes[part++%sizes.size]);output+=filter.process(input.copyOfRange(at,end)).toList();at=end}
        assertEquals(input.size/3,output.size)
        assertTrue(filter.finish().isEmpty()) // Ending a run never invents tail audio.
        return output.toFloatArray()
    }
    @Test fun arbitraryBlocksMatchOneContinuousCausalFir() {
        val input=FloatArray(48017){Random(it).nextFloat()*2-1}
        val expected=FloatArray(input.size/3){i->
            val frame=(i+1)*3-1;var value=0.0
            Decimate3.taps.forEachIndexed{k,tap->if(frame-k>=0)value+=input[frame-k]*tap};value.toFloat()
        }
        for(sizes in listOf(listOf(input.size),listOf(1),listOf(7),listOf(319),listOf(1024),List(100){Random(it).nextInt(1,1500)}))
            assertArrayEquals(expected,convert(input,sizes),1e-6f)
    }
    @Test fun normalizedConstantAndPassbandAndStopbandRemainA3Kernel() {
        fun rms(x:FloatArray)=sqrt(x.drop(100).sumOf{it.toDouble()*it}/(x.size-100))
        val dc=convert(FloatArray(48000){0.5f},listOf(7));assertEquals(0.5,dc.drop(100).average(),1e-6)
        fun tone(hz:Int)=convert(FloatArray(48000){sin(2*PI*hz*it/48000).toFloat()},listOf(319))
        assertEquals(sqrt(.5),rms(tone(440)),.01)
        assertTrue(rms(tone(12000))<.01)
    }
    @Test fun resetDiscardsHistoryAndModuloPhase() {
        val filter=StreamingDecimate3();filter.process(FloatArray(31){1f});filter.reset()
        assertArrayEquals(StreamingDecimate3().process(FloatArray(97)),filter.process(FloatArray(97)),0f)
        assertTrue(filter.process(FloatArray(0)).isEmpty())
    }
}
