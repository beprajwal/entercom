package com.beprajwal.entercom.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/** Chakra Petch SemiBold / Bold: the operator voice (headlines, keys, body). */
val ChakraPetch = FontFamily(
    Font(R.font.chakra_petch_semibold, FontWeight.SemiBold),
    Font(R.font.chakra_petch_bold, FontWeight.Bold),
)

/** Fragment Mono Regular: the machine voice (LCD traffic, data readouts). */
val FragmentMono = FontFamily(Font(R.font.fragment_mono_regular, FontWeight.Normal))

/**
 * iOS tracking in points, as em of the font size: the same at the design
 * size, and it shrinks with the text when a label autosizes to fit.
 */
private fun tracking(points: Float, size: Int) = (points / size).em

/**
 * The type scale. Line height is the font's own (as on iOS). Sizes and tracking are the iOS points (`Theme.operatorFont`,
 * `.tracking`), one pt = one sp.
 */
object FieldRadioType {
    /** `Theme.operatorFont(size, bold:)`: SemiBold, or Bold. */
    fun operator(size: Int, bold: Boolean = false, tracking: Float = 0f): TextStyle = TextStyle(
        fontFamily = ChakraPetch,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.SemiBold,
        fontSize = size.sp,
        letterSpacing = tracking(tracking, size),
    )

    /** `Theme.machineFont(size)`. */
    fun machine(size: Int, tracking: Float = 0f): TextStyle = TextStyle(
        fontFamily = FragmentMono,
        fontWeight = FontWeight.Normal,
        fontSize = size.sp,
        letterSpacing = tracking(tracking, size),
    )

    /** Plate label: Chakra 17 bold +3 (PlateButtonStyle). */
    val plate = operator(17, bold = true, tracking = 3f)
    /** Hold-to-talk plate: Chakra 24 bold +5. */
    val ptt = operator(24, bold = true, tracking = 5f)
    /** Screen title: Chakra 20 bold +4 (ScreenHeader). */
    val title = operator(20, bold = true, tracking = 4f)
    /** Header subtitle and data captions: Mono 12. */
    val subtitle = machine(12)
    /** Back plate word: Chakra 13 bold +1. */
    val back = operator(13, bold = true, tracking = 1f)
    /** SectionLabel: Chakra 13 SemiBold +3. */
    val section = operator(13, tracking = 3f)
    /** PlateTag (BETA, NEW, STARTER): Chakra 10 bold +1. */
    val tag = operator(10, bold = true, tracking = 1f)
    /** LCD readout lines: Mono 14 on the boards' 1.35 line pitch. */
    val lcd = machine(14).copy(
        lineHeight = 1.35.em,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    )
    /** LCD field entry: Mono 17. */
    val field = machine(17)
    /** RockerRow title: Chakra 16 bold. */
    val rowTitle = operator(16, bold = true)
    /** RockerRow caption: Chakra 12 SemiBold. */
    val caption = operator(12)
    /** Member plate call sign: Chakra 15 SemiBold +2. */
    val callSign = operator(15, tracking = 2f)
    /** LinkButton: Chakra 15 SemiBold +3, underlined. */
    val link = operator(15, tracking = 3f).copy(textDecoration = TextDecoration.Underline)
}

/** The spacing scale (iOS points as dp). */
object Spacing {
    /** Screen side padding and scaffold content padding. */
    val gutter: Dp = 16.dp
    /** Gap between stacked blocks on a screen. */
    val stack: Dp = 14.dp
    /** Gap between actions in the bottom band. */
    val actions: Dp = 12.dp
    /** Gap between keys in a key grid. */
    val keyGap: Dp = 10.dp
    /** Gap between member plates. */
    val rosterGap: Dp = 8.dp
    /** Minimum height of anything pressable (glove target). */
    val target: Dp = 64.dp
    /** Smallest touch target for a control drawn smaller (the 44 dp header plates). */
    val minTouch: Dp = 48.dp
    /** Header plates (BACK, LOOPS). */
    val headerPlate: Dp = 44.dp
    /** How far a plate travels when pressed, and its base edge. */
    val depth: Dp = 4.dp
    /** LCD bezel. */
    val lcdBorder: Dp = 3.dp
    /** Scaffold content is capped at this width (tablets, landscape). */
    val maxContentWidth: Dp = 640.dp
}

internal val LocalRadioTextStyle = compositionLocalOf { FieldRadioType.operator(15) }

/** The text style the enclosing component set (a plate's label style and ink). */
val currentRadioTextStyle: TextStyle
    @Composable get() = LocalRadioTextStyle.current

/** Runs [content] with [style] merged over the current radio text style. */
@Composable
fun ProvideRadioTextStyle(style: TextStyle, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalRadioTextStyle provides LocalRadioTextStyle.current.merge(style), content = content)
}

/**
 * Text in the current radio style (a plate's label voice and ink unless
 * [style] or [color] say otherwise). [minScale] shrinks a single line to fit,
 * like SwiftUI's `minimumScaleFactor`.
 */
@Composable
fun RadioText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = TextStyle.Default,
    color: Color = Color.Unspecified,
    textAlign: TextAlign? = null,
    maxLines: Int = Int.MAX_VALUE,
    minScale: Float? = null,
) {
    val merged = currentRadioTextStyle.merge(style).let {
        var s = it
        if (color != Color.Unspecified) s = s.copy(color = color)
        if (textAlign != null) s = s.copy(textAlign = textAlign)
        s
    }
    val size: TextUnit = merged.fontSize
    BasicText(
        text = text,
        modifier = modifier,
        style = merged,
        maxLines = if (minScale != null) 1 else maxLines,
        softWrap = minScale == null && maxLines != 1,
        overflow = if (maxLines == Int.MAX_VALUE && minScale == null) TextOverflow.Clip else TextOverflow.Ellipsis,
        autoSize = if (minScale != null && size.isSp) {
            TextAutoSize.StepBased(minFontSize = (size.value * minScale).sp, maxFontSize = size, stepSize = 0.5.sp)
        } else {
            null
        },
    )
}
