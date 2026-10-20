package com.beprajwal.entercom.ble

/** Small seedable generator so noisy runs repeat exactly (`core`'s test `SplitMix64`). */
class SplitMix64(private var state: ULong) {
    fun next(): ULong {
        state += 0x9E3779B97F4A7C15uL
        var z = state
        z = (z xor (z shr 30)) * 0xBF58476D1CE4E5B9uL
        z = (z xor (z shr 27)) * 0x94D049BB133111EBuL
        return z xor (z shr 31)
    }

    /**
     * Uniform-ish in [range] by modulo. Swift's `Int.random(in:using:)` uses
     * Lemire's method, so the draws differ from the Swift suites': tests that
     * depend on them hold statistical bounds, not exact sequences.
     */
    fun nextInt(range: IntRange): Int = (next() % (range.last - range.first + 1).toULong()).toInt() + range.first

    fun nextBoolean(): Boolean = next() and 1uL == 1uL
}
