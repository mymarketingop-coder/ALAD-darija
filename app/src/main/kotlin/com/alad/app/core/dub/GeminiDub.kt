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
import java.util.concurrent.TimeUnit

/** One spoken passage, in seconds from the start of the video. */
data class Line(val start: Double, val end: Double, val text: String)

private const val SCHEMA = """{"type":"ARRAY","items":{"type":"OBJECT",
"properties":{"start":{"type":"NUMBER"},"end":{"type":"NUMBER"},"text":{"type":"STRING"}},
"required":["start","end","text"]}}"""

/** One entry of the answer. The "end" label is optional because the model sometimes leaves it out. */
private val ENTRY = Regex(
    """"start"\s*:\s*([0-9.]+)\s*,\s*(?:"end"\s*:\s*)?([0-9.]+)\s*,\s*"text"\s*:\s*"((?:[^"\\]|\\.)*)""""
)

/** Reads the sentences one by one, so that one badly written entry does not lose all the others. */
fun parseLines(answer: String, offset: Double): List<Line> {
    val lines = ENTRY.findAll(answer).mapNotNull { match ->
        val (start, end, raw) = match.destructured
        val text = runCatching { JSONArray("[\"$raw\"]").getString(0) }.getOrDefault(raw)
        val from = start.toDoubleOrNull() ?: return@mapNotNull null
        Line(offset + from, offset + (end.toDoubleOrNull() ?: from), text)
    }.filter { it.text.isNotBlank() }.toList()
    if (lines.isEmpty() && answer.filterNot { it.isWhitespace() } != "[]") {
        throw IOException("Unreadable translation")
    }
    return lines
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

    /** [wav] is a short piece of the soundtrack; [offset] is where it starts in the video. */
    suspend fun translate(wav: ByteArray, language: String, offset: Double): List<Line> {
        val prompt = "Listen to this recording and translate everything that is said into $language. " +
            "Be faithful to the meaning: keep names, numbers and negations exactly, and use the context of the whole recording. " +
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
            .put(
                "generationConfig", JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", JSONObject(SCHEMA))
            )
        val answer = parts(firstWorking(textModels) { post("models/$it:generateContent", body) })
        val text = (0 until answer.length()).joinToString("") { answer.getJSONObject(it).optString("text") }
        return parseLines(text, offset)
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
