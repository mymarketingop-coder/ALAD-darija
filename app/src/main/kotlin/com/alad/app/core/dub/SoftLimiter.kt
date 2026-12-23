package com.alad.app.core.dub

import kotlin.math.abs
import kotlin.math.exp

/**
 * Makes speech much louder without clipping it: the gain drops for an instant on loud
 * sounds and comes back gradually, so quiet parts get the full amplification.
 */
class Limiter {
    private var envelope = 0f
    private val release = exp(-1f / (0.08f * MIX_RATE))

    fun process(sample: Int, gain: Float): Int {
        val x = sample * gain
        envelope = maxOf(abs(x), envelope * release)
        val ceiling = 32000f
        return (if (envelope > ceiling) x * ceiling / envelope else x).toInt()
    }
}
