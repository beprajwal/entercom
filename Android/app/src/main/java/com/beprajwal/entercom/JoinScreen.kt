package com.beprajwal.entercom

import androidx.compose.runtime.Composable
import com.beprajwal.entercom.ui.*

/** Debug A3 entry point, using the same field-radio controls as Talk. */
@Composable
fun JoinScreen(
    callSign: String,
    onCallSign: (String) -> Unit,
    invite: String,
    onInvite: (String) -> Unit,
    nodeId: String,
    error: String?,
    onJoin: () -> Unit,
    onNewNode: () -> Unit,
    ready: Boolean,
) {
    ScreenScaffold(
        header = { ScreenHeader("ENTERCOM", subtitle = "JOIN A LOOP · A3") },
        actions = {
            PlateButton("JOIN · ON AIR", onClick = onJoin, variant = PlateVariant.Primary, enabled = ready)
        },
    ) {
        SectionLabel("CALL SIGN")
        LCDField(callSign, onCallSign, label = "Call sign")
        SectionLabel("INVITE")
        LCDField(invite, onInvite, placeholder = "PASTE entercom://join/…", label = "Invite")
        if (error != null) LCDReadout(listOf(LcdLine(error, urgent = true)))
        RadioText("NODE $nodeId", style = FieldRadioType.machine(12), color = FieldRadio.colors.inkMuted)
        LinkButton("NEW NODE ID", onClick = onNewNode)
    }
}
