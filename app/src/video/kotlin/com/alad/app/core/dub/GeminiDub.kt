package com.alad.app.core.dub

import android.util.Base64
import kotlinx.coroutines.CancellationException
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
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val SCHEMA = """{"type":"ARRAY","items":{"type":"OBJECT",
"properties":{"clip":{"type":"INTEGER"},"text":{"type":"STRING"}},"required":["clip","text"]}}"""

private val ENTRY = Regex(""""clip"\s*:\s*([0-9]+)\s*,\s*"text"\s*:\s*"((?:[^"\\]|\\.)*)"""")

/** Reads the answers one by one, so that one badly written entry does not lose all the others. */
private fun parseClips(answer: String): Map<Int, String> {
    val found = ENTRY.findAll(answer).associate { match ->
        val (number, raw) = match.destructured
        number.toInt() to runCatching { JSONArray("[\"$raw\"]").getString(0) }.getOrDefault(raw).trim()
    }
    if (found.isEmpty() && answer.filterNot { it.isWhitespace() } != "[]") {
        throw IOException("Unreadable translation")
    }
    return found
}

/** Translation and speech through the Gemini REST API. */
class GeminiDub(private val apiKey: String) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    private val textModels = listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
    private val voiceModels = listOf("gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts", "gemini-3.1-flash-tts-preview")
    private var textModel: String? = null
    private var voiceRoute: Pair<String, Boolean>? = null // model, uses the Interactions API

    /** Returns the answer, or throws with the reason. Waits when the service is busy or the quota is reached. */
    private suspend fun post(path: String, body: JSONObject, retries: Int = 1): JSONObject {
        var attempt = 0
        while (true) {
            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/$path")
                .header("x-goog-api-key", apiKey)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val (code, text) = client.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
            if (code == 200) return JSONObject(text)
            if ((code == 429 || code == 503) && attempt++ < retries) {
                delay(35_000)
                continue
            }
            val message = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                .getOrDefault("")
            throw IOException("$code ${message.take(90)}")
        }
    }

    private fun parts(response: JSONObject): JSONArray =
        response.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")

    /** Each entry of [clips] is the sound of one clip and its length. Returns the texts by number. */
    suspend fun translate(clips: List<Pair<ByteArray, Double>>, language: String): Map<Int, String> {
        val prompt = "These are consecutive numbered clips of one recording. For each clip, translate into " +
            "$language what is said in that clip. Use the other clips to understand, but never move words " +
            "from one clip to another. Keep names, numbers and negations exactly. Each translation must be " +
            "short enough to be said within the length of its clip. Use an empty text when nobody speaks. " +
            "Return only a JSON array of objects {\"clip\": number, \"text\": string}."
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        clips.forEachIndexed { i, (wav, seconds) ->
            parts.put(JSONObject().put("text", "Clip ${i + 1} (${"%.1f".format(Locale.US, seconds)} seconds):"))
            parts.put(
                JSONObject().put(
                    "inlineData", JSONObject()
                        .put("mimeType", "audio/wav")
                        .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))
                )
            )
        }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put(
                "generationConfig", JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", JSONObject(SCHEMA))
            )
        // The model that answered last is asked first
        val models = (listOfNotNull(textModel) + textModels).distinct()
        val answer = parts(firstWorking(models) { name ->
            post("models/$name:generateContent", body).also { textModel = name }
        })
        val text = (0 until answer.length()).joinToString("") { answer.getJSONObject(it).optString("text") }
        return parseClips(text)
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
        voiceRoute?.let { (model, interactions) -> return synthesize(model, interactions, body, text, voice, 4) }
        val routes = voiceModels.map { it to false } + voiceModels.take(2).map { it to true }
        return firstWorking(routes) { (model, interactions) ->
            synthesize(model, interactions, body, text, voice).also { voiceRoute = model to interactions }
        }
    }

    private suspend fun synthesize(
        model: String,
        interactions: Boolean,
        body: JSONObject,
        text: String,
        voice: String,
        retries: Int = 1
    ): ByteArray {
        val encoded = if (!interactions) {
            parts(post("models/$model:generateContent", body, retries))
                .getJSONObject(0).getJSONObject("inlineData").getString("data")
        } else {
            val content = JSONArray().put(JSONObject().put("type", "text").put("text", text))
            val request = JSONObject()
                .put("model", model)
                .put("input", JSONArray().put(JSONObject().put("type", "user_input").put("content", content)))
                .put("response_format", JSONObject().put("type", "audio"))
                .put(
                    "generation_config",
                    JSONObject().put("speech_config", JSONArray().put(JSONObject().put("voice", voice)))
                )
            val steps = post("interactions", request, retries).getJSONArray("steps")
            var found = ""
            for (i in 0 until steps.length()) {
                val items = steps.getJSONObject(i).optJSONArray("content") ?: continue
                for (j in 0 until items.length()) {
                    found = items.getJSONObject(j).optString("data", found)
                }
            }
            if (found.isEmpty()) throw IOException("No sound received")
            found
        }
        val data = Base64.decode(encoded, Base64.DEFAULT)
        return if (isWav(data)) wavToPcm(data, MIX_RATE) else data
    }

    /** Tries each choice in turn and, if all fail, reports every reason. */
    private suspend fun <T, R> firstWorking(choices: List<T>, attempt: suspend (T) -> R): R {
        val reasons = mutableListOf<String>()
        for (choice in choices) {
            try {
                return attempt(choice)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val name = if (choice is Pair<*, *>) choice.first else choice
                reasons += "$name: ${e.message}"
            }
        }
        throw IOException(reasons.joinToString(" | "))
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
