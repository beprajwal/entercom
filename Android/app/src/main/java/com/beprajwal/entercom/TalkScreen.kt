package com.beprajwal.entercom

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.ui.*

/** Catalog T1 geometry, populated by the service's single traffic snapshot. */
@Composable
fun TalkScreen(loop: Loop, state: TalkState, onKey: (KeyLabel) -> Unit,
    @Suppress("UNUSED_PARAMETER") onOffAir: () -> Unit, onLoops: () -> Unit = {}, onLoopDetail: () -> Unit = {},
    onSettings: () -> Unit = {}, canSend: Boolean = true) {
    val c = FieldRadio.colors
    Column(
        Modifier.fillMaxSize().background(c.surface)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(Spacing.stack),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            HeaderPlate(onClick = onLoops, modifier = Modifier.heightIn(min = 64.dp).testTag("talk-loops"), contentDescription = "My loops") {
                RadioText("LOOPS", style = FieldRadioType.operator(12, bold = true, tracking = 1f), maxLines = 1)
            }
            Column(Modifier.weight(1f).heightIn(min = 64.dp).testTag("talk-loop-detail").semantics { contentDescription = "Loop details" }.clickable(role = Role.Button, onClick = onLoopDetail), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                RadioText(loop.name, style = FieldRadioType.title, color = c.ink, minScale = 0.6f)
                RadioText(loop.template.id.displayName, style = FieldRadioType.subtitle, color = c.inkMuted, maxLines = 1)
            }
            HeaderPlate(onClick = onSettings, modifier = Modifier.heightIn(min = 64.dp).testTag("talk-settings"), contentDescription = "Settings") {
                RadioText("SET", style = FieldRadioType.operator(12, bold = true, tracking = 1f), maxLines = 1)
            }
        }
        MemberStrip(state.members)
        LCDReadout(state.lines, fill = true, modifier = Modifier.weight(1f))
        KeyPlateGrid(loop.template.keys.map { KeyLabel(it.label, it.urgent) }, onKey = onKey, enabled = canSend)
        PttPlate(PttState.Disabled("VOICE UNAVAILABLE"), onPress = {}, onRelease = {})
    }
}
