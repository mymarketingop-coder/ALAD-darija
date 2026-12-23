package com.alad.app.core.dub

import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.tanh

/** Amplifies a sample (-32768..32767). Only the peaks are rounded off, so loud speech does not crackle. */
fun boost(sample: Int, gain: Float): Int {
    val x = sample * gain / 32768f
    val knee = 0.7f
    val y = if (abs(x) <= knee) x else sign(x) * (knee + (1 - knee) * tanh((abs(x) - knee) / (1 - knee)))
    return (y * 32767f).toInt()
}
