package com.beprajwal.entercom.app.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.loop.PastLoop
import com.beprajwal.entercom.loop.PastReason
import com.beprajwal.entercom.ui.*

@Composable
fun PastLoopScreen(past: PastLoop, onBack: () -> Unit, onStartLike: () -> Unit, onRemove: () -> Unit, error: String? = null) {
    val c = FieldRadio.colors
    val reason = when (val reason = past.reason) { PastReason.Left -> "YOU LEFT"; is PastReason.EndedBy -> "ENDED BY ${reason.name}" }
    ScreenScaffold(header = { LoopHeader(past.name, onBack, subtitle = "PAST · $reason") }, actions = {
        PlateButton("START A NEW LOOP LIKE THIS", onStartLike, Modifier.testTag("start-like-past"), PlateVariant.Primary, enabled = past.template != null)
        PlateButton("REMOVE FROM HISTORY", onRemove, Modifier.testTag("remove-history"), PlateVariant.Outline)
    }) {
        Column(Modifier.fillMaxWidth().background(c.panel, Chamfer(6.dp)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FactRow("TEMPLATE", past.templateId.displayName)
            FactRow("STARTED BY", if (past.startedByYou) "YOU" else past.starterName ?: "—")
            FactRow("JOINED", loopDate(past.joinedAtMillis))
            FactRow(if (past.reason == PastReason.Left) "LEFT" else "ENDED", loopDate(past.endedAtMillis))
        }
        if (error?.startsWith("KEY NOT DELETED") != true) LoopReadout("KEY DELETED", "CAN'T TALK ON IT")
        error?.let { LoopReadout(it) }
        SectionLabel("WHO WAS IN")
        LoopReadout(*((listOf("YOU") + past.members).distinct()).toTypedArray())
        SectionLabel("KEYS IT USED")
        KeyPreviewGrid(past.keys.map { KeyLabel(it.label, it.urgent) })
    }
}
@Composable
private fun FactRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioText(label, Modifier.weight(1f), style = FieldRadioType.machine(12), color = FieldRadio.colors.inkMuted)
        RadioText(value, Modifier.weight(1f), style = FieldRadioType.operator(15))
    }
}
