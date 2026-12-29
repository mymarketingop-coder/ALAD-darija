package com.alad.app.core.dub

import java.io.File
import kotlin.math.sqrt

/** A stretch of the soundtrack between two pauses, in seconds. */
data class Clip(val start: Double, val end: Double)

private const val FRAME = SEND_RATE / 10

/** Cuts the 16 kHz soundtrack at its pauses, in clips of about 3 to 10 seconds. */
fun findClips(sound: File): List<Clip> {
    val levels = ArrayList<Float>()
    sound.inputStream().buffered().use { input ->
        val bytes = ByteArray(FRAME * 2)
        while (true) {
            var n = 0
            while (n < bytes.size) {
                val r = input.read(bytes, n, bytes.size - n)
                if (r < 0) break
                n += r
            }
            if (n < 2) break
            var sum = 0.0
            for (i in 0 until n / 2) {
                val x = sampleAt(bytes, i).toShort().toDouble()
                sum += x * x
            }
            levels.add(sqrt(sum / (n / 2)).toFloat())
            if (n < bytes.size) break
        }
    }
    if (levels.isEmpty()) return emptyList()
    val sorted = levels.sorted()
    // Above the background noise, but never so high that soft speech is lost
    val quiet = (sorted[sorted.size / 10] * 2.5f).coerceIn(120f, 900f)
    val clips = mutableListOf<Clip>()
    var from = 0
    while (from < levels.size) {
        if (levels[from] < quiet) {
            from++
            continue
        }
        var end = minOf(from + 100, levels.size)
        var cut = -1
        var i = from + 30
        while (i + 2 < end) {
            if (levels[i] < quiet && levels[i + 1] < quiet && levels[i + 2] < quiet) {
                cut = i
                break
            }
            i++
        }
        // A short sentence followed by a long silence ends there
        if (cut < 0) {
            var silent = 0
            for (j in from until end) {
                silent = if (levels[j] < quiet) silent + 1 else 0
                if (silent == 10) {
                    cut = j - 9
                    break
                }
            }
        }
        if (cut < 0 && end < levels.size) {
            cut = (from + 30 until end).minByOrNull { levels[it] } ?: end
        }
        if (cut > from) end = cut
        var last = end
        while (last > from + 1 && levels[last - 1] < quiet) last--
        if (last - from >= 3) clips.add(Clip(from / 10.0, last / 10.0))
        from = end
    }
    return clips
}
