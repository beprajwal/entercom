package com.beprajwal.entercom.listen

import org.junit.Assert.*
import org.junit.Test

/** Synthetic algorithm inputs only; these strings are not device/source-honor evidence. */
class ProbeDiscriminationTest {
    @Test fun pipePhraseAcceptsEveryDeclaredWakeSpellingAsWholeWords() {
        WakeWordDetector.defaultVariants.forEach { wake ->
            assertTrue(wake,ProbeDiscrimination.recordedPipe(listOf("$wake hazard regroup"),"entercom hazard regroup").passed)
        }
        assertTrue(ProbeDiscrimination.recordedPipe(listOf("Enter calm, HAZARD! REGROUP."),"entercom hazard regroup").passed)
        assertTrue(ProbeDiscrimination.recordedPipe(listOf("intercom", "hazard regroup"),"entercom hazard regroup").passed)
        assertFalse(ProbeDiscrimination.recordedPipe(listOf("superintercom hazard regroup"),"entercom hazard regroup").passed)
        assertFalse(ProbeDiscrimination.recordedPipe(listOf("intercom hazard"),"entercom hazard regroup").passed)
        assertFalse(ProbeDiscrimination.recordedPipe(emptyList(),"entercom hazard regroup").passed)
    }
    @Test fun silentPipeRejectsPartialLivePhraseAndAnyOtherRecognizedSpeech() {
        listOf("left", "left puncture", "puncture stopping", "stopped", "unrelated conversation").forEach { text ->
            assertFalse(text,ProbeDiscrimination.silentPipe(listOf(text)).passed)
        }
        assertTrue(ProbeDiscrimination.silentPipe(emptyList()).passed)
        assertTrue(ProbeDiscrimination.silentPipe(listOf("", "...", "  ")).passed)
        assertEquals("LIVE MICROPHONE WORDS RECOGNIZED",ProbeDiscrimination.silentPipe(listOf("left puncture")).reason)
        assertEquals("UNEXPECTED SPEECH FROM SILENT PIPE",ProbeDiscrimination.silentPipe(listOf("unrelated conversation")).reason)
    }
}
