package com.beprajwal.entercom.app.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.loop.PastLoop
import com.beprajwal.entercom.loop.PastReason
import com.beprajwal.entercom.ui.*

@Composable
fun EndLoopConfirmScreen(loop: Loop, onEnd: () -> Unit, onKeep: () -> Unit, error: String? = null) {
    ScreenScaffold(header = { LoopHeader("END LOOP", onKeep) }, actions = {
        PlateButton("END LOOP", onEnd, Modifier.testTag("confirm-end"), PlateVariant.Urgent, enabled = loop.isStarter)
        PlateButton("KEEP IT", onKeep, Modifier.testTag("keep-loop"))
    }) {
        RadioText("END ${loop.name} FOR EVERYONE?", style = FieldRadioType.operator(24, bold = true, tracking = 3f))
        LoopReadout("PHONES THAT HEAR THE END DELETE THEIR KEY.", "THIS PHONE STAYS ON AIR FOR 30 S.",
            "PHONES OUT OF RANGE MAY STILL KEEP THE LOOP.", "${loop.name} MOVES TO PAST.", "THIS CAN'T BE UNDONE.")
        error?.let { LoopReadout(it) }
    }
}

@Composable
fun LoopEndedScreen(past: PastLoop, error: String?, onMyLoops: () -> Unit) {
    ScreenScaffold(centered = true, actions = {
        PlateButton("OK · MY LOOPS", onMyLoops, Modifier.testTag("ended-my-loops"), PlateVariant.Primary)
    }) {
        RadioText("${past.name} HAS ENDED", style = FieldRadioType.operator(26, bold = true, tracking = 3f))
        val starter = (past.reason as? PastReason.EndedBy)?.name ?: past.starterName ?: "THE STARTER"
        LoopReadout("${loopTime(past.endedAtMillis)} ENDED BY $starter", "IT'S NOW UNDER PAST")
        if (error?.startsWith("KEY NOT DELETED") != true) LoopReadout("KEY DELETED")
        error?.let { LoopReadout(it) }
    }
}

@Composable
fun LeaveLoopConfirmScreen(name: String, onLeave: () -> Unit, onCancel: () -> Unit, error: String? = null) {
    ScreenScaffold(header = { LoopHeader("LEAVE LOOP", onCancel) }, actions = {
        PlateButton("LEAVE LOOP", onLeave, Modifier.testTag("confirm-leave"), PlateVariant.Outline)
        PlateButton("CANCEL", onCancel, Modifier.testTag("cancel-leave"))
    }) {
        error?.let { LoopReadout(it) }
        RadioText("LEAVE $name?", style = FieldRadioType.operator(24, bold = true, tracking = 3f))
        LoopReadout("THIS DEVICE FORGETS THE LOOP'S KEY.", "THE OTHER MEMBERS KEEP TALKING.", "TO COME BACK, ASK FOR AN INVITE.")
    }
}

@Composable
fun RemovePastConfirmScreen(name: String, onRemove: () -> Unit, onCancel: () -> Unit, deletionPending: Boolean = false, error: String? = null) {
    ScreenScaffold(header = { LoopHeader("REMOVE HISTORY", onCancel) }, actions = {
        PlateButton("REMOVE FROM HISTORY", onRemove, Modifier.testTag("confirm-remove"), PlateVariant.Outline)
        PlateButton("CANCEL", onCancel, Modifier.testTag("cancel-remove"))
    }) {
        error?.let { LoopReadout(it) }
        RadioText("REMOVE $name?", style = FieldRadioType.operator(24, bold = true, tracking = 3f))
        LoopReadout("ONLY THIS HISTORY RECORD GOES.", if (deletionPending) "KEY DELETION STILL NEEDS STORAGE RECOVERY." else "THE LOOP'S KEY WAS ALREADY DELETED.",
            "AN ENDED LOOP STILL CANNOT BE JOINED.")
    }
}

/** Loop instructions and recovery errors remain readable with enlarged text. */
@Composable
internal fun LoopReadout(vararg lines: String) {
    LCDReadout(lines.map { LcdLine(it) }, maxLinesEach = Int.MAX_VALUE)
}
