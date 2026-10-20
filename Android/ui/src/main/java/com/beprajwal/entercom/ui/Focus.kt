package com.beprajwal.entercom.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The keyboard / switch-access focus ring: a [width] stroke in [color]
 * following [shape], [gap] outside the bounds. Drawn only while [focused];
 * the path is cached per size.
 */
fun Modifier.focusOutline(
    focused: Boolean,
    shape: Shape,
    color: Color,
    width: Dp = 2.dp,
    gap: Dp = 3.dp,
): Modifier = drawWithCache {
    val g = gap.toPx()
    val w = width.toPx()
    val inflate = g + w / 2
    val outline = shape.createOutline(Size(size.width + 2 * inflate, size.height + 2 * inflate), layoutDirection, this)
    val stroke = Stroke(w)
    onDrawWithContent {
        drawContent()
        if (focused) translate(-inflate, -inflate) { drawOutline(outline, color, style = stroke) }
    }
}
