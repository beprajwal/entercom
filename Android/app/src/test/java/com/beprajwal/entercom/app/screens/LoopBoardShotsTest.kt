package com.beprajwal.entercom.app.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.app.loop.*
import com.beprajwal.entercom.app.qr.InviteQr
import com.beprajwal.entercom.loop.*
import com.beprajwal.entercom.ui.*
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Native host renders. Camera is a synthetic paper fixture; bars/IME occupancy use explicit padding,
 * like the catalog board harness. These are layout evidence, not hardware camera/keyboard evidence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], qualifiers="w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LoopBoardShotsTest {
    @get:Rule val rule = createComposeRule()
    private fun shot(name: String, appearance: Appearance, state: String, ime: Boolean = false) {
        rule.setContent {
            FieldRadioTheme(appearance) {
                Box(Modifier.fillMaxSize().background(FieldRadio.colors.surface).padding(top=40.dp,bottom=if(ime) 304.dp else 24.dp)) {
                    ScreenState(state)
                }
            }
        }
        rule.onRoot().captureRoboImage("${System.getProperty("loop.shots")}/$name.png")
    }
    @Composable private fun ScreenState(state: String) {
        val loop = screenFixture()
        when {
            state.startsWith("l1") -> NoLoopScreen("RIDER", when(state) {"l1_loading" -> LoopLoad.Loading; "l1_storage" -> LoopLoad.Failed("KEY UNAVAILABLE"); else -> LoopLoad.Ready},
                if(state=="l1_history") 2 else 0, state=="l1_history", {}, {}, {}, {}, {})
            state.startsWith("l2") -> StartLoopScreen(if(state=="l2_prefill") "MOUNTAIN WALK" else "SUNDAY RIDE", if(state=="l2_custom") TemplateId.CUSTOM else TemplateId.RIDE,
                if(state=="l2_custom") KeyDraft() else KeyDraft.from(LoopTemplate.RIDE), {}, {}, {}, {_,_->}, {})
            state.startsWith("l3") -> {
                val codeState=when(state) {"l3_preparing" -> CodeSession.State.PREPARING; "l3_used" -> CodeSession.State.USED; "l3_expired" -> CodeSession.State.EXPIRED; "l3_locked" -> CodeSession.State.LOCKED; else -> CodeSession.State.OPEN}
                InviteScreen(loop,PairingState(CodeSession(PairingCode.parse("K7QM4XRDP2VE")!!,0,codeState), joinedThisVisitByCode=2),19000, {}, {}, {}, {})
            }
            else -> JoinLoopScreen(if(state=="l4_error") "K7QM-4XRD-P2VE" else "", when(state) {
                "l4_searching" -> JoinPhase.Searching
                "l4_busy" -> JoinPhase.Busy
                "l4_error" -> JoinPhase.Failed("CODE EXPIRED · ASK FOR A NEW ONE")
                "l4_confirm" -> JoinPhase.Confirm(loop.preview)
                else -> JoinPhase.Idle
            },state=="l4_scanning", {}, {}, {}, {}, {}, {}, {}, {}, cameraNeedsSettings=state=="l4_off") {
                // Host-only fixture: production receives a CameraX PreviewView from the route owner.
                Box(Modifier.align(Alignment.Center).rotate(-5f).background(FieldRadio.colors.paper).padding(14.dp)) {
                    QRCanvas(InviteQr.modules(loop),Modifier.size(190.dp))
                }
            }
        }
    }
    @Test fun l1_empty_dark() = shot("l1_empty_dark",Appearance.Dark,"l1_empty")
    @Test fun l1_history_dark() = shot("l1_history_dark",Appearance.Dark,"l1_history")
    @Test fun l1_loading_dark() = shot("l1_loading_dark",Appearance.Dark,"l1_loading")
    @Test fun l1_storage_dark() = shot("l1_storage_dark",Appearance.Dark,"l1_storage")
    @Test fun l2_ride_dark() = shot("l2_ride_dark",Appearance.Dark,"l2_ride")
    @Test fun l2_custom_dark() = shot("l2_custom_dark",Appearance.Dark,"l2_custom")
    @Test fun l2_prefill_dark() = shot("l2_prefill_dark",Appearance.Dark,"l2_prefill")
    @Test fun l3_preparing_dark() = shot("l3_preparing_dark",Appearance.Dark,"l3_preparing")
    @Test fun l3_open_dark() = shot("l3_open_dark",Appearance.Dark,"l3_open")
    @Test fun l3_used_dark() = shot("l3_used_dark",Appearance.Dark,"l3_used")
    @Test fun l3_expired_dark() = shot("l3_expired_dark",Appearance.Dark,"l3_expired")
    @Test fun l3_locked_dark() = shot("l3_locked_dark",Appearance.Dark,"l3_locked")
    @Test fun l4_off_dark() = shot("l4_off_dark",Appearance.Dark,"l4_off")
    @Test fun l4_scanning_dark() = shot("l4_scanning_dark",Appearance.Dark,"l4_scanning")
    @Test fun l4_searching_dark() = shot("l4_searching_dark",Appearance.Dark,"l4_searching")
    @Test fun l4_busy_dark() = shot("l4_busy_dark",Appearance.Dark,"l4_busy")
    @Test fun l4_error_dark() = shot("l4_error_dark",Appearance.Dark,"l4_error")
    @Test fun l4_confirm_dark() = shot("l4_confirm_dark",Appearance.Dark,"l4_confirm")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l2_ride_dark_360_font2() = shot("l2_ride_dark_360_font2",Appearance.Dark,"l2_ride",false)
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l2_ride_dark_360_font2_ime() = shot("l2_ride_dark_360_font2_ime",Appearance.Dark,"l2_ride",true)
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l2_custom_dark_360_font2() = shot("l2_custom_dark_360_font2",Appearance.Dark,"l2_custom",false)
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l2_custom_dark_360_font2_ime() = shot("l2_custom_dark_360_font2_ime",Appearance.Dark,"l2_custom",true)
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l4_error_dark_360_font2() = shot("l4_error_dark_360_font2",Appearance.Dark,"l4_error",false)
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l4_error_dark_360_font2_ime() = shot("l4_error_dark_360_font2_ime",Appearance.Dark,"l4_error",true)
    @Test fun l1_empty_light() = shot("l1_empty_light",Appearance.Light,"l1_empty")
    @Test fun l1_history_light() = shot("l1_history_light",Appearance.Light,"l1_history")
    @Test fun l1_loading_light() = shot("l1_loading_light",Appearance.Light,"l1_loading")
    @Test fun l1_storage_light() = shot("l1_storage_light",Appearance.Light,"l1_storage")
    @Test fun l2_ride_light() = shot("l2_ride_light",Appearance.Light,"l2_ride")
    @Test fun l2_custom_light() = shot("l2_custom_light",Appearance.Light,"l2_custom")
    @Test fun l2_prefill_light() = shot("l2_prefill_light",Appearance.Light,"l2_prefill")
    @Test fun l3_preparing_light() = shot("l3_preparing_light",Appearance.Light,"l3_preparing")
    @Test fun l3_open_light() = shot("l3_open_light",Appearance.Light,"l3_open")
    @Test fun l3_used_light() = shot("l3_used_light",Appearance.Light,"l3_used")
    @Test fun l3_expired_light() = shot("l3_expired_light",Appearance.Light,"l3_expired")
    @Test fun l3_locked_light() = shot("l3_locked_light",Appearance.Light,"l3_locked")
    @Test fun l4_off_light() = shot("l4_off_light",Appearance.Light,"l4_off")
    @Test fun l4_scanning_light() = shot("l4_scanning_light",Appearance.Light,"l4_scanning")
    @Test fun l4_searching_light() = shot("l4_searching_light",Appearance.Light,"l4_searching")
    @Test fun l4_busy_light() = shot("l4_busy_light",Appearance.Light,"l4_busy")
    @Test fun l4_error_light() = shot("l4_error_light",Appearance.Light,"l4_error")
    @Test fun l4_confirm_light() = shot("l4_confirm_light",Appearance.Light,"l4_confirm")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l2_ride_light_360_font2() = shot("l2_ride_light_360_font2",Appearance.Light,"l2_ride",false)
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l2_ride_light_360_font2_ime() = shot("l2_ride_light_360_font2_ime",Appearance.Light,"l2_ride",true)
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l2_custom_light_360_font2() = shot("l2_custom_light_360_font2",Appearance.Light,"l2_custom",false)
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l2_custom_light_360_font2_ime() = shot("l2_custom_light_360_font2_ime",Appearance.Light,"l2_custom",true)
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l4_error_light_360_font2() = shot("l4_error_light_360_font2",Appearance.Light,"l4_error",false)
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun l4_error_light_360_font2_ime() = shot("l4_error_light_360_font2_ime",Appearance.Light,"l4_error",true)
}
