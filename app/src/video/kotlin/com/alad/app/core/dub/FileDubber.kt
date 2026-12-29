package com.alad.app.core.dub

import android.content.Context
import android.net.Uri
import android.util.Log
import com.alad.app.R
import com.alad.app.core.LocaleHelper
import com.alad.app.core.offline.OfflineEngine
import com.alad.app.core.offline.OfflinePacks
import com.alad.app.core.saveToGallery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import kotlin.coroutines.CoroutineContext
import java.io.IOException
import kotlin.coroutines.coroutineContext

data class FileDubState(
    val running: Boolean = false,
    val message: String = "",
    val progress: Float = 0f,
    val result: Uri? = null,
    /** The last dubbing is still at hand, so its volumes can be changed without doing it again. */
    val canRemix: Boolean = false
)

data class FileDubOptions(
    val sourceLanguage: String,
    val targetLanguage: String,
    val voice: Int,
    val dubVolume: Float,
    val originalVolume: Float,
    /** With Google and the user's key, instead of the pack on the phone. */
    val online: Boolean = false,
    val apiKey: String = "",
    val style: String = "eg",
    val onlineVoice: String = "Kore"
)

/** A sentence of the video, with its time in seconds. */
data class Line(val start: Double, val end: Double, val text: String)

/** Dubs a video file with the packs and saves the copy in Movies/ALAD. */
object FileDubber {
    private const val TAG = "FileDubber"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null
    private var lastVideo: Uri? = null
    private var note = ""
    private val _state = MutableStateFlow(FileDubState())
    val state: StateFlow<FileDubState> = _state

    private fun folder(app: Context) = File(app.cacheDir, "dub")

    fun start(context: Context, video: Uri, options: FileDubOptions) {
        work(context) { app ->
            lastVideo = null
            note = ""
            val dir = folder(app).apply { deleteRecursively(); mkdirs() }
            if (options.online && options.apiKey.isBlank()) error(app.getString(R.string.file_no_key))
            if (!options.online && !OfflinePacks.isReady(app)) error(app.getString(R.string.offline_need_packs))
            if (!options.online && options.targetLanguage == OfflineEngine.EGYPTIAN && !OfflinePacks.egyptianReady(app)) {
                error(app.getString(R.string.egypt_need))
            }
            // Works on a copy: the permission on the chosen video is lost if the app is closed
            // while dubbing, and some videos (cloud, chat apps) cannot be read piece by piece.
            val input = File(dir, "input")
            copyVideo(app, video, input, coroutineContext)
            val local = Uri.fromFile(input)
            try {
                checkVideo(app, local, if (options.online) OnlineDub.MAX_MINUTES else 24 * 60)
            } catch (e: IOException) {
                error(app.getString(R.string.file_unreadable))
            }
            val send = File(dir, "send.pcm")
            decodeAudio(app, local, send, File(dir, "original.pcm"), coroutineContext)
            if (options.online) {
                note = OnlineDub.dub(app, send, options, File(dir, "dub.pcm")) { message, progress ->
                    _state.value = FileDubState(true, message, progress)
                }
            } else {
                dubTrack(app, send, options, File(dir, "dub.pcm"))
            }
            lastVideo = local
            save(app, local, options.dubVolume, options.originalVolume)
        }
    }

    private fun copyVideo(app: Context, video: Uri, out: File, job: CoroutineContext) {
        val stream = try {
            app.contentResolver.openInputStream(video)
        } catch (e: Exception) {
            null
        } ?: error(app.getString(R.string.file_unreadable))
        stream.use { input ->
            out.outputStream().use { output ->
                val buffer = ByteArray(1 shl 16)
                var copied = 0L
                while (true) {
                    job.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    copied += n
                    // Keeps room for the sound files and the finished copy
                    if (out.parentFile!!.usableSpace < 500L * 1024 * 1024) {
                        error(app.getString(R.string.file_no_space))
                    }
                }
                if (copied == 0L) error(app.getString(R.string.file_unreadable))
            }
        }
    }

    /** Saves a new copy of the last dubbing with other volumes. */
    fun remix(context: Context, dubVolume: Float, originalVolume: Float) {
        val video = lastVideo ?: return
        work(context) { app -> save(app, video, dubVolume, originalVolume) }
    }

    private fun work(context: Context, task: suspend CoroutineScope.(Context) -> Uri) {
        if (job?.isCompleted == false) return
        val app = LocaleHelper.wrap(context.applicationContext)
        _state.value = FileDubState(true, app.getString(R.string.file_preparing))
        job = scope.launch {
            try {
                val saved = task(app)
                _state.value = FileDubState(false, (app.getString(R.string.video_saved) + "\n" + note).trim(), 1f, saved, true)
            } catch (e: CancellationException) {
                _state.value = FileDubState(false, app.getString(R.string.file_cancelled), canRemix = lastVideo != null)
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Dubbing failed", e)
                _state.value = FileDubState(false, (e.message ?: e.toString()).take(300), canRemix = lastVideo != null)
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    private suspend fun save(app: Context, video: Uri, dubVolume: Float, originalVolume: Float): Uri {
        val dir = folder(app)
        _state.value = FileDubState(true, app.getString(R.string.file_saving), 0.95f)
        val mixed = File(dir, "mixed.pcm")
        mix(File(dir, "original.pcm"), File(dir, "dub.pcm"), mixed, originalVolume, dubVolume)
        val aac = File(dir, "audio.m4a")
        encodeAac(mixed, aac, coroutineContext)
        val result = File(dir, "result.mp4")
        muxVideo(app, video, aac, result, coroutineContext)
        val saved = saveToGallery(app, result)
        result.delete()
        mixed.delete()
        return saved
    }

    private suspend fun dubTrack(app: Context, send: File, options: FileDubOptions, dub: File) {
        val job = coroutineContext
        _state.value = FileDubState(true, app.getString(R.string.offline_listening), 0.1f)
        val heard = OfflineEngine.transcribe(app, send, options.sourceLanguage, job) {
            _state.value = FileDubState(true, app.getString(R.string.offline_listening), 0.1f + 0.35f * it)
        }
        if (heard.isEmpty()) error(app.getString(R.string.file_no_speech))
        _state.value = FileDubState(true, app.getString(R.string.file_translating), 0.45f)
        val lines = OfflineEngine.translate(app, heard, options.targetLanguage, job) {
            _state.value = FileDubState(true, app.getString(R.string.file_translating), 0.45f + 0.05f * it)
        }
        if (lines.isEmpty()) error(app.getString(R.string.file_no_speech))
        val speaker = OfflineEngine.Speaker(app, OfflineEngine.spoken(options.targetLanguage), options.voice)
        val timeline = DubTimeline(dub)
        try {
            for ((i, line) in lines.withIndex()) {
                job.ensureActive()
                _state.value = FileDubState(
                    true, app.getString(R.string.file_voicing, i + 1, lines.size), 0.5f + 0.4f * i / lines.size
                )
                // The room left before the next sentence starts
                val next = lines.getOrNull(i + 1)?.start ?: (line.end + 2.0)
                timeline.add(speaker.speak(line.text, next - line.start), line.start, next)
            }
        } finally {
            speaker.release()
            timeline.close()
        }
    }
}
