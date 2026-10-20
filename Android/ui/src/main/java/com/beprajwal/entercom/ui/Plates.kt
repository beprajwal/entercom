package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

/** What a plate is for, which sets its face and ink. */
enum class PlateVariant {
    /** The everyday verb and the selected option: tan. */
    Primary,
    /** Urgent only (hazard key): signal orange. */
    Urgent,
    /** Idle keys, secondary actions. */
    Neutral,
    /** The one destructive verb (LEAVE LOOP): surface face, 3 dp orange outline, no base edge. */
    Outline,
    /** Hold-to-talk at rest. */
    Ptt,
}

/** A plate's face and ink in the current palette. */
@Immutable
data class PlateColors(val fill: Color, val ink: Color)

@Composable
fun plateColors(variant: PlateVariant): PlateColors {
    val c = FieldRadio.colors
    return when (variant) {
        PlateVariant.Primary -> PlateColors(c.primary, c.primaryInk)
        PlateVariant.Urgent -> PlateColors(c.urgent, c.urgentInk)
        PlateVariant.Neutral -> PlateColors(c.key, c.ink)
        PlateVariant.Outline -> PlateColors(c.surface, c.ink)
        PlateVariant.Ptt -> PlateColors(c.pttFill, c.pttInk)
    }
}

/** Opacity of anything that cannot be pressed right now. */
const val DisabledAlpha = 0.45f

/**
 * The plate surface shared by every pressable plate: a chamfered face on a
 * darker [depth] base edge; pressed, the face travels down onto it. Takes
 * [depth] extra height below the face. The Outline variant has no base.
 */
