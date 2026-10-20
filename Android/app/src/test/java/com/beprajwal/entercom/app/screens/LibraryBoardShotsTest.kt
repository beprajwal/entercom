package com.beprajwal.entercom.app.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.app.loop.*
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.RosterEntry
import com.beprajwal.entercom.loop.*
import com.beprajwal.entercom.ui.*
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Native host layout evidence, not device keyboard or radio evidence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], qualifiers="en-rUS-w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryBoardShotsTest {
    @get:Rule val rule = createComposeRule()
    private fun shot(name: String, appearance: Appearance, state: String) {
        rule.setContent { FieldRadioTheme(appearance) {
            Box(Modifier.fillMaxSize().background(FieldRadio.colors.surface).padding(top=40.dp,bottom=24.dp)) { Page(state) }
        } }
        rule.onRoot().captureRoboImage("${System.getProperty("loop.shots")}/$name.png")
    }
    @Composable private fun Page(state: String) {
        val loop = screenFixture()
        val time = 1760010000000L
        val old = Loop.create("MOUNTAIN WALK",LoopTemplate.TREK,NodeId(7u),"RIDER",time)
        var library = LoopLibrary().add(old,time-200000).retire(old.loopId,PastReason.Left,time-100000).add(loop,time)
        val past = library.past.single()
        if(state=="lp1_saved") {
            val home = Loop.create("HOME",LoopTemplate.HOME,NodeId(7u),"RIDER",time)
            library = library.add(home,time-10000).activate(loop.loopId,time)
        }
        val error = if(state.contains("failed")) "KEY NOT DELETED YET · STORAGE ERROR" else null
        when {
            state.startsWith("lp1") -> MyLoopsScreen(LoopState(if(state=="lp1_empty") LoopLibrary() else library,
                LoopLoad.Ready,LoopRoute.MyLoops,endingUntilMillis=if(state=="lp1_grace") time+19000 else null),2,time,{}, {}, {}, {}, {}, {})
            state.startsWith("lp2") -> {
                val shown = when(state) { "lp2_member" -> loop.withoutSigningKey
                    "lp2_v1" -> Loop(loop.loopId,loop.keyData,loop.config); else -> loop }
                val roster = if(state=="lp2_empty") emptyList() else listOf(RosterEntry(NodeId(7u),"RIDER",1,98.0),
                    RosterEntry(NodeId(8u),"ANA",2,42.0),RosterEntry(NodeId(9u),"SAM",3,0.0))
                LoopDetailScreen(shown,roster,100.0,{}, {}, {}, {}, {})
            }
            state=="lp3_confirm" -> EndLoopConfirmScreen(loop,{}, {})
            state.startsWith("lp4") -> LoopEndedScreen(past.copy(reason=PastReason.EndedBy("ANA")),error,{})
            state.startsWith("lp5") -> PastLoopScreen(if(state=="lp5_ended") past.copy(reason=PastReason.EndedBy("ANA")) else past,{}, {}, {},error)
            state=="leave" -> LeaveLoopConfirmScreen(loop.name,{}, {})
            state=="remove" -> RemovePastConfirmScreen(past.name,{}, {})
            else -> KeyEditorScreen(loop,when(state) {
                "k1_duplicate" -> KeyDraft(listOf("HELP","HELP","WAIT","GO","LEFT","RIGHT"))
                "k1_long" -> KeyDraft(listOf("SIXTEEN BYTE KEY!","HELP","WAIT","ON MY WAY","WHERE ARE YOU?","DONE"))
                else -> KeyDraft.from(loop.template)
            },TemplateId.CUSTOM,{}, {}, { _ -> }, {})
        }
    }
    @Test fun lp1_saved_dark() = shot("lp1_saved_dark",Appearance.Dark,"lp1_saved")
    @Test fun lp1_saved_light() = shot("lp1_saved_light",Appearance.Light,"lp1_saved")
    @Test fun lp1_active_dark() = shot("lp1_active_dark",Appearance.Dark,"lp1_active")
    @Test fun lp1_empty_dark() = shot("lp1_empty_dark",Appearance.Dark,"lp1_empty")
    @Test fun lp1_grace_dark() = shot("lp1_grace_dark",Appearance.Dark,"lp1_grace")
    @Test fun lp2_starter_dark() = shot("lp2_starter_dark",Appearance.Dark,"lp2_starter")
    @Test fun lp2_member_dark() = shot("lp2_member_dark",Appearance.Dark,"lp2_member")
    @Test fun lp2_v1_dark() = shot("lp2_v1_dark",Appearance.Dark,"lp2_v1")
    @Test fun lp2_empty_dark() = shot("lp2_empty_dark",Appearance.Dark,"lp2_empty")
    @Test fun lp3_confirm_dark() = shot("lp3_confirm_dark",Appearance.Dark,"lp3_confirm")
    @Test fun lp4_deleted_dark() = shot("lp4_deleted_dark",Appearance.Dark,"lp4_deleted")
    @Test fun lp4_failed_dark() = shot("lp4_failed_dark",Appearance.Dark,"lp4_failed")
    @Test fun lp5_left_dark() = shot("lp5_left_dark",Appearance.Dark,"lp5_left")
    @Test fun lp5_ended_dark() = shot("lp5_ended_dark",Appearance.Dark,"lp5_ended")
    @Test fun lp5_failed_dark() = shot("lp5_failed_dark",Appearance.Dark,"lp5_failed")
    @Test fun k1_valid_dark() = shot("k1_valid_dark",Appearance.Dark,"k1_valid")
    @Test fun k1_duplicate_dark() = shot("k1_duplicate_dark",Appearance.Dark,"k1_duplicate")
    @Test fun k1_long_dark() = shot("k1_long_dark",Appearance.Dark,"k1_long")
    @Test fun leave_dark() = shot("leave_dark",Appearance.Dark,"leave")
    @Test fun remove_dark() = shot("remove_dark",Appearance.Dark,"remove")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun lp1_active_dark_360_font2() = shot("lp1_active_dark_360_font2",Appearance.Dark,"lp1_active")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun lp2_starter_dark_360_font2() = shot("lp2_starter_dark_360_font2",Appearance.Dark,"lp2_starter")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun lp3_confirm_dark_360_font2() = shot("lp3_confirm_dark_360_font2",Appearance.Dark,"lp3_confirm")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun lp4_failed_dark_360_font2() = shot("lp4_failed_dark_360_font2",Appearance.Dark,"lp4_failed")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun lp5_failed_dark_360_font2() = shot("lp5_failed_dark_360_font2",Appearance.Dark,"lp5_failed")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun k1_duplicate_dark_360_font2() = shot("k1_duplicate_dark_360_font2",Appearance.Dark,"k1_duplicate")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun leave_dark_360_font2() = shot("leave_dark_360_font2",Appearance.Dark,"leave")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun remove_dark_360_font2() = shot("remove_dark_360_font2",Appearance.Dark,"remove")
    @Test fun lp1_active_light() = shot("lp1_active_light",Appearance.Light,"lp1_active")
    @Test fun lp1_empty_light() = shot("lp1_empty_light",Appearance.Light,"lp1_empty")
    @Test fun lp1_grace_light() = shot("lp1_grace_light",Appearance.Light,"lp1_grace")
    @Test fun lp2_starter_light() = shot("lp2_starter_light",Appearance.Light,"lp2_starter")
    @Test fun lp2_member_light() = shot("lp2_member_light",Appearance.Light,"lp2_member")
    @Test fun lp2_v1_light() = shot("lp2_v1_light",Appearance.Light,"lp2_v1")
    @Test fun lp2_empty_light() = shot("lp2_empty_light",Appearance.Light,"lp2_empty")
    @Test fun lp3_confirm_light() = shot("lp3_confirm_light",Appearance.Light,"lp3_confirm")
    @Test fun lp4_deleted_light() = shot("lp4_deleted_light",Appearance.Light,"lp4_deleted")
    @Test fun lp4_failed_light() = shot("lp4_failed_light",Appearance.Light,"lp4_failed")
    @Test fun lp5_left_light() = shot("lp5_left_light",Appearance.Light,"lp5_left")
    @Test fun lp5_ended_light() = shot("lp5_ended_light",Appearance.Light,"lp5_ended")
    @Test fun lp5_failed_light() = shot("lp5_failed_light",Appearance.Light,"lp5_failed")
    @Test fun k1_valid_light() = shot("k1_valid_light",Appearance.Light,"k1_valid")
    @Test fun k1_duplicate_light() = shot("k1_duplicate_light",Appearance.Light,"k1_duplicate")
    @Test fun k1_long_light() = shot("k1_long_light",Appearance.Light,"k1_long")
    @Test fun leave_light() = shot("leave_light",Appearance.Light,"leave")
    @Test fun remove_light() = shot("remove_light",Appearance.Light,"remove")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun lp1_active_light_360_font2() = shot("lp1_active_light_360_font2",Appearance.Light,"lp1_active")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun lp2_starter_light_360_font2() = shot("lp2_starter_light_360_font2",Appearance.Light,"lp2_starter")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun lp3_confirm_light_360_font2() = shot("lp3_confirm_light_360_font2",Appearance.Light,"lp3_confirm")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun lp4_failed_light_360_font2() = shot("lp4_failed_light_360_font2",Appearance.Light,"lp4_failed")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun lp5_failed_light_360_font2() = shot("lp5_failed_light_360_font2",Appearance.Light,"lp5_failed")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun k1_duplicate_light_360_font2() = shot("k1_duplicate_light_360_font2",Appearance.Light,"k1_duplicate")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun leave_light_360_font2() = shot("leave_light_360_font2",Appearance.Light,"leave")
    @Test @Config(qualifiers="w360dp-h800dp-xxhdpi",fontScale=2f)
    fun remove_light_360_font2() = shot("remove_light_360_font2",Appearance.Light,"remove")
}
