package com.alad.app.core.dub

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import com.alad.app.R
import com.alad.app.core.LocaleHelper
import com.alad.app.core.audio.AudioUtils
import com.alad.app.core.network.ALADWebSocketManager
import com.alad.app.data.repository.UserPreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

data class FileDubState(
    val running: Boolean = false,
    val message: String = "",
    val progress: Float = 0f,
    val result: Uri? = null
)

/** Dubs a video file and saves the copy in Movies/ALAD. */
object FileDubber {
    private const val TAG = "FileDubber"
    private const val MAX_MINUTES = 10
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null
    private val _state = MutableStateFlow(FileDubState())
    val state: StateFlow<FileDubState> = _state

    fun start(context: Context, video: Uri, keepOriginal: Boolean) {
        if (job?.isCompleted == false) return
        val app = LocaleHelper.wrap(context.applicationContext)
        _state.value = FileDubState(true, app.getString(R.string.file_preparing))
        job = scope.launch {
            val dir = File(app.cacheDir, "dub").apply { deleteRecursively(); mkdirs() }
            try {
                val saved = run(app, dir, video, keepOriginal)
                _state.value = FileDubState(false, app.getString(R.string.file_done), 1f, saved)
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

    private suspend fun run(app: Context, dir: File, video: Uri, keepOriginal: Boolean): Uri {
        val prefs = UserPreferencesRepository(app)
        val apiKey = prefs.apiKeyFlow.first()
        if (apiKey.isBlank()) error(app.getString(R.string.file_no_key))
        checkVideo(app, video, MAX_MINUTES)

        val send = File(dir, "send.pcm")
        val original = File(dir, "original.pcm")
        val dub = File(dir, "dub.pcm")
        decodeAudio(app, video, send, original, coroutineContext)
        translate(app, prefs, apiKey, send, dub)

        _state.value = FileDubState(true, app.getString(R.string.file_saving), 0.95f)
        val mixed = File(dir, "mixed.pcm")
        mix(original, dub, mixed, if (keepOriginal) 0.15f else 0f)
        val aac = File(dir, "audio.m4a")
        encodeAac(mixed, aac, coroutineContext)
        val result = File(dir, "result.mp4")
        muxVideo(app, video, aac, result, coroutineContext)
        return saveToGallery(app, result)
    }

    private suspend fun translate(
        app: Context,
        prefs: UserPreferencesRepository,
        apiKey: String,
        send: File,
        dub: File
    ) {
        val client = OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).build()
        val socket = ALADWebSocketManager(client)
        val timeline = DubTimeline(dub)
        val ready = AtomicBoolean(false)
        val failed = AtomicReference<String?>(null)
        var startedAt = 0L
        var speechAt = -1.0
        var lag = -1.0
        val lastAudioAt = AtomicLong(0L)

        socket.onStatusChanged = { status ->
            if (status == "Gemini Ready") ready.set(true)
            if (status.startsWith("Error") || status.startsWith("Disconnected")) failed.set(status)
        }
        socket.onBinaryMessageReceived = { audio ->
            if (startedAt > 0) {
                val now = SystemClock.elapsedRealtime()
                lastAudioAt.set(now)
                val arrived = (now - startedAt) / 1000.0
                // Remove the translation delay so the voice lines up with the picture
                if (lag < 0) lag = (arrived - maxOf(speechAt, 0.0)).coerceIn(0.0, 8.0)
                timeline.add(audio, arrived - lag)
            }
        }

        try {
            socket.connect(
                apiKey = apiKey,
                sourceLang = "",
                targetLang = prefs.targetLangFlow.first(),
                voicePersona = prefs.voicePersonaFlow.first(),
                targetDialect = prefs.targetDialectFlow.first()
            )
            val deadline = SystemClock.elapsedRealtime() + 20_000
            while (!ready.get()) {
                failed.get()?.let { error(it) }
                if (SystemClock.elapsedRealtime() > deadline) error(app.getString(R.string.file_timeout))
                delay(100)
            }

            // The service expects sound at normal speed: 100 ms of audio every 100 ms
            val total = maxOf(send.length(), 1L)
            val chunk = ByteArray(SEND_RATE / 10 * 2)
            startedAt = SystemClock.elapsedRealtime()
            var index = 0
            send.inputStream().buffered().use { input ->
                while (true) {
                    val n = input.read(chunk)
                    if (n <= 0) break
                    failed.get()?.let { error(it) }
                    val data = chunk.copyOf(n)
                    if (speechAt < 0 && AudioUtils.calculateRms(data) > 500f) speechAt = index / 10.0
                    socket.sendAudioData(data)
                    index++
                    _state.value = FileDubState(
                        true,
                        app.getString(R.string.file_translating),
                        (index * chunk.size.toFloat() / total).coerceAtMost(1f) * 0.9f
                    )
                    delay(startedAt + index * 100L - SystemClock.elapsedRealtime())
                }
            }

            // Send silence until the last sentences have come back
            val silence = ByteArray(SEND_RATE / 10 * 2)
            val inputEnd = SystemClock.elapsedRealtime()
            while (failed.get() == null) {
                val now = SystemClock.elapsedRealtime()
                val quiet = now - maxOf(lastAudioAt.get(), inputEnd)
                if (quiet > 6_000 || now - inputEnd > 40_000) break
                socket.sendAudioData(silence)
                delay(100)
            }
            if (lastAudioAt.get() == 0L) error(failed.get() ?: app.getString(R.string.file_no_speech))
        } finally {
            socket.onStatusChanged = null
            socket.onBinaryMessageReceived = null
            socket.disconnect()
            timeline.close()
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
