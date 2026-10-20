package com.beprajwal.entercom.app.screens

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.app.loop.CodeSession
import com.beprajwal.entercom.app.loop.PairingState
import com.beprajwal.entercom.app.qr.InviteQr
import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.ui.*
import kotlin.math.ceil

@Composable
fun InviteScreen(loop: Loop, pairing: PairingState, nowMillis: Long, onBack: () -> Unit, onCopy: () -> Unit,
    onNewCode: () -> Unit, onStartTalking: () -> Unit, modifier: Modifier = Modifier, pairingUnavailable: Boolean = false,
) {
    val modules = remember(loop) {InviteQr.modules(loop)}
    val session = pairing.codeSession
    val joined = if(pairing.joinedCount==0) "0 JOINED · WAITING" else "${pairing.joinedCount} JOINED" +
        pairing.visitJoiners.takeIf {it.isNotEmpty()}?.joinToString(", ", " · ") {it.name}.orEmpty()
    ScreenScaffold(modifier, scrolls=false, header={LoopHeader(loop.name,onBack,subtitle="SCAN TO JOIN · OR TYPE THE CODE")}, actions={
        Row(horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
            LCDReadout(listOf(LcdLine(joined)), Modifier.weight(1f), maxLinesEach=3)
            Column(Modifier.width(if(session?.isSpent==true) 128.dp else 96.dp), verticalArrangement=Arrangement.spacedBy(8.dp)) {
                PlateButton("COPY",onCopy,Modifier.testTag("invite-copy"))
                if(session?.isSpent==true || pairingUnavailable) PlateButton("NEW CODE",onNewCode,Modifier.testTag("invite-new-code"))
            }
        }
        PlateButton("START TALKING",onStartTalking,Modifier.testTag("invite-talk"),variant=PlateVariant.Primary)
    }) {
        QRPlate(modules, Modifier.weight(1f).fillMaxWidth().testTag("invite-paper"), code=session?.code?.grouped,
            status=if(pairingUnavailable) "PAIRING UNAVAILABLE · QR AND COPY STILL WORK" else inviteStatus(session,nowMillis),
            description="Loop invite QR code · ${loop.template.id.displayName}")
    }
}

private fun inviteStatus(session: CodeSession?, nowMillis: Long): String = when(session?.state) {
    null, CodeSession.State.PREPARING -> "STARTING PAIRING…"
    CodeSession.State.OPEN -> {
        val left=ceil((session.expiresAtMillis-nowMillis).coerceAtLeast(0).toDouble()/1000).toInt()
        "CODE VALID ${left/60}:${(left%60).toString().padStart(2,'0')} · ONE USE"
    }
    CodeSession.State.USED -> "CODE USED · NEW CODE FOR THE NEXT"
    CodeSession.State.LOCKED -> "CODE LOCKED · TOO MANY TRIES"
    CodeSession.State.EXPIRED -> "CODE EXPIRED"
}
