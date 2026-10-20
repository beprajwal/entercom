package com.beprajwal.entercom.voice

/** Causal A3 FIR, zero initial history and persistent modulo-three phase. No PTT tail padding. */
class StreamingDecimate3 {
    private val history=FloatArray(Decimate3.taps.size)
    private var next=0
    private var phase=0
    fun process(samples: FloatArray): FloatArray {
        val result=FloatArray((phase+samples.size)/3);var count=0
        for(sample in samples) {
            history[next]=sample;next=(next+1)%history.size
            if(++phase==3) {
                phase=0;var value=0.0
                for(k in history.indices)value+=history[(next-1-k+history.size)%history.size]*Decimate3.taps[k]
                result[count++]=value.toFloat()
            }
        }
        return result
    }
    /** Explicit run end: incomplete groups and filter delay never become fabricated mic frames. */
    fun finish(): FloatArray {reset();return FloatArray(0)}
    fun reset(){history.fill(0f);next=0;phase=0}
}
