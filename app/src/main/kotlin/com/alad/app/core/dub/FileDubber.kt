package com.alad.app.core.dub

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.alad.app.R
import com.alad.app.core.LocaleHelper
import com.alad.app.data.repository.UserPreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import com.alad.app.presentation.main.supportedLanguages
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import kotlin.coroutines.coroutineContext

data class FileDubState(
    val running: Boolean = false,
    val message: String = "",
    val progress: Float = 0f,
    val result: Uri? = null
)

data class FileDubOptions(
    val style: String,
    val voice: String,
    val keepOriginal: Boolean,
    val phoneFallback: Boolean
)

/** Dubs a video file and saves the copy in Movies/ALAD. */
object FileDubber {
    private const val TAG = "FileDubber"
    private const val MAX_MINUTES = 30
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null
    private val _state = MutableStateFlow(FileDubState())
    val state: StateFlow<FileDubState> = _state

    fun start(context: Context, video: Uri, options: FileDubOptions) {
        if (job?.isCompleted == false) return
        val app = LocaleHelper.wrap(context.applicationContext)
        _state.value = FileDubState(true, app.getString(R.string.file_preparing))
        job = scope.launch {
            val dir = File(app.cacheDir, "dub").apply { deleteRecursively(); mkdirs() }
            try {
                val (saved, report) = run(app, dir, video, options)
                _state.value = FileDubState(false, report, 1f, saved)
            } catch (e: CancellationException) {
                _state.value = FileDubState(false, app.getString(R.string.file_cancelled))
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Dubbing failed", e)
                _state.value = FileDubState(false, app.getString(R.string.file_failed, e.message ?: ""))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    private suspend fun run(app: Context, dir: File, video: Uri, options: FileDubOptions): Pair<Uri, String> {
        val prefs = UserPreferencesRepository(app)
        val apiKey = prefs.apiKeyFlow.first()
        if (apiKey.isBlank()) error(app.getString(R.string.file_no_key))
        checkVideo(app, video, MAX_MINUTES)

        val send = File(dir, "send.pcm")
        val original = File(dir, "original.pcm")
        val dub = File(dir, "dub.pcm")
        decodeAudio(app, video, send, original, coroutineContext)

        val gemini = GeminiDub(apiKey)
        val language = prefs.targetLangFlow.first().split("-")[0]
        val lines = translate(app, gemini, send, languageName(language, options.style))
        if (lines.isEmpty()) error(app.getString(R.string.file_no_speech))
        val note = voice(app, dir, gemini, lines, language, options, dub)

        _state.value = FileDubState(true, app.getString(R.string.file_saving), 0.95f)
        val mixed = File(dir, "mixed.pcm")
        mix(original, dub, mixed, if (options.keepOriginal) 0.15f else 0f)
        val aac = File(dir, "audio.m4a")
        encodeAac(mixed, aac, coroutineContext)
        val result = File(dir, "result.mp4")
        muxVideo(app, video, aac, result, coroutineContext)
        // Lengths help to spot a soundtrack or a voice that stops too early
        val videoSeconds = original.length() / 2 / MIX_RATE
        val voiceSeconds = dub.length() / 2 / MIX_RATE
        return saveToGallery(app, result) to
            app.getString(R.string.file_report, videoSeconds.toInt(), voiceSeconds.toInt(), note)
    }

    private fun languageName(code: String, style: String): String {
        if (code == "ar") {
            return when (style) {
                "fusha" -> "Modern Standard Arabic (fusha), natural and clear, with no dialect words"
                "dz" -> "Algerian Arabic (darja) exactly as people speak it in everyday life, in Arabic script"
                else -> "Egyptian colloquial Arabic exactly as Egyptians speak it in everyday life, " +
                    "warm and lively like a human dubbing actor, in Arabic script, with natural punctuation, " +
                    "never formal Arabic"
            }
        }
        val label = supportedLanguages.find { it.first == code }?.second ?: code
        return label.substringAfter(' ')
    }

    /** The soundtrack is sent in pieces of four minutes to stay under the request size limit. */
    private suspend fun translate(app: Context, gemini: GeminiDub, send: File, language: String): List<Line> {
        val lines = mutableListOf<Line>()
        val piece = ByteArray(SEND_RATE * 2 * 240)
        val total = maxOf(send.length(), 1L)
        var done = 0L
        java.io.DataInputStream(send.inputStream().buffered()).use { input ->
            while (done < total) {
                coroutineContext.ensureActive()
                val n = minOf(piece.size.toLong(), total - done).toInt()
                if (n < 2) break
                input.readFully(piece, 0, n)
                _state.value = FileDubState(
                    true, app.getString(R.string.file_translating), 0.1f + 0.3f * done / total
                )
                lines += gemini.translate(pcmToWav(piece, n, SEND_RATE), language, done / 2.0 / SEND_RATE)
                done += n
            }
        }
        return lines.sortedBy { it.start }
    }

    /** Nearby sentences are voiced together, which needs far fewer requests. */
    private fun group(lines: List<Line>): List<Line> {
        // Long videos use longer passages, to stay within the number of free requests
        val longest = if (lines.last().end > 300) 45.0 else 20.0
        val blocks = mutableListOf<Line>()
        for (line in lines) {
            val last = blocks.lastOrNull()
            if (last != null && line.start - last.end < 1.0 && line.end - last.start <= longest) {
                blocks[blocks.size - 1] = Line(last.start, line.end, last.text + " " + line.text)
            } else {
                blocks += line
            }
        }
        return blocks
    }

    /** Fills the voice track and returns which voice was used. */
    private suspend fun voice(
        app: Context,
        dir: File,
        gemini: GeminiDub,
        lines: List<Line>,
        language: String,
        options: FileDubOptions,
        dub: File
    ): String {
        val blocks = group(lines)
        suspend fun fill(speak: suspend (String) -> ByteArray) {
            dub.delete()
            val timeline = DubTimeline(dub)
            try {
                blocks.forEachIndexed { i, block ->
                    coroutineContext.ensureActive()
                    _state.value = FileDubState(
                        true, app.getString(R.string.file_voicing, i + 1, blocks.size), 0.4f + 0.5f * i / blocks.size
                    )
                    timeline.add(speak(block.text), block.start)
                }
            } finally {
                timeline.close()
            }
        }
        return try {
            fill { gemini.speak(it, options.voice) }
            app.getString(R.string.voice_gemini)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!options.phoneFallback) throw e
            Log.w(TAG, "Gemini voice unavailable, using the phone voice", e)
            val phone = PhoneVoice.open(app, language, dir)
            try {
                fill { phone.speak(it) }
            } finally {
                phone.close()
            }
            app.getString(R.string.voice_phone, e.message ?: "")
        }
    }

    private fun saveToGallery(app: Context, file: File): Uri {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "ALAD_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ALAD")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error(app.getString(R.string.file_save_error))
        try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }
}
