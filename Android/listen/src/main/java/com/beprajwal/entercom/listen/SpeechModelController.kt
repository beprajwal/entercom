package com.beprajwal.entercom.listen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface SpeechModelBackend {
    fun check(language: String, onEvidence: (ModelEvidence) -> Unit, onFailure: (String) -> Unit)
    fun download(language: String, onEvent: (ModelDownloadEvent) -> Unit)
    fun close()
}
sealed interface ModelDownloadEvent {
    data object Scheduled : ModelDownloadEvent
    data class Progress(val percent: Int?) : ModelDownloadEvent
    data object Success : ModelDownloadEvent
    data class Failed(val reason: String) : ModelDownloadEvent
}
/** Owner-dispatcher model projection. Only explicit download() initiates a network-capable OS request. */
class SpeechModelController(val language: String, private val backend: SpeechModelBackend) : AutoCloseable {
    private val mutableState = MutableStateFlow<SpeechModelState>(SpeechModelState.Unknown)
    val state: StateFlow<SpeechModelState> = mutableState.asStateFlow()
    private var generation = 0L
    private var closed = false
    private var downloading = false
    fun refresh() {
        if (closed || downloading) return
        val token = ++generation
        mutableState.value = SpeechModelState.Checking
        if (closed || token != generation) return
        try {
            backend.check(language, onEvidence = {
                if (!closed && token == generation) mutableState.value = modelState(it, language)
            }, onFailure = { if (!closed && token == generation) mutableState.value = SpeechModelState.Failed(it) })
        } catch (error: Exception) { if (!closed && token == generation) mutableState.value = SpeechModelState.Failed(error.message ?: "MODEL CHECK FAILED") }
    }
    fun download() {
        if (closed || downloading || state.value == SpeechModelState.Installed) return
        val token = ++generation
        downloading = true; mutableState.value = SpeechModelState.DownloadRequested
        if (closed || token != generation) return
        try {
            backend.download(language) callback@{ event ->
                if (closed || token != generation) return@callback
                when (event) {
                    ModelDownloadEvent.Scheduled -> { generation++; downloading = false; mutableState.value = SpeechModelState.DownloadRequested }
                    is ModelDownloadEvent.Progress -> {
                        if (event.percent != null && event.percent !in 0..100) {
                            generation++; downloading = false; mutableState.value = SpeechModelState.Failed("INVALID MODEL PROGRESS")
                        } else mutableState.value = SpeechModelState.Downloading(event.percent)
                    }
                    ModelDownloadEvent.Success -> { downloading = false; refresh() }
                    is ModelDownloadEvent.Failed -> { generation++; downloading = false; mutableState.value = SpeechModelState.Failed(event.reason) }
                }
            }
        } catch (error: Exception) { downloading = false
            if (!closed && token == generation) mutableState.value = SpeechModelState.Failed(error.message ?: "MODEL DOWNLOAD FAILED") }
    }
    override fun close() { if (closed) return; closed = true; generation++; downloading = false; backend.close() }
}
