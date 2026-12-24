package com.alad.app.core.network

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

class ALADWebSocketManager(private val client: OkHttpClient) {
    private var webSocket: WebSocket? = null
    var onBinaryMessageReceived: ((ByteArray) -> Unit)? = null
    var onTextMessageReceived: ((String) -> Unit)? = null
    var onSourceTextReceived: ((String) -> Unit)? = null
    var onTurnComplete: (() -> Unit)? = null
    var onStatusChanged: ((String) -> Unit)? = null

    companion object {
        private const val TAG = "ALADWebSocketManager"
        private const val MAX_ATTEMPTS = 20
        private const val GEMINI_WS_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }

    private var isSetupComplete = false
    private var currentVoicePersona = "Puck"
    private var currentDubbingMode = "HYBRID"
    private var currentTargetDialect = ""

    private class Params(val apiKey: String, val targetLang: String)

    private var params: Params? = null
    private val handler = Handler(Looper.getMainLooper())
    private val retry = Runnable { openSocket() }
    private var attempts = 0
    private var readyAt = 0L
    private var resumeHandle: String? = null

    @Synchronized
    fun connect(
        apiKey: String,
        sourceLang: String,
        targetLang: String,
        voicePersona: String = "Puck",
        dubbingMode: String = "HYBRID",
        targetDialect: String = ""
    ) {
        currentVoicePersona = voicePersona
        currentDubbingMode = dubbingMode
        currentTargetDialect = targetDialect
        params = Params(apiKey, targetLang)
        attempts = 0
        resumeHandle = null
        handler.removeCallbacks(retry)
        openSocket()
    }

    /** Opens the connection again after a cut, waiting longer after each failure. */
    @Synchronized
    private fun connectionLost(socket: WebSocket, code: Int, reason: String) {
        if (socket !== webSocket || params == null) return
        webSocket = null
        isSetupComplete = false
        socket.cancel()
        // A connection that lasted resets the count; one that drops at once does not
        if (readyAt > 0 && SystemClock.elapsedRealtime() - readyAt > 20_000) attempts = 0
        readyAt = 0
        val refused = code in listOf(400, 401, 403) || reason.contains("API key", ignoreCase = true) ||
            (code in listOf(1007, 1008) && resumeHandle == null && attempts >= 2)
        if (refused || attempts >= MAX_ATTEMPTS) {
            onStatusChanged?.invoke("Error: $reason")
            return
        }
        // An old session may no longer be accepted
        if (attempts >= 1) resumeHandle = null
        val wait = minOf(1000L shl minOf(attempts, 4), 15_000L)
        attempts++
        onStatusChanged?.invoke("Reconnecting ($attempts)")
        handler.postDelayed(retry, wait)
    }

