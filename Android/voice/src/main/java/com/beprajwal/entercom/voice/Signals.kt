package com.beprajwal.entercom.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Exact recipes shared with Swift's FixturesVoiceTests: Double until final Float rounding. */
object Signals {
    const val SAMPLE_RATE = 16_000

    fun tone440(count: Int = SAMPLE_RATE): FloatArray =
        FloatArray(count) { (0.3 * sin(2 * PI * 440 * it / SAMPLE_RATE)).toFloat() }

    fun noise(count: Int = SAMPLE_RATE): FloatArray {
        if (count == 0) return floatArrayOf()
        var state = 0xE17EC0DEL
        var y = 0.0
        val output = DoubleArray(count) {
            // Signed Long arithmetic deliberately wraps modulo 2^64 (SplitMix64).
            state += 0x9E3779B97F4A7C15uL.toLong()
            var z = state
            z = (z xor (z ushr 30)) * 0xBF58476D1CE4E5B9uL.toLong()
            z = (z xor (z ushr 27)) * 0x94D049BB133111EBuL.toLong()
            z = z xor (z ushr 31)
            val x = (z ushr 11).toDouble() * (1.0 / 9_007_199_254_740_992.0) * 2 - 1
            y = 0.2 * x + 0.8 * y
            y
        }
        val rms = sqrt(output.sumOf { it * it } / count)
        return FloatArray(count) { (output[it] * 0.2 / rms).toFloat() }
    }

    fun rms(samples: FloatArray): Double = if (samples.isEmpty()) 0.0 else
        sqrt(samples.sumOf { it.toDouble() * it.toDouble() } / samples.size)

    fun rmsE4(samples: FloatArray): Int = (rms(samples) * 10_000).roundToInt()

    fun peakHz(samples: FloatArray, offset: Int = 2_000): Double {
        val n = 4_096
        require(offset >= 0)
        if (samples.size < offset + n) return 0.0
        var best = 0
        var bestPower = -1.0
        for (k in 1 until n / 2) {
            var re = 0.0
            var im = 0.0
            val w = 2 * PI * k / n
            for (i in 0 until n) {
                val v = samples[offset + i].toDouble()
                re += v * cos(w * i)
                im -= v * sin(w * i)
            }
            val power = re * re + im * im
            if (power > bestPower) { best = k; bestPower = power }
        }
        return best.toDouble() * SAMPLE_RATE / n
    }
}
