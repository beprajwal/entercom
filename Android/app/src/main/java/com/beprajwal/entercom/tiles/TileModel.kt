package com.beprajwal.entercom.tiles

import com.beprajwal.entercom.background.BackgroundPhase
import com.beprajwal.entercom.locked.*
import kotlin.math.ceil

enum class SurfaceTileState { Unavailable, Inactive, Active }
data class TileModel(val label:String,val subtitle:String,val state:SurfaceTileState,
    val action:LockedAction?=null,val opensActivity:Boolean=false) {
    val description:String get()="$label, $subtitle"
    companion object {
        private fun absent(surface:LockedSurfaceState,label:String)=TileModel(label,
            if(surface.background.phase==BackgroundPhase.Restoring)"RESTORING" else "NO LOOP",SurfaceTileState.Unavailable)
        fun talk(surface:LockedSurfaceState,nowMillis:Long,nowElapsedMillis:Long?=null):TileModel {
            if(surface.session==null)return absent(surface,"TALK")
            val content=surface.content
            if(content.mode==LockedMode.Talking){
                val actualStart=surface.talkStartedAtElapsedMillis
                val remaining=if(actualStart!=null&&nowElapsedMillis!=null)actualStart+10_000-nowElapsedMillis
                    else content.talkUntilMillis?.minus(nowMillis)
                val left=remaining?.let{ceil(it.coerceAtLeast(0)/1000.0).toLong()}
                return TileModel("ON AIR",left?.let{"$it S LEFT"}?:"TAP TO SEND",SurfaceTileState.Active,LockedAction.StopTalk)
            }
            if(content.mode==LockedMode.Sending)return TileModel("TALK","SENDING",SurfaceTileState.Unavailable)
            if(content.members<=0)return TileModel("TALK","NO MEMBERS",SurfaceTileState.Unavailable)
            if(!surface.eligibility.canCutLocked)return TileModel("TALK","UNLOCK TO TALK",SurfaceTileState.Inactive,opensActivity=true)
            return TileModel("TALK",surface.loopName.orEmpty(),SurfaceTileState.Inactive,LockedAction.ToggleTalk)
        }
        fun urgent(surface:LockedSurfaceState,nowMillis:Long):TileModel {
            if(surface.session==null)return absent(surface,"URGENT KEY")
            val key=surface.allKeys.firstOrNull{it.urgent}?:return TileModel("URGENT KEY","NO URGENT KEY",SurfaceTileState.Unavailable)
            val pressed=surface.pressed?.takeIf{it.index==key.index&&it.untilMillis>nowMillis}
            if(surface.content.mode==LockedMode.Talking||surface.content.mode==LockedMode.Sending)
                return TileModel(key.label,if(surface.content.mode==LockedMode.Sending)"SENDING" else "TALKING",SurfaceTileState.Unavailable)
            if(surface.content.members<=0)return TileModel(key.label,pressed?.value?:"NO MEMBERS",SurfaceTileState.Unavailable)
            return TileModel(key.label,pressed?.value?:surface.loopName.orEmpty(),
                if(pressed!=null)SurfaceTileState.Active else SurfaceTileState.Inactive,LockedAction.Urgent)
        }
    }
}
