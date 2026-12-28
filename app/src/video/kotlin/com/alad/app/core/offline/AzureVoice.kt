package com.alad.app.core.offline

import android.content.Context
import com.alad.app.R
import com.alad.app.core.LocaleHelper
import com.alad.app.core.dub.toBytes
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/** Something that reads a sentence aloud, as 24 kHz mono sound. */
interface Voice {
    fun speak(text: String, seconds: Double): ByteArray
    fun release()
}

/**
 * Egyptian voices of Microsoft Azure Speech, with the user's own key and its free monthly
 * allowance. Only the translated sentences are sent.
 */
class AzureVoice(context: Context, voice: Int) : Voice {
    private val app = LocaleHelper.wrap(context.applicationContext)
    private val name = if (voice == FIRST) "ar-EG-SalmaNeural" else "ar-EG-ShakirNeural"
    private val key = prefs(app).getString("azure_key", "").orEmpty().trim()
    private val region = prefs(app).getString("azure_region", "").orEmpty().lowercase().filter { it.isLetterOrDigit() }
    private val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()

    init {
        if (key.isEmpty() || region.isEmpty()) error(app.getString(R.string.azure_missing))
    }

    private fun request(text: String, faster: Int): ShortArray {
        val safe = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val ssml = "<speak version='1.0' xml:lang='ar-EG'><voice name='$name'>" +
            "<prosody rate='+$faster%'>$safe</prosody></voice></speak>"
        var attempt = 0
        while (true) {
            // The free allowance takes 20 requests a minute
            synchronized(AzureVoice) {
                val wait = last + 3_100 - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                last = System.currentTimeMillis()
            }
            val call = Request.Builder()
                .url("https://$region.tts.speech.microsoft.com/cognitiveservices/v1")
                .header("Ocp-Apim-Subscription-Key", key)
                .header("X-Microsoft-OutputFormat", "raw-24khz-16bit-mono-pcm")
                .header("User-Agent", "ALAD-Video")
                .post(ssml.toRequestBody("application/ssml+xml".toMediaType()))
                .build()
            try {
                client.newCall(call).execute().use { response ->
                    if (response.isSuccessful) {
                        val bytes = response.body!!.bytes()
                        return ShortArray(bytes.size / 2) {
                            ((bytes[it * 2].toInt() and 0xFF) or (bytes[it * 2 + 1].toInt() shl 8)).toShort()
                        }
                    }
                    if (response.code == 401 || response.code == 403) error(app.getString(R.string.azure_bad_key))
                    if (response.code != 429 && response.code < 500) error("Azure ${response.code}")
                    if (attempt >= 4) error(app.getString(R.string.azure_busy))
                }
            } catch (e: IOException) {
                if (attempt >= 4) error(app.getString(R.string.offline_no_network))
            }
            attempt++
            Thread.sleep(attempt * 5_000L)
        }
    }

    override fun speak(text: String, seconds: Double): ByteArray {
        var samples = request(text, 0)
        val length = samples.size / 24000.0
        if (seconds > 0 && length > seconds * 1.15) {
            samples = request(text, ((length / seconds - 1) * 100).roundToInt().coerceAtMost(40))
        }
        // Same level as the voices of the pack
        var peak = 0
        for (s in samples) peak = maxOf(peak, abs(s.toInt()))
        val gain = if (peak > 300) 0.25f * 32767f / peak else 0f
        return ShortArray(samples.size) { (samples[it] * gain).toInt().toShort() }.toBytes()
    }

    override fun release() {}

    companion object {
        const val FIRST = 10
        private var last = 0L
        fun prefs(context: Context) = context.getSharedPreferences("alad_azure", Context.MODE_PRIVATE)
    }
}
