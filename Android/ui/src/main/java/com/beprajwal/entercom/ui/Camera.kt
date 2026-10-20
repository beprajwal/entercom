package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Faint horizontal scan lines over the viewfinder (iOS `ScanLines`): 2 dp at
 * 12 % black every 4 dp. Fills its bounds; draw it over the camera preview.
 */
@Composable
fun ScanLines(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().clearAndSetSemantics { }.scanLines())
}

/**
 * Tan corner brackets framing where to hold the QR (iOS `CornerBrackets`):
 * [stroke] wide, square ends, arms [armFraction] of the side.
 */
@Composable
fun CornerBrackets(
    modifier: Modifier = Modifier,
    color: Color = FieldRadio.colors.primary,
    stroke: Dp = 6.dp,
    armFraction: Float = 0.18f,
) {
    Spacer(
        modifier
            .clearAndSetSemantics { }
            .drawWithCache {
                val w = size.width
                val h = size.height
                val arm = minOf(w, h) * armFraction
                val path = Path().apply {
                    moveTo(0f, arm); lineTo(0f, 0f); lineTo(arm, 0f)
                    moveTo(w - arm, 0f); lineTo(w, 0f); lineTo(w, arm)
                    moveTo(w, h - arm); lineTo(w, h); lineTo(w - arm, h)
                    moveTo(arm, h); lineTo(0f, h); lineTo(0f, h - arm)
                }
                val style = Stroke(stroke.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter)
                onDrawBehind { drawPath(path, color, style = style) }
            },
    )
}

/** The 250 dp scan target: [CornerBrackets] and the orange 3 dp scan line across the middle. */
@Composable
fun ScanTarget(modifier: Modifier = Modifier, side: Dp = 250.dp) {
    val c = FieldRadio.colors
    Box(modifier.size(side), contentAlignment = Alignment.Center) {
        CornerBrackets(Modifier.fillMaxSize())
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(3.dp).background(c.urgent))
    }
}

/**
 * The full viewfinder (L4): LCD glass ground, [feed] (the camera preview or a
 * prompt), scan lines, the centred [ScanTarget] when [showTarget], and the
 * [hint] strip on glass 24 dp in from the bottom.
 */
@Composable
fun Viewfinder(
    modifier: Modifier = Modifier,
    showTarget: Boolean = true,
    hint: String = "POINT AT A LOOP CODE",
    feed: @Composable BoxScope.() -> Unit = {},
) {
    val c = FieldRadio.colors
    Box(modifier.fillMaxSize().background(c.lcdGlass).clipToBounds()) {
        feed()
        ScanLines()
        if (showTarget) ScanTarget(Modifier.align(Alignment.Center))
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .padding(24.dp)
                .fillMaxWidth()
                .background(c.lcdGlass)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            RadioText(hint, style = FieldRadioType.lcd, color = c.lcdText, maxLines = 1)
        }
    }
}
