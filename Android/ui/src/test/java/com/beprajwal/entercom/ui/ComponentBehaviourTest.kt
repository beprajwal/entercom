package com.beprajwal.entercom.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Semantics and behaviour of the kit's interactive components. */
@RunWith(RobolectricTestRunner::class)
class ComponentBehaviourTest {
    @get:Rule val rule = createComposeRule()

    private fun hasRole(role: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

    @Test fun plateButtonClicksWhenEnabledOnly() {
        var taps = 0
        var enabled by mutableStateOf(true)
        rule.setContent { FieldRadioTheme { PlateButton("SEND", onClick = { taps++ }, enabled = enabled) } }
        rule.onNodeWithText("SEND", useUnmergedTree = true).assertIsDisplayed()
        rule.onNode(hasRole(Role.Button)).assertIsEnabled().assertHasClickAction().performClick()
        assertEquals(1, taps)
        enabled = false
        rule.onNode(hasRole(Role.Button)).assertIsNotEnabled().performClick()
        assertEquals(1, taps)
    }

    @Test fun rockerRowIsASwitchThatToggles() {
        var on by mutableStateOf(false)
        rule.setContent { FieldRadioTheme { RockerRow("EARCONS", on, { on = it }, beta = true) } }
        val row = rule.onNode(hasRole(Role.Switch))
        row.assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        row.performClick()
        assertTrue(on)
        row.assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
        rule.onNodeWithText("BETA", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun keyGridSendsTheKeyAndDisablesEveryKey() {
        val sent = mutableListOf<KeyLabel>()
        var enabled by mutableStateOf(true)
        val keys = listOf(KeyLabel("STOPPING"), KeyLabel("HAZARD", urgent = true), KeyLabel("REGROUP"), KeyLabel("LEFT"))
        rule.setContent { FieldRadioTheme { KeyPlateGrid(keys, onKey = { sent += it }, enabled = enabled) } }
        rule.onNodeWithText("HAZARD").performClick()
        assertEquals(listOf(KeyLabel("HAZARD", urgent = true)), sent)
        enabled = false
        rule.onNodeWithText("LEFT").assertIsNotEnabled().performClick()
        assertEquals(1, sent.size)
    }

    @Test fun pttFiresOnDownAndOnUp() {
        val events = mutableListOf<String>()
        rule.setContent { FieldRadioTheme { PttPlate(PttState.Idle(), onPress = { events += "down" }, onRelease = { events += "up" }) } }
        val plate = rule.onNodeWithText("HOLD TO TALK")
        plate.performTouchInput { down(center) }
        assertEquals(listOf("down"), events)
        plate.performTouchInput { up() }
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun pttDisabledIgnoresTouches() {
        val events = mutableListOf<String>()
        rule.setContent { FieldRadioTheme { PttPlate(PttState.Disabled(), onPress = { events += "down" }, onRelease = { events += "up" }) } }
        rule.onNodeWithText("NO MEMBERS").assertIsDisplayed()
        rule.onNode(hasRole(Role.Button)).assertIsNotEnabled().performTouchInput { down(center); up() }
        assertTrue(events.isEmpty())
    }

    @Test fun pttOnAirShowsSecondsLeft() {
        rule.setContent { FieldRadioTheme { PttPlate(PttState.OnAir(7.25f), onPress = {}, onRelease = {}) } }
        rule.onNodeWithText("ON AIR").assertIsDisplayed()
        rule.onNodeWithText("07.3 S").assertIsDisplayed()
    }

    @Test fun lcdFieldShowsPlaceholderThenTypedText() {
        var text by mutableStateOf("")
        rule.setContent { FieldRadioTheme { LCDField(text, { text = it.uppercase() }, placeholder = "LOOP NAME") } }
        rule.onNodeWithText("LOOP NAME", useUnmergedTree = true).assertIsDisplayed()
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)).performTextInput("sunday")
        assertEquals("SUNDAY", text)
        rule.onNodeWithText("LOOP NAME", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun screenHeaderBackPlate() {
        var backs = 0
        rule.setContent { FieldRadioTheme { ScreenHeader("SETTINGS", subtitle = "S1", onBack = { backs++ }, backLabel = "TALK") } }
        rule.onNodeWithContentDescription("Talk").performClick()
        assertEquals(1, backs)
        rule.onNodeWithText("SETTINGS").assertIsDisplayed()
        rule.onNodeWithText("S1").assertIsDisplayed()
    }

    @Test fun memberPlateReadsNameHopsAndSignal() {
        rule.setContent {
            FieldRadioTheme {
                Column {
                    MemberPlate(MemberSignal("jo", 3, hops = 2))
                    MemberStrip(emptyList())
                }
            }
        }
        rule.onNodeWithText("JO", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("Signal 3 of 4", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("2 hops", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("NO MEMBERS").assertIsDisplayed()
    }

    @Test fun optionRowSelects() {
        var picked by mutableStateOf(Appearance.System)
        rule.setContent { FieldRadioTheme { OptionRow(Appearance.entries, picked, { picked = it }, label = { it.label }) } }
        rule.onNodeWithText("DARK").performClick()
        assertEquals(Appearance.Dark, picked)
    }

    @Test fun iconPlateHasItsDescription() {
        var taps = 0
        rule.setContent { FieldRadioTheme { PlateButton(onClick = { taps++ }, contentDescription = "Settings") { GearGlyph() } } }
        rule.onNodeWithContentDescription("Settings").assert(hasRole(Role.Button)).performClick()
        assertEquals(1, taps)
    }

    @Test fun optionPlatesAreRadioButtonsInAGroup() {
        rule.setContent { FieldRadioTheme { OptionRow(Appearance.entries, Appearance.Light, {}, label = { it.label }) } }
        rule.onNodeWithText("LIGHT").assert(hasRole(Role.RadioButton))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        rule.onNodeWithText("DARK").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)).assertExists()
    }

    @Test fun lcdFieldIsNamedByItsLabel() {
        rule.setContent { FieldRadioTheme { LCDField("", {}, placeholder = "SUNDAY RIDE", label = "Loop name", isError = true) } }
        rule.onNodeWithContentDescription("Loop name")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "Loop name is not valid"))
    }

    @Test fun plateShowsFocus() {
        val focus = androidx.compose.ui.focus.FocusRequester()
        lateinit var input: androidx.compose.ui.input.InputModeManager
        rule.setContent {
            input = androidx.compose.ui.platform.LocalInputModeManager.current
            FieldRadioTheme {
                PlateButton("SEND", onClick = {}, modifier = Modifier.focusRequester(focus))
            }
        }
        // Plates take focus from a keyboard or switch, not from touch.
        rule.runOnIdle {
            input.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard)
            focus.requestFocus()
        }
        rule.onNode(hasRole(Role.Button)).assertIsFocused()
    }

    @Test fun qrCanvasIsLabelled() {
        rule.setContent { FieldRadioTheme { QRCanvas(QRModules(21) { x, y -> (x + y) % 2 == 0 }, description = "Invite for SUNDAY RIDE") } }
        rule.onNodeWithContentDescription("Invite for SUNDAY RIDE").assertIsDisplayed()
    }
}
