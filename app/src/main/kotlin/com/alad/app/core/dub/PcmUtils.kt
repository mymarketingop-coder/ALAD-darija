package com.alad.app.core.dub

/** Streaming linear resampler for 16-bit mono audio. */
class Resampler(inRate: Int, outRate: Int) {
    private val step = inRate.toDouble() / outRate
    private var pos = 0.0
    private var last: Short = 0

    fun process(input: ShortArray): ShortArray {
        if (input.isEmpty()) return input
        val out = ShortArray((input.size / step).toInt() + 2)
        var n = 0
        // index 0 is the last sample of the previous block
        while (pos < input.size) {
            val i = pos.toInt()
            val a = if (i == 0) last else input[i - 1]
            val b = input[i]
            out[n++] = (a + (b - a) * (pos - i)).toInt().toShort()
            pos += step
        }
        pos -= input.size
        last = input[input.size - 1]
        return out.copyOf(n)
    }
}

fun ShortArray.toBytes(): ByteArray {
    val b = ByteArray(size * 2)
    for (i in indices) {
        b[i * 2] = (this[i].toInt() and 0xFF).toByte()
        b[i * 2 + 1] = (this[i].toInt() shr 8).toByte()
    }
    return b
}

fun sampleAt(b: ByteArray, i: Int): Int =
    ((b[i * 2 + 1].toInt() shl 8) or (b[i * 2].toInt() and 0xFF))
