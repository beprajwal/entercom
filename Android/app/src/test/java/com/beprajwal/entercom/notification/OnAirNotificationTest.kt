package com.beprajwal.entercom.notification
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.File
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.beprajwal.entercom.R
import com.beprajwal.entercom.locked.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Suppress("DEPRECATION") // Inspect the actual RemoteViews supplied through the supported custom-view builder APIs.
class OnAirNotificationTest {
    private val context:Context=RuntimeEnvironment.getApplication()
    private val ref=SessionRef(SessionKey("random"),1)
    private fun model()=NotificationModel.from("NORTH LOOP",LockedTalkState().apply{
        apply(LockedEvent.OnAir("BLE",listOf(LockedKey(0,"WAIT",false),LockedKey(5,"HAZARD",true)),1000))
        apply(LockedEvent.Link(1,3,4))
    }.content)
    @Test fun notificationIsLowSilentPublicOngoingAndUsesStableChannelWithNativeFallback() {
        val built=OnAirNotification(context).build(model(),ref)
        val channel=context.getSystemService(NotificationManager::class.java).getNotificationChannel("on-air")
        assertEquals(NotificationManager.IMPORTANCE_LOW,channel.importance);assertNull(channel.sound);assertFalse(channel.shouldVibrate())
        assertEquals(Notification.VISIBILITY_PUBLIC,built.visibility)
        assertTrue(built.flags and Notification.FLAG_ONGOING_EVENT!=0);assertTrue(built.flags and Notification.FLAG_ONLY_ALERT_ONCE!=0)
        assertNotNull(built.smallIcon);assertNotNull(built.contentIntent);assertEquals("NORTH LOOP",built.extras.getCharSequence(Notification.EXTRA_TITLE))
    }
    @Test fun realRemoteViewsBindTextDescriptionsAndOnlyAllowedClickTargets() {
        val built=OnAirNotification(context).build(model(),ref)
        val root=built.bigContentView.apply(context,FrameLayout(context))
        assertEquals("NORTH LOOP",root.findViewById<TextView>(R.id.notification_title).text.toString())
        assertEquals("3 MEMBERS",root.findViewById<TextView>(R.id.notification_members).text.toString())
        assertEquals("TALK",root.findViewById<TextView>(R.id.notification_talk).text.toString())
        assertEquals("HAZARD",root.findViewById<TextView>(R.id.notification_urgent).text.toString())
        assertTrue(root.findViewById<View>(R.id.notification_talk).performClick())
        val ended=model().copy(ongoing=false,actions=emptyList())
        val hidden=OnAirNotification(context).build(ended,null).bigContentView.apply(context,FrameLayout(context))
        for(id in listOf(R.id.notification_talk,R.id.notification_urgent,R.id.notification_other)){
            val button=hidden.findViewById<View>(id);assertEquals(View.GONE,button.visibility);assertFalse(button.performClick())
        }
    }
    @Test fun compactLayoutMeasuresAt48DpAndNoActionWithoutLiveSession() {
        val built=OnAirNotification(context).build(model(),null)
        val root=built.contentView.apply(context,FrameLayout(context))
        val width=(320*context.resources.displayMetrics.density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
        assertTrue(root.measuredHeight<=48*context.resources.displayMetrics.density)
        val big=built.bigContentView.apply(context,FrameLayout(context))
        assertEquals(View.GONE,big.findViewById<View>(R.id.notification_actions).visibility)
    }
    private fun cases():List<Pair<String,NotificationModel>> {
        fun state()=LockedTalkState().apply {
            apply(LockedEvent.OnAir("BLE",listOf(LockedKey(0,"STOPPING",false),LockedKey(5,"HAZARD",true)),1000))
            apply(LockedEvent.Link(1,3,4));apply(LockedEvent.Announced)
        }
        fun board(name:String,event:LockedEvent?=null):Pair<String,NotificationModel> {
            val state=state();if(event is LockedEvent.TalkEnded)state.apply(LockedEvent.TalkBegan(1000));if(event!=null)state.apply(event)
            return name to NotificationModel.from("NORTH LOOP",state.content,formatClock={"12:04"})
        }
        val delivered=state().apply{apply(LockedEvent.PresetSent(1u,"STOPPING",false,3,3,2000));apply(LockedEvent.Delivery(1u,1,3))}
        return listOf(board("idle"),board("talking",LockedEvent.TalkBegan(2000)),board("sending",LockedEvent.TalkEnded(2500)),
            board("received",LockedEvent.ReceivedClip("ALICE",2.1,2000)),board("urgent",LockedEvent.ReceivedPreset("ALICE","HAZARD",true,false,2000)),
            board("caught_up",LockedEvent.ReceivedPreset("ALICE","STOPPING",false,true,2000)),board("no_members",LockedEvent.Link(0,0,0)),
            board("needs_unlock",LockedEvent.NeedsUnlock(2000)),board("mic_standby",LockedEvent.Mic(LockedMic.Standby)),
            board("not_delivered",LockedEvent.PresetSent(1u,"STOPPING",false,0,3,2000)),
            "delivery" to NotificationModel.from("NORTH LOOP",delivered.content,formatClock={"12:04"}),
            board("ended",LockedEvent.Ended("ALICE",2000)),board("left",LockedEvent.Ended(null,2000)),
            "asleep" to NotificationModel.from("NORTH LOOP",state().content,StaleObservation(1000,32000),formatClock={"12:04"}))
    }
    private fun render(view:View,widthDp:Int,maxHeightDp:Int,name:String,host:Context=context) {
        val density=host.resources.displayMetrics.density
        val width=(widthDp*density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
        view.layout(0,0,view.measuredWidth,view.measuredHeight)
        val directory=File(System.getProperty("a7.shots")?:"/tmp/a7-notification-shots");directory.mkdirs()
        val bitmap=Bitmap.createBitmap(view.measuredWidth,view.measuredHeight,Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File(directory,name+".png").outputStream().use{assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}
        bitmap.recycle()
        assertTrue("$name exceeds system custom-view budget: ${view.measuredHeight/density}",view.measuredHeight<=maxHeightDp*density)
    }
    private fun matrix(palette:String) {
        for((name,model) in cases()) {
            val built=OnAirNotification(context).build(model,if(model.ongoing)ref else null)
            render(built.contentView.apply(context,FrameLayout(context)),320,48,"n1_${name}_${palette}_small")
            render(built.bigContentView.apply(context,FrameLayout(context)),320,252,"n1_${name}_${palette}_big")
        }
    }
    @Test @Config(qualifiers="notnight") fun nativeBoardMatrixLight()=matrix("light")
    @Test @Config(qualifiers="night") fun nativeBoardMatrixDark()=matrix("dark")
    @Test @Config(qualifiers="night",fontScale=2f) fun nativeFontTwoFitsRealCompactAndExpandedBudgets() {
        val state=LockedTalkState().apply {
            apply(LockedEvent.OnAir("BLE",listOf(LockedKey(0,"WAIT AT CROSSING",false),LockedKey(5,"URGENT HAZARD",true)),1000))
            apply(LockedEvent.Link(1,3,4));apply(LockedEvent.Mic(LockedMic.Standby))
            apply(LockedEvent.ReceivedPreset("ALPHA NORTH GUIDE","WAIT AT CROSSING",false,true,2000))
        }
        val large=NotificationModel.from("NORTH RIDGE LONG WAY HOME",state.content,formatClock={"12:04"})
        val built=OnAirNotification(context).build(large,ref)
        val compact=built.contentView.apply(context,FrameLayout(context))
        render(compact,320,48,"n1_font2_dark_small")
        for(id in listOf(R.id.notification_title,R.id.notification_members,R.id.notification_lcd)) {
            val text=compact.findViewById<TextView>(id)
            assertTrue("glyphs clipped: $id",text.baseline+text.paint.fontMetricsInt.descent<=text.height-text.paddingBottom)
        }
        val expanded=built.bigContentView.apply(context,FrameLayout(context))
        render(expanded,320,252,"n1_font2_dark_big")
        for(id in listOf(R.id.notification_talk,R.id.notification_urgent,R.id.notification_other)) {
            val key=expanded.findViewById<TextView>(id)
            assertTrue("Action label clipped",key.layout.lineCount<=key.maxLines)
            assertTrue("Action glyphs clipped",key.paddingTop+key.layout.getLineBaseline(key.layout.lineCount-1)+key.paint.fontMetricsInt.descent<=key.height-key.paddingBottom)
        }
    }

}
