package com.beprajwal.entercom.media

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.beprajwal.entercom.locked.*
import com.beprajwal.entercom.settings.FeatureStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk=[35])
class EarbudSessionTest {
    private val context:Context=ApplicationProvider.getApplicationContext()
    private val first=SessionRef(SessionKey("first"),1)
    private val second=SessionRef(SessionKey("second"),2)
    private class Native: EarbudPlatformSession {
        var callback:MediaSession.Callback?=null;var handler:Handler?=null;var activeFlag=false;var released=0
        var playing=false;var throwCleanup=false
        override fun setCallback(callback:MediaSession.Callback?,handler:Handler){this.callback=callback;this.handler=handler;if(callback==null&&throwCleanup)error("callback cleanup")}
        override fun setActive(active:Boolean){this.activeFlag=active}
        override fun setOutputPlaying(playing:Boolean){this.playing=playing}
        override fun close(){released++}
    }
    @Test fun defaultDisabledOwnsNothingAndOneLiveSessionTracksActualOutput() {
        val natives=mutableListOf<Native>();val actions=mutableListOf<Pair<SessionRef,LockedAction>>()
        val owner=EarbudSession(context,{ref,action->actions+=ref to action},{fail(it)},sessionFactory={Native().also(natives::add)})
        owner.update(false,first,false,false);owner.update(true,null,false,false);assertTrue(natives.isEmpty())
        owner.update(true,first,false,false);val native=natives.single()
        assertTrue(native.activeFlag);assertFalse(native.playing);assertEquals(Looper.getMainLooper(),native.handler!!.looper)
        owner.update(true,first,false,true);assertEquals(1,natives.size);assertTrue(native.playing)
        native.callback!!.onPlay();assertEquals(listOf(first to LockedAction.ToggleTalk),actions)
        owner.update(true,first,true,false);native.callback!!.onPlay();native.callback!!.onPause()
        assertEquals(listOf(first to LockedAction.ToggleTalk,first to LockedAction.StopTalk),actions)
        owner.close();assertFalse(native.activeFlag);assertNull(native.callback);assertEquals(1,native.released)
    }
    @Test fun actualAndroidKeysDeduplicateDownUpAndIgnoreUnrelatedButtons() {
        val native=Native();val actions=mutableListOf<LockedAction>()
        val owner=EarbudSession(context,{_,action->actions+=action},{fail(it)},sessionFactory={native})
        owner.update(true,first,false,false)
        fun send(key:Int,action:Int=KeyEvent.ACTION_DOWN,repeat:Int=0)=native.callback!!.onMediaButtonEvent(Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT,KeyEvent(10,11,action,key,repeat)))
        assertTrue(send(KeyEvent.KEYCODE_HEADSETHOOK));assertTrue(send(KeyEvent.KEYCODE_HEADSETHOOK));assertTrue(send(KeyEvent.KEYCODE_HEADSETHOOK,KeyEvent.ACTION_UP))
        assertTrue(send(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,repeat=1));assertFalse(send(KeyEvent.KEYCODE_VOLUME_UP));assertFalse(send(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(listOf(LockedAction.ToggleTalk),actions);owner.close()
    }
    @Test fun switchDisableOffAirAndDestroyIgnoreCapturedOldCallbacks() {
        val natives=mutableListOf<Native>();val actions=mutableListOf<SessionRef>()
        val owner=EarbudSession(context,{ref,_->actions+=ref},{fail(it)},sessionFactory={Native().also(natives::add)})
        owner.update(true,first,false,false);val old=natives.last().callback!!
        owner.update(true,second,false,false);old.onPlay();assertTrue(actions.isEmpty());assertEquals(1,natives.first().released)
        val current=natives.last().callback!!;owner.update(false,second,false,false);current.onPlay();assertTrue(actions.isEmpty())
        owner.update(true,second,false,false);val off=natives.last().callback!!;owner.update(true,null,false,false);off.onPlay();assertTrue(actions.isEmpty())
        owner.update(true,first,false,false);val closed=natives.last().callback!!;owner.close();closed.onPlay();assertTrue(actions.isEmpty())
        owner.update(true,second,false,false);assertEquals(4,natives.size);assertTrue(natives.all{it.released==1})
    }
    @Test fun closeObserverAndCleanupFailureCannotLeaveNativeSessionActive() {
        val native=Native();native.throwCleanup=true
        val owner=EarbudSession(context,{_,_->fail("stale action")},{},sessionFactory={native})
        val scope=CoroutineScope(Dispatchers.Unconfined)
        val observer=scope.launch{owner.state.collect{if(it==FeatureStatus.Active)owner.close()}}
        owner.update(true,first,false,false)
        assertEquals(1,native.released);assertFalse(native.activeFlag);assertEquals(FeatureStatus.Inactive,owner.state.value)
        observer.cancel();scope.cancel()
    }
    @Test fun constructionFailureIsHonestAndDoesNotRetryOnEveryStatePublication() {
        var created=0;val failures=mutableListOf<String>()
        val owner=EarbudSession(context,{_,_->},failures::add,sessionFactory={created++;error("Media service unavailable")})
        repeat(10){owner.update(true,first,false,false)}
        assertEquals(1,created);assertTrue(owner.state.value is FeatureStatus.Failed);assertEquals(1,failures.size)
        owner.update(false,first,false,false);owner.update(true,first,false,false);assertEquals(2,created);owner.close()
    }
    @Test fun synchronousCloseDuringFactoryReleasesReturnedResourceBeforeActivation() {
        val native=Native();var owner:EarbudSession?=null
        owner=EarbudSession(context,{_,_->fail("closed")},{fail(it)},sessionFactory={owner!!.close();native})
        owner.update(true,first,false,false)
        assertEquals(1,native.released);assertFalse(native.activeFlag);assertNull(native.callback)
    }
    @Test fun realFrameworkPlaybackStateUsesActualOutputAndReleases() {
        var framework:MediaSession?=null
        val owner=EarbudSession(context,{_,_->},{fail(it)},sessionFactory={ctx->AndroidEarbudPlatformSession(ctx).also{framework=it.session}})
        owner.update(true,first,false,false)
        assertTrue(framework!!.isActive)
        // Robolectric MediaController shadow does not forward the session Binder state.
        // Inspect the state stored by the actual framework setter, never seed a shadow result.
        fun stored()=org.robolectric.util.ReflectionHelpers.getField<PlaybackState>(framework,"mPlaybackState")
        assertEquals(PlaybackState.STATE_STOPPED,stored().state)
        owner.update(true,first,false,true)
        assertEquals(PlaybackState.STATE_PLAYING,stored().state)
        owner.close();assertFalse(framework!!.isActive)
    }
}
