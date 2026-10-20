package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Small caps label above a section ("LOOP NAME", "APPEARANCE"): Chakra 13
 * SemiBold +3, with an optional [tag] plate after it (BETA, NEW).
 */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, tag: String? = null) {
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioText(text, style = FieldRadioType.section, color = FieldRadio.colors.ink, maxLines = 1)
        if (tag != null) PlateTag(tag)
    }
}

/** Tags a [SectionLabel] or [RockerRow] can carry. */
object Tags {
    const val BETA = "BETA"
    const val NEW = "NEW"
}

/**
 * A flat header plate (BACK, LOOPS): key fill, chamfer 8, no depth; 64 × 44
 * at the design size, growing with large fonts rather than clipping. The
 * touch target is at least 48 dp tall around the 44 dp plate. Content is
 * centred in Chakra 13 bold +1.
 */
@Composable
fun HeaderPlate(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    width: Dp = 64.dp,
    content: @Composable () -> Unit,
) {
    val c = FieldRadio.colors
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val shape = Chamfer(8.dp)
    Box(
        modifier
            .defaultMinSize(minHeight = Spacing.minTouch)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
            .then(if (contentDescription != null) Modifier.semantics { this.contentDescription = contentDescription } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .focusOutline(focused, shape, c.ink)
                .defaultMinSize(width, Spacing.headerPlate)
                .background(c.key, shape)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            ProvideRadioTextStyle(FieldRadioType.back.copy(color = c.ink)) { content() }
        }
    }
}

/**
 * Title row (iOS `ScreenHeader`): an optional 64 × 44 back plate, the title in
 * Chakra 20 bold +4 (shrinks to 60 % before it truncates), an optional Mono 12
 * subtitle, and an optional [trailing] slot.
 */
@Composable
fun ScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    backLabel: String = "BACK",
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val c = FieldRadio.colors
    Row(
        modifier.fillMaxWidth().defaultMinSize(minHeight = Spacing.headerPlate),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            HeaderPlate(
                onClick = onBack,
                contentDescription = if (backLabel == "BACK") "Back" else backLabel.lowercase().replaceFirstChar { it.uppercase() },
            ) { RadioText(backLabel, maxLines = 1) }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            RadioText(title, style = FieldRadioType.title, color = c.ink, minScale = 0.6f)
            if (subtitle != null) RadioText(subtitle, style = FieldRadioType.subtitle, color = c.inkMuted, maxLines = 1)
        }
        trailing?.invoke(this)
    }
}

/** The settings gear (the board's glyph): a toothed ring around a hub. */
@Composable
fun GearGlyph(modifier: Modifier = Modifier, color: Color = FieldRadio.colors.ink, size: Dp = 24.dp) {
    Spacer(
        modifier
            .size(size)
            .clearAndSetSemantics { }
            .drawWithCache {
                val u = this.size.minDimension / 24f
                val centre = Offset(this.size.width / 2, this.size.height / 2)
                val teeth = Stroke(width = 3.6f * u, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.2f * u, 3.24f * u)))
                // The hub: a disc of radius 6.6 with a 2.6 hole, drawn as a ring.
                val hub = Stroke(width = 4f * u)
                onDrawBehind {
                    drawCircle(color, radius = 8.2f * u, center = centre, style = teeth)
                    drawCircle(color, radius = 4.6f * u, center = centre, style = hub)
                }
            },
    )
}
