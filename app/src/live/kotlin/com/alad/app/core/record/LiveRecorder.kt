package com.alad.app.core.record

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.alad.app.R
import com.alad.app.core.LocaleHelper
import com.alad.app.core.dub.DubTimeline
import com.alad.app.core.saveToGallery
import com.alad.app.core.dub.MIX_RATE
import com.alad.app.core.dub.Resampler
import com.alad.app.core.dub.encodeAac
import com.alad.app.core.dub.mix
import com.alad.app.core.dub.muxVideo
import com.alad.app.core.dub.sampleAt
import com.alad.app.core.dub.toBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

data class RecordState(val recording: Boolean = false, val saving: Boolean = false, val message: String = "")

/** Records the screen with the dubbed voice during live dubbing, then saves it in Movies/ALAD. */
object LiveRecorder {
    private const val TAG = "LiveRecorder"
    private const val MAX_MS = 120 * 60 * 1000
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val _state = MutableStateFlow(RecordState())
    val state: StateFlow<RecordState> = _state

    class Take(val dir: File, val seconds: Double)

    private class Session(
        val dir: File,
        val recorder: MediaRecorder,
        val dub: DubTimeline,
        val source: DubTimeline,
        val startedAt: Long
    ) {
        val resampler = Resampler(16000, MIX_RATE)
    }

    @Volatile private var session: Session? = null
    /** Android 14 allows one mirror per permission: it is kept between two recordings. */
    private var mirror: VirtualDisplay? = null

    fun releaseMirror() {
        mirror?.release()
        mirror = null
    }

    private fun prefs(context: Context) = context.getSharedPreferences("alad_ui", Context.MODE_PRIVATE)
    fun isEnabled(context: Context) = prefs(context).getBoolean("live_record", false)
    fun setEnabled(context: Context, on: Boolean) = prefs(context).edit().putBoolean("live_record", on).apply()
    fun isLandscape(context: Context) = prefs(context).getBoolean("record_landscape", true)
    fun setLandscape(context: Context, on: Boolean) = prefs(context).edit().putBoolean("record_landscape", on).apply()

    private fun toast(context: Context, text: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }

    /** Can be called several times during one projection, between two [stop]. */
    fun start(context: Context, projection: MediaProjection) {
        val app = LocaleHelper.wrap(context.applicationContext)
        var recorder: MediaRecorder? = null
        try {
            val dir = File(app.cacheDir, "live/${System.currentTimeMillis()}").apply { mkdirs() }
            val landscape = isLandscape(app)
            val width = if (landscape) 1280 else 720
            val height = if (landscape) 720 else 1280
            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(app) else MediaRecorder()
            recorder = r
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(width, height)
            r.setVideoFrameRate(30)
            r.setVideoEncodingBitRate(3_000_000)
            r.setMaxDuration(MAX_MS)
            r.setOutputFile(File(dir, "picture.mp4").path)
            r.prepare()
            val dpi = app.resources.displayMetrics.densityDpi
            val shown = mirror
            if (shown == null) {
                mirror = projection.createVirtualDisplay(
                    "alad-record", width, height, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
                ) ?: error("no virtual display")
            } else {
                shown.resize(width, height, dpi)
                shown.setSurface(r.surface)
            }
            r.start()
            session = Session(
                dir, r,
                DubTimeline(File(dir, "dub.pcm")), DubTimeline(File(dir, "source.pcm")),
                SystemClock.elapsedRealtime()
            )
            _state.value = RecordState(recording = true, message = app.getString(R.string.record_running))
        } catch (e: Exception) {
            Log.e(TAG, "Could not start recording", e)
            mirror?.setSurface(null)
            recorder?.release()
            val text = app.getString(R.string.record_failed, e.message ?: "")
            _state.value = RecordState(message = text)
            toast(app, text)
        }
    }

    private fun elapsed(s: Session) = SystemClock.elapsedRealtime() - s.startedAt

    fun addDub(pcm: ByteArray) {
        val s = session ?: return
        val now = elapsed(s)
        if (now > MAX_MS) return
        try {
            s.dub.add(pcm, now / 1000.0)
        } catch (e: Exception) {
            Log.w(TAG, "Dub not recorded", e)
        }
    }

    /** The original sound as captured (16 kHz), kept quietly under the dub. */
    fun addSource(pcm: ByteArray, gain: Float) {
        val s = session ?: return
        val now = elapsed(s)
        if (now > MAX_MS) return
        try {
            val samples = ShortArray(pcm.size / 2) { (sampleAt(pcm, it) * gain).toInt().toShort() }
            val out = s.resampler.process(samples).toBytes()
            s.source.add(out, maxOf(0.0, now / 1000.0 - samples.size / 16000.0))
        } catch (e: Exception) {
            Log.w(TAG, "Original sound not recorded", e)
        }
    }

    /** Stops the screen mirror at once. Returns what has to be saved, if anything. */
    fun stop(): Take? {
        val s = session ?: return null
        session = null
        val ms = minOf(elapsed(s), MAX_MS.toLong())
        var ok = true
        try {
            s.recorder.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Nothing was recorded", e)
            ok = false
        }
        mirror?.setSurface(null)
        s.recorder.release()
        // Makes the soundtrack at least as long as the picture
        s.source.add(ByteArray(2), ms / 1000.0)
        s.source.close()
        s.dub.close()
        if (!ok) {
            s.dir.deleteRecursively()
            _state.value = RecordState()
            return null
        }
        return Take(s.dir, ms / 1000.0)
    }

    fun save(context: Context, take: Take, done: () -> Unit) {
        val app = LocaleHelper.wrap(context.applicationContext)
        _state.value = RecordState(saving = true, message = app.getString(R.string.record_saving))
        scope.launch {
            val text = try {
                val mixed = File(take.dir, "mixed.pcm")
                val aac = File(take.dir, "sound.m4a")
                val result = File(take.dir, "result.mp4")
                mix(File(take.dir, "source.pcm"), File(take.dir, "dub.pcm"), mixed, 1f)
                encodeAac(mixed, aac, coroutineContext)
                muxVideo(app, Uri.fromFile(File(take.dir, "picture.mp4")), aac, result, coroutineContext)
                saveToGallery(app, result)
                take.dir.deleteRecursively()
                app.getString(R.string.record_saved)
            } catch (e: Exception) {
                Log.e(TAG, "Could not save the recording", e)
                app.getString(R.string.record_failed, e.message ?: "")
            }
            if (session == null) _state.value = RecordState(message = text)
            toast(app, text)
            Handler(Looper.getMainLooper()).post { done() }
        }
    }
}