    @Synchronized
    private fun openSocket() {
        val current = params ?: return
        val targetLang = current.targetLang
        val request = Request.Builder().url("$GEMINI_WS_URL?key=${current.apiKey}").build()
        isSetupComplete = false

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                Log.d(TAG, "Connected to Gemini Live API")
                onStatusChanged?.invoke("Connected")
                sendGeminiSetup(targetLang, currentVoicePersona, currentDubbingMode, currentTargetDialect)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                Log.d(TAG, "Raw message: $text")
                try {
                    val json = JSONObject(text)

                    val resumption = json.optJSONObject("sessionResumptionUpdate")
                        ?: json.optJSONObject("session_resumption_update")
                    if (resumption != null) {
                        val handle = resumption.optString("newHandle", resumption.optString("new_handle", ""))
                        if (handle.isNotEmpty()) resumeHandle = handle
                    }

                    if (json.has("serverContent") || json.has("server_content")) {
                        val serverContent = json.optJSONObject("serverContent") ?: json.optJSONObject("server_content")
                        if (serverContent != null) {
                            // 1. Output transcription: translated text for live subtitles
                            val outputTranscription = serverContent.optJSONObject("outputTranscription")
                                ?: serverContent.optJSONObject("output_transcription")
                            if (outputTranscription != null) {
                                val translatedText = outputTranscription.optString("text", "")
                                if (translatedText.isNotEmpty()) {
                                    Log.d(TAG, "Live subtitle output: $translatedText")
                                    onTextMessageReceived?.invoke(translatedText)
                                }
                            }

                            // 2. Input transcription: source speech transcript
                            val inputTranscription = serverContent.optJSONObject("inputTranscription")
                                ?: serverContent.optJSONObject("input_transcription")
                            if (inputTranscription != null) {
                                val sourceText = inputTranscription.optString("text", "")
                                if (sourceText.isNotEmpty()) {
                                    Log.d(TAG, "Source speech input: $sourceText")
                                    onSourceTextReceived?.invoke(sourceText)
                                }
                            }

                            // 3. Model turn parts: audio PCM chunks & optional text parts
                            val modelTurn = serverContent.optJSONObject("modelTurn") ?: serverContent.optJSONObject("model_turn")
                            val parts = modelTurn?.optJSONArray("parts")
                            if (parts != null) {
                                for (i in 0 until parts.length()) {
                                    val part = parts.getJSONObject(i)

                                    if (part.has("text")) {
                                        val textDelta = part.optString("text", "")
                                        if (textDelta.isNotEmpty()) {
                                            Log.d(TAG, "Part text: $textDelta")
                                            onTextMessageReceived?.invoke(textDelta)
                                        }
                                    }

                                    val inlineData = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                                    if (inlineData != null) {
                                        val base64Data = inlineData.getString("data")
                                        val audioBytes = Base64.decode(base64Data, Base64.DEFAULT)
                                        onBinaryMessageReceived?.invoke(audioBytes)
                                    }
                                }
                            }

                            // 4. Check for turn completion
                            val turnComplete = serverContent.optBoolean("turnComplete", false)
                                || serverContent.optBoolean("turn_complete", false)
                            if (turnComplete) {
                                Log.d(TAG, "Turn complete from Gemini Live API")
                                onTurnComplete?.invoke()
                            }
                        }
                    } else if (json.has("setupComplete") || json.has("setup_complete")) {
                        synchronized(pendingAudio) {
                            pendingAudio.forEach { sendAudioNow(it) }
                            pendingAudio.clear()
                            isSetupComplete = true
                        }
                        val again = attempts > 0
                        readyAt = SystemClock.elapsedRealtime()
                        Log.d(TAG, "Gemini Setup Complete - Ready for audio streaming")
                        onStatusChanged?.invoke("Gemini Ready")
                        if (again) onStatusChanged?.invoke("Reconnected")
                    } else if (json.has("error")) {
                        val errMessage = json.getJSONObject("error").optString("message", "Unknown error")
                        Log.e(TAG, "API Error: $errMessage")
                        onStatusChanged?.invoke("Error: $errMessage")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing message", e)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                val text = bytes.utf8()
                onMessage(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "Closing: $code $reason")
                webSocket.close(1000, null)
                connectionLost(webSocket, code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "WebSocket error", t)
                connectionLost(webSocket, response?.code ?: 0, t.message ?: "network")
            }
        })
    }

    private fun sendGeminiSetup(targetLang: String, voicePersona: String, dubbingMode: String, targetDialect: String) {
        val targetLangCode = targetLang.split("-")[0]

        val dialectInstruction = com.alad.app.presentation.main.supportedDialects[targetLangCode]
            ?.find { it.code.equals(targetDialect, ignoreCase = true) }
            ?.promptInstruction ?: if (targetDialect.isNotEmpty()) "Speak and translate in $targetDialect dialect" else ""

        val setupPayload = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", "models/gemini-3.5-live-translate-preview")
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))

                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", voicePersona)
                            })
                        })
                    })

                    put("translationConfig", JSONObject().apply {
                        put("targetLanguageCode", targetLangCode)
                        put("echoTargetLanguage", true)
                    })
                })

                if (dialectInstruction.isNotEmpty()) {
                    put("systemInstruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", "You are an expert real-time AI live audio dubber. $dialectInstruction. Maintain natural pacing and high clarity.")
                        }))
                    })
                }

                // Direct children of BidiGenerateContentSetup according to Google Gemini Live API specification
                put("inputAudioTranscription", JSONObject())
                put("outputAudioTranscription", JSONObject())
                put("sessionResumption", JSONObject().apply {
                    put("handle", resumeHandle ?: JSONObject.NULL)
                })
            })
        }
        Log.d(TAG, "Setup message payload: $setupPayload")
        webSocket?.send(setupPayload.toString())
    }

    private val pendingAudio = mutableListOf<String>()

    fun sendAudioData(pcmData: ByteArray) {
        val base64Audio = Base64.encodeToString(pcmData, Base64.NO_WRAP)
        synchronized(pendingAudio) {
            if (!isSetupComplete) {
                // Keeps the last 3 seconds while the connection comes back
                pendingAudio.add(base64Audio)
                if (pendingAudio.size > 75) pendingAudio.removeAt(0)
                return
            }
        }
        sendAudioNow(base64Audio)
    }

    private fun sendAudioNow(base64Audio: String) {
        val inputPayload = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("audio", JSONObject().apply {
                    put("mimeType", "audio/pcm;rate=16000")
                    put("data", base64Audio)
                })
            })
        }
        webSocket?.send(inputPayload.toString())
    }

    @Synchronized
    fun disconnect() {
        params = null
        handler.removeCallbacks(retry)
        isSetupComplete = false
        synchronized(pendingAudio) { pendingAudio.clear() }
        val oldSocket = webSocket
        webSocket = null
        oldSocket?.close(1000, "User requested stop")
        onStatusChanged?.invoke("Disconnected")
    }
}
