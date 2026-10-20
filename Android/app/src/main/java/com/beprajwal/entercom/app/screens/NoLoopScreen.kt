package com.beprajwal.entercom.app.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.R
import com.beprajwal.entercom.app.loop.LoopLoad
import com.beprajwal.entercom.core.Text
import com.beprajwal.entercom.ui.*

@Composable
fun NoLoopScreen(callSign: String, load: LoopLoad, savedCount: Int, hasPast: Boolean,
    onStart: () -> Unit, onJoin: () -> Unit, onMyLoops: () -> Unit, onSettings: () -> Unit, onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ScreenScaffold(modifier, centered=true, actions={
        when(load) {
            LoopLoad.Ready -> {
                if(savedCount>0 || hasPast) PlateButton("MY LOOPS · $savedCount SAVED", onMyLoops, Modifier.testTag("no-loop-library"))
                PlateButton("START A LOOP", onStart, Modifier.testTag("no-loop-start"), variant=PlateVariant.Primary)
                PlateButton("JOIN A LOOP", onJoin, Modifier.testTag("no-loop-join"))
            }
            is LoopLoad.Failed -> PlateButton("RETRY", onRetry, Modifier.testTag("storage-retry"), variant=PlateVariant.Primary)
            LoopLoad.Loading -> Unit
        }
        if(load != LoopLoad.Loading) LinkButton("SETTINGS", onSettings, Modifier.fillMaxWidth().heightIn(min=64.dp).testTag("no-loop-settings"))
    }) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment=Alignment.CenterHorizontally, verticalArrangement=Arrangement.spacedBy(14.dp)) {
            Image(painterResource(R.drawable.ic_entercom_mark), contentDescription=null, modifier=Modifier.size(88.dp))
            RadioText("ENTERCOM", style=FieldRadioType.operator(28,true,6f), color=FieldRadio.colors.ink)
            when(load) {
                LoopLoad.Ready -> LCDReadout("NO LOOP ON AIR", "CALL SIGN · ${Text.uppercased(callSign)}",
                    if(savedCount>0 || hasPast) "RADIOS OFF · SWITCH, START OR JOIN" else "RADIOS OFF · START OR JOIN A LOOP")
                LoopLoad.Loading -> LCDReadout("READING LOOPS…")
                is LoopLoad.Failed -> LCDReadout("STORAGE ERROR", "CAN'T READ THE LOOPS", load.message, "NOTHING WAS DELETED")
            }
        }
    }
}
