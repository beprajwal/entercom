package com.beprajwal.entercom.listen

interface RecognitionPort {
    fun start(session: Long, language: String, labels: List<String>, source: AudioSource,
        events: (RecognitionEvent) -> Unit)
    fun cancel()
    fun close()
}
interface AudioSource { suspend fun write(pcm16: ByteArray); fun close() }
sealed interface RecognitionEvent {
    val session: Long
    data class Ready(override val session: Long) : RecognitionEvent
    data class SpeechBegan(override val session: Long) : RecognitionEvent
    data class Text(override val session: Long, val text: String, val final: Boolean,
        val parts: List<Part> = emptyList()) : RecognitionEvent
    data class Ended(override val session: Long) : RecognitionEvent
    data class Failed(override val session: Long, val kind: FailureKind) : RecognitionEvent
}
data class Part(val text: String, val startMs: Long, val endMs: Long? = null)
enum class FailureKind { NoMatch, SpeechTimeout, Busy, Audio, Client, Permission,
    LanguageUnavailable, LanguageUnsupported, UnsupportedSource, Server, Network, TooManyRequests, Other }
