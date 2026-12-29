package com.alad.app.core.dub

/** Removes the silence that voices often put before and after the words. */
fun trimSilence(pcm: ByteArray): ByteArray {
    val count = pcm.size / 2
    fun loud(i: Int) = sampleAt(pcm, i).toShort().toInt().let { it > 250 || it < -250 }
    var first = 0
    while (first < count && !loud(first)) first++
    if (first == count) return pcm
    var last = count - 1
    while (!loud(last)) last--
    val from = maxOf(first - MIX_RATE / 50, 0)
    val to = minOf(last + MIX_RATE / 10, count)
    return pcm.copyOfRange(from * 2, to * 2)
}

/** Plays speech [factor] times faster without making the voice higher (overlap and add). */
fun speedUp(pcm: ByteArray, factor: Double): ByteArray {
    val input = ShortArray(pcm.size / 2) { sampleAt(pcm, it).toShort() }
    val window = MIX_RATE / 25
    val overlap = MIX_RATE / 100
    val search = MIX_RATE / 100
    val hop = window - overlap
    if (input.size < window * 3) return pcm
    val out = ShortArray((input.size / factor).toInt() + window * 2)
    input.copyInto(out, 0, 0, window)
    var written = window
    var step = 1
    while (written - overlap + window <= out.size) {
        val target = (step * hop * factor).toInt()
        if (target + search + window > input.size) break
        // The piece that best continues what is already written
        val at = written - overlap
        var best = target
        var bestScore = -Double.MAX_VALUE
        for (candidate in maxOf(target - search, 0)..target + search) {
            var dot = 0.0
            var energy = 1.0
            var i = 0
            while (i < overlap) {
                val x = input[candidate + i].toDouble()
                dot += x * out[at + i]
                energy += x * x
                i += 2
            }
            val score = dot / kotlin.math.sqrt(energy)
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        for (i in 0 until overlap) {
            val share = i.toFloat() / overlap
            out[at + i] = (out[at + i] * (1 - share) + input[best + i] * share).toInt().toShort()
        }
        input.copyInto(out, written, best + overlap, best + window)
        written += hop
        step++
    }
    return out.copyOf(written).toBytes()
}
