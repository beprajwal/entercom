package com.beprajwal.entercom.notification

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.beprajwal.entercom.MainActivity
import com.beprajwal.entercom.OnAirService
import com.beprajwal.entercom.locked.*

/** Identity is public process-session metadata, never loop identity/key material or durable state. */
object NotificationActions {
    const val ACTION="com.beprajwal.entercom.LOCKED_ACTION"
    fun intent(context:Context,request:ActionRequest):Intent {
        val command=when(request.action){LockedAction.ToggleTalk->"talk";LockedAction.StopTalk->"stop";LockedAction.Urgent->"urgent";is LockedAction.Preset->"preset"}
        val uri=Uri.Builder().scheme("entercom-action").authority("surface")
            .appendPath(request.session.key.value).appendPath(request.session.generation.toString())
            .appendPath(request.source.name).appendPath(command).apply {
                (request.action as? LockedAction.Preset)?.key?.let{appendQueryParameter("label",it.label);appendQueryParameter("urgent",if(it.urgent)"1" else "0")}
            }.build()
        return Intent(context,OnAirService::class.java).setAction(ACTION).setData(uri)
    }
    fun parse(intent:Intent?):ActionRequest? {
        if(intent?.action!=ACTION)return null
        val uri=intent.data?:return null
        if(uri.scheme!="entercom-action"||uri.host!="surface"||uri.fragment!=null)return null
        val parts=uri.pathSegments
        if(parts.size!=4||parts[0].isBlank()||parts[0].length>256)return null
        val generation=parts[1].toLongOrNull()?.takeIf{it>0}?:return null
        val source=ActionSource.entries.firstOrNull{it.name==parts[2]}?:return null
        val command=when(parts[3]){
            "talk"->LockedAction.ToggleTalk
            "stop"->LockedAction.StopTalk
            "urgent"->LockedAction.Urgent
            "preset"->{
                if(uri.queryParameterNames!=setOf("label","urgent"))return null
                val label=uri.getQueryParameters("label").singleOrNull()?.takeIf{it.isNotBlank()&&it.length<=256}?:return null
                val urgent=when(uri.getQueryParameters("urgent").singleOrNull()){"1"->true;"0"->false;else->return null}
                LockedAction.Preset(KeyRef(label,urgent))
            }
            else->return null
        }
        if(command !is LockedAction.Preset&&uri.query!=null)return null
        return ActionRequest(SessionRef(SessionKey(parts[0]),generation),command,source)
    }
    fun pending(context:Context,request:ActionRequest):PendingIntent {
        val intent=intent(context,request)
        return PendingIntent.getForegroundService(context,intent.data.toString().hashCode(),intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
    fun activityIntent(context:Context):Intent=Intent(context,MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        .setData(Uri.Builder().scheme("entercom-surface").authority("activity").appendPath("talk").build())
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    fun openActivity(context:Context):PendingIntent=PendingIntent.getActivity(context,0,activityIntent(context),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}
