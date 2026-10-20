package com.beprajwal.entercom.listen
import org.junit.Assert.*
import org.junit.Test
class SpeechModelTest {
    @Test fun onlyInstalledLocalLanguageIsReady() {
        val e = ModelEvidence(true, true, setOf("en-US"), setOf("fr-FR"), setOf("de-DE"))
        assertEquals(SpeechModelState.Installed, modelState(e, "EN-us"))
        assertEquals(SpeechModelState.DownloadRequested, modelState(e, "fr-FR"))
        assertEquals(SpeechModelState.AvailableToDownload, modelState(e, "de-DE"))
        assertEquals(SpeechModelState.Unsupported, modelState(e, "en-GB"))
        assertEquals(SpeechModelState.Unknown, modelState(e.copy(querySupported=false), "en-US"))
        assertEquals(SpeechModelState.Unsupported, modelState(e.copy(engineAvailable=false), "en-US"))
    }
    @Test fun onlineOnlyLanguageCannotBecomeInstalled() {
        assertEquals(SpeechModelState.Unsupported,
            modelState(ModelEvidence(true, true, emptySet(), emptySet(), emptySet()), "en-US"))
    }
}
