package com.beprajwal.entercom.app.navigation

import com.beprajwal.entercom.app.loop.*
import com.beprajwal.entercom.core.Hex
import com.beprajwal.entercom.loop.LoopId
import com.beprajwal.entercom.loop.LoopLibrary

/** Navigation Compose saves only these public route names and loop IDs. */
object LoopRoutes {
    val patterns = listOf("no-loop","start","invite","join","talk","my-loops","loop/{id}","end","ended/{id}",
        "past/{id}","keys","settings","leave/{id}","remove/{id}")
    fun encode(route: LoopRoute): String = when(route) {
        LoopRoute.NoLoop->"no-loop";LoopRoute.Start->"start";LoopRoute.Invite->"invite";LoopRoute.Join->"join"
        LoopRoute.Talk->"talk";LoopRoute.MyLoops->"my-loops";LoopRoute.EndConfirm->"end";LoopRoute.EditKeys->"keys"
        LoopRoute.Settings->"settings"
        is LoopRoute.LoopDetail->"loop/${route.loopId.hex}"
        is LoopRoute.Ended->"ended/${route.loopId.hex}"
        is LoopRoute.Past->"past/${route.loopId.hex}"
        is LoopRoute.LeaveConfirm->"leave/${route.loopId.hex}"
        is LoopRoute.RemovePast->"remove/${route.loopId.hex}"
    }
    fun decode(value: String, library: LoopLibrary): LoopRoute {
        val pieces=value.split('/')
        val id=pieces.getOrNull(1)?.takeIf{it.length==32}?.let(Hex::decode)?.let(LoopId::of)
        val route=when(value){
            "no-loop"->LoopRoute.NoLoop;"start"->LoopRoute.Start;"invite"->LoopRoute.Invite;"join"->LoopRoute.Join
            "talk"->LoopRoute.Talk;"my-loops"->LoopRoute.MyLoops;"end"->LoopRoute.EndConfirm;"keys"->LoopRoute.EditKeys;"settings"->LoopRoute.Settings
            else->if(pieces.size==2&&id!=null)when(pieces[0]){
                "loop"->LoopRoute.LoopDetail(id);"past"->LoopRoute.Past(id);"ended"->LoopRoute.Ended(id)
                "leave"->LoopRoute.LeaveConfirm(id);"remove"->LoopRoute.RemovePast(id);else->LoopRoute.MyLoops
            }else LoopRoute.MyLoops
        }
        return route.validated(library)
    }
}
