package com.beprajwal.entercom.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 48 kHz → 16 kHz: a normalized 31-tap Hamming-windowed sinc at 6.4 kHz. */
object Decimate3 {
    internal val taps = DoubleArray(31) { i ->
        val x = i - 15
        val cutoff = 6_400.0 / 48_000
        val sinc = if (x == 0) 2 * cutoff else sin(2 * PI * cutoff * x) / (PI * x)
        sinc * (0.54 - 0.46 * cos(2 * PI * i / 30))
    }.let { kernel -> val sum = kernel.sum(); DoubleArray(kernel.size) { kernel[it] / sum } }

    /** Centered convolution with zero extension; discards any incomplete output sample. */
    fun apply(samples48k: FloatArray): FloatArray = FloatArray(samples48k.size / 3) { i ->
        var value = 0.0
        for (k in taps.indices) {
            val index = i * 3 + k - 15
            if (index in samples48k.indices) value += samples48k[index] * taps[k]
        }
        value.toFloat()
    }
}
