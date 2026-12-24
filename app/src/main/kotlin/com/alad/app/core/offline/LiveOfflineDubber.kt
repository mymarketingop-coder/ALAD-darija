package com.alad.app.core.offline

import android.content.Context
import android.util.Log
import com.alad.app.core.dub.sampleAt
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Live dubbing with the downloaded packs only. One thread listens and translates,
 * a second one speaks. When the phone falls behind, the oldest sentences are skipped.
 */
class LiveOfflineDubber(
    context: Context,
    private val sourceLanguage: String,
    private val targetLanguage: String,
    private val voice: Int,
    private val onReady: () -> Unit,
    private val onHeard: (String) -> Unit,
    private val onLine: (String) -> Unit,
    private val onSound: (ByteArray) -> Unit,
    private val onError: (String) -> Unit
) {
    private val app = context.applicationContext
    @Volatile private var running = true
    private val sound = LinkedBlockingDeque<ByteArray>(750) // 30 seconds
    private val lines = LinkedBlockingDeque<String>(3)

    fun add(pcm: ByteArray) {
        if (!running) return
        while (!sound.offerLast(pcm)) sound.pollFirst()
    }

    fun start() {
        Thread({ listen() }, "offline-listen").start()
        Thread({ speak() }, "offline-speak").start()
    }

    fun stop() {
        running = false
    }

    private fun listen() {
        var listener: OfflineEngine.Listener? = null
        try {
            val l = OfflineEngine.Listener(app, sourceLanguage, 6f, 0.3f)
            listener = l
            if (running) onReady()
            val window = FloatArray(512)
            var filled = 0
            while (running) {
                val chunk = sound.pollFirst(200, TimeUnit.MILLISECONDS) ?: continue
                for (i in 0 until chunk.size / 2) {
                    window[filled++] = sampleAt(chunk, i) / 32768f
                    if (filled == window.size) {
                        l.add(window.copyOf())
                        filled = 0
                    }
                }
                while (running && l.hasSentence()) {
                    val heard = l.next() ?: continue
                    onHeard(heard.line.text)
                    val line = OfflineEngine.translate(app, listOf(heard), targetLanguage, EmptyCoroutineContext)
                        .firstOrNull() ?: continue
                    while (!lines.offerLast(line.text)) lines.pollFirst()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Offline listening failed", e)
            if (running) onError(e.message ?: "")
        } finally {
            listener?.release()
        }
    }

    private fun speak() {
        var speaker: OfflineEngine.Speaker? = null
        try {
            // Fewer steps than for files, to answer sooner
            val s = OfflineEngine.Speaker(app, targetLanguage, voice, steps = 5)
            speaker = s
            while (running) {
                val text = lines.pollFirst(200, TimeUnit.MILLISECONDS) ?: continue
                onLine(text)
                // The live player amplifies more than the file mixer
                val pcm = s.speak(text, 0.0, level = 0.14f)
                if (running) onSound(pcm)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Offline voice failed", e)
            if (running) onError(e.message ?: "")
        } finally {
            speaker?.release()
        }
    }

    private companion object {
        const val TAG = "LiveOfflineDubber"
    }
}
