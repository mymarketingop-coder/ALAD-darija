package com.alad.app.core.offline

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.UnknownHostException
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

    /** A folder of the phone itself: Android does not erase it with the app. */
    private fun shared() = File(Environment.getExternalStorageDirectory(), "ALAD_packs")

    private fun private(context: Context) = File(context.filesDir, "offline")

    fun canKeep(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun root(context: Context) = if (canKeep(context)) shared() else private(context)

    /** Set once the translation models, which live inside the app, are there. */
    private fun marker(context: Context) = File(context.filesDir, "offline_ready")
    fun ttsDir(context: Context) = File(root(context), TTS)
    fun asrDir(context: Context) = File(root(context), ASR)
    fun vad(context: Context) = File(root(context), "silero_vad.onnx")

    fun egyptianDir(context: Context) = File(root(context), "nllb-egyptian")
    fun egyptianReady(context: Context) = File(egyptianDir(context), "complete").exists()

    /** The extra translation model (about 900 MB) for Egyptian Arabic. */
    fun downloadEgyptian(context: Context) {
        if (job?.isCompleted == false) return
        val app = LocaleHelper.wrap(context.applicationContext)
        _state.value = PackState(ready = isReady(app), running = true)
        job = scope.launch {
            try {
                val dir = egyptianDir(app).apply { mkdirs() }
                val missing = 1000L * 1024 * 1024 - (dir.listFiles()?.sumOf { it.length() } ?: 0L)
                if (dir.usableSpace < missing) error(app.getString(R.string.offline_no_space))
                val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
                val files = listOf(
                    Nllb.TOKENIZER to "https://huggingface.co/facebook/nllb-200-distilled-600M/resolve/main/${Nllb.TOKENIZER}",
                    Nllb.ENCODER to "https://huggingface.co/Xenova/nllb-200-distilled-600M/resolve/main/onnx/${Nllb.ENCODER}",
                    Nllb.DECODER to "https://github.com/mymarketingop-coder/ALAD-darija/releases/download/nllb-egyptian-v1/nllb-decoder-int8.onnx"
                )
                files.forEachIndexed { i, (name, url) ->
                    val out = File(dir, name)
                    if (!out.exists()) fetch(app, client, url, out, i + 1)
                }
                File(dir, "complete").writeText("1")
                _state.value = PackState(ready = isReady(app), message = app.getString(R.string.egypt_ready))
            } catch (e: CancellationException) {
                _state.value = PackState(ready = isReady(app))
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Egyptian download failed", e)
                val reason = if (e is UnknownHostException) app.getString(R.string.offline_no_network)
                else (e.message ?: "").take(200)
                _state.value = PackState(ready = isReady(app), message = app.getString(R.string.offline_failed, reason))
            }
        }
    }

    fun isReady(context: Context) = marker(context).exists() && vad(context).exists() &&
        File(asrDir(context), "complete").exists() && File(ttsDir(context), "complete").exists()

    /** Also moves packs downloaded earlier to the kept folder, once that is allowed. */
    fun refresh(context: Context) {
        if (job?.isCompleted == false) return
        val app = LocaleHelper.wrap(context.applicationContext)
        val old = private(app)
        if (!canKeep(app) || !old.exists()) {
            _state.value = _state.value.copy(ready = isReady(app))
            return
        }
        _state.value = PackState(running = true, message = app.getString(R.string.packs_moving))
        job = scope.launch {
            val text = try {
                if (!old.copyRecursively(shared(), overwrite = true)) error("copy")
                old.deleteRecursively()
                app.getString(R.string.packs_kept)
            } catch (e: Exception) {
                Log.e(TAG, "Could not move the packs", e)
                app.getString(R.string.offline_failed, (e.message ?: "").take(200))
            }
            _state.value = PackState(ready = isReady(app), message = text)
        }
    }

    fun delete(context: Context) {
        if (job?.isCompleted == false) return
        val app = LocaleHelper.wrap(context.applicationContext)
        _state.value = PackState(running = true, message = app.getString(R.string.packs_deleting))
        job = scope.launch {
            marker(app).delete()
            private(app).deleteRecursively()
            if (canKeep(app)) shared().deleteRecursively()
            try {
                val manager = RemoteModelManager.getInstance()
                for (code in LANGUAGES) {
                    Tasks.await(manager.deleteDownloadedModel(TranslateRemoteModel.Builder(code).build()))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Translation models not deleted", e)
            }
            _state.value = PackState(message = app.getString(R.string.packs_deleted))
        }
    }

    fun hasFiles(context: Context) = root(context).exists()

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
                marker(app).writeText("1")
                _state.value = PackState(ready = true, message = app.getString(R.string.offline_ready))
            } catch (e: CancellationException) {
                _state.value = PackState(ready = isReady(app))
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Download failed", e)
                val reason = if (e is UnknownHostException) app.getString(R.string.offline_no_network)
                else (e.message ?: "").take(200)
                _state.value = PackState(ready = isReady(app), message = app.getString(R.string.offline_failed, reason))
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    /** Tries several times and continues a half-downloaded file where it stopped. */
    private suspend fun fetch(app: Context, client: OkHttpClient, url: String, out: File, step: Int) {
        val part = File(out.path + ".part")
        var attempt = 0
        while (true) {
            val before = part.length()
            try {
                fetchOnce(app, client, url, part, step)
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                // Progress since the last cut starts the count again
                if (part.length() > before + 1_000_000) attempt = 0
                if (++attempt > 8) throw e
                _state.value = _state.value.copy(message = app.getString(R.string.offline_retry, attempt))
                delay(minOf(3000L * attempt, 15_000L))
            }
        }
        if (!part.renameTo(out)) error(out.name)
    }

    private suspend fun fetchOnce(app: Context, client: OkHttpClient, url: String, part: File, step: Int) {
        val have = if (part.exists()) part.length() else 0L
        val request = Request.Builder().url(url)
        if (have > 0) request.header("Range", "bytes=$have-")
        client.newCall(request.build()).execute().use { response ->
            if (response.code == 416) {
                part.delete()
                throw IOException("restart")
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val resumed = response.code == 206
            val body = response.body ?: throw IOException("empty")
            var done = if (resumed) have else 0L
            val total = if (body.contentLength() > 0) done + body.contentLength() else -1L
            var shown = 0L
            body.byteStream().use { input ->
                FileOutputStream(part, resumed).use { output ->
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
                                ready = _state.value.ready,
                                running = true,
                                message = app.getString(R.string.offline_downloading, step, (done shr 20).toInt()),
                                progress = if (total > 0) done.toFloat() / total else 0f
                            )
                        }
                    }
                }
            }
            if (total > 0 && done < total) throw IOException("cut")
        }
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
