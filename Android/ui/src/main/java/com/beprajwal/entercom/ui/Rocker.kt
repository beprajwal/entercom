package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Two-state rocker (iOS `Rocker`): two 44 × 32 halves in Mono 12; the lit
 * half is the state, ON in tan, OFF in ink; a 1.5 dp keyEdge outline just
 * outside. Display only: [RockerRow] is the control.
 */
@Composable
fun Rocker(isOn: Boolean, modifier: Modifier = Modifier) {
    val c = FieldRadio.colors
    val edge = c.keyEdge
    Row(
        modifier
            .clearAndSetSemantics { }
            .drawWithContent {
                drawContent()
                val w = 1.5.dp.toPx()
                drawRect(edge, topLeft = Offset(-w / 2, -w / 2), size = Size(size.width + w, size.height + w), style = Stroke(w))
            },
    ) {
        RockerHalf("ON", lit = isOn, fill = c.primary, ink = c.primaryInk)
        RockerHalf("OFF", lit = !isOn, fill = c.ink, ink = c.surface)
    }
}

@Composable
private fun RockerHalf(text: String, lit: Boolean, fill: Color, ink: Color) {
    val c = FieldRadio.colors
    // 44 × 32 at the design size; grows with large fonts rather than clipping.
    Box(
        Modifier
            .defaultMinSize(44.dp, 32.dp)
            .background(if (lit) fill else c.surface)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        RadioText(
            text,
            // Fragment Mono ships one weight; lit halves get a synthesized bold, as on iOS.
            style = FieldRadioType.machine(12).copy(fontWeight = if (lit) FontWeight.Bold else FontWeight.Normal),
            color = if (lit) ink else c.inkMuted,
            maxLines = 1,
        )
    }
}

/**
 * A setting with an ON / OFF [Rocker] (iOS `RockerRow`; no Material switches
 * in the product): panel plate, chamfer 8, 64 dp minimum, title Chakra 16
 * bold, optional BETA tag and muted caption. The whole row toggles.
 */
@Composable
fun RockerRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    caption: String? = null,
    beta: Boolean = false,
    tracking: Float = 0f,
    enabled: Boolean = true,
) {
    val c = FieldRadio.colors
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Row(
        modifier
            .fillMaxWidth()
            .focusOutline(focused, Chamfer(8.dp), c.ink)
            .alpha(if (enabled) 1f else DisabledAlpha)
            .defaultMinSize(minHeight = Spacing.target)
            .background(c.panel, Chamfer(8.dp))
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                interactionSource = source,
                indication = null,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioText(title, style = FieldRadioType.operator(16, bold = true, tracking = tracking), color = c.ink)
                if (beta) PlateTag(Tags.BETA)
            }
            if (caption != null) RadioText(caption, style = FieldRadioType.caption, color = c.inkMuted)
        }
        Spacer(Modifier.width(12.dp))
        Rocker(checked)
    }
}

/** A row of [OptionPlate]s with 10 dp gaps (APPEARANCE: SYSTEM / LIGHT / DARK). */
@Composable
fun <T> OptionRow(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: (T) -> String = { it.toString() },
) {
    Row(modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Spacing.keyGap)) {
        for (o in options) {
            OptionPlate(label(o), selected = o == selected, onClick = { onSelect(o) }, modifier = Modifier.weight(1f))
        }
    }
}
