package com.beprajwal.entercom.notification

import com.beprajwal.entercom.locked.*
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Both timestamps use the caller's monotonic observation clock; no polling or freshness is invented here. */
data class StaleObservation(val lastObservedMillis:Long,val nowMillis:Long,val maxAgeMillis:Long=30_000) {
    val stale:Boolean get()=nowMillis-lastObservedMillis>=maxAgeMillis
}
data class NotificationActionSpec(val label:String,val action:LockedAction?=null,val opensActivity:Boolean=false,val urgent:Boolean=false)
data class NotificationModel(
    val title:String,val subtitle:String,val members:String,val bars:Int,val lcd:String,val lcdDescription:String,
    val micTag:String?,val tone:LockedTone,val actions:List<NotificationActionSpec>,val ongoing:Boolean,
) {
    companion object {
        private val clock=DateTimeFormatter.ofPattern("HH:mm",Locale.ROOT).withZone(ZoneOffset.UTC)
        fun from(loopName:String,content:OnAirContent,stale:StaleObservation?=null,
                 formatClock:(Long)->String={clock.format(Instant.ofEpochMilli(it))}):NotificationModel {
            val ended=content.mode==LockedMode.Ended
            val asleep=!ended&&stale?.stale==true
            val title=if(ended)if(content.endedBy==null)"YOU LEFT $loopName" else "$loopName HAS ENDED" else loopName
            val members=when(content.members){0->"NO MEMBERS";1->"1 MEMBER";else->"${content.members} MEMBERS"}
            val mic=if(content.mode==LockedMode.Talking||ended||asleep)null else when(content.mic){LockedMic.Off->null;LockedMic.Standby->"MIC STANDBY";LockedMic.Wake->"WAKE ON"}
            val subtitle=when {
                asleep->content.line?.let{"LAST ${formatClock(it.atMillis)}"}?:"OPEN ENTERCOM"
                content.mode==LockedMode.Talking->"TAP TO STOP · SENDS AT 10 S"
                else->"RADIO ${content.radio}"
            }
            val lcd=when {
                ended->{ val at=content.endedAtMillis?.let{" · ${formatClock(it)}"}.orEmpty()
                    content.endedBy?.let{"ENDED BY $it$at"}?:"YOU LEFT$at · IN PAST LOOPS" }
                asleep->"ENTERCOM ASLEEP · OPEN TO RESUME"
                content.mode==LockedMode.Sending->"SENDING · ${String.format(Locale.ROOT,"%.1f",content.sendingSeconds?:0.0)} S CLIP"
                content.mode==LockedMode.NoMembers&&content.line==null->"NO MEMBERS"
                content.mode==LockedMode.Talking->"TALKING · TAP TO STOP"
                else->content.line?.let{(if(it.stamped)"${formatClock(it.atMillis)} " else "")+it.text}?:"ON AIR"
            }
            val tone=content.line?.tone?:LockedTone.Normal
            val described=Regex("✓(\\d+)/(\\d+)").replace(lcd){"${it.groupValues[1]} of ${it.groupValues[2]} members acknowledged"}
            val description=(if(tone==LockedTone.Urgent)"Urgent, " else "")+described
            val actions=if(ended||asleep||(content.members<=0&&content.controls!=LockedControls.StopOnly))emptyList() else when(content.controls){
                LockedControls.StopOnly->listOf(NotificationActionSpec("STOP",LockedAction.StopTalk))
                LockedControls.None,LockedControls.Dimmed->emptyList()
                LockedControls.All,LockedControls.TalkOpensApp->buildList {
                    add(if(content.controls==LockedControls.TalkOpensApp)NotificationActionSpec("TALK",opensActivity=true)
                        else NotificationActionSpec("TALK",LockedAction.ToggleTalk))
                    if(content.members>0) for(key in content.keys.sortedByDescending{it.urgent}.take(2))
                        add(NotificationActionSpec(key.label,LockedAction.Preset(KeyRef(key.label,key.urgent)),urgent=key.urgent))
                }
            }
            return NotificationModel(title,subtitle,members,if(asleep||ended)0 else content.bars.coerceIn(0,4),lcd,description,mic,tone,actions,!ended)
        }
    }
}
