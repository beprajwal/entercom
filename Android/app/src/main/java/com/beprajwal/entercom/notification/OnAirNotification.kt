package com.beprajwal.entercom.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import com.beprajwal.entercom.R
import com.beprajwal.entercom.locked.*

/** Framework decoration owns the app/status mark; only the content uses Field Radio colors. */
class OnAirNotification(private val context:Context) {
    fun build(model:NotificationModel,session:SessionRef?,ongoing:Boolean=model.ongoing):Notification {
        val manager=context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID,"ON AIR",NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null,null);enableVibration(false)
        })
        return Notification.Builder(context,CHANNEL_ID).setSmallIcon(R.drawable.ic_entercom_status)
            .setColor(context.getColor(R.color.notification_urgent)).setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(ongoing).setOnlyAlertOnce(true).setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentTitle(model.title).setContentText(model.lcd).setContentIntent(NotificationActions.openActivity(context))
            .setCustomContentView(views(model,session,false)).setCustomBigContentView(views(model,session,true))
            .setStyle(Notification.DecoratedCustomViewStyle()).build()
    }
    private fun views(model:NotificationModel,session:SessionRef?,big:Boolean):RemoteViews =
        RemoteViews(context.packageName,if(big)R.layout.on_air_notification_big else R.layout.on_air_notification_small).apply {
            setContentDescription(R.id.notification_root,context.getString(R.string.notification_open)+", "+model.title)
            setTextViewText(R.id.notification_title,model.title);setContentDescription(R.id.notification_title,model.title)
            setTextViewText(R.id.notification_members,model.members)
            setTextViewText(R.id.notification_bars,"▮".repeat(model.bars)+"▯".repeat(4-model.bars))
            setContentDescription(R.id.notification_bars,"${model.bars} of 4 signal bars")
            setTextViewText(R.id.notification_lcd,model.lcd);setContentDescription(R.id.notification_lcd,model.lcdDescription)
            setTextColor(R.id.notification_lcd,context.getColor(if(model.tone==LockedTone.Urgent)R.color.notification_urgent else R.color.notification_lcd_ink))
            if(!big)fitCompact(this)
            if(big){
                val largeText=context.resources.configuration.fontScale>1.3f
                // Preserve full text scale and action labels inside the system's expanded budget.
                // Context remains available in native descriptions when a title/LCD line ellipsizes.
                setTextViewText(R.id.notification_subtitle,model.subtitle+if(largeText&&model.micTag!=null)" · ${model.micTag}" else "")
                setTextViewText(R.id.notification_mic,model.micTag.orEmpty())
                setViewVisibility(R.id.notification_mic,if(model.micTag==null||largeText)View.GONE else View.VISIBLE)
                if(largeText){
                    val density=context.resources.displayMetrics.density
                    setViewPadding(R.id.notification_root,(8*density).toInt(),(6*density).toInt(),(8*density).toInt(),(6*density).toInt())
                    setInt(R.id.notification_title,"setMaxLines",1)
                    setInt(R.id.notification_lcd,"setMaxLines",2)
                    val padding=(6*context.resources.displayMetrics.density).toInt()
                    setViewPadding(R.id.notification_lcd,padding,0,padding,0)
                }
                val actions=if(session==null||!model.ongoing)emptyList() else model.actions
                setViewVisibility(R.id.notification_actions,if(actions.isEmpty())View.GONE else View.VISIBLE)
                for((index,id) in listOf(R.id.notification_talk,R.id.notification_urgent,R.id.notification_other).withIndex()){
                    val spec=actions.getOrNull(index)
                    setViewVisibility(id,if(spec==null)View.GONE else View.VISIBLE)
                    if(spec!=null){
                        setTextViewText(id,spec.label);setContentDescription(id,if(spec.opensActivity)"Open Entercom to talk" else spec.label)
                        setInt(id,"setBackgroundColor",context.getColor(if(spec.urgent)R.color.notification_urgent else if(index==0)R.color.notification_primary else R.color.notification_key))
                        setTextColor(id,if(spec.urgent)context.getColor(R.color.notification_urgent_ink) else if(index==0)android.graphics.Color.rgb(39,46,33) else context.getColor(R.color.notification_ink))
                        val action=spec.action
                        val pending=if(spec.opensActivity)NotificationActions.openActivity(context)
                            else action?.let{NotificationActions.pending(context,ActionRequest(session!!,it,ActionSource.Notification))}
                        if(pending!=null)setOnClickPendingIntent(id,pending)
                    }
                }
            }
        }
    /** A collapsed custom view has only 48 dp. Honor requested scaling until a 24 dp row's
     * actual font metrics no longer fit; expanded content retains the full system font scale. */
    private fun fitCompact(views:RemoteViews){
        val metrics=context.resources.displayMetrics
        val requested=TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,11f,metrics)
        val available=(22*metrics.density).toInt()
        for((id,typeface) in listOf(R.id.notification_title to Typeface.DEFAULT_BOLD,
            R.id.notification_members to Typeface.DEFAULT,R.id.notification_bars to Typeface.DEFAULT,
            R.id.notification_lcd to Typeface.MONOSPACE)){
            val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply{this.typeface=typeface;textSize=requested}
            val size=fitCompactTextSize(requested,available){value->
                paint.textSize=value
                paint.fontMetricsInt.descent-paint.fontMetricsInt.ascent
            }
            views.setTextViewTextSize(id,TypedValue.COMPLEX_UNIT_PX,size)
        }
        views.setViewPadding(R.id.notification_lcd,(4*metrics.density).toInt(),0,(4*metrics.density).toInt(),0)
    }
    companion object {const val CHANNEL_ID="on-air";const val NOTIFICATION_ID=1}
}

/** Font providers (including legacy host graphics) need not change their integer metrics.
 * Fit work is strictly bounded; never spin the service owner on a presentation calculation. */
internal fun fitCompactTextSize(requested:Float,available:Int,measure:(Float)->Int):Float {
    require(requested>0&&available>0)
    var size=requested
    var height=measure(size)
    repeat(4){
        if(height<=available)return size
        val next=(size*available/height-.5f).coerceIn(minOf(1f,requested),size)
        if(next>=size)return size
        val measured=measure(next)
        size=next
        if(measured>=height)return size
        height=measured
    }
    return size
}
