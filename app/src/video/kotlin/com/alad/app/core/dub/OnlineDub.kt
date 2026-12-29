package com.alad.app.core.dub

import android.content.Context
import android.util.Log
import com.alad.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile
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
            "kw" -> "Kuwaiti Arabic exactly as Kuwaitis speak it in everyday life, in Arabic script"
            "jo" -> "Jordanian colloquial Arabic exactly as people in Amman speak it, in Arabic script"
            "sa" -> "Saudi colloquial Arabic exactly as people in Riyadh speak it, in Arabic script"
            "dz" -> "Algerian Arabic (darja) exactly as people speak it in everyday life, in Arabic script"
            else -> "Egyptian colloquial Arabic exactly as Egyptians speak it in everyday life, " +
                "warm and lively like a human dubbing actor, in Arabic script, with natural punctuation, " +
                "never formal Arabic"
        }
    }

    private fun accent(options: FileDubOptions) = when {
        options.targetLanguage != "ar" -> "the language of the script"
        options.style == "fusha" -> "Modern Standard Arabic"
        options.style == "kw" -> "Kuwaiti Arabic with a Kuwaiti accent"
        options.style == "jo" -> "Jordanian Arabic with an Amman accent"
        options.style == "sa" -> "Saudi Arabic with a Saudi accent"
        options.style == "dz" -> "Algerian Arabic with an Algerian accent"
        else -> "Egyptian colloquial Arabic with a Cairo accent"
    }

    /** The clips are sent about two minutes at a time. */
    private suspend fun translate(
        app: Context,
        gemini: GeminiDub,
        send: File,
        language: String,
        report: (String, Float) -> Unit
    ): List<Line> {
        val clips = findClips(send)
        val groups = mutableListOf<MutableList<Clip>>()
        for (clip in clips) {
            val group = groups.lastOrNull()
            if (group != null && clip.end - group.first().start <= 120) group.add(clip)
            else groups.add(mutableListOf(clip))
        }
        val lines = mutableListOf<Line>()
        RandomAccessFile(send, "r").use { input ->
            for ((g, group) in groups.withIndex()) {
                coroutineContext.ensureActive()
                report(app.getString(R.string.file_translating), 0.1f + 0.3f * g / groups.size)
                val sounds = group.map { clip ->
                    val from = (clip.start * SEND_RATE).toLong() * 2
                    val length = minOf(((clip.end - clip.start) * SEND_RATE).toLong() * 2, input.length() - from)
                    val piece = ByteArray(length.toInt().coerceAtLeast(0))
                    input.seek(from)
                    input.readFully(piece)
                    pcmToWav(piece, piece.size, SEND_RATE) to clip.end - clip.start
                }
                val texts = gemini.translate(sounds, language)
                group.forEachIndexed { i, clip ->
                    val text = texts[i + 1].orEmpty()
                    if (text.isNotBlank()) lines.add(Line(clip.start, clip.end, text))
                }
            }
        }
        return lines
    }

    /** Sentences that follow each other closely are voiced together, which needs fewer requests. */
    private fun group(lines: List<Line>): List<Line> {
        val longest = 12.0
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
                // Up to where the next sentence starts
                val next = blocks.getOrNull(i + 1)?.start ?: (block.end + 2.0)
                timeline.add(quarter(sound), block.start, next)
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
