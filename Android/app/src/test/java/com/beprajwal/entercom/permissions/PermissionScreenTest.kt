package com.beprajwal.entercom.permissions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.Strings
import com.beprajwal.entercom.ui.*
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], qualifiers="w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PermissionScreenTest {
    @get:Rule val rule = createComposeRule()
    private fun pinned(tag: String) {
        val bounds=rule.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
        val root=rule.onRoot().getUnclippedBoundsInRoot()
        assertTrue("$tag $bounds", bounds.height >=64.dp)
        assertTrue(bounds.bottom<=root.bottom); assertTrue(bounds.top>=root.top)
    }
    private fun noEllipsis(text: String) {
        val result=mutableListOf<TextLayoutResult>()
        rule.onNodeWithText(text,useUnmergedTree=true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(result)
        for(line in 0 until result.single().lineCount) assertFalse(text,result.single().isLineEllipsized(line))
        assertFalse(text,result.single().didOverflowHeight)
    }
    @Test fun everyNoticeHasMeasuredRecoveryAndBackWithoutAutomaticLaunch() {
        var notice by mutableStateOf(PermissionPolicy.notice(NoticeKind.BLUETOOTH_OFF,false))
        val actions=mutableListOf<RecoveryAction>(); var back=0
        rule.setContent { FieldRadioTheme(Appearance.Dark) { PermissionScreen(notice,{actions+=it},{back++}) } }
        assertTrue(actions.isEmpty())
        for(kind in NoticeKind.entries) {
            rule.runOnIdle { notice=PermissionPolicy.notice(kind,false) }
            rule.onNodeWithTag("permission-title").assertIsDisplayed()
            when(kind) {
                NoticeKind.BLUETOOTH_DENIED -> rule.onNodeWithText("Entercom needs Bluetooth to find nearby members.").assertIsDisplayed()
                NoticeKind.MIC_DENIED -> rule.onNodeWithText("Entercom needs the microphone to send voice clips.").assertIsDisplayed()
                NoticeKind.NOTIFICATIONS_DENIED -> rule.onNodeWithText("Entercom needs notifications to show TALK on the lock screen. The loop stays on air without them.").assertIsDisplayed()
                else -> Unit
            }
            if(notice.action==RecoveryAction.NONE) rule.onNodeWithTag("permission-action").assertDoesNotExist()
            else { pinned("permission-action"); rule.onNodeWithTag("permission-action").performClick(); assertEquals(notice.action,actions.last()) }
        }
        rule.onNodeWithTag("permission-back").performClick(); assertEquals(1,back)
    }
    @Test fun firstRequestExplainsNearbyDevicesWithoutClaimingLocationAccess() {
        var action:RecoveryAction?=null
        rule.setContent { FieldRadioTheme(Appearance.Dark) {
            PermissionScreen(PermissionPolicy.notice(NoticeKind.BLUETOOTH_DENIED,true),{action=it},{})
        } }
        rule.onNodeWithText("NEARBY DEVICES").assertIsDisplayed()
        rule.onNodeWithText("PHONE TO PHONE OVER BLUETOOTH").assertIsDisplayed()
        rule.onNodeWithText("NO INTERNET · NO LOCATION").assertIsDisplayed()
        assertNull(action); rule.onNodeWithTag("permission-action").performClick()
        assertEquals(RecoveryAction.REQUEST_BLUETOOTH,action)
    }
    @Test fun batteryActionsAreExplicitAndRequestingCannotLaunchTwiceOrSkip() {
        var state by mutableStateOf(BatteryExplanationState(BatteryPrompt.EXPLANATION))
        var request=0; var skip=0; var back=0
        rule.setContent { FieldRadioTheme(Appearance.Light) { BatteryExplanationScreen(state,{request++},{skip++},{back++}) } }
        assertEquals(0,request); pinned("battery-request"); pinned("battery-continue")
        rule.onNodeWithTag("battery-request").performClick(); assertEquals(1,request)
        rule.runOnIdle { state=BatteryExplanationState(BatteryPrompt.REQUESTING) }
        rule.onNodeWithTag("battery-request").assertIsNotEnabled(); rule.onNodeWithTag("battery-continue").assertIsNotEnabled()
        rule.runOnIdle { state=BatteryExplanationState(BatteryPrompt.EXPLANATION,"COULDN'T SAVE BATTERY CHOICE") }
        rule.onNodeWithText("COULDN'T SAVE BATTERY CHOICE").assertIsDisplayed()
        rule.onNodeWithTag("battery-continue").performClick()
        rule.runOnIdle { rule.onNodeWithTag("permission-back").fetchSemanticsNode().config[SemanticsActions.CustomActions].single().action() }
        assertEquals(1,skip); assertEquals(1,back)
    }
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun largeTypeKeepsActionsVisibleAndExplanationsReadableWithKeyboardOccupancy() {
        rule.setContent { FieldRadioTheme(Appearance.Dark) { Box(Modifier.fillMaxSize().padding(bottom=280.dp)) {
            BatteryExplanationScreen(BatteryExplanationState(BatteryPrompt.EXPLANATION),{},{},{})
        } } }
        pinned("battery-request"); pinned("battery-continue")
        rule.onNodeWithText(Strings.BATTERY_EXPLANATION).performScrollTo()
        noEllipsis(Strings.BATTERY_EXPLANATION)
        pinned("battery-request"); pinned("battery-continue")
    }
    private fun shots(appearance: Appearance) {
        var notice by mutableStateOf<PermissionNotice?>(PermissionPolicy.notice(NoticeKind.BLUETOOTH_OFF,false))
        val battery = BatteryExplanationState(BatteryPrompt.EXPLANATION)
        rule.setContent { FieldRadioTheme(appearance) { Box(Modifier.fillMaxSize().background(FieldRadio.colors.surface).padding(top=40.dp,bottom=24.dp)) {
            notice?.let { PermissionScreen(it,{},{}) } ?: BatteryExplanationScreen(battery,{},{},{})
        } } }
        val directory=java.io.File(requireNotNull(System.getProperty("loop.shots","build/loop-board-shots"))).resolveSibling("permission-board-shots")
        for(kind in NoticeKind.entries) for(retry in listOf(false,true)) {
            rule.runOnIdle { notice=PermissionPolicy.notice(kind,retry) }
            rule.onRoot().captureRoboImage("$directory/${kind.name.lowercase()}-$retry-${appearance.name.lowercase()}.png")
        }
        rule.runOnIdle { notice=null }
        rule.onRoot().captureRoboImage("$directory/battery-${appearance.name.lowercase()}.png")
    }
    @Test fun nativeBoardsDark()=shots(Appearance.Dark)
    @Test fun nativeBoardsLight()=shots(Appearance.Light)
}
