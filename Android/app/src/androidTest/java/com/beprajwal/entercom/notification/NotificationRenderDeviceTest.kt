package com.beprajwal.entercom.notification

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.beprajwal.entercom.R
import com.beprajwal.entercom.locked.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Compiled engineering probe; posting success is not a lock-screen visibility/device signoff claim. */
@RunWith(AndroidJUnit4::class)
@Suppress("DEPRECATION") // Inspect framework RemoteViews supplied by supported notification builder methods.
class NotificationRenderDeviceTest {
    @Test fun realFrameworkAppliesPostsAndCancelsCustomNotification() {
        val instrumentation=InstrumentationRegistry.getInstrumentation();val context=instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName,Manifest.permission.POST_NOTIFICATIONS)
        val state=LockedTalkState().apply {
            apply(LockedEvent.OnAir("BLE",listOf(LockedKey(0,"WAIT",false),LockedKey(5,"HAZARD",true)),1000))
            apply(LockedEvent.Link(1,3,4))
        }
        val model=NotificationModel.from("NOTIFICATION PROBE",state.content)
        val notification=OnAirNotification(context).build(model,SessionRef(SessionKey("device-probe"),1))
        instrumentation.runOnMainSync {
            val compact=notification.contentView.apply(context,FrameLayout(context))
            compact.measure(View.MeasureSpec.makeMeasureSpec(context.resources.displayMetrics.widthPixels,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
            assertEquals((48*context.resources.displayMetrics.density).toInt(),compact.measuredHeight)
            val expanded=notification.bigContentView.apply(context,FrameLayout(context))
            assertEquals("NOTIFICATION PROBE",expanded.findViewById<TextView>(R.id.notification_title).text.toString())
        }
        val manager=context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assumeTrue("User notification/channel blocking is not a renderer failure",manager.areNotificationsEnabled()&&manager.getNotificationChannel(OnAirNotification.CHANNEL_ID).importance!=NotificationManager.IMPORTANCE_NONE)
        try {manager.notify(9001,notification);assertTrue(manager.activeNotifications.any{it.id==9001})}
        finally {manager.cancel(9001)}
    }
}
