package com.beprajwal.entercom.voice
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
class EarconSynthTest {
    @Test fun durationsPeaksEdgesAndDeterminismMatchSoundDesign() {
        val durations=listOf(.18,.07,.26,.2,.06,.09)
        for(rate in listOf(16000.0,48000.0))for((i,sound)in Earcon.entries.withIndex()) {
            val samples=EarconSynth.samples(sound,rate)
            assertEquals((durations[i]*rate).toInt(),samples.size);assertEquals(durations[i],EarconSynth.targetDuration(sound),1e-9)
            assertTrue(samples.all{it.isFinite() && abs(it)<=.6f});assertEquals(0f,samples.first(),0f);assertEquals(0f,samples.last(),0f)
            assertEquals(if(sound==Earcon.MemberJoin||sound==Earcon.MemberLost).3f else .5f,samples.maxOf{abs(it)},1e-6f)
            assertArrayEquals(samples,EarconSynth.samples(sound,rate),0f)
        }
    }
    @Test fun silenceSegmentsRemainSilent() {
        assertTrue(EarconSynth.samples(Earcon.ListenOpen).sliceArray(1120 until 1440).all{it==0f})
        assertTrue(EarconSynth.samples(Earcon.Error).sliceArray(1280 until 1920).all{it==0f})
    }
    @Test fun rogerNoiseTailDecays() {
        val tail=EarconSynth.samples(Earcon.Roger).drop(1920)
        assertTrue(tail.take(600).sumOf{abs(it).toDouble()}>tail.takeLast(600).sumOf{abs(it).toDouble()}*3)
    }
    @Test fun memberSweepsMoveInOppositeDirections() {
        fun crossings(values:FloatArray)=values.asIterable().zipWithNext().count{(a,b)->a<=0&&b>0}
        for(sound in listOf(Earcon.MemberJoin,Earcon.MemberLost)) {
            val samples=EarconSynth.samples(sound,48000.0);val half=samples.size/2
            val first=crossings(samples.copyOfRange(0,half));val last=crossings(samples.copyOfRange(half,samples.size))
            if(sound==Earcon.MemberJoin)assertTrue(last>first)else assertTrue(last<first)
        }
    }
}
