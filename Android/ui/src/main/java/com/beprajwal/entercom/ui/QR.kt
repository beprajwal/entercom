package com.beprajwal.entercom.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A QR code as its square module matrix, `true` = dark, top row first. Build
 * one from ZXing with `QRModules(m.width) { x, y -> m[x, y] }`.
 */
@Immutable
class QRModules(val size: Int, private val bits: BooleanArray) {
    init {
        require(size > 0 && bits.size == size * size) { "QR modules must be a non-empty square" }
    }

    constructor(size: Int, dark: (x: Int, y: Int) -> Boolean) :
        this(size, BooleanArray(size * size) { dark(it % size, it / size) })

    operator fun get(x: Int, y: Int): Boolean = bits[y * size + x]

    override fun equals(other: Any?) = other is QRModules && other.size == size && other.bits.contentEquals(bits)
    override fun hashCode() = 31 * size + bits.contentHashCode()

    companion object {
        /** From rows of booleans (each row as long as there are rows). */
        fun fromRows(rows: List<BooleanArray>): QRModules {
            require(rows.isNotEmpty() && rows.all { it.size == rows.size }) { "QR modules must be a non-empty square" }
            return QRModules(rows.size) { x, y -> rows[y][x] }
        }
    }
}

/** Quiet zone around the modules, in modules (as on iOS). */
const val QRQuietModules = 2

/**
 * Where [QRCanvas] draws: whole device pixels per module, the code centred
 * on a pixel boundary. `px` is the side in pixels.
 */
internal data class QRGeometry(val modulePx: Int, val originX: Int, val originY: Int) {
    companion object {
        fun fit(count: Int, width: Float, height: Float): QRGeometry {
            val total = count + 2 * QRQuietModules
            val module = max(1, floor(min(width, height) / total).toInt())
            val side = module * total
            return QRGeometry(module, ((width - side) / 2f).roundToInt(), ((height - side) / 2f).roundToInt())
        }
    }
}

/**
 * Square modules in paper ink with a 2-module quiet zone, snapped to whole
 * device pixels so every edge stays crisp for a camera. Square; draws no
 * background (put it on [QRPlate] or another paper ground).
 */
@Composable
fun QRCanvas(
    modules: QRModules,
    modifier: Modifier = Modifier,
    description: String = "Loop invite QR code",
    ink: Color = FieldRadio.colors.paperInk,
) {
    Canvas(
        modifier
            .aspectRatio(1f)
            .semantics { contentDescription = description },
    ) {
        val g = QRGeometry.fit(modules.size, size.width, size.height)
        val m = g.modulePx.toFloat()
        for (y in 0 until modules.size) {
            var x = 0
            while (x < modules.size) {
                if (!modules[x, y]) { x++; continue }
                // One rect per horizontal run: fewer draws, no seams between modules.
                val start = x
                while (x < modules.size && modules[x, y]) x++
                drawRect(
                    ink,
                    topLeft = Offset(g.originX + (start + QRQuietModules) * m, g.originY + (y + QRQuietModules) * m),
                    size = Size((x - start) * m, m),
                )
            }
        }
    }
}

/**
 * The paper plate (L3): paper in both appearances, so the camera always sees
 * dark modules on light. Chamfer 14, 18 dp padding; the QR takes the room
 * left above the optional grouped [code] (Mono 28 +2) and [status] (Chakra 13 +2).
 * With [fillHeight] false (inside a scroll) the QR is as wide as the plate.
 */
@Composable
fun QRPlate(
    modules: QRModules,
    modifier: Modifier = Modifier,
    code: String? = null,
    status: String? = null,
    fillHeight: Boolean = true,
    description: String = "Loop invite QR code",
) {
    val c = FieldRadio.colors
    Column(
        modifier
            .background(c.paper, Chamfer(14.dp))
            .padding(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(if (fillHeight) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            QRCanvas(modules, description = description, ink = c.paperInk)
        }
        if (code != null) {
            RadioText(code, style = FieldRadioType.machine(28, tracking = 2f), color = c.paperInk, textAlign = TextAlign.Center, minScale = 0.6f)
        }
        if (status != null) {
            RadioText(status, style = FieldRadioType.operator(13, tracking = 2f), color = c.paperInk, textAlign = TextAlign.Center)
        }
    }
}
