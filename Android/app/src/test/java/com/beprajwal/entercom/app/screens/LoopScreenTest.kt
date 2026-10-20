package com.beprajwal.entercom.app.screens

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.beprajwal.entercom.app.loop.*
import com.beprajwal.entercom.loop.*
import com.beprajwal.entercom.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LoopScreenTest {
    @get:Rule val rule = createComposeRule()
    private fun content(block: @Composable () -> Unit) = rule.setContent { FieldRadioTheme(Appearance.Dark, content = block) }
    private fun pinned(tag: String, minHeight: Int = 64, reservedBottom: Int = 0) {
        val bounds = rule.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
        val root = rule.onRoot().getUnclippedBoundsInRoot()
        assertTrue("$tag target is $bounds", bounds.height >= minHeight.dp)
        assertTrue("$tag below viewport", bounds.bottom <= root.bottom-reservedBottom.dp)
        assertTrue("$tag above viewport", bounds.top >= root.top)
    }
    private fun noEllipsis(text: String) {
        val results=mutableListOf<TextLayoutResult>()
        rule.onNodeWithText(text,useUnmergedTree=true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        for(line in 0 until results.single().lineCount) assertFalse("$text is ellipsized",results.single().isLineEllipsized(line))
        assertFalse("$text is vertically clipped",results.single().didOverflowHeight)
    }
    @Test fun emptyAndHistoryExposeOnlyTheirAvailableActions() {
        val actions = mutableListOf<String>()
        var saved by mutableStateOf(0)
        content { NoLoopScreen("RIDER", LoopLoad.Ready, saved, false, {actions += "start"}, {actions += "join"}, {actions += "loops"}, {actions += "settings"}, {}) }
        rule.onNodeWithTag("no-loop-library").assertDoesNotExist()
        rule.onNodeWithTag("no-loop-start").performClick(); rule.onNodeWithTag("no-loop-join").performClick()
        rule.onNodeWithTag("no-loop-settings").performClick()
        saved = 2
        rule.onNodeWithTag("no-loop-library").performClick()
        assertEquals(listOf("start", "join", "settings", "loops"), actions)
    }
    @Test fun unreadableStorageIsNotAnEmptyLibraryAndRetryIsExplicit() {
        var retries = 0
        content { NoLoopScreen("RIDER", LoopLoad.Failed("KEY UNAVAILABLE"), 0, false, {}, {}, {}, {}, {retries++}) }
        rule.onNodeWithText("STORAGE ERROR").assertIsDisplayed()
        rule.onNodeWithTag("no-loop-start").assertDoesNotExist()
        rule.onNodeWithTag("no-loop-join").assertDoesNotExist()
        rule.onNodeWithTag("storage-retry").performClick()
        assertEquals(1, retries)
    }
    @Test fun loadingDoesNotShowNoLoopOrStartActions() {
        content { NoLoopScreen("RIDER", LoopLoad.Loading, 0, false, {}, {}, {}, {}, {}) }
        rule.onNodeWithText("READING LOOPS…").assertIsDisplayed()
        rule.onNodeWithText("NO LOOP ON AIR").assertDoesNotExist()
        rule.onNodeWithTag("no-loop-start").assertDoesNotExist()
    }
    @Test fun startUsesModelFittingAndDoesNotSubmitInvalidCustomDraft() {
        var name by mutableStateOf("")
        var draft by mutableStateOf(KeyDraft())
        val submitted = mutableListOf<String>()
        content { StartLoopScreen(name, TemplateId.CUSTOM, draft, {name=it}, {}, {draft=it}, {n,_->submitted+=n}, {}) }
        rule.onNodeWithTag("start-submit").assertIsNotEnabled()
        rule.onNodeWithTag("loop-name").performTextInput(" é".repeat(20))
        assertTrue(com.beprajwal.entercom.core.Text.utf8Size(name) <= 32)
        assertEquals(com.beprajwal.entercom.core.Text.uppercased(name), name)
        rule.onNodeWithTag("key-label-0").performTextReplacement("help")
        rule.onNodeWithTag("start-submit").assertIsNotEnabled()
        rule.onNodeWithTag("draft-error").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("key-label-0").performTextReplacement("ready")
        rule.onNodeWithTag("start-submit").performClick()
        assertEquals(listOf(name.trim()), submitted)
    }
    @Test fun startTemplateAndBackAreExplicitCallbacks() {
        val events = mutableListOf<String>()
        content { StartLoopScreen("SUNDAY RIDE", TemplateId.RIDE, KeyDraft.from(LoopTemplate.RIDE), {}, {events+=it.displayName}, {}, {_,_->events+="start"}, {events+="back"}) }
        rule.onNodeWithTag("template-TREK").performClick()
        rule.onNodeWithTag("loop-back").performClick()
        rule.onNodeWithTag("start-back").performClick()
        rule.onNodeWithTag("start-submit").performClick()
        assertEquals(listOf("TREK", "back", "back", "start"), events)
        pinned("loop-back"); pinned("start-submit"); pinned("start-back")
    }
    @Test fun spentInviteKeepsCopyAndQrAndOnlyNewCodeRegenerates() {
        val events = mutableListOf<String>()
        content { InviteScreen(screenFixture(), PairingState(codeSession=CodeSession(PairingCode.parse("K7QM4XRDP2VE")!!, 0, CodeSession.State.EXPIRED)), 1000000, {events+="back"}, {events+="copy"}, {events+="new"}, {events+="talk"}) }
        rule.onNodeWithContentDescription("Loop invite QR code · RIDE").assertIsDisplayed()
        rule.onNodeWithTag("invite-copy").performClick(); rule.onNodeWithTag("invite-new-code").performClick()
        rule.onNodeWithTag("loop-back").performClick(); rule.onNodeWithTag("invite-talk").performClick()
        assertEquals(listOf("copy", "new", "back", "talk"), events)
        pinned("invite-copy"); pinned("invite-new-code"); pinned("invite-talk")
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).assertCountEquals(0)
    }
    @Test fun manualInvitePreservesUrlCaseAndJoinRequiresClick() {
        var input by mutableStateOf("")
        val joined = mutableListOf<String>()
        content { JoinLoopScreen(input, JoinPhase.Idle, false, {input=it}, {joined+=it}, {}, {}, {}, {}, {}, {}) }
        rule.onNodeWithTag("join-submit").assertIsNotEnabled()
        val url = "entercom://join/AbCdEF_123"
        rule.onNodeWithTag("join-input").performTextInput(url)
        assertTrue(joined.isEmpty())
        rule.onNodeWithTag("join-submit").performClick()
        assertEquals(listOf(url), joined)
        rule.onNodeWithText("PASTE INVITE").assertDoesNotExist()
    }
    @Test fun workingStopCancelsSessionAndConfirmNeverJoinsAutomatically() {
        var phase: JoinPhase by mutableStateOf(JoinPhase.Searching)
        val events = mutableListOf<String>()
        content { JoinLoopScreen("K7QM4XRDP2VE", phase, false, {}, {}, {events+="stop"}, {events+="confirm"}, {events+="cancel"}, {events+="back"}, {}, {}) }
        rule.onNodeWithTag("join-stop").performClick()
        assertEquals(listOf("stop"), events)
        phase = JoinPhase.Confirm(screenFixture().preview)
        rule.onNodeWithText(screenFixture().preview.confirmPrompt).assertIsDisplayed()
        for (key in LoopTemplate.RIDE.keys) rule.onNodeWithText(key.label).assertExists()
        rule.onNodeWithContentDescription("Urgent key: HAZARD").assertExists()
        assertEquals(listOf("stop"), events)
        rule.onNodeWithTag("join-confirm").performClick(); rule.onNodeWithTag("join-cancel").performClick()
        rule.onNodeWithTag("loop-back").performClick()
        assertEquals(listOf("stop", "confirm", "cancel", "back"), events)
    }
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi", fontScale=2f)
    fun maximumNameConfirmationKeepsWholeIdentityTemplateAndHeadingReadable() {
        val preview=screenFixture().preview.copy(name="ABCDEFGHIJKLMNOPQRSTUVWXYZABCDEF")
        content { JoinLoopScreen("", JoinPhase.Confirm(preview), false, {}, {}, {}, {}, {}, {}, {}, {}) }
        rule.onNodeWithText(preview.confirmPrompt).performScrollTo().assertIsDisplayed()
        noEllipsis(preview.confirmPrompt)
        rule.onNodeWithText("KEYS FOR THIS LOOP").performScrollTo()
        noEllipsis("KEYS FOR THIS LOOP")
        pinned("join-confirm"); pinned("join-cancel")
    }
    @Test fun cameraPermissionActionsAreExplicitAndDoNotJoin() {
        val events = mutableListOf<String>()
        content { JoinLoopScreen("", JoinPhase.Idle, false, {}, {}, {}, {}, {}, {}, {events+="enable"}, {events+="settings"}, cameraNeedsSettings=true) }
        assertTrue(events.isEmpty())
        rule.onNodeWithTag("camera-turn-on").performClick(); rule.onNodeWithTag("camera-settings").performClick()
        assertEquals(listOf("enable", "settings"), events)
    }
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi", fontScale=2f)
    fun customLargeFontWithKeyboardKeepsStartAndBackPinned() {
        content { Box(Modifier.fillMaxSize().padding(bottom=280.dp)) { StartLoopScreen("界".repeat(10), TemplateId.CUSTOM, KeyDraft(), {}, {}, {}, {_,_->}, {}) } }
        pinned("start-submit", reservedBottom=280); pinned("start-back", reservedBottom=280); pinned("loop-back")
        rule.onNodeWithText("KEYS FOR THIS LOOP").performScrollTo()
        noEllipsis("KEYS FOR THIS LOOP")
        rule.onNodeWithText("STOPPING · HAZARD · LEFT").performScrollTo()
        noEllipsis("STOPPING · HAZARD · LEFT")
        rule.onNodeWithTag("key-label-5").performScrollTo().assertIsDisplayed()
    }
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi", fontScale=2f)
    fun manualEntryWithKeyboardKeepsInputAndJoinVisible() {
        content { Box(Modifier.fillMaxSize().padding(bottom=280.dp)) { JoinLoopScreen("K7QM-4XRD-P2VE", JoinPhase.Failed("CODE EXPIRED · ASK FOR A NEW ONE"), false, {}, {}, {}, {}, {}, {}, {}, {}) } }
        pinned("join-submit", reservedBottom=280); pinned("join-stop", reservedBottom=280); rule.onNodeWithTag("join-input").assertIsDisplayed(); pinned("loop-back")
        val results=mutableListOf<TextLayoutResult>()
        rule.onNodeWithText("OR TYPE THE CODE").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        assertFalse("manual entry heading is ellipsized",results.single().isLineEllipsized(0))
        rule.onNodeWithText("Stay near the person who started the loop — the code pairs over the radio.").performScrollTo().assertIsDisplayed()
    }
}

internal fun screenFixture(): Loop {
    val node = com.beprajwal.entercom.core.NodeId(7u)
    val seed = ByteArray(32) { (it + 64).toByte() }
    return Loop(LoopId.of(ByteArray(16) { it.toByte() })!!, ByteArray(32) { (it+32).toByte() },
        LoopConfig("SUNDAY RIDE", LoopTemplate.RIDE, 1u, node), LoopStarter(Loop.publicKeyFor(seed), node, "RIDER", 1760000000000u), seed)
}
