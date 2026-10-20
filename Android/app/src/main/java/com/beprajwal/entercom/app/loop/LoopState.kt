package com.beprajwal.entercom.app.loop

import com.beprajwal.entercom.loop.LoopId
import com.beprajwal.entercom.loop.LoopLibrary
import com.beprajwal.entercom.loop.LoopTemplate

sealed interface LoopRoute {
    data object NoLoop : LoopRoute
    data object Start : LoopRoute
    data object Invite : LoopRoute
    data object Join : LoopRoute
    data object Talk : LoopRoute
    data object MyLoops : LoopRoute
    data class LoopDetail(val loopId: LoopId) : LoopRoute
    data object EndConfirm : LoopRoute
    data class Ended(val loopId: LoopId) : LoopRoute
    data class Past(val loopId: LoopId) : LoopRoute
    data object EditKeys : LoopRoute
    data object Settings : LoopRoute
    data class LeaveConfirm(val loopId: LoopId) : LoopRoute
    data class RemovePast(val loopId: LoopId) : LoopRoute
}
sealed interface LoopLoad {
    data object Loading : LoopLoad
    data object Ready : LoopLoad
    data class Failed(val message: String) : LoopLoad
}
data class StartDraft(val name: String, val template: LoopTemplate)
data class EndReport(val loopName: String, val msgId: ULong? = null, val heard: Int = 0, val untilMillis: Long) {
    fun lines(nowMillis: Long): List<String> {
        val remaining = maxOf(0, kotlin.math.ceil((untilMillis - nowMillis).toDouble() / 1000).toInt())
        val phones = "$heard ${if (heard == 1) "PHONE" else "PHONES"} HEARD IT"
        return when {
            remaining > 0 && heard > 0 -> listOf("$loopName ENDED · $phones", "ON AIR $remaining S MORE FOR PHONES COMING IN RANGE")
            remaining > 0 -> listOf("NOBODY HEARD THE END YET", "PHONES IN RANGE IN THE NEXT $remaining S GET IT")
            heard > 0 -> listOf("ENDED · $phones", "PHONES OUT OF RANGE STILL HAVE THE LOOP")
            else -> listOf("NOBODY HEARD THE END", "THE OTHERS STILL HAVE THE LOOP · THEY CAN LEAVE IT")
        }
    }
}
data class LoopState(
    val library: LoopLibrary = LoopLibrary(),
    val load: LoopLoad = LoopLoad.Loading,
    val route: LoopRoute = LoopRoute.NoLoop,
    val error: String? = null,
    val startDraft: StartDraft? = null,
    val endingUntilMillis: Long? = null,
    val endReport: EndReport? = null,
    val rejectedEnds: Int = 0,
)

/** Routes contain public IDs only. Missing or no-longer-active selections never expose another loop. */
fun LoopRoute.validated(library: LoopLibrary): LoopRoute = when (this) {
    is LoopRoute.LoopDetail -> if (library.activeId == loopId && library.saved(loopId) != null) this else LoopRoute.MyLoops
    is LoopRoute.LeaveConfirm -> if (library.activeId == loopId && library.saved(loopId) != null) this else LoopRoute.MyLoops
    is LoopRoute.Past -> if (library.past.any { it.loopId == loopId }) this else LoopRoute.MyLoops
    is LoopRoute.RemovePast -> if (library.past.any { it.loopId == loopId }) this else LoopRoute.MyLoops
    is LoopRoute.Ended -> if (library.past.any { it.loopId == loopId && it.wasEnded }) this else LoopRoute.MyLoops
    LoopRoute.EndConfirm -> if (library.active?.loop?.isStarter == true) this else LoopRoute.MyLoops
    LoopRoute.Invite, LoopRoute.EditKeys -> if (library.active != null) this else LoopRoute.MyLoops
    LoopRoute.Talk -> if (library.active != null) this else LoopRoute.NoLoop
    else -> this
}
