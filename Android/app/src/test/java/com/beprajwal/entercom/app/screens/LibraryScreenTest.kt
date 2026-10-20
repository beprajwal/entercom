package com.beprajwal.entercom.app.screens

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.beprajwal.entercom.app.loop.*
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.loop.*
import com.beprajwal.entercom.ui.FieldRadioTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi")
class LibraryScreenTest {
    @get:Rule val rule = createComposeRule()
    private fun loop() = Loop.create("SUNDAY RIDE", LoopTemplate.RIDE, NodeId(7u), "ANA", 1000)
    @Test fun myLoopsExposesSavedSwitchAndPastWithoutChangingSelection() {
        val a = loop(); val b = Loop.create("HOME", LoopTemplate.HOME, NodeId(7u), "ANA", 1000)
        val c = Loop.create("OLD", LoopTemplate.TREK, NodeId(7u), "ANA", 1000)
        val library = LoopLibrary().add(c, 1).retire(c.loopId, PastReason.Left, 2).add(a, 3).add(b, 4)
        var switched: LoopId? = null; var past: LoopId? = null; var talked = 0
        rule.setContent { FieldRadioTheme {
            MyLoopsScreen(LoopState(library, LoopLoad.Ready, LoopRoute.MyLoops), 2, 1000,
                { talked++ }, { switched = it }, { past = it }, {}, {}, {})
        } }
        rule.onNodeWithTag("on-air-card").performClick(); assertEquals(1, talked)
        rule.onNodeWithTag("switch-${a.loopId.hex}").performClick(); assertEquals(a.loopId, switched)
        rule.onNodeWithTag("past-${c.loopId.hex}").performClick(); assertEquals(c.loopId, past)
        assertEquals(b.loopId, library.activeId)
    }
    @Test fun memberCannotEndAndStarterCanRequestEnd() {
        val loop = loop(); var ended = 0
        rule.setContent { FieldRadioTheme {
            LoopDetailScreen(loop.withoutSigningKey, emptyList(), 0.0, {}, {}, {}, {}, { ended++ })
        } }
        rule.onNodeWithTag("end-everyone").assertDoesNotExist()
        rule.onNodeWithText("Only ANA, who started it, can end this loop for everyone.").assertExists()
        rule.onNodeWithText("NO MEMBERS HEARD YET").assertExists()
        assertEquals(0, ended)
    }
    @Test fun starterEndButtonRequestsConfirmationAndLeaveIsSeparate() {
        val loop = loop(); var ended = 0; var left = 0
        rule.setContent { FieldRadioTheme {
            LoopDetailScreen(loop, emptyList(), 0.0, {}, {}, {}, { left++ }, { ended++ })
        } }
        rule.onNodeWithTag("end-everyone").assertIsDisplayed().performClick(); assertEquals(1, ended); assertEquals(0,left)
        rule.onNodeWithTag("leave-loop").performClick(); assertEquals(1,left)
    }
    @Test fun endAndLeaveConfirmationsNeverExecuteDuringComposition() {
        var ended = 0; var kept = 0
        rule.setContent { FieldRadioTheme { EndLoopConfirmScreen(loop(), { ended++ }, { kept++ }) } }
        assertEquals(0,ended); rule.onNodeWithTag("keep-loop").performClick(); assertEquals(1,kept)
        rule.onNodeWithTag("confirm-end").performClick(); assertEquals(1,ended)
    }
    @Test fun pastHasNoInviteOrSwitchAndOffersNewIdentityAndConfirmedRemoval() {
        val loop = loop(); val past = LoopLibrary().add(loop, 1).retire(loop.loopId, PastReason.Left, 2).past.single()
        var start = 0; var remove = 0
        rule.setContent { FieldRadioTheme { PastLoopScreen(past, {}, { start++ }, { remove++ }) } }
        rule.onNodeWithTag("invite-loop").assertDoesNotExist(); rule.onNodeWithTag("switch-${loop.loopId.hex}").assertDoesNotExist()
        rule.onNodeWithTag("start-like-past").performClick(); assertEquals(1,start)
        rule.onNodeWithTag("remove-history").performClick(); assertEquals(1,remove)
        rule.onNodeWithText("KEY DELETED").assertExists()
    }
    @Test fun endedStorageFailureNeverClaimsKeyDeleted() {
        val loop = loop(); val past = LoopLibrary().add(loop, 1).retire(loop.loopId, PastReason.EndedBy("ANA"), 2).past.single()
        rule.setContent { FieldRadioTheme { LoopEndedScreen(past, "KEY NOT DELETED YET · STORAGE ERROR", {}) } }
        rule.onNodeWithText("KEY DELETED").assertDoesNotExist()
        rule.onNodeWithText("KEY NOT DELETED YET · STORAGE ERROR").assertExists()
        rule.onNodeWithTag("ended-my-loops").assertHasClickAction()
    }
    @Test fun invalidKeyDraftDisablesSaveAndCancelDiscardsWithoutSave() {
        val loop = loop(); val draft = KeyDraft(listOf("HELP","HELP","WAIT","GO","LEFT","RIGHT"))
        var saved = 0; var cancelled = 0
        rule.setContent { FieldRadioTheme {
            KeyEditorScreen(loop, draft, TemplateId.CUSTOM, {}, {}, { saved++ }, { cancelled++ })
        } }
        rule.onNodeWithTag("save-keys").assertIsNotEnabled()
        rule.onNodeWithTag("cancel-keys").performClick(); assertEquals(1,cancelled); assertEquals(0,saved)
    }
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun endWarningRemainsFullyReadableWithLargeText() {
        rule.setContent { FieldRadioTheme { EndLoopConfirmScreen(loop(),{}, {}) } }
        val warning = rule.onNodeWithText("PHONES THAT HEAR THE END DELETE THEIR KEY.")
        warning.performScrollTo()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        warning.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.isNotEmpty())
        assertFalse("End warning must wrap without ellipsis",layouts.single().isLineEllipsized(layouts.single().lineCount-1))
        rule.onNodeWithText("THIS CAN'T BE UNDONE.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("confirm-end").assertIsDisplayed()
        rule.onNodeWithTag("keep-loop").assertIsDisplayed()
        rule.onNodeWithTag("loop-back").assertIsDisplayed()
    }
    @Test fun leaveConfirmationRequiresExplicitActionAndCancelIsSeparate() {
        var left=0;var cancelled=0
        rule.setContent { FieldRadioTheme { LeaveLoopConfirmScreen("HOME",{left++},{cancelled++}) } }
        assertEquals(0,left)
        rule.onNodeWithTag("cancel-leave").performClick();assertEquals(1,cancelled);assertEquals(0,left)
        rule.onNodeWithTag("confirm-leave").performClick();assertEquals(1,left)
    }
    @Test fun historyRemovalRequiresConfirmationAndReportsPendingDeletionHonestly() {
        var removed=0;var cancelled=0
        rule.setContent { FieldRadioTheme { RemovePastConfirmScreen("HOME",{removed++},{cancelled++},true) } }
        assertEquals(0,removed)
        rule.onNodeWithText("THE LOOP'S KEY WAS ALREADY DELETED.").assertDoesNotExist()
        rule.onNodeWithText("KEY DELETION STILL NEEDS STORAGE RECOVERY.").assertExists()
        rule.onNodeWithTag("cancel-remove").performClick();assertEquals(1,cancelled);assertEquals(0,removed)
        rule.onNodeWithTag("confirm-remove").performClick();assertEquals(1,removed)
    }

    @Test fun detailReportsDirectAndRelayedAgeAndStarterWithoutChangingRoster() {
        val roster=listOf(com.beprajwal.entercom.core.RosterEntry(NodeId(7u),"ANA",1,98.0),
            com.beprajwal.entercom.core.RosterEntry(NodeId(8u),"SAM",3,0.0))
        rule.setContent { FieldRadioTheme { LoopDetailScreen(loop(),roster,100.0,{}, {}, {}, {}, {}) } }
        rule.onNodeWithText("DIRECT · HEARD 2 S AGO").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("3 HOPS · HEARD 1 MIN AGO").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("STARTER").assertExists()
    }

}
