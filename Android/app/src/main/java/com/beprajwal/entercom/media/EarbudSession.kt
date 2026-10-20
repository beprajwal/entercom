package com.beprajwal.entercom.media

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import com.beprajwal.entercom.locked.LockedAction
import com.beprajwal.entercom.locked.SessionRef
import com.beprajwal.entercom.settings.FeatureStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Framework seam, containing no microphone, focus request or alternate command owner. */
interface EarbudPlatformSession:AutoCloseable {
    fun setCallback(callback:MediaSession.Callback?,handler:Handler)
    fun setActive(active:Boolean)
    fun setOutputPlaying(playing:Boolean)
}
internal class AndroidEarbudPlatformSession(context:Context):EarbudPlatformSession {
    val session=MediaSession(context,"entercom.earbud")
    init {
        try{session.setMediaButtonBroadcastReceiver(null)}catch(error:RuntimeException){session.release();throw error}
    }
    override fun setCallback(callback:MediaSession.Callback?,handler:Handler)=session.setCallback(callback,handler)
    override fun setActive(active:Boolean){session.isActive=active}
    override fun setOutputPlaying(playing:Boolean){
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or PlaybackState.ACTION_PLAY_PAUSE)
            .setState(if(playing)PlaybackState.STATE_PLAYING else PlaybackState.STATE_STOPPED,
                PlaybackState.PLAYBACK_POSITION_UNKNOWN,if(playing)1f else 0f).build())
    }
    override fun close()=session.release()
}

/** Main-owned, opt-in BETA control lifetime. Active means a real framework session, not mic readiness.
 * The service projects actual capture eligibility to S1 and dispatches through its one action router. */
class EarbudSession(private val context:Context,
    private val onAction:(SessionRef,LockedAction)->Unit,
    private val onFailure:(String)->Unit,
    private val sessionFactory:(Context)->EarbudPlatformSession={AndroidEarbudPlatformSession(it)},
):AutoCloseable {
    private val main=Handler(Looper.getMainLooper())
    private val mutable=MutableStateFlow<FeatureStatus>(FeatureStatus.Inactive)
    val state:StateFlow<FeatureStatus> = mutable.asStateFlow()
    private var closed=false
    private var generation=0L
    private var ref:SessionRef?=null
    private var failedRef:SessionRef?=null
    private var owned:EarbudPlatformSession?=null
    private var activeTalk=false
    private val policy=MediaButtonPolicy(MediaButtonKeys(KeyEvent.KEYCODE_HEADSETHOOK,KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,KeyEvent.KEYCODE_MEDIA_PAUSE,KeyEvent.KEYCODE_MEDIA_STOP))
    private fun checkMain(){check(Looper.myLooper()==Looper.getMainLooper()){ "Earbud session must be used on Main" }}
    private fun current(token:Long,session:SessionRef)=!closed&&generation==token&&ref==session
    fun update(requested:Boolean,session:SessionRef?,activeTalk:Boolean,outputPlaying:Boolean) {
        checkMain();if(closed)return
        this.activeTalk=activeTalk
        if(!requested||session==null){
            failedRef=null;val retired=generation+1;retire()
            if(!closed&&generation==retired)mutable.value=FeatureStatus.Inactive
            return
        }
        if(failedRef==session)return
        if(ref==session&&owned!=null){
            val token=generation
            try{owned?.setOutputPlaying(outputPlaying)}catch(error:RuntimeException){fail(token,session,error)}
            return
        }
        val retired=generation+1;retire()
        if(closed||generation!=retired)return
        failedRef=null;ref=session
        val token=generation
        try{
            val native=sessionFactory(context)
            if(!current(token,session)){runCatching{native.close()};return}
            owned=native
            native.setCallback(object:MediaSession.Callback(){
                override fun onMediaButtonEvent(mediaButtonIntent:Intent):Boolean {
                    if(!current(token,session)||mediaButtonIntent.action!=Intent.ACTION_MEDIA_BUTTON)return false
                    val key=mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT,KeyEvent::class.java)?:return false
                    val result=policy.event(key.keyCode,key.action,key.repeatCount,key.downTime,key.eventTime,this@EarbudSession.activeTalk)
                    result.action?.let{dispatch(token,session,it)}
                    return result.consumed
                }
                override fun onPlay(){if(!this@EarbudSession.activeTalk)dispatch(token,session,LockedAction.ToggleTalk)}
                override fun onPause(){if(this@EarbudSession.activeTalk)dispatch(token,session,LockedAction.StopTalk)}
                override fun onStop(){if(this@EarbudSession.activeTalk)dispatch(token,session,LockedAction.StopTalk)}
            },main)
            if(!current(token,session))return
            native.setOutputPlaying(outputPlaying)
            if(!current(token,session))return
            native.setActive(true)
            if(!current(token,session))return
            mutable.value=FeatureStatus.Active
        }catch(error:RuntimeException){fail(token,session,error)}
    }
    private fun dispatch(token:Long,session:SessionRef,action:LockedAction){
        if(current(token,session))runCatching{onAction(session,action)}.onFailure{failure->
            if(current(token,session))runCatching{onFailure(failure.message?:"EARBUD ACTION UNAVAILABLE")}
        }
    }
    private fun fail(token:Long,session:SessionRef,error:RuntimeException){
        if(!current(token,session))return
        val retired=generation+1;retire()
        if(closed||generation!=retired)return
        failedRef=session
        val reason=error.message?:"EARBUD CONTROL UNAVAILABLE"
        mutable.value=FeatureStatus.Failed(reason)
        if(!closed&&failedRef==session)runCatching{onFailure(reason)}
    }
    private fun retire(){
        generation++;ref=null;policy.clear()
        val old=owned;owned=null
        if(old!=null){
            runCatching{old.setCallback(null,main)}
            runCatching{old.setActive(false)}
            runCatching{old.close()}
        }
    }
    override fun close(){checkMain();if(closed)return;closed=true;failedRef=null;retire();mutable.value=FeatureStatus.Inactive}
}
