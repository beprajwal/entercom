package com.beprajwal.entercom.app.navigation

import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import com.beprajwal.entercom.TalkScreen
import com.beprajwal.entercom.TalkState
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.loop.LoopTemplate
import com.beprajwal.entercom.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TalkNavigationTest {
    @get:Rule val rule=createComposeRule()
    private val loop=Loop.create("RIDE",LoopTemplate.RIDE,NodeId(7u),"AARAB",1000)
    @Test fun talkHeaderActionsAreFunctionalAndAllSixPresetKeysRemainAvailable() {
        val actions=mutableListOf<String>();val sent=mutableListOf<String>()
        rule.setContent{FieldRadioTheme(Appearance.Dark){TalkScreen(loop,TalkState(),{sent+=it.label},{},
            onLoops={actions+="loops"},onLoopDetail={actions+="detail"},onSettings={actions+="settings"})}}
        rule.onNodeWithTag("talk-loops").assertHeightIsAtLeast(64.dp).performClick()
        rule.onNodeWithTag("talk-loop-detail").performClick()
        rule.onNodeWithTag("talk-settings").assertHeightIsAtLeast(64.dp).performClick()
        assertEquals(listOf("loops","detail","settings"),actions)
        rule.onNodeWithText("NO MEMBERS").assertExists()
        loop.template.keys.forEach{rule.onNodeWithText(it.label).performClick()}
        assertEquals(loop.template.keys.map{it.label},sent)
        rule.onNodeWithText("OFF AIR").assertDoesNotExist()
        rule.onNodeWithText("VOICE UNAVAILABLE").assertExists()
    }
    @Test fun unavailableRuntimeDisablesUserPresetSending() {
        rule.setContent{FieldRadioTheme(Appearance.Dark){TalkScreen(loop,TalkState(),{}, {},canSend=false)}}
        loop.template.keys.forEach{rule.onNodeWithText(it.label).assertIsNotEnabled()}
    }
}
