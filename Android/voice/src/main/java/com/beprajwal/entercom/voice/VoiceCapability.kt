package com.beprajwal.entercom.voice

import java.util.concurrent.CancellationException

/** Runtime codec support; engineering interoperability evidence is not a device eligibility list. */
data class VoiceCapability(val canDecode: Boolean, val canEncode: Boolean, val reason: String?)

object VoiceCapabilities {
    fun evaluate(decoderPresent: Boolean, encoderPresent: Boolean, encoderConfigured: Boolean): VoiceCapability = when {
        !decoderPresent -> VoiceCapability(false,false,"OPUS DECODER UNAVAILABLE")
        !encoderPresent -> VoiceCapability(true,false,"OPUS ENCODER UNAVAILABLE")
        !encoderConfigured -> VoiceCapability(true,false,"OPUS ENCODER CONFIGURATION FAILED")
        else -> VoiceCapability(true,true,null)
    }

    /** The platform owns discovery/configuration and resource cleanup; failures preserve decode-only use. */
    fun discover(decoderPresent: () -> Boolean, encoderPresent: () -> Boolean, configureEncoder: () -> Boolean): VoiceCapability {
        val decoder = available(decoderPresent)
        if (!decoder) return evaluate(false,false,false)
        val encoder = available(encoderPresent)
        return evaluate(true,encoder,encoder && available(configureEncoder))
    }
    private fun available(probe: () -> Boolean): Boolean = try { probe() }
    catch(cancelled: CancellationException) { throw cancelled }
    catch(_: Exception) { false }
}
