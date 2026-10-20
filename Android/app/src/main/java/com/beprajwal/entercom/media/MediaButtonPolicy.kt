package com.beprajwal.entercom.media

import com.beprajwal.entercom.locked.LockedAction

data class MediaButtonKeys(val headset:Int,val toggle:Int,val play:Int,val pause:Int,val stop:Int)
data class MediaButtonDecision(val consumed:Boolean,val action:LockedAction?=null)
/** Android-free physical gesture policy. Key constants are supplied by the framework adapter. */
class MediaButtonPolicy(private val keys:MediaButtonKeys) {
    private val gestures=linkedSetOf<Pair<Int,Long>>()
    private val events=linkedSetOf<Pair<Int,Long>>()
    val retainedGestures:Int get()=gestures.size
    fun clear(){gestures.clear();events.clear()}
    fun event(key:Int,action:Int,repeat:Int,downTime:Long,eventTime:Long,activeTalk:Boolean):MediaButtonDecision {
        val handled=key in setOf(keys.headset,keys.toggle,keys.play,keys.pause,keys.stop)
        if(!handled)return MediaButtonDecision(false)
        if(action!=0||repeat!=0||downTime<0||eventTime<downTime)return MediaButtonDecision(true)
        val gesture=key to downTime;val event=key to eventTime
        if(gesture in gestures||event in events)return MediaButtonDecision(true)
        gestures+=gesture;events+=event
        while(gestures.size>64)gestures.remove(gestures.first())
        while(events.size>64)events.remove(events.first())
        return MediaButtonDecision(true,when(key){
            keys.headset,keys.toggle->LockedAction.ToggleTalk
            keys.play->if(activeTalk)null else LockedAction.ToggleTalk
            keys.pause,keys.stop->if(activeTalk)LockedAction.StopTalk else null
            else->null
        })
    }
}
