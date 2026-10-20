package com.beprajwal.entercom.settings

import com.beprajwal.entercom.ui.Appearance

/** Requested operator preferences only; permissions and runtime capability are never persisted here. */
data class OperatorPreferences(
    val displayName:String,
    val appearance:Appearance=Appearance.System,
    val earcons:Boolean=true,
    val micStandby:Boolean=false,
    val wakeWord:Boolean=false,
    val earbudVoice:Boolean=false,
)
enum class SettingsOrigin { TALK, MY_LOOPS, NO_LOOP, LOOP }
/** Unknown system state starts false until a monitor supplies a measured snapshot. */
data class SettingsFacts(val microphoneActive:Boolean=false,val notificationsEnabled:Boolean=false)
data class SettingsState(
    val preferences:OperatorPreferences,
    val draftName:String=preferences.displayName,
    val origin:SettingsOrigin=SettingsOrigin.NO_LOOP,
    val facts:SettingsFacts=SettingsFacts(),
    val error:String?=null,
    val saving:Boolean=false,
)
