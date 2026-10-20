package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** A preset key as the UI shows it: its label and whether it is the urgent one. */
@Immutable
data class KeyLabel(val label: String, val urgent: Boolean = false)

/**
 * The six preset keys (iOS `PresetGrid`): 3 per row, 64 dp plates, 10 dp
 * gaps, the urgent key in signal orange. Disabled, every key sits at 45 %.
 */
@Composable
fun KeyPlateGrid(
    keys: List<KeyLabel>,
    onKey: (KeyLabel) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    columns: Int = 3,
    gap: Dp = Spacing.keyGap,
    labelMaxLines: Int = 1,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
        for (row in keys.chunked(columns)) {
            Row(Modifier.fillMaxWidth().then(if(labelMaxLines>1)Modifier.height(IntrinsicSize.Min) else Modifier), horizontalArrangement = Arrangement.spacedBy(gap)) {
                for (key in row) {
                    if(labelMaxLines>1)PlateButton(onClick={onKey(key)},
                        modifier=Modifier.weight(1f).fillMaxHeight(),
                        variant=if(key.urgent)PlateVariant.Urgent else PlateVariant.Neutral,enabled=enabled) {
                        RadioText(key.label,Modifier.padding(vertical=8.dp),textAlign=TextAlign.Center,
                            maxLines=labelMaxLines)
                    } else PlateButton(
                        text = key.label,
                        onClick = { onKey(key) },
                        variant = if (key.urgent) PlateVariant.Urgent else PlateVariant.Neutral,
                        enabled = enabled,
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/**
 * The six keys as flat, non-pressable tags (iOS `KeyPreviewGrid`): panel
 * chamfer 6, min 40 dp, Chakra 12 bold +1; the urgent one orange. A preview,
 * not controls: no depth.
 */
@Composable
fun KeyPreviewGrid(keys: List<KeyLabel>, modifier: Modifier = Modifier) {
    val c = FieldRadio.colors
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in keys.chunked(3)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (key in row) {
                    Box(
                        Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 40.dp)
                            .background(if (key.urgent) c.urgent else c.panel, Chamfer(6.dp))
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        RadioText(
                            key.label,
                            style = FieldRadioType.operator(12, bold = true, tracking = 1f),
                            color = if (key.urgent) c.urgentInk else c.ink,
                            textAlign = TextAlign.Center,
                            minScale = 0.6f,
                        )
                    }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
