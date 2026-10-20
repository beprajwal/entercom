package com.beprajwal.entercom.voice

import java.util.concurrent.CancellationException

enum class FocusChange { Gain, LossTransient, LossPermanent, LossCanDuck }
interface FocusBackend {
    fun request(onChange:(FocusChange)->Unit):Boolean
    fun abandon()
}

/** Owner-thread focus shared by a queue run and independent short cues. Capture takes no lease. */
class AudioFocus(private val backend:FocusBackend,private val onChange:(FocusChange)->Unit={}):AutoCloseable {
    class Lease internal constructor(private val valid:()->Boolean,private val sounding:()->Boolean,private val release:()->Unit):AutoCloseable {
        private var closed=false
        val isValid:Boolean get()=!closed&&valid()
        val canPlay:Boolean get()=isValid&&sounding()
        override fun close(){if(!closed){closed=true;release()}}
    }
    private var closed=false
    private var requested=false
    private var generation=0L
    private var sequence=0L
    private val leases=mutableSetOf<Long>()
    var isSuspended=false
        private set

    fun acquire():Lease? {
        if(closed||isSuspended)return null
        if(!requested) {
            val token=++generation
            requested=true
            val granted=try{backend.request{change(token,it)}}
            catch(cancelled:CancellationException){if(generation==token)retire();throw cancelled}
            catch(_:Exception){false}
            // A synchronous callback may already have retired this request or started a replacement.
            if(generation!=token||!requested)return null
            if(!granted||isSuspended||closed){retire();return null}
        }
        val epoch=generation;val id=++sequence;leases+=id
        fun valid()=!closed&&requested&&epoch==generation&&id in leases
        return Lease(::valid,{!isSuspended}) {
            if(epoch==generation&&leases.remove(id)&&leases.isEmpty())retire()
        }
    }
    private fun change(token:Long,change:FocusChange) {
        if(closed||!requested||token!=generation)return
        when(change) {
            FocusChange.Gain->if(isSuspended){isSuspended=false;onChange(change)}
            FocusChange.LossTransient,FocusChange.LossCanDuck->if(!isSuspended){isSuspended=true;onChange(change)}
            FocusChange.LossPermanent->{retire();onChange(change)}
        }
    }
    private fun retire() {
        val abandon=requested
        requested=false;generation++;leases.clear();isSuspended=false
        if(abandon)try{backend.abandon()}catch(_:Exception){}
    }
    override fun close(){if(!closed){closed=true;retire()}}
}
