package com.beprajwal.entercom.listen

/** Framework-free lifecycle facade. Dispatch executes inline on Main or posts to Main. */
interface RecognitionBackend {
    fun start(language: String, labels: List<String>, source: AudioSource, events: (ProviderEvent) -> Unit)
    fun cancel()
    fun close()
}
sealed interface ProviderEvent {
    data object Ready : ProviderEvent
    data object SpeechBegan : ProviderEvent
    data class Text(val text: String, val final: Boolean, val terminal: Boolean, val parts: List<Part> = emptyList()) : ProviderEvent
    data object Ended : ProviderEvent
    data class Failed(val kind: FailureKind) : ProviderEvent
}
class LocalRecognitionController(private val available: () -> Boolean,
    private val createOnDevice: () -> RecognitionBackend,
    private val dispatch: (() -> Unit) -> Unit) : RecognitionPort {
    private var generation = 0L
    private var current: RecognitionBackend? = null
    private var source: AudioSource? = null
    override fun start(session: Long, language: String, labels: List<String>, source: AudioSource,
        events: (RecognitionEvent) -> Unit) = dispatch {
        retire()
        val token = ++generation
        this.source = source
        fun current() = token == generation
        fun terminal(event: RecognitionEvent) {
            if (!current()) return
            retire()
            if (generation == token + 1) events(event)
        }
        try {
            if (!available()) { terminal(RecognitionEvent.Failed(session, FailureKind.LanguageUnsupported)); return@dispatch }
            val backend = createOnDevice()
            if (!current()) { safely { backend.close() }; return@dispatch }
            this.current = backend
            backend.start(language, labels, source) { event -> dispatch callback@{
                if (!current()) return@callback
                when (event) {
                    ProviderEvent.Ready -> events(RecognitionEvent.Ready(session))
                    ProviderEvent.SpeechBegan -> events(RecognitionEvent.SpeechBegan(session))
                    is ProviderEvent.Text -> {
                        events(RecognitionEvent.Text(session, event.text, event.final, event.parts.toList()))
                        if (event.terminal && current()) terminal(RecognitionEvent.Ended(session))
                    }
                    ProviderEvent.Ended -> terminal(RecognitionEvent.Ended(session))
                    is ProviderEvent.Failed -> terminal(RecognitionEvent.Failed(session, event.kind))
                }
            } }
        } catch (_: SecurityException) { terminal(RecognitionEvent.Failed(session, FailureKind.Permission)) }
        catch (_: UnsupportedOperationException) { terminal(RecognitionEvent.Failed(session, FailureKind.UnsupportedSource)) }
        catch (_: Exception) { terminal(RecognitionEvent.Failed(session, FailureKind.Other)) }
    }
    override fun cancel() = dispatch { retire() }
    override fun close() = dispatch { retire() }
    private fun retire() {
        generation++
        val backend = current; current = null
        val pipe = source; source = null
        safely { pipe?.close() }; safely { backend?.cancel() }; safely { backend?.close() }
    }
    private inline fun safely(action: () -> Unit) { try { action() } catch (_: Exception) { /* Retire every resource. */ } }
}
