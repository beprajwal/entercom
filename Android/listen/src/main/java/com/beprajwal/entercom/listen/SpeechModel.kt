package com.beprajwal.entercom.listen
import java.util.Locale

sealed interface SpeechModelState {
    data object Checking : SpeechModelState
    data object Unknown : SpeechModelState
    data object Unsupported : SpeechModelState
    data object AvailableToDownload : SpeechModelState
    data object DownloadRequested : SpeechModelState
    data class Downloading(val percent: Int?) : SpeechModelState {
        init { require(percent == null || percent in 0..100) }
    }
    data object Installed : SpeechModelState
    data class Failed(val reason: String) : SpeechModelState
}
data class ModelEvidence(val engineAvailable: Boolean, val querySupported: Boolean,
    val installed: Set<String>, val pending: Set<String>, val supported: Set<String>)
fun modelState(e: ModelEvidence, language: String): SpeechModelState {
    val tag = language.lowercase(Locale.ROOT)
    fun Set<String>.has() = any { it.lowercase(Locale.ROOT) == tag }
    return when {
        !e.engineAvailable -> SpeechModelState.Unsupported
        !e.querySupported -> SpeechModelState.Unknown
        e.installed.has() -> SpeechModelState.Installed
        e.pending.has() -> SpeechModelState.DownloadRequested
        e.supported.has() -> SpeechModelState.AvailableToDownload
        else -> SpeechModelState.Unsupported
    }
}
