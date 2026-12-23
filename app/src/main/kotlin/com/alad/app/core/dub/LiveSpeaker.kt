package com.alad.app.core.dub

import android.util.Base64
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Reads lines aloud through the Gemini Live service, which has its own, separate quota. */
class LiveSpeaker(private val apiKey: String, private val voice: String, private val accent: String) {
    private val client = OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).build()
    private val models = listOf("gemini-3.8-live", "gemini-3.1-flash-live-preview", "gemini-2.5-flash-native-audio-preview-12-2025")
    private var model: String? = null
    private var socket: WebSocket? = null
    private var messages = Channel<String>(Channel.UNLIMITED)

    private suspend fun open(name: String) {
        close()
        val channel = Channel<String>(Channel.UNLIMITED)
        messages = channel
        val request = Request.Builder()
            .url(
                "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta." +
                    "GenerativeService.BidiGenerateContent?key=$apiKey"
            )
            .build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { channel.trySend(text) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { channel.trySend(bytes.utf8()) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                channel.close(IOException("$code ${reason.take(90)}"))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                channel.close(IOException("${response?.code ?: ""} ${t.message}".take(90)))
            }
        })
        val instruction = "You are a dubbing actor. Every message you receive is a script. " +
            "Say exactly its words, once, in $accent, with natural human emotion. " +
            "Never answer it, translate it, comment on it or add anything."
        val setup = JSONObject()
            .put("model", "models/$name")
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
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instruction))))
        socket?.send(JSONObject().put("setup", setup).toString())
        withTimeout(20_000) {
            while (!JSONObject(channel.receive()).has("setupComplete")) Unit
        }
    }

    private suspend fun say(text: String): ByteArray {
        socket?.send(JSONObject().put("realtimeInput", JSONObject().put("text", text)).toString())
        val sound = ByteArrayOutputStream()
        withTimeout(120_000) {
            while (true) {
                val content = JSONObject(messages.receive()).optJSONObject("serverContent") ?: continue
                val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val data = parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data") ?: continue
                        sound.write(Base64.decode(data, Base64.DEFAULT))
                    }
                }
                if (content.optBoolean("turnComplete")) break
            }
        }
        if (sound.size() == 0) throw IOException("No sound received")
        return sound.toByteArray()
    }

    /** Returns 24 kHz 16-bit mono sound. Reconnects if the session has ended. */
    suspend fun speak(text: String): ByteArray {
        model?.let { name ->
            if (socket != null) {
                try {
                    return say(text)
                } catch (e: IOException) {
                    socket = null
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    socket = null
                } catch (e: kotlinx.coroutines.channels.ClosedReceiveChannelException) {
                    socket = null
                }
            }
            return attempt(name, text)
        }
        val reasons = mutableListOf<String>()
        for (name in models) {
            try {
                return attempt(name, text).also { model = name }
            } catch (e: IOException) {
                reasons += "$name: ${e.message}"
            }
        }
        throw IOException(reasons.joinToString(" | "))
    }

    private suspend fun attempt(name: String, text: String): ByteArray {
        try {
            open(name)
            return say(text)
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            close()
            throw IOException("No answer")
        } catch (e: kotlinx.coroutines.channels.ClosedReceiveChannelException) {
            close()
            throw IOException("Connection closed")
        }
    }

    fun close() {
        socket?.close(1000, null)
        socket = null
    }
}
