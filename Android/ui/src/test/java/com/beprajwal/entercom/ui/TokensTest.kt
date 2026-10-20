package com.beprajwal.entercom.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Pure checks: the palette is Theme.swift's, chamfers cut the right corners, QR modules snap. */
@RunWith(RobolectricTestRunner::class)
class TokensTest {
    private fun hex(c: Color) = String.format("%06X", c.toArgb() and 0xFFFFFF)

    @Test fun paletteMatchesThemeSwift() {
        val pairs: List<Triple<String, (FieldRadioColors) -> Color, Pair<String, String>>> = listOf(
            Triple("surface", { it.surface }, "E6DFC8" to "39422F"),
            Triple("panel", { it.panel }, "D6CEB4" to "272E21"),
            Triple("keyEdge", { it.keyEdge }, "A39B80" to "272E21"),
            Triple("key", { it.key }, "C9C1A6" to "4C5740"),
            Triple("ink", { it.ink }, "272E21" to "E6DFC8"),
            Triple("inkMuted", { it.inkMuted }, "55584A" to "9A9885"),
            Triple("primary", { it.primary }, "CF9B3A" to "CF9B3A"),
            Triple("primaryInk", { it.primaryInk }, "272E21" to "272E21"),
            Triple("pttFill", { it.pttFill }, "39422F" to "CF9B3A"),
            Triple("pttInk", { it.pttInk }, "E6DFC8" to "272E21"),
            Triple("urgent", { it.urgent }, "BF4F24" to "BF4F24"),
            Triple("urgentInk", { it.urgentInk }, "FFFFFF" to "E6DFC8"),
            Triple("paper", { it.paper }, "E6DFC8" to "E6DFC8"),
            Triple("paperInk", { it.paperInk }, "272E21" to "272E21"),
            Triple("lcdGlass", { it.lcdGlass }, "181510" to "181510"),
            Triple("lcdText", { it.lcdText }, "E2A83D" to "E2A83D"),
            Triple("lcdUrgent", { it.lcdUrgent }, "BF4F24" to "BF4F24"),
            Triple("lcdBorder", { it.lcdBorder }, "4C5740" to "272E21"),
            Triple("signalFresh", { it.signalFresh }, "3F6B30" to "7BB069"),
            Triple("signalStale", { it.signalStale }, "9A6F1E" to "CF9B3A"),
            Triple("signalLost", { it.signalLost }, "BF4F24" to "BF4F24"),
            Triple("signalUnfilled", { it.signalUnfilled }, "BDB59A" to "39422F"),
            Triple("hopBadge", { it.hopBadge }, "6E5119" to "E2A83D"),
        )
        for ((name, get, pair) in pairs) {
            assertEquals("$name light", pair.first, hex(get(LightFieldRadio)))
            assertEquals("$name dark", pair.second, hex(get(DarkFieldRadio)))
        }
        assertFalse(LightFieldRadio.isDark)
        assertTrue(DarkFieldRadio.isDark)
    }

    @Test fun chamferCutsTopLeftAndBottomRightOnly() {
        val outline = Chamfer(10.dp).createOutline(Size(100f, 64f), LayoutDirection.Ltr, Density(1f)) as Outline.Generic
        val bounds = outline.path.getBounds()
        assertEquals(0f, bounds.left); assertEquals(0f, bounds.top)
        assertEquals(100f, bounds.right); assertEquals(64f, bounds.bottom)
        // Cut corners: top-left and bottom-right; top-right and bottom-left stay square.
        assertEquals(
            listOf(Offset(10f, 0f), Offset(100f, 0f), Offset(100f, 54f), Offset(90f, 64f), Offset(0f, 64f), Offset(0f, 10f)),
            chamferPoints(Size(100f, 64f), 10f),
        )
    }

    @Test fun chamferNeverCutsPastHalfTheSide() {
        val outline = Chamfer(40.dp).createOutline(Size(30f, 20f), LayoutDirection.Ltr, Density(1f)) as Outline.Generic
        assertEquals(20f, outline.path.getBounds().height)
    }

    @Test fun qrGeometrySnapsToWholePixels() {
        // 25 modules + 2 × 2 quiet = 29; 300 px fits 10 px modules, 290 px code centred.
        val g = QRGeometry.fit(25, 300f, 320f)
        assertEquals(10, g.modulePx)
        assertEquals(5, g.originX)
        assertEquals(15, g.originY)
        // Never below one pixel per module.
        assertEquals(1, QRGeometry.fit(25, 10f, 10f).modulePx)
    }

    @Test fun qrModulesValidateAndCompare() {
        val rows = listOf(booleanArrayOf(true, false), booleanArrayOf(false, true))
        val a = QRModules.fromRows(rows)
        assertTrue(a[0, 0]); assertFalse(a[1, 0]); assertTrue(a[1, 1])
        assertEquals(a, QRModules(2) { x, y -> x == y })
        assertNotEquals(a, QRModules(2) { _, _ -> true })
        val bad = runCatching { QRModules.fromRows(listOf(booleanArrayOf(true, false))) }
        assertTrue(bad.isFailure)
    }

    @Test fun signalColoursFollowIos() {
        val c = DarkFieldRadio
        assertEquals(c.signalFresh, signalColor(4, c))
        assertEquals(c.signalStale, signalColor(3, c))
        assertEquals(c.signalStale, signalColor(2, c))
        assertEquals(c.signalLost, signalColor(1, c))
    }
}
