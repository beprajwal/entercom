package com.beprajwal.entercom.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The hold-to-talk plate never sticks on air, holds like iOS, and toggles for TalkBack. */
@RunWith(RobolectricTestRunner::class)
class PttPlateTest {
    @get:Rule val rule = createComposeRule()

    private val events = mutableListOf<String>()
    private var state by mutableStateOf<PttState>(PttState.Idle())
    private var shown by mutableStateOf(true)

    private fun setUp() {
        rule.setContent {
            FieldRadioTheme {
                Box(Modifier.padding(40.dp)) {
                    if (shown) PttPlate(state, onPress = { events += "down" }, onRelease = { events += "up" })
                }
            }
        }
    }

    private fun plate() = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Role))

    @Test fun releasesWhenDisabledMidHold() {
        setUp()
        plate().performTouchInput { down(center) }
        state = PttState.OnAir(9f)
        rule.waitForIdle()
        state = PttState.Disabled()
        rule.waitForIdle()
        assertEquals(listOf("down", "up"), events)
        // The finger lifting later does not release twice.
        plate().performTouchInput { up() }
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun releasesWhenRemovedMidHold() {
        setUp()
        plate().performTouchInput { down(center) }
        shown = false
        rule.waitForIdle()
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun holdSurvivesSlidingOffThePlate() {
        setUp()
        plate().performTouchInput {
            down(center)
            moveTo(Offset(center.x, -300f))
            moveTo(Offset(width + 300f, height + 300f))
        }
        assertEquals(listOf("down"), events)
        plate().performTouchInput { up() }
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun talkBackActivationToggles() {
        setUp()
        val node = plate()
        assertEquals(PttSpeech.START, node.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        node.performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("down"), events)
        state = PttState.OnAir(7.3f)
        rule.waitForIdle()
        val config = node.fetchSemanticsNode().config
        assertEquals("On air, 7 seconds left", config[SemanticsProperties.StateDescription])
        assertEquals(PttSpeech.STOP, config[SemanticsActions.OnClick].label)
        assertEquals(listOf(PttSpeech.STOP,PttSpeech.CANCEL), config[SemanticsActions.CustomActions].map { it.label })
        node.performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun talkBackCustomActions() {
        setUp()
        val start = plate().fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        assertEquals(PttSpeech.START, start.label)
        start.action()
        rule.waitForIdle()
        val stop = plate().fetchSemanticsNode().config[SemanticsActions.CustomActions].single{it.label==PttSpeech.STOP}
        assertEquals(PttSpeech.STOP, stop.label)
        stop.action()
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun talkBackHoldReleasedWhenPlateGoes() {
        setUp()
        plate().performSemanticsAction(SemanticsActions.OnClick)
        shown = false
        rule.waitForIdle()
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun disabledHasNoActions() {
        state = PttState.Disabled()
        setUp()
        rule.onNodeWithText("NO MEMBERS").assertExists()
        assertEquals(null, plate().fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions))
    }

    @Test fun onAirSpeech() {
        assertEquals("On air, 1 second left", PttSpeech.onAir(1.9f))
        assertEquals("On air, 0 seconds left", PttSpeech.onAir(-1f))
    }
    @Test fun explicitCancelNeverUsesSendReleaseOnPointerCancellationOrDisposal() {
        rule.setContent{FieldRadioTheme{if(shown)PttPlate(PttState.Idle(),{events+="down"},{events+="send"},onCancel={events+="cancel"})}}
        plate().performTouchInput{down(center);cancel()}
        assertEquals(listOf("down","cancel"),events)
        plate().performSemanticsAction(SemanticsActions.OnClick)
        shown=false;rule.waitForIdle()
        assertEquals(listOf("down","cancel","down","cancel"),events)
    }
    @Test fun accessibleCancelRetiresHoldOnceWithoutSending() {
        rule.setContent{FieldRadioTheme{PttPlate(PttState.Idle(),{events+="down"},{events+="send"},onCancel={events+="cancel"})}}
        plate().performSemanticsAction(SemanticsActions.OnClick)
        val cancel=plate().fetchSemanticsNode().config[SemanticsActions.CustomActions].single{it.label==PttSpeech.CANCEL}
        rule.runOnIdle{cancel.action();cancel.action()}
        assertEquals(listOf("down","cancel"),events)
    }

}
