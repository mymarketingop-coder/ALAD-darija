package com.alad.app.core.dub

import android.content.Context
import android.util.Log
import com.alad.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.DataInputStream
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/**
 * Dubbing through Google with the user's own Gemini key: the soundtrack is translated in pieces,
 * then read by a Gemini voice.
 */
object OnlineDub {
    private const val TAG = "OnlineDub"
    const val MAX_MINUTES = 30

    /** Writes the dub track. Returns a note when only the beginning could be voiced, else "". */
    suspend fun dub(
        app: Context,
        send: File,
        options: FileDubOptions,
        dub: File,
        report: (String, Float) -> Unit
    ): String {
        val gemini = GeminiDub(options.apiKey)
        val lines = translate(app, gemini, send, languageName(options), report)
        if (lines.isEmpty()) error(app.getString(R.string.file_no_speech))
        return voice(app, gemini, lines, options, dub, report)
    }

    private fun languageName(options: FileDubOptions) = when (options.targetLanguage) {
        "fr" -> "French"
        "en" -> "English"
        else -> when (options.style) {
            "fusha" -> "Modern Standard Arabic (fusha), natural and clear, with no dialect words"
            "dz" -> "Algerian Arabic (darja) exactly as people speak it in everyday life, in Arabic script"
            else -> "Egyptian colloquial Arabic exactly as Egyptians speak it in everyday life, " +
                "warm and lively like a human dubbing actor, in Arabic script, with natural punctuation, " +
                "never formal Arabic"
        }
    }

    private fun accent(options: FileDubOptions) = when {
        options.targetLanguage != "ar" -> "the language of the script"
        options.style == "fusha" -> "Modern Standard Arabic"
        options.style == "dz" -> "Algerian Arabic with an Algerian accent"
        else -> "Egyptian colloquial Arabic with a Cairo accent"
    }

    /** The soundtrack is sent in pieces of two minutes, which keeps the timing accurate. */
    private suspend fun translate(
        app: Context,
        gemini: GeminiDub,
        send: File,
        language: String,
        report: (String, Float) -> Unit
    ): List<Line> {
        val lines = mutableListOf<Line>()
        val piece = ByteArray(SEND_RATE * 2 * 120)
        val total = maxOf(send.length(), 1L)
        var done = 0L
        DataInputStream(send.inputStream().buffered()).use { input ->
            while (done < total) {
                coroutineContext.ensureActive()
                val n = minOf(piece.size.toLong(), total - done).toInt()
                if (n < 2) break
                input.readFully(piece, 0, n)
                report(app.getString(R.string.file_translating), 0.1f + 0.3f * done / total)
                lines += gemini.translate(pcmToWav(piece, n, SEND_RATE), language, done / 2.0 / SEND_RATE)
                done += n
            }
        }
        return lines.sortedBy { it.start }
    }

    /** Sentences that follow each other closely are voiced together, which needs fewer requests. */
    private fun group(lines: List<Line>): List<Line> {
        val longest = if (lines.last().end > 300) 25.0 else 12.0
        val blocks = mutableListOf<Line>()
        for (line in lines) {
            val last = blocks.lastOrNull()
            if (last != null && line.start - last.end < 0.7 && line.end - last.start <= longest) {
                blocks[blocks.size - 1] = Line(last.start, line.end, last.text + " " + line.text)
            } else {
                blocks += line
            }
        }
        return blocks
    }

    /** If the quota runs out part of the way, what is done is kept. */
    private suspend fun voice(
        app: Context,
        gemini: GeminiDub,
        lines: List<Line>,
        options: FileDubOptions,
        dub: File,
        report: (String, Float) -> Unit
    ): String {
        val blocks = group(lines)
        val live = LiveSpeaker(options.apiKey, options.onlineVoice, accent(options))
        // One source for the whole video, so the voice does not change on the way
        var useLive = true
        var liveError = ""
        var done = 0
        val timeline = DubTimeline(dub)
        try {
            for ((i, block) in blocks.withIndex()) {
                coroutineContext.ensureActive()
                report(app.getString(R.string.file_voicing, i + 1, blocks.size), 0.4f + 0.5f * i / blocks.size)
                var sound: ByteArray? = null
                var reason = ""
                for (attempt in 0..2) {
                    try {
                        sound = if (useLive) live.speak(block.text) else gemini.speak(block.text, options.onlineVoice)
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Voice failed", e)
                        reason = e.message ?: ""
                        if (useLive && done == 0) {
                            useLive = false
                            liveError = reason
                        } else if (attempt < 2) {
                            delay(60_000)
                        }
                    }
                }
                if (sound == null) {
                    if (done == 0) error("$liveError | $reason")
                    val at = block.start.toInt()
                    return app.getString(R.string.voice_partial, at / 60, at % 60, reason.take(150))
                }
                timeline.add(quarter(sound), block.start)
                done++
            }
        } finally {
            live.close()
            timeline.close()
        }
        return ""
    }

    /** Same level as the voices of the pack: the mixer amplifies the dub four times. */
    private fun quarter(pcm: ByteArray): ByteArray {
        val samples = pcm.size / 2
        var peak = 0
        for (i in 0 until samples) peak = maxOf(peak, abs(sampleAt(pcm, i)))
        if (peak < 300) return pcm
        val gain = 0.25f * 32767f / peak
        return ShortArray(samples) { (sampleAt(pcm, it) * gain).toInt().toShort() }.toBytes()
    }
}
