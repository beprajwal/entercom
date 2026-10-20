package com.beprajwal.entercom.listen.android
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.SpeechRecognizer
import com.beprajwal.entercom.listen.*

/** Own model recognizer, never a microphone. Call download only from an explicit visible S1 action. */
class AndroidSpeechModel(context: Context) : SpeechModelBackend {
    private val app = context.applicationContext
    private var recognizer: SpeechRecognizer? = null
    private var epoch = 0L
    private fun engine(): SpeechRecognizer? {
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(app)) return null
        return recognizer ?: SpeechRecognizer.createOnDeviceSpeechRecognizer(app).also {
            recognizer = it
            it.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {}
                override fun onResults(results: Bundle?) {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }
    override fun check(language: String, onEvidence: (ModelEvidence) -> Unit, onFailure: (String) -> Unit) = onMain {
        val token = ++epoch
        try {
            val engine = engine()
            if (engine == null) { onEvidence(ModelEvidence(false, true, emptySet(), emptySet(), emptySet())); return@onMain }
            engine.checkRecognitionSupport(modelIntent(language), app.mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(support: RecognitionSupport) {
                    if (epoch == token) onEvidence(ModelEvidence(true, true,
                        support.installedOnDeviceLanguages.toSet(), support.pendingOnDeviceLanguages.toSet(), support.supportedOnDeviceLanguages.toSet()))
                }
                override fun onError(error: Int) {
                    if (epoch != token) return
                    if (error == SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)
                        onEvidence(ModelEvidence(true, false, emptySet(), emptySet(), emptySet()))
                    else if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
                        onEvidence(ModelEvidence(true, true, emptySet(), emptySet(), emptySet()))
                    else onFailure("MODEL CHECK · ${recognitionFailure(error).name.uppercase()}")
                }
            })
        } catch (_: UnsupportedOperationException) { if (epoch == token) onEvidence(ModelEvidence(true, false, emptySet(), emptySet(), emptySet())) }
        catch (_: SecurityException) { if (epoch == token) onFailure("MICROPHONE ACCESS REQUIRED") }
        catch (error: Exception) { if (epoch == token) onFailure(error.message ?: "MODEL CHECK FAILED") }
    }
    override fun download(language: String, onEvent: (ModelDownloadEvent) -> Unit) = onMain {
        val token = ++epoch
        try {
            val engine = engine()
            if (engine == null) { onEvent(ModelDownloadEvent.Failed("ON-DEVICE RECOGNITION NOT SUPPORTED")); return@onMain }
            val intent = modelIntent(language)
            if (Build.VERSION.SDK_INT >= 34) {
                engine.triggerModelDownload(intent, app.mainExecutor, object : ModelDownloadListener {
                    override fun onScheduled() { if (epoch == token) onEvent(ModelDownloadEvent.Scheduled) }
                    override fun onProgress(completedPercent: Int) { if (epoch == token) onEvent(ModelDownloadEvent.Progress(completedPercent)) }
                    override fun onSuccess() { if (epoch == token) onEvent(ModelDownloadEvent.Success) }
                    override fun onError(error: Int) { if (epoch == token) onEvent(ModelDownloadEvent.Failed("MODEL DOWNLOAD · ${recognitionFailure(error).name.uppercase()}")) }
                })
            } else { engine.triggerModelDownload(intent); onEvent(ModelDownloadEvent.Scheduled) }
        } catch (_: SecurityException) { if (epoch == token) onEvent(ModelDownloadEvent.Failed("MICROPHONE ACCESS REQUIRED")) }
        catch (error: Exception) { if (epoch == token) onEvent(ModelDownloadEvent.Failed(error.message ?: "MODEL DOWNLOAD FAILED")) }
    }
    override fun close() = onMain {
        epoch++
        val previous = recognizer; recognizer = null
        runCatching { previous?.destroy() }
    }
}
