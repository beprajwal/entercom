package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every component in every state, light and dark, against the goldens in
 * src/test/screenshots (record with -Proborazzi.record=true).
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(qualifiers = "w412dp-h2400dp-xxhdpi")
class ComponentScreenshotTest(private val appearance: Appearance) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun appearances() = listOf(arrayOf<Any>(Appearance.Light), arrayOf<Any>(Appearance.Dark))
    }

    @get:Rule val rule = createComposeRule()

    private val keys = listOf(
        KeyLabel("STOPPING"), KeyLabel("HAZARD", urgent = true), KeyLabel("REGROUP"),
        KeyLabel("PUNCTURE"), KeyLabel("LEFT"), KeyLabel("RIGHT"),
    )

    private fun snap(name: String, content: @Composable ColumnScope.() -> Unit) {
        rule.setContent {
            FieldRadioTheme(appearance) {
                Column(
                    Modifier.width(412.dp).background(FieldRadio.colors.surface).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    content = content,
                )
            }
        }
        rule.onRoot().captureRoboImage(
            "src/test/screenshots/${name}_${appearance.name.lowercase()}.png",
            // Up to 1 % of pixels may move: anti-aliasing differs a little between hosts (macOS / Linux CI).
            roborazziOptions = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f)),
        )
    }

    @Composable
    private fun held(): MutableInteractionSource {
        val source = remember { MutableInteractionSource() }
        LaunchedEffect(source) {
        // Wait a frame so the plate is collecting before the press arrives.
        withFrameNanos { }
        source.emit(PressInteraction.Press(Offset.Zero))
    }
        return source
    }

    @Test fun plates() = snap("plates") {
        for (v in listOf(PlateVariant.Primary, PlateVariant.Urgent, PlateVariant.Neutral, PlateVariant.Outline)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PlateButton(v.name.uppercase(), onClick = {}, variant = v, modifier = Modifier.weight(1f))
                PlateButton("PRESSED", onClick = {}, variant = v, interactionSource = held(), modifier = Modifier.weight(1f))
                PlateButton("OFF", onClick = {}, variant = v, enabled = false, modifier = Modifier.weight(1f))
            }
        }
        PttPlate(PttState.Idle(), onPress = {}, onRelease = {})
        PttPlate(PttState.OnAir(7.3f), onPress = {}, onRelease = {})
        PttPlate(PttState.Disabled(), onPress = {}, onRelease = {})
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PlateTag(Tags.BETA); PlateTag(Tags.NEW); PlateTag("STARTER")
            LinkButton("SETTINGS", onClick = {})
        }
    }

    @Test fun lcd() = snap("lcd") {
        LCDReadout("CAMERA OFF", "ALLOW IT IN SETTINGS, OR TYPE THE CODE")
        LCDReadout(listOf(LcdLine("12:06 YOU · REGROUP · ✓3/3"), LcdLine("12:09 YOU · HAZARD · ✓1/3", urgent = true)), scanLines = true)
        LCDField("", {}, placeholder = "XXXX-XXXX-XXXX")
        LCDField("K7QM-4XRD", {}, isError = true)
        LCDReadout(
            (0..9).map { LcdLine("12:0$it LINE $it", urgent = it == 9) },
            fill = true,
            modifier = Modifier.height(120.dp),
        )
    }

    @Test fun rows() = snap("rows") {
        ScreenHeader("SUNDAY RIDE", subtitle = "SCAN TO JOIN · OR TYPE THE CODE", onBack = {})
        ScreenHeader("SETTINGS", onBack = {}, backLabel = "TALK")
        SectionLabel("LOCKED PHONE", tag = Tags.NEW)
        OptionRow(Appearance.entries, Appearance.System, {}, label = { it.label })
        RockerRow("Earcons", true, {}, caption = "Short beeps for listen, sent, roger, error and members coming and going.")
        RockerRow("MIC STANDBY", false, {}, beta = true, tracking = 1f, caption = "Keeps the mic open while a loop is on air.")
        RockerRow("Disabled", false, {}, enabled = false)
    }

    @Test fun membersAndKeys() = snap("members_keys") {
        MemberStrip(listOf(MemberSignal("MARA", 4), MemberSignal("JO", 3, hops = 2), MemberSignal("DAWA", 2), MemberSignal("KILO-42", 1)))
        MemberStrip(emptyList())
        KeyPlateGrid(keys, onKey = {})
        KeyPlateGrid(keys, onKey = {}, enabled = false)
        KeyPreviewGrid(keys)
    }

    @Test fun qrAndCamera() = snap("qr_camera") {
        val modules = QRModules(25) { x, y ->
            val finder = { cx: Int, cy: Int -> x in cx until cx + 7 && y in cy until cy + 7 && (x == cx || x == cx + 6 || y == cy || y == cy + 6 || (x in cx + 2..cx + 4 && y in cy + 2..cy + 4)) }
            finder(0, 0) || finder(18, 0) || finder(0, 18) || (x > 8 && y > 8 && (x * 7 + y * 13) % 5 < 2)
        }
        QRPlate(modules, code = "K7QM-4XRD-P2VE", status = "CODE VALID 9:41 · ONE USE", fillHeight = false)
        Box(Modifier.fillMaxWidth().height(320.dp)) {
            Viewfinder { Box(Modifier.size(1.dp)) }
        }
    }
}
