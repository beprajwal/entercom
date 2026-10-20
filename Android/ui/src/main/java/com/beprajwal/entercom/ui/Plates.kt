package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.floor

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
 * [focused] draws the focus ring around the face.
 */
@Composable
internal fun PlateSurface(
    pressed: Boolean,
    variant: PlateVariant,
    modifier: Modifier = Modifier,
    focused: Boolean = false,
    colors: PlateColors = plateColors(variant),
    cut: Dp = 10.dp,
    minHeight: Dp = Spacing.target,
    depth: Dp = Spacing.depth,
    textStyle: TextStyle = FieldRadioType.plate,
    content: @Composable () -> Unit,
) {
    val edge = FieldRadio.colors.keyEdge
    val urgent = FieldRadio.colors.urgent
    val ring = FieldRadio.colors.ink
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
                    Modifier.drawWithCache {
                        val base = shape.createOutline(size, layoutDirection, this)
                        val drop = depth.toPx()
                        onDrawBehind { translate(top = drop) { drawOutline(base, edge) } }
                    }
                },
            )
            .offset { IntOffset(0, if (pressed) depth.roundToPx() else 0) }
            .focusOutline(focused, shape, ring)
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

/** A plate whose press behaviour (click, select) the caller puts on [modifier], reporting to [source]. */
@Composable
private fun InteractivePlate(
    source: MutableInteractionSource,
    modifier: Modifier,
    variant: PlateVariant,
    enabled: Boolean,
    cut: Dp,
    minHeight: Dp,
    textStyle: TextStyle,
    contentDescription: String?,
    content: @Composable RowScope.() -> Unit,
) {
    val pressed by source.collectIsPressedAsState()
    val focused by source.collectIsFocusedAsState()
    PlateSurface(
        pressed = pressed && enabled,
        focused = focused,
        variant = variant,
        cut = cut,
        minHeight = minHeight,
        textStyle = textStyle,
        modifier = modifier
            .alpha(if (enabled) 1f else DisabledAlpha)
            .then(if (contentDescription != null) Modifier.semantics { this.contentDescription = contentDescription } else Modifier),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

/**
 * Physical key (iOS `PlateButtonStyle`): 64 dp minimum, Chakra 17 bold +3,
 * a 4 dp darker base edge that the face travels onto when pressed. Disabled
 * plates sit at 45 %. Fills the width it is given. Give icon-only plates a
 * [contentDescription] (the gear: "Settings").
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
    contentDescription: String? = null,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    InteractivePlate(
        source = source,
        modifier = modifier.clickable(interactionSource = source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        variant = variant,
        enabled = enabled,
        cut = cut,
        minHeight = minHeight,
        textStyle = textStyle,
        contentDescription = contentDescription,
        content = content,
    )
}

/** Label sizes a plate may shrink to before it truncates (large font scales). */
internal const val PlateLabelMinScale = 0.4f

/** A [PlateButton] with a one-line caps label that shrinks to fit. */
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
    PlateButton(onClick, modifier, variant, enabled, cut, minHeight, textStyle, null, interactionSource) {
        RadioText(text, textAlign = TextAlign.Center, minScale = PlateLabelMinScale)
    }
}

/**
 * One option of a picker (APPEARANCE, template): tan when [selected]. A radio
 * button to accessibility; put the options in a `Modifier.selectableGroup()`
 * row ([OptionRow] does).
 */
@Composable
fun OptionPlate(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    InteractivePlate(
        source = source,
        modifier = modifier.selectable(
            selected = selected,
            interactionSource = source,
            indication = null,
            enabled = enabled,
            role = Role.RadioButton,
            onClick = onClick,
        ),
        variant = if (selected) PlateVariant.Primary else PlateVariant.Neutral,
        enabled = enabled,
        cut = 10.dp,
        minHeight = Spacing.target,
        textStyle = FieldRadioType.plate,
        contentDescription = null,
    ) {
        RadioText(text, textAlign = TextAlign.Center, minScale = PlateLabelMinScale)
    }
}

/** What the hold-to-talk plate shows. */
sealed interface PttState {
    /** HOLD TO TALK (or [label]) on the PTT plate. */
    data class Idle(val label: String = "HOLD TO TALK") : PttState
    /** Nobody to talk to: [label] at 45 %. */
    data class Disabled(val label: String = "NO MEMBERS") : PttState
    /** Recording: orange, seconds left on the [cap] and a shrinking bar. */
    data class OnAir(val remaining: Float, val cap: Float = 10f) : PttState
}

/** Accessibility words for the PTT plate. */
object PttSpeech {
    const val START = "Start talking"
    const val STOP = "Stop talking"
    const val CANCEL = "Cancel talking"

    /** "On air, 7 seconds left" (whole seconds, rounded down). */
    fun onAir(remaining: Float): String {
        val s = floor(remaining.coerceAtLeast(0f)).toInt()
        return "On air, $s ${if (s == 1) "second" else "seconds"} left"
    }
}

/**
 * The hold-to-talk plate (iOS `PTTPlate`): 112 dp, chamfer 16, Chakra 24 bold
 * +5. [onPress] fires on touch down and [onRelease] once every finger has
 * lifted, wherever it slid to (as iOS). A hold that is interrupted (the plate
 * is disabled or leaves the screen) calls [onCancel], which defaults to [onRelease]
 * for existing callers. A recorder can abandon a canceled hold without sending it.
 *
 * For TalkBack and switch access the plate is a toggle: the first activation
 * (or the "Start talking" action) presses, the second ("Stop talking")
 * releases; its state reads "On air, 7 seconds left".
 */
@Composable
fun PttPlate(
    state: PttState,
    onPress: () -> Unit,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
    interactionSource: MutableInteractionSource? = null,
    onCancel: () -> Unit = onRelease,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val focused by source.collectIsFocusedAsState()
    val enabled = state !is PttState.Disabled
    val press by rememberUpdatedState(onPress)
    val release by rememberUpdatedState(onRelease)
    val cancelPress by rememberUpdatedState(onCancel)
    val c = FieldRadio.colors
    val onAir = state is PttState.OnAir
    val colors = if (onAir) PlateColors(c.urgent, c.urgentInk) else PlateColors(c.pttFill, c.pttInk)
    val label = when (state) {
        is PttState.Idle -> state.label
        is PttState.Disabled -> state.label
        is PttState.OnAir -> "ON AIR"
    }

    // The accessibility toggle: held from "Start talking" until "Stop talking".
    val held = remember { mutableStateOf(false) }
    val sawOnAir = remember { mutableStateOf(false) }
    fun start() {
        if (!held.value && enabled) { held.value = true; press() }
    }
    fun stop() {
        if (held.value) { held.value = false; release() }
    }
    fun cancel() {
        if (held.value) { held.value = false; cancelPress() }
    }
    LaunchedEffect(enabled, onAir) {
        when {
            !enabled -> cancel()
            // The clip ended by itself (10 s cap): nothing left to stop.
            onAir -> sawOnAir.value = true
            sawOnAir.value -> { sawOnAir.value = false; held.value = false }
        }
    }
    DisposableEffect(Unit) {
        onDispose { cancel() }
    }

    PlateSurface(
        pressed = (pressed || held.value) && enabled,
        focused = focused,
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
                if (state is PttState.OnAir) stateDescription = PttSpeech.onAir(state.remaining)
                val toggle = if (held.value) PttSpeech.STOP else PttSpeech.START
                onClick(label = toggle) {
                    if (held.value) stop() else start()
                    true
                }
                if (enabled) {
                    customActions = if(held.value) listOf(
                        CustomAccessibilityAction(PttSpeech.STOP) { stop(); true },
                        CustomAccessibilityAction(PttSpeech.CANCEL) { cancel(); true },
                    ) else listOf(CustomAccessibilityAction(PttSpeech.START) { start(); true })
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val interaction = PressInteraction.Press(down.position)
                    // tryEmit: a MutableInteractionSource buffers, so this never drops.
                    source.tryEmit(interaction)
                    start()
                    var lifted = false
                    try {
                        // Held until every finger is up, even off the plate or under a
                        // consuming parent (iOS: DragGesture(minimumDistance: 0)).
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.changes.none { it.pressed }) {
                                // Compose marks synthetic ACTION_CANCEL changes consumed.
                                lifted = event.changes.none { it.isConsumed }
                                break
                            }
                        }
                    } finally {
                        // Also on cancellation: disabled mid-hold, or the plate left composition.
                        source.tryEmit(if (lifted) PressInteraction.Release(interaction) else PressInteraction.Cancel(interaction))
                        if (lifted) stop() else cancel()
                    }
                }
            },
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            RadioText(label, textAlign = TextAlign.Center, minScale = PlateLabelMinScale)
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
    val focused by source.collectIsFocusedAsState()
    val ink = FieldRadio.colors.ink
    Box(
        modifier
            .defaultMinSize(minHeight = Spacing.target)
            .widthIn(min = 160.dp)
            .focusOutline(focused, RectangleShape, ink)
            .alpha(if (enabled) 1f else DisabledAlpha)
            .clickable(interactionSource = source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        RadioText(text, style = FieldRadioType.link, color = ink.copy(alpha = if (pressed) 0.6f else 1f), maxLines = 1)
    }
}
