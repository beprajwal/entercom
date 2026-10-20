package com.beprajwal.entercom.app.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.core.RosterEntry
import com.beprajwal.entercom.core.Text
import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.ui.*

@Composable
fun LoopDetailScreen(loop: Loop, roster: List<RosterEntry>, nowSeconds: Double,
    onBack: () -> Unit, onEdit: () -> Unit, onInvite: () -> Unit, onLeave: () -> Unit, onEnd: () -> Unit,
    error: String? = null) {
    val c = FieldRadio.colors
    val starter = loop.starter
    val started = starter?.let { "STARTED BY ${if (loop.isStarter) "YOU" else Text.uppercased(it.name)} · ${loopDate(it.startedAtMillis.toLong())}" } ?: "NO STARTER ON RECORD"
    ScreenScaffold(header = { LoopHeader(loop.name, onBack, subtitle = started) }, actions = {
        PlateButton("INVITE · SHOW CODE", onInvite, Modifier.testTag("invite-loop"), PlateVariant.Primary)
        PlateButton("LEAVE LOOP", onLeave, Modifier.testTag("leave-loop"), PlateVariant.Outline)
        if (loop.isStarter) PlateButton("END LOOP FOR EVERYONE", onEnd, Modifier.testTag("end-everyone"), PlateVariant.Urgent)
        else RadioText(starter?.let { "Only ${Text.uppercased(it.name)}, who started it, can end this loop for everyone." }
            ?: "This loop has no starter on record, so nobody can end it for everyone. You can leave it.",
            style = FieldRadioType.operator(14), color = c.inkMuted)
    }) {
        error?.let { LoopReadout(it) }
        SectionLabel("TEMPLATE · ${loop.template.id.displayName}")
        KeyPreviewGrid(loop.template.keys.map { KeyLabel(it.label, it.urgent) })
        PlateButton("EDIT KEYS", onEdit, Modifier.testTag("edit-keys"))
        SectionLabel("MEMBERS · ${roster.size}")
        if (roster.isEmpty()) Box(Modifier.fillMaxWidth().heightIn(min = 64.dp).background(c.panel, Chamfer(6.dp)).padding(12.dp)) {
            RadioText("NO MEMBERS HEARD YET", style = FieldRadioType.operator(15, tracking = 3f), color = c.inkMuted)
        }
        for (entry in roster) {
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).background(c.panel, Chamfer(6.dp)).padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioText(Text.uppercased(entry.name ?: "…"), Modifier.weight(1f), style = FieldRadioType.operator(16, bold = true, tracking = 2f), maxLines = 1)
                        if (entry.nodeId == starter?.nodeId) PlateTag("STARTER")
                    }
                    val age = (nowSeconds - entry.lastHeard).coerceAtLeast(0.0).toInt()
                    val heard = if (age < 60) "$age S" else "${age / 60} MIN"
                    val route = if (entry.hops <= 1) "DIRECT" else "${entry.hops} HOPS"
                    RadioText("$route · HEARD $heard AGO", style = FieldRadioType.machine(12), color = if (entry.hops > 1) c.hopBadge else c.inkMuted)
                }
                SignalBars(entry.segments(nowSeconds))
            }
        }
    }
}
