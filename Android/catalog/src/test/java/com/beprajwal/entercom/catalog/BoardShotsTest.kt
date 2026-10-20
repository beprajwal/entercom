package com.beprajwal.entercom.catalog

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.ui.Appearance
import com.beprajwal.entercom.ui.FieldRadio
import com.beprajwal.entercom.ui.FieldRadioTheme
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Catalog pages rendered at the boards' phone size (412 × 915 dp) with the
 * boards' 40 dp status bar and 24 dp gesture bar, for side-by-side review
 * against the A6 boards. Robolectric draws no system bars, so the insets are
 * stood in for by padding. Output: build/board-shots.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w412dp-h915dp-xxhdpi")
class BoardShotsTest {
    @get:Rule val rule = createComposeRule()

    private fun shot(name: String, appearance: Appearance = Appearance.Dark, page: @Composable () -> Unit) {
        rule.setContent {
            FieldRadioTheme(appearance) {
                Box(Modifier.fillMaxSize().background(FieldRadio.colors.surface).padding(top = 40.dp, bottom = 24.dp)) { page() }
            }
        }
        rule.onRoot().captureRoboImage("${System.getProperty("catalog.shots")}/$name.png")
    }

    @Test fun talkIdle() = shot("t1a_talk_idle") { TalkPage("") }
    @Test fun talkOnAir() = shot("t1b_talk_on_air") { TalkPage("hold") }
    @Test fun talkReceiving() = shot("t1d_talk_receiving") { TalkPage("receiving") }
    @Test fun talkEmpty() = shot("t1e_talk_no_peers") { TalkPage("empty") }
    @Test fun talkLight() = shot("t1f_talk_light", Appearance.Light) { TalkPage("") }
    @Test fun invite() = shot("l3b_invite") { QrPage({}, "") }
    @Test fun join() = shot("l4b_join") { CameraPage({}, "") }
    @Test fun settings() = shot("s1_rows") { RowsPage({}) }
    @Test fun settingsLight() = shot("s1f_rows_light", Appearance.Light) { RowsPage({}) }
}
