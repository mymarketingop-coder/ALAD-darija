package com.alad.app.core.offline

import android.content.Context
import android.util.Log
import com.alad.app.R
import com.alad.app.core.LocaleHelper
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class PackState(
    val ready: Boolean = false,
    val running: Boolean = false,
    val message: String = "",
    val progress: Float = 0f
)

/** The files needed to dub without Internet. They are downloaded once. */
object OfflinePacks {
    private const val TAG = "OfflinePacks"
    private const val BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
    private const val TTS = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"
    private const val ASR = "sherpa-onnx-whisper-base"
    /** Translation packs fetched in advance. English is built in. */
    private val LANGUAGES = listOf("ar", "fr", "es")

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null
    private val _state = MutableStateFlow(PackState())
    val state: StateFlow<PackState> = _state

    private fun root(context: Context) = File(context.filesDir, "offline")
    fun ttsDir(context: Context) = File(root(context), TTS)
    fun asrDir(context: Context) = File(root(context), ASR)
    fun vad(context: Context) = File(root(context), "silero_vad.onnx")

    fun isReady(context: Context) = File(root(context), "ready").exists()

    fun refresh(context: Context) {
        if (!_state.value.running) _state.value = _state.value.copy(ready = isReady(context))
    }

    fun download(context: Context) {
        if (job?.isCompleted == false) return
        val app = LocaleHelper.wrap(context.applicationContext)
        _state.value = PackState(running = true)
        job = scope.launch {
            try {
                val root = root(app).apply { mkdirs() }
                if (root.usableSpace < 900L * 1024 * 1024) error(app.getString(R.string.offline_no_space))
                val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()

                if (!vad(app).exists()) {
                    fetch(app, client, BASE + "asr-models/silero_vad.onnx", vad(app), 1)
                }
                archive(app, client, BASE + "asr-models/$ASR.tar.bz2", asrDir(app), 2) {
                    it.endsWith("int8.onnx") || it.endsWith("tokens.txt")
                }
                archive(app, client, BASE + "tts-models/$TTS.tar.bz2", ttsDir(app), 3) { true }

                _state.value = PackState(running = true, message = app.getString(R.string.offline_step_translation), progress = 0.9f)
                val manager = RemoteModelManager.getInstance()
                for (code in LANGUAGES) {
                    coroutineContext.ensureActive()
                    val model = TranslateRemoteModel.Builder(code).build()
                    Tasks.await(manager.download(model, DownloadConditions.Builder().build()), 10, TimeUnit.MINUTES)
                }
                File(root, "ready").writeText("1")
                _state.value = PackState(ready = true, message = app.getString(R.string.offline_ready))
            } catch (e: CancellationException) {
                _state.value = PackState(ready = isReady(app))
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Download failed", e)
                _state.value = PackState(
                    ready = isReady(app),
                    message = app.getString(R.string.offline_failed, (e.message ?: "").take(200))
                )
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    private suspend fun fetch(app: Context, client: OkHttpClient, url: String, out: File, step: Int) {
        val part = File(out.path + ".part")
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code} ${out.name}")
            val body = response.body ?: error("empty")
            val total = body.contentLength()
            var done = 0L
            var shown = 0L
            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        if (done - shown > 1_000_000) {
                            shown = done
                            _state.value = PackState(
                                running = true,
                                message = app.getString(R.string.offline_downloading, step, (done shr 20).toInt()),
                                progress = if (total > 0) done.toFloat() / total else 0f
                            )
                        }
                    }
                }
            }
            if (total > 0 && done != total) error(out.name)
        }
        if (!part.renameTo(out)) error(out.name)
    }

    private suspend fun archive(
        app: Context,
        client: OkHttpClient,
        url: String,
        dir: File,
        step: Int,
        wanted: (String) -> Boolean
    ) {
        val done = File(dir, "complete")
        if (done.exists()) return
        val packed = File(dir.path + ".tar.bz2")
        if (!packed.exists()) fetch(app, client, url, packed, step)
        _state.value = PackState(running = true, message = app.getString(R.string.offline_unpacking, step), progress = 1f)
        dir.deleteRecursively()
        dir.mkdirs()
        try {
            TarArchiveInputStream(BZip2CompressorInputStream(packed.inputStream().buffered())).use { tar ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val entry = tar.nextEntry ?: break
                    val name = entry.name.substringAfterLast('/')
                    // Only plain files, placed directly in the pack folder
                    if (!entry.isFile || entry.name.contains("test_wavs") || name.isEmpty() ||
                        name.startsWith(".") || !wanted(name)
                    ) continue
                    File(dir, name).outputStream().use { output ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = tar.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (e !is CancellationException) packed.delete()
            throw e
        }
        done.writeText("1")
        packed.delete()
    }
}
