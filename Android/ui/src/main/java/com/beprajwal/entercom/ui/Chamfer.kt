package com.beprajwal.entercom.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Cut-metal-tag plate: the top-left and bottom-right corners chamfered by
 * [cut] (iOS `Chamfer`). The product has no rounded corners anywhere.
 * Sizes in use: 3 (tag), 6 (member plate, key preview), 8 (header plates,
 * rocker rows), 10 (plates), 14 (paper plate), 16 (hold-to-talk).
 */
@Immutable
data class Chamfer(val cut: Dp = 10.dp) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val c = with(density) { cut.toPx() }.coerceAtMost(minOf(size.width, size.height) / 2)
        return Outline.Generic(chamferPath(size, c))
    }
}

/** The six corners of a chamfer in a `size` box cutting `c` px, clockwise from the top-left cut. */
internal fun chamferPoints(size: Size, c: Float): List<Offset> = listOf(
    Offset(c, 0f),
    Offset(size.width, 0f),
    Offset(size.width, size.height - c),
    Offset(size.width - c, size.height),
    Offset(0f, size.height),
    Offset(0f, c),
)

/** The chamfer outline as a closed path. */
internal fun chamferPath(size: Size, c: Float): Path = Path().apply {
    val points = chamferPoints(size, c)
    moveTo(points[0].x, points[0].y)
    for (p in points.drop(1)) lineTo(p.x, p.y)
    close()
}
