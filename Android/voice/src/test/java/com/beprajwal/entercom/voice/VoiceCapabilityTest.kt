package com.beprajwal.entercom.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceCapabilityTest {
    @Test fun missingEncoderKeepsPlaybackAvailable() {
        assertEquals(VoiceCapability(true,false,"OPUS ENCODER UNAVAILABLE"),VoiceCapabilities.evaluate(true,false,false))
    }
    @Test fun configuredEncoderCanSendWithoutDeviceIdentity() {
        assertEquals(VoiceCapability(true,true,null),VoiceCapabilities.evaluate(true,true,true))
    }
    @Test fun encoderConfigurationFailureKeepsPlaybackAvailable() {
        assertEquals(VoiceCapability(true,false,"OPUS ENCODER CONFIGURATION FAILED"),VoiceCapabilities.evaluate(true,true,false))
    }
    @Test fun decoderAbsenceTakesPriorityOverEncoderSupport() {
        for(encoder in listOf(false,true)) assertEquals(VoiceCapability(false,false,"OPUS DECODER UNAVAILABLE"),VoiceCapabilities.evaluate(false,encoder,true))
    }
    @Test fun encoderDiscoveryFailureIsUnsupportedAndDoesNotConfigure() {
        var configured=false
        assertEquals(VoiceCapability(true,false,"OPUS ENCODER UNAVAILABLE"),VoiceCapabilities.discover({true},{error("discovery")},{configured=true;true}))
        assertFalse(configured)
    }
    @Test fun decoderDiscoveryFailureDoesNotProbeEncoder() {
        var probed=false
        assertEquals(VoiceCapability(false,false,"OPUS DECODER UNAVAILABLE"),VoiceCapabilities.discover({error("decoder")},{probed=true;true},{true}))
        assertFalse(probed)
    }
    @Test fun configureExceptionIsRecoverableDecodeOnly() {
        assertEquals(VoiceCapability(true,false,"OPUS ENCODER CONFIGURATION FAILED"),VoiceCapabilities.discover({true},{true},{error("configure")}))
    }
    @Test(expected=java.util.concurrent.CancellationException::class)
    fun cancellationIsNotAnUnsupportedDevice() {
        VoiceCapabilities.discover({true},{throw java.util.concurrent.CancellationException()},{true})
    }

}
