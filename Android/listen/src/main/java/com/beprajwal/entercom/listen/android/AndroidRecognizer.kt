package com.beprajwal.entercom.listen.android
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionPart
import android.speech.SpeechRecognizer
import com.beprajwal.entercom.listen.*

/** Explicit on-device factory only. Intent flags are requests; device probes establish pipe honor. */
class AndroidRecognizer(context: Context) : RecognitionPort {
    private val app = context.applicationContext
    private val controller = LocalRecognitionController(
        available = { SpeechRecognizer.isOnDeviceRecognitionAvailable(app) },
        createOnDevice = { AndroidBackend(SpeechRecognizer.createOnDeviceSpeechRecognizer(app)) },
        dispatch = ::onMain)
    override fun start(session: Long, language: String, labels: List<String>, source: AudioSource,
        events: (RecognitionEvent) -> Unit) = controller.start(session, language, labels, source, events)
    override fun cancel() = controller.cancel()
    override fun close() = controller.close()
}
private class AndroidBackend(private val recognizer: SpeechRecognizer) : RecognitionBackend {
    override fun start(language: String, labels: List<String>, source: AudioSource, events: (ProviderEvent) -> Unit) {
        val pipe = source as? AudioPipe ?: throw UnsupportedOperationException("SHARED AUDIO SOURCE REQUIRED")
        fun text(bundle: Bundle?, final: Boolean, terminal: Boolean) {
            val value = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            val parts = if (Build.VERSION.SDK_INT >= 34) {
                bundle?.getParcelableArrayList(SpeechRecognizer.RECOGNITION_PARTS, RecognitionPart::class.java)
                    ?.map { Part(it.rawText, it.timestampMillis) }.orEmpty()
            } else emptyList()
            events(ProviderEvent.Text(value, final, terminal, parts))
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { events(ProviderEvent.Ready) }
            override fun onBeginningOfSpeech() { events(ProviderEvent.SpeechBegan) }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) { events(ProviderEvent.Failed(recognitionFailure(error))) }
            override fun onResults(results: Bundle?) { text(results, true, true) }
            override fun onPartialResults(partialResults: Bundle?) { text(partialResults, false, false) }
            override fun onSegmentResults(segmentResults: Bundle) { text(segmentResults, true, false) }
            override fun onEndOfSegmentedSession() { events(ProviderEvent.Ended) }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer.startListening(recognitionIntent(language, labels, pipe.read))
    }
    override fun cancel() { recognizer.cancel() }
    override fun close() { recognizer.destroy() }
}
internal fun recognitionFailure(code: Int): FailureKind = when (code) {
    SpeechRecognizer.ERROR_NO_MATCH -> FailureKind.NoMatch
    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> FailureKind.SpeechTimeout
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> FailureKind.Busy
    SpeechRecognizer.ERROR_AUDIO -> FailureKind.Audio
    SpeechRecognizer.ERROR_CLIENT -> FailureKind.Client
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> FailureKind.Permission
    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> FailureKind.LanguageUnavailable
    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> FailureKind.LanguageUnsupported
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> FailureKind.Network
    SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> FailureKind.Server
    SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> FailureKind.TooManyRequests
    else -> FailureKind.Other
}
