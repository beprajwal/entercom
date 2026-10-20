package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * At font scale 2.0 on a 360 dp phone no plate label is cut ("BA…",
 * "HOLD TO TA…"), the LOOPS plate holds its two lines, and the back plate
 * keeps a 48 dp touch target.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", fontScale = 2.0f)
class LargeFontTest {
    @get:Rule val rule = createComposeRule()

    private val keys = listOf(
        KeyLabel("STOPPING"), KeyLabel("HAZARD", urgent = true), KeyLabel("REGROUP"),
        KeyLabel("PUNCTURE"), KeyLabel("LEFT"), KeyLabel("RIGHT"),
    )

    private fun content() {
        rule.setContent {
            FieldRadioTheme(Appearance.Dark) {
                Column(
                    Modifier.width(360.dp).background(FieldRadio.colors.surface).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        HeaderPlate(onClick = {}, contentDescription = "My loops", modifier = Modifier.testTag("loops")) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                RadioText("LOOPS", style = FieldRadioType.operator(12, bold = true, tracking = 1f))
                                RadioText("3", style = FieldRadioType.machine(13))
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            RadioText("SUNDAY RIDE", style = FieldRadioType.title, minScale = 0.6f)
                        }
                        PlateButton(onClick = {}, modifier = Modifier.width(72.dp), contentDescription = "Settings") { GearGlyph() }
                    }
                    ScreenHeader("SETTINGS", onBack = {})
                    RockerRow("Earcons", true, {})
                    KeyPlateGrid(keys, onKey = {})
                    PttPlate(PttState.Idle(), onPress = {}, onRelease = {})
                    OptionRow(Appearance.entries, Appearance.System, {}, label = { it.label })
                }
            }
        }
    }

    private fun layout(node: SemanticsNode): TextLayoutResult? {
        val results = mutableListOf<TextLayoutResult>()
        val get = node.config.getOrElseNullable(SemanticsActions.GetTextLayoutResult) { null } ?: return null
        get.action?.invoke(results)
        return results.firstOrNull()
    }

    @Test fun noLabelIsCut() {
        content()
        val texts = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNodes()
        assertTrue(texts.size > 10)
        for (node in texts) {
            val result = layout(node) ?: continue
            val text = result.layoutInput.text.text
            // A loop name is free text: like iOS (lineLimit 1, 60 % min scale) it may truncate.
            if (text == "SUNDAY RIDE") continue
            for (line in 0 until result.lineCount) assertFalse("\"$text\" is ellipsized", result.isLineEllipsized(line))
            // The paragraph may be laid out wider than the node (alignment); what matters is
            // that no line is wider than the text node and no line is cut off below it.
            for (line in 0 until result.lineCount) {
                val width = result.getLineRight(line) - result.getLineLeft(line)
                assertTrue("\"$text\" line $line is ${width}px in ${result.size.width}px", width <= result.size.width + 0.5f)
            }
            assertFalse("\"$text\" is cut off below", result.didOverflowHeight)
        }
    }

    @Test fun loopsPlateHoldsItsLines() {
        content()
        val plate = rule.onNodeWithTag("loops").getUnclippedBoundsInRoot()
        val texts = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .filter { it.config[SemanticsProperties.Text].joinToString() in setOf("LOOPS", "3") }
        assertTrue(texts.size == 2)
        val density = rule.density
        for (t in texts) {
            val b = t.boundsInRoot
            with(density) {
                assertTrue("LOOPS plate spills", b.left >= plate.left.toPx() - 0.5f && b.right <= plate.right.toPx() + 0.5f)
                assertTrue("LOOPS plate spills", b.top >= plate.top.toPx() - 0.5f && b.bottom <= plate.bottom.toPx() + 0.5f)
            }
        }
    }

    @Test fun backPlateTouchTarget() {
        content()
        val back = rule.onNodeWithContentDescription("Back").getUnclippedBoundsInRoot()
        assertTrue("back target ${back.height}", back.height >= 48.dp)
        val gear = rule.onNodeWithContentDescription("Settings").getUnclippedBoundsInRoot()
        assertTrue(gear.height >= 64.dp)
    }

    @Test fun screenshot() {
        content()
        rule.onRoot().captureRoboImage(
            "src/test/screenshots/large_font_2x_360dp.png",
            roborazziOptions = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f)),
        )
    }
}
