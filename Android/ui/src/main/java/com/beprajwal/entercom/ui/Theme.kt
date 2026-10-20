package com.beprajwal.entercom.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * "Field Radio" tokens: the exact `Theme.swift` pairs (light / dark). Dark is
 * the night chassis, light the daylight theme. Signal orange means act-now and
 * appears nowhere else.
 */
@Immutable
data class FieldRadioColors(
    /** Screen ground. */
    val surface: Color,
    /** Roster plates, inset panels, key shadow base. */
    val panel: Color,
    /** The 4 dp base edge under a pressable plate: always darker than the key. */
    val keyEdge: Color,
    /** Idle keys, SET. */
    val key: Color,
    /** Text on surface, panels and keys. */
    val ink: Color,
    /** Secondary text on panels ("NO MEMBERS"); 4.5:1 on `panel`. */
    val inkMuted: Color,
    /** Primary action / selected option plate (tan) and its ink. */
    val primary: Color,
    val primaryInk: Color,
    /** Hold-to-talk plate at rest and its ink. */
    val pttFill: Color,
    val pttInk: Color,
    /** Urgent only: hazard key, ON AIR, lost member. */
    val urgent: Color,
    val urgentInk: Color,
    /** The QR / code plate: printed paper in both modes. */
    val paper: Color,
    val paperInk: Color,
    /** Hardware readout: identical in both modes except its bezel. */
    val lcdGlass: Color,
    val lcdText: Color,
    val lcdUrgent: Color,
    val lcdBorder: Color,
    /** Signal-age segments on a member plate. */
    val signalFresh: Color,
    val signalStale: Color,
    val signalLost: Color,
    val signalUnfilled: Color,
    /** `·N` hop badge on a member plate. */
    val hopBadge: Color,
    val isDark: Boolean,
)

private fun rgb(hex: Long) = Color(0xFF000000 or hex)

val LightFieldRadio = FieldRadioColors(
    surface = rgb(0xE6DFC8),
    panel = rgb(0xD6CEB4),
    keyEdge = rgb(0xA39B80),
    key = rgb(0xC9C1A6),
    ink = rgb(0x272E21),
    inkMuted = rgb(0x55584A),
    primary = rgb(0xCF9B3A),
    primaryInk = rgb(0x272E21),
    pttFill = rgb(0x39422F),
    pttInk = rgb(0xE6DFC8),
    urgent = rgb(0xBF4F24),
    urgentInk = rgb(0xFFFFFF),
    paper = rgb(0xE6DFC8),
    paperInk = rgb(0x272E21),
    lcdGlass = rgb(0x181510),
    lcdText = rgb(0xE2A83D),
    lcdUrgent = rgb(0xBF4F24),
    lcdBorder = rgb(0x4C5740),
    signalFresh = rgb(0x3F6B30),
    signalStale = rgb(0x9A6F1E),
    signalLost = rgb(0xBF4F24),
    signalUnfilled = rgb(0xBDB59A),
    hopBadge = rgb(0x6E5119),
    isDark = false,
)

val DarkFieldRadio = FieldRadioColors(
    surface = rgb(0x39422F),
    panel = rgb(0x272E21),
    keyEdge = rgb(0x272E21),
    key = rgb(0x4C5740),
    ink = rgb(0xE6DFC8),
    inkMuted = rgb(0x9A9885),
    primary = rgb(0xCF9B3A),
    primaryInk = rgb(0x272E21),
    pttFill = rgb(0xCF9B3A),
    pttInk = rgb(0x272E21),
    urgent = rgb(0xBF4F24),
    urgentInk = rgb(0xE6DFC8),
    paper = rgb(0xE6DFC8),
    paperInk = rgb(0x272E21),
    lcdGlass = rgb(0x181510),
    lcdText = rgb(0xE2A83D),
    lcdUrgent = rgb(0xBF4F24),
    lcdBorder = rgb(0x272E21),
    signalFresh = rgb(0x7BB069),
    signalStale = rgb(0xCF9B3A),
    signalLost = rgb(0xBF4F24),
    signalUnfilled = rgb(0x39422F),
    hopBadge = rgb(0xE2A83D),
    isDark = true,
)

/** System / Light / Dark, as in Settings › APPEARANCE. */
enum class Appearance {
    System, Light, Dark;

    val label: String get() = name.uppercase()
}

internal val LocalFieldRadioColors = staticCompositionLocalOf { DarkFieldRadio }

/** Entry point to the tokens inside [FieldRadioTheme]. */
object FieldRadio {
    val colors: FieldRadioColors
        @Composable @ReadOnlyComposable get() = LocalFieldRadioColors.current
    val type: FieldRadioType get() = FieldRadioType
    val spacing: Spacing get() = Spacing
}

/** Resolves [appearance] (System follows the phone) to a palette. */
@Composable
fun colorsFor(appearance: Appearance): FieldRadioColors = when (appearance) {
    Appearance.System -> if (isSystemInDarkTheme()) DarkFieldRadio else LightFieldRadio
    Appearance.Light -> LightFieldRadio
    Appearance.Dark -> DarkFieldRadio
}

/**
 * Provides the Field Radio palette, the operator text style and LCD-amber
 * text selection to [content].
 */
@Composable
fun FieldRadioTheme(appearance: Appearance = Appearance.System, content: @Composable () -> Unit) {
    val colors = colorsFor(appearance)
    CompositionLocalProvider(
        LocalFieldRadioColors provides colors,
        LocalRadioTextStyle provides FieldRadioType.operator(15).copy(color = colors.ink),
        LocalTextSelectionColors provides TextSelectionColors(
            handleColor = colors.lcdText,
            backgroundColor = colors.lcdText.copy(alpha = 0.35f),
        ),
        content = content,
    )
}
