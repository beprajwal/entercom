package com.beprajwal.entercom.voice
import kotlin.math.*
/** Deterministic Swift-compatible band-limited beeps and seeded radio squelch. */
object EarconSynth {
    const val DEFAULT_SAMPLE_RATE=16000.0
    const val PEAK_LIMIT=.6f
    private data class Segment(val ms:Double,val from:Double=0.0,val to:Double=from,val noise:Boolean=false)
    private fun segments(sound:Earcon):List<Segment> = when(sound) {
        Earcon.ListenOpen->listOf(Segment(70.0,880.0),Segment(20.0),Segment(90.0,1320.0))
        Earcon.Sent->listOf(Segment(70.0,1760.0))
        Earcon.Roger->listOf(Segment(120.0,1000.0),Segment(140.0,noise=true))
        Earcon.Error->listOf(Segment(80.0,220.0),Segment(40.0),Segment(80.0,220.0))
        Earcon.MemberJoin->listOf(Segment(60.0,600.0,900.0))
        Earcon.MemberLost->listOf(Segment(90.0,900.0,500.0))
    }
    fun targetDuration(sound:Earcon):Double=segments(sound).sumOf{it.ms}/1000
    fun samples(sound:Earcon,sampleRate:Double=DEFAULT_SAMPLE_RATE):FloatArray {
        require(sampleRate.isFinite() && sampleRate>0 && sampleRate<=384000)
        val parts=segments(sound);val counts=parts.map{floor(it.ms/1000*sampleRate+.5).toInt()}
        val result=FloatArray(counts.sum());var offset=0;var phase=0.0;var rng=0xE17EC0DEuL
        val ramp=maxOf(1,floor(.005*sampleRate).toInt())
        for((index,segment)in parts.withIndex()) {
            val count=counts[index];var lp=0.0
            for(i in 0 until count) {
                val envelope=minOf(1f,i.toFloat()/ramp,(count-1-i).toFloat()/ramp)
                val value=when {
                    segment.noise->{
                        rng+=0x9E3779B97F4A7C15uL
                        var z=rng;z=(z xor(z shr 30))*0xBF58476D1CE4E5B9uL;z=(z xor(z shr 27))*0x94D049BB133111EBuL;z=z xor(z shr 31)
                        val white=(z shr 11).toDouble()/9007199254740992.0*2-1;lp+=.5*(white-lp)
                        (lp*exp(-4.0*i/maxOf(1,count))).toFloat()*.8f*envelope
                    }
                    segment.from>0->{
                        val t=if(count>1)i.toDouble()/(count-1)else 0.0
                        val frequency=segment.from+(segment.to-segment.from)*t;phase+=frequency/sampleRate;phase-=floor(phase)
                        var sum=0.0;var harmonic=1
                        while(harmonic<=7 && harmonic*frequency<sampleRate*.4) {sum+=sin(2*PI*phase*harmonic)/harmonic;harmonic+=2}
                        sum.toFloat()*envelope
                    }
                    else->0f
                }
                result[offset+i]=value
            }
            offset+=count
        }
        val peak=result.maxOfOrNull{abs(it)}?:0f
        if(peak>0) {
            val gain=if(sound==Earcon.MemberJoin||sound==Earcon.MemberLost).6f else 1f;val scale=.5f*gain/peak
            for(i in result.indices)result[i]*=scale
        }
        return result
    }
}