@Composable
internal fun PlateSurface(
    pressed: Boolean,
    variant: PlateVariant,
    modifier: Modifier = Modifier,
    colors: PlateColors = plateColors(variant),
    cut: Dp = 10.dp,
    minHeight: Dp = Spacing.target,
    depth: Dp = Spacing.depth,
    textStyle: TextStyle = FieldRadioType.plate,
    content: @Composable () -> Unit,
) {
    val edge = FieldRadio.colors.keyEdge
    val urgent = FieldRadio.colors.urgent
    val shape = Chamfer(cut)
    val outline = variant == PlateVariant.Outline
    Box(
        modifier
            .padding(bottom = depth)
            .then(
                if (outline) {
                    Modifier
                } else {
                    // The base sits `depth` below the face's rest position; a pressed face covers it.
                    Modifier.drawBehind {
                        translate(top = depth.toPx()) { drawOutline(shape.createOutline(size, layoutDirection, this), edge) }
                    }
                },
            )
            .offset { IntOffset(0, if (pressed) depth.roundToPx() else 0) }
            .defaultMinSize(minHeight = minHeight)
            .then(
                if (outline) {
                    Modifier
                        .background(urgent, shape)
                        .padding(3.dp)
                        .background(colors.fill, Chamfer((cut - 1.dp).coerceAtLeast(0.dp)))
                } else {
                    Modifier.background(colors.fill, shape)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        ProvideRadioTextStyle(textStyle.copy(color = colors.ink)) { content() }
    }
}

/**
 * Physical key (iOS `PlateButtonStyle`): 64 dp minimum, Chakra 17 bold +3,
 * a 4 dp darker base edge that the face travels onto when pressed. Disabled
 * plates sit at 45 %. Fills the width it is given.
 */
@Composable
fun PlateButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: PlateVariant = PlateVariant.Neutral,
    enabled: Boolean = true,
    cut: Dp = 10.dp,
    minHeight: Dp = Spacing.target,
    textStyle: TextStyle = FieldRadioType.plate,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    PlateSurface(
        pressed = pressed && enabled,
        variant = variant,
        cut = cut,
        minHeight = minHeight,
        textStyle = textStyle,
        modifier = modifier
            .alpha(if (enabled) 1f else DisabledAlpha)
            .clickable(interactionSource = source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

/** A [PlateButton] with a one-line caps label. */
@Composable
fun PlateButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: PlateVariant = PlateVariant.Neutral,
    enabled: Boolean = true,
    cut: Dp = 10.dp,
    minHeight: Dp = Spacing.target,
    textStyle: TextStyle = FieldRadioType.plate,
    interactionSource: MutableInteractionSource? = null,
) {
    PlateButton(onClick, modifier, variant, enabled, cut, minHeight, textStyle, interactionSource) {
        RadioText(text, textAlign = TextAlign.Center, maxLines = 1, minScale = 0.7f)
    }
}

/** One option of a picker (APPEARANCE, template): tan when [selected]. */
@Composable
fun OptionPlate(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    PlateButton(
        text = text,
        onClick = onClick,
        modifier = modifier.semantics { this.selected = selected },
        variant = if (selected) PlateVariant.Primary else PlateVariant.Neutral,
        enabled = enabled,
    )
}

/** What the hold-to-talk plate shows. */
sealed interface PttState {
    /** HOLD TO TALK (or [label]) on the PTT plate. */
    data class Idle(val label: String = "HOLD TO TALK") : PttState
    /** Nobody to talk to: [label] at 45 %. */
    data class Disabled(val label: String = "NO PEERS") : PttState
    /** Recording: orange, seconds left on the [cap] and a shrinking bar. */
    data class OnAir(val remaining: Float, val cap: Float = 10f) : PttState
}

/**
 * The hold-to-talk plate (iOS `PTTPlate`): 112 dp, chamfer 16, Chakra 24 bold
 * +5. [onPress] fires on touch down and [onRelease] on lift or cancel.
 */
@Composable
fun PttPlate(
    state: PttState,
    onPress: () -> Unit,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
    interactionSource: MutableInteractionSource? = null,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val enabled = state !is PttState.Disabled
    val press by rememberUpdatedState(onPress)
    val release by rememberUpdatedState(onRelease)
    val c = FieldRadio.colors
    val onAir = state is PttState.OnAir
    val colors = if (onAir) PlateColors(c.urgent, c.urgentInk) else PlateColors(c.pttFill, c.pttInk)
    val label = when (state) {
        is PttState.Idle -> state.label
        is PttState.Disabled -> state.label
        is PttState.OnAir -> "ON AIR"
    }
    PlateSurface(
        pressed = pressed && enabled,
        variant = PlateVariant.Ptt,
        colors = colors,
        cut = 16.dp,
        minHeight = 112.dp,
        textStyle = FieldRadioType.ptt,
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else DisabledAlpha)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (!enabled) disabled()
                onClick(label = "Hold to talk") { press(); release(); true }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val interaction = PressInteraction.Press(down.position)
                    // tryEmit: a MutableInteractionSource buffers, so this never drops.
                    source.tryEmit(interaction)
                    press()
                    val up = waitForUpOrCancellation()
                    source.tryEmit(if (up != null) PressInteraction.Release(interaction) else PressInteraction.Cancel(interaction))
                    release()
                }
            },
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            RadioText(label, maxLines = 1)
            if (state is PttState.OnAir) {
                val left = state.remaining.coerceIn(0f, state.cap)
                RadioText(String.format(java.util.Locale.ROOT, "%04.1f S", left), style = FieldRadioType.machine(16))
                Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp).height(6.dp)) {
                    Box(
                        Modifier
                            .fillMaxWidth(left / state.cap)
                            .height(6.dp)
                            .background(colors.ink),
                    )
                }
            }
        }
    }
}

/**
 * A small flat tag after a label or on a row (BETA, NEW, STARTER, ON AIR):
 * not pressable. Chakra 10 bold +1 on a chamfer-3 tan plate.
 */
@Composable
fun PlateTag(
    text: String,
    modifier: Modifier = Modifier,
    fill: Color = FieldRadio.colors.primary,
    ink: Color = FieldRadio.colors.primaryInk,
) {
    Box(modifier.background(fill, Chamfer(3.dp)).padding(horizontal = 6.dp, vertical = 2.dp)) {
        RadioText(text, style = FieldRadioType.tag, color = ink, maxLines = 1)
    }
}

/**
 * A plain text control (SETTINGS on L1, SOUND CREDITS): underlined Chakra 15
 * +3, still a 64 dp target; 60 % while pressed.
 */
@Composable
fun LinkButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val ink = FieldRadio.colors.ink
    Box(
        modifier
            .defaultMinSize(minHeight = Spacing.target)
            .widthIn(min = 160.dp)
            .alpha(if (enabled) 1f else DisabledAlpha)
            .clickable(interactionSource = source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        RadioText(text, style = FieldRadioType.link, color = ink.copy(alpha = if (pressed) 0.6f else 1f), maxLines = 1)
    }
}
