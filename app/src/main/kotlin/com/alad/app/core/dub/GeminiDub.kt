package com.alad.app.core.dub

import android.util.Base64
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/** One spoken passage, in seconds from the start of the video. */
data class Line(val start: Double, val end: Double, val text: String)

/** Translation and speech through the Gemini REST API. */
class GeminiDub(private val apiKey: String) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    private val textModels = listOf("gemini-3.8-flash", "gemini-3.5-flash", "gemini-2.5-flash")
    private val voiceModels = listOf("gemini-3.8-flash-tts", "gemini-3.1-flash-tts-preview", "gemini-2.5-flash-preview-tts")
    private var voiceModel: String? = null

    /** Tries each model in turn; waits once when the per-minute quota is reached. */
    private suspend fun call(models: List<String>, body: JSONObject): Pair<String, JSONObject> {
        var last = ""
        for (model in models) {
            for (attempt in 0..1) {
                val request = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    .header("x-goog-api-key", apiKey)
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                val (code, text) = client.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
                if (code == 200) return model to JSONObject(text)
                val message = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                    .getOrDefault("")
                last = "$code $message".take(200)
                if (code == 429 && attempt == 0) delay(35_000) else break
            }
        }
        throw IOException(last)
    }

    private fun parts(response: JSONObject): JSONArray =
        response.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")

    /** [wav] is a short piece of the soundtrack; [offset] is where it starts in the video. */
    suspend fun translate(wav: ByteArray, language: String, offset: Double): List<Line> {
        val prompt = "Listen to this recording and translate everything that is said into $language. " +
            "Return only a JSON array of objects {\"start\": number, \"end\": number, \"text\": string}, " +
            "one per sentence, in order. start and end are the times in seconds when the sentence is spoken. " +
            "text is the translation only, short enough to be said in the same time. " +
            "Return [] if nobody speaks."
        val body = JSONObject()
            .put(
                "contents", JSONArray().put(
                    JSONObject().put(
                        "parts", JSONArray()
                            .put(JSONObject().put("text", prompt))
                            .put(
                                JSONObject().put(
                                    "inlineData", JSONObject()
                                        .put("mimeType", "audio/wav")
                                        .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))
                                )
                            )
                    )
                )
            )
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        val answer = parts(call(textModels, body).second)
        val text = (0 until answer.length()).joinToString("") { answer.getJSONObject(it).optString("text") }
        val array = JSONArray(text.substring(text.indexOf('['), text.lastIndexOf(']') + 1))
        return (0 until array.length()).map {
            val o = array.getJSONObject(it)
            Line(offset + o.getDouble("start"), offset + o.getDouble("end"), o.getString("text"))
        }.filter { it.text.isNotBlank() }
    }

    /** Returns 24 kHz 16-bit mono sound. The same model is kept so the voice does not change. */
    suspend fun speak(text: String, voice: String): ByteArray {
        val body = JSONObject()
            .put(
                "contents", JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))
                )
            )
            .put(
                "generationConfig", JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig", JSONObject().put(
                            "voiceConfig", JSONObject().put(
                                "prebuiltVoiceConfig", JSONObject().put("voiceName", voice)
                            )
                        )
                    )
            )
        val (model, response) = call(voiceModel?.let { listOf(it) } ?: voiceModels, body)
        voiceModel = model
        val inline = parts(response).getJSONObject(0).getJSONObject("inlineData")
        val data = Base64.decode(inline.getString("data"), Base64.DEFAULT)
        return if (isWav(data)) wavToPcm(data, MIX_RATE) else data
    }
}

private fun isWav(b: ByteArray) = b.size > 44 && String(b, 0, 4) == "RIFF"

/** Reads a 16-bit WAV file and returns mono sound at [rate]. */
fun wavToPcm(wav: ByteArray, rate: Int): ByteArray {
    val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
    var pos = 12
    var channels = 1
    var inRate = rate
    while (pos + 8 <= wav.size) {
        val id = String(wav, pos, 4)
        val size = buf.getInt(pos + 4)
        if (id == "fmt ") {
            channels = buf.getShort(pos + 10).toInt()
            inRate = buf.getInt(pos + 12)
            if (buf.getShort(pos + 22).toInt() != 16) throw IOException("Unsupported WAV")
        } else if (id == "data") {
            val length = if (size <= 0 || pos + 8 + size > wav.size) wav.size - pos - 8 else size
            val frames = length / (2 * channels)
            val mono = ShortArray(frames) { f -> buf.getShort(pos + 8 + f * 2 * channels) }
            return Resampler(inRate, rate).process(mono).toBytes()
        }
        pos += 8 + size + (size and 1)
    }
    throw IOException("Empty WAV")
}

/** Wraps 16 kHz mono sound in a WAV header. */
fun pcmToWav(pcm: ByteArray, length: Int, rate: Int): ByteArray {
    val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    h.put("RIFF".toByteArray()).putInt(36 + length).put("WAVEfmt ".toByteArray())
    h.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
    h.put("data".toByteArray()).putInt(length)
    return ByteArrayOutputStream(44 + length).apply {
        write(h.array())
        write(pcm, 0, length)
    }.toByteArray()
}
