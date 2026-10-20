package com.beprajwal.entercom.app.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.app.loop.LoopState
import com.beprajwal.entercom.loop.LoopId
import com.beprajwal.entercom.loop.PastReason
import com.beprajwal.entercom.ui.*
import java.text.DateFormat
import java.util.Date

@Composable
fun MyLoopsScreen(state: LoopState, memberCount: Int, nowMillis: Long,
    onTalk: () -> Unit, onSwitch: (LoopId) -> Unit, onPast: (LoopId) -> Unit,
    onStart: () -> Unit, onJoin: () -> Unit, onBack: () -> Unit) {
    val c = FieldRadio.colors
    val library = state.library
    ScreenScaffold(header = { LoopHeader("MY LOOPS", onBack) }, actions = {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PlateButton("START A LOOP", onStart, Modifier.weight(1f).testTag("library-start"), PlateVariant.Primary)
            PlateButton("JOIN", onJoin, Modifier.weight(1f).testTag("library-join"))
        }
        RadioText("One loop on air at a time. Switching keeps the others saved.", style = FieldRadioType.operator(13), color = c.inkMuted)
    }) {
        state.error?.let { LoopReadout(it) }
        library.active?.let { active ->
            SectionLabel("ON AIR")
            Column(Modifier.fillMaxWidth().heightIn(min = 64.dp).background(c.primary, Chamfer(12.dp))
                .testTag("on-air-card").semantics { contentDescription = "Talk on ${active.loop.name}" }
                .clickable(role = Role.Button, onClick = onTalk).padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                RadioText("ON AIR", style = FieldRadioType.operator(11, bold = true, tracking = 3f), color = c.primaryInk)
                RadioText(active.loop.name, style = FieldRadioType.operator(22, bold = true, tracking = 3f), color = c.primaryInk, maxLines = 1, minScale = 0.6f)
                RadioText("${active.loop.template.id.displayName} · $memberCount ${if (memberCount == 1) "MEMBER" else "MEMBERS"} HEARD", style = FieldRadioType.machine(12), color = c.primaryInk)
            }
        }
        state.endReport?.let { LoopReadout(*it.lines(nowMillis).toTypedArray()) }
        if (state.endReport == null) state.endingUntilMillis?.let {
            val left = kotlin.math.ceil((it - nowMillis).coerceAtLeast(0).toDouble() / 1000).toInt()
            LoopReadout("LOOP ENDED · ON AIR $left S MORE", "FOR PHONES COMING IN RANGE")
        }
        val saved = library.saved.filter { it.loop.loopId != library.activeId }.sortedByDescending { it.lastOnAirMillis ?: it.joinedAtMillis }
        if (saved.isNotEmpty()) SectionLabel("SAVED")
        for (entry in saved) {
            Row(Modifier.fillMaxWidth().background(c.panel, Chamfer(6.dp)).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    RadioText(entry.loop.name, style = FieldRadioType.operator(16, bold = true, tracking = 2f), maxLines = 1)
                    val whenText = entry.lastOnAirMillis?.let { "LAST ON AIR ${loopDate(it)}" } ?: "JOINED ${loopDate(entry.joinedAtMillis)}"
                    RadioText("${entry.loop.template.id.displayName} · $whenText", style = FieldRadioType.machine(12), color = c.inkMuted)
                }
                PlateButton("SWITCH", { onSwitch(entry.loop.loopId) }, Modifier.width(108.dp).testTag("switch-${entry.loop.loopId.hex}")
                    .semantics { contentDescription = "Switch to ${entry.loop.name}" })
            }
        }
        if (library.past.isNotEmpty()) SectionLabel("PAST")
        for (past in library.past) {
            Column(Modifier.fillMaxWidth().heightIn(min = 64.dp).background(c.panel, Chamfer(6.dp))
                .testTag("past-${past.loopId.hex}").clickable(role = Role.Button) { onPast(past.loopId) }.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                RadioText(past.name, style = FieldRadioType.operator(16, tracking = 2f), color = c.inkMuted)
                val reason = when (val reason = past.reason) { PastReason.Left -> "YOU LEFT"; is PastReason.EndedBy -> "ENDED BY ${reason.name}" }
                RadioText("${past.templateId.displayName} · $reason · ${loopDate(past.endedAtMillis)}", style = FieldRadioType.machine(12), color = c.inkMuted)
            }
        }
        if (library.saved.isEmpty() && library.past.isEmpty()) LoopReadout("NO LOOPS YET")
    }
}
internal fun loopDate(millis: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(millis))
internal fun loopTime(millis: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(millis))
