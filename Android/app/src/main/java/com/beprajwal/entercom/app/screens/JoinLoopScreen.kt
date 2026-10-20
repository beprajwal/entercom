package com.beprajwal.entercom.app.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.app.loop.JoinPhase
import com.beprajwal.entercom.app.loop.Strings
import com.beprajwal.entercom.ui.*

/** Presentation only. The caller owns permission, CameraX binding and the unconfirmed invite. */
@Composable
fun JoinLoopScreen(input: String, phase: JoinPhase, cameraEnabled: Boolean, onInputChange: (String) -> Unit,
    onJoin: (String) -> Unit, onStop: () -> Unit, onConfirm: () -> Unit, onCancel: () -> Unit, onBack: () -> Unit,
    onTurnOnCamera: () -> Unit, onCameraSettings: () -> Unit, modifier: Modifier = Modifier,
    cameraNeedsSettings: Boolean = false, cameraFeed: @Composable BoxScope.() -> Unit = {},
) {
    if(phase is JoinPhase.Confirm) {
        ScreenScaffold(modifier, header={LoopHeader("JOIN THIS LOOP",onBack)}, actions={
            PlateButton("JOIN",onConfirm,Modifier.testTag("join-confirm"),variant=PlateVariant.Primary)
            PlateButton("CANCEL",onCancel,Modifier.testTag("join-cancel"))
        }) {
            LCDReadout(listOf(LcdLine(phase.preview.confirmPrompt)),maxLinesEach=Int.MAX_VALUE)
            RadioText("KEYS FOR THIS LOOP",Modifier.fillMaxWidth(),style=FieldRadioType.section,color=FieldRadio.colors.ink,minScale=0.6f)
            KeyPreviewGrid(phase.preview.keyLabels.map {KeyLabel(it,it==phase.preview.urgentLabel)}, Modifier.semantics {contentDescription="Urgent key: ${phase.preview.urgentLabel}"})
        }
        return
    }
    val c=FieldRadio.colors
    val note="Stay near the person who started the loop — the code pairs over the radio."
    val status=when(phase) {
        JoinPhase.Idle -> null
        JoinPhase.Searching -> "SEARCHING FOR LOOP"
        JoinPhase.Found -> Strings.CHECKING_CODE
        JoinPhase.Busy -> Strings.BUSY_RETRYING
        JoinPhase.Saving -> "SAVING LOOP…"
        is JoinPhase.Failed -> phase.message
        is JoinPhase.Confirm -> null
    }
    val cameraOff: @Composable () -> Unit = {
        LCDReadout("CAMERA OFF",if(cameraNeedsSettings) "ALLOW IT IN SETTINGS, OR TYPE THE CODE" else "TURN IT ON, OR TYPE THE CODE")
        PlateButton("TURN ON CAMERA",onTurnOnCamera,Modifier.testTag("camera-turn-on"))
        if(cameraNeedsSettings) PlateButton("OPEN SETTINGS",onCameraSettings,Modifier.testTag("camera-settings"))
    }
    val bottomInsets=WindowInsets.navigationBars.union(WindowInsets.ime).only(WindowInsetsSides.Bottom)
    val density=LocalDensity.current
    BoxWithConstraints(modifier.fillMaxSize().background(c.surface).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal+WindowInsetsSides.Top))) {
        val compact=density.fontScale > 1.5f || maxHeight-with(density) {bottomInsets.getBottom(this).toDp()} < 600.dp
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().padding(horizontal=24.dp,vertical=16.dp)) {LoopHeader("JOIN BY QR",onBack)}
            if(compact) {
                // Keyboard/large text: the explanatory content scrolls; STOP, entry and JOIN stay pinned.
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=24.dp,vertical=12.dp),
                    verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    if(status!=null) LCDReadout(status,modifier=Modifier.testTag("join-status"))
                    RadioText(note,style=FieldRadioType.machine(12),color=c.inkMuted)
                    if(cameraEnabled) Viewfinder(Modifier.height(240.dp),showTarget=!phase.isWorking,feed=cameraFeed)
                    else cameraOff()
                }
            } else Viewfinder(Modifier.weight(1f).testTag("join-viewfinder"), showTarget=cameraEnabled && !phase.isWorking) {
                if(cameraEnabled) cameraFeed()
                else Column(Modifier.fillMaxSize().padding(horizontal=24.dp,vertical=20.dp),verticalArrangement=Arrangement.spacedBy(10.dp,Alignment.CenterVertically)) {cameraOff()}
            }
            Column(Modifier.fillMaxWidth().background(c.surface).windowInsetsPadding(bottomInsets)
                .padding(start=24.dp,end=24.dp,top=if(compact) 8.dp else 20.dp,bottom=if(compact) 16.dp else 32.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                if(status!=null) {
                    if(!compact) LCDReadout(status,modifier=Modifier.testTag("join-status"))
                    PlateButton("STOP",onStop,Modifier.testTag("join-stop"))
                }
                RadioText("OR TYPE THE CODE",Modifier.fillMaxWidth(),style=FieldRadioType.section,color=c.ink,minScale=0.6f)
                Row(horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.Top) {
                    LCDField(input,onInputChange,Modifier.weight(1f).testTag("join-input"),placeholder="XXXX-XXXX-XXXX",label="Code or invite URL",enabled=!phase.isWorking)
                    PlateButton("JOIN",{onJoin(input)},Modifier.width(96.dp).testTag("join-submit"),variant=PlateVariant.Primary,enabled=input.isNotBlank() && !phase.isWorking)
                }
                if(!compact) RadioText(note,style=FieldRadioType.machine(12),color=c.inkMuted)
            }
        }
    }
}
