package com.beprajwal.entercom.settings

/** Runtime adapters supply these facts. The screen never simulates installation or support. */
sealed interface VoiceModelState {
    data object Checking:VoiceModelState
    data object Unknown:VoiceModelState
    data object DownloadRequested:VoiceModelState
    data class Unsupported(val reason:String):VoiceModelState
    data object NotInstalled:VoiceModelState
    data class Downloading(val progress:Double?=null):VoiceModelState
    data class Failed(val reason:String):VoiceModelState
    data object Installed:VoiceModelState
}
sealed interface FeatureStatus {
    data object Checking:FeatureStatus
    data class Unsupported(val reason:String):FeatureStatus
    data object Inactive:FeatureStatus
    data object Active:FeatureStatus
    data class Paused(val reason:String):FeatureStatus
    data class Failed(val reason:String):FeatureStatus
}
