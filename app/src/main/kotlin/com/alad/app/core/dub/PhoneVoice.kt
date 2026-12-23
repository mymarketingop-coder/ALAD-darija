package com.alad.app.core.dub

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Locale

/** The phone's own text-to-speech, used when the Gemini voice is not available. */
class PhoneVoice private constructor(private val tts: TextToSpeech, private val dir: File) {

    suspend fun speak(text: String): ByteArray {
        val file = File(dir, "tts.wav")
        val done = CompletableDeferred<Boolean>()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { done.complete(true) }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { done.complete(false) }
        })
        check(tts.synthesizeToFile(text, null, file, "line") == TextToSpeech.SUCCESS) { "Text-to-speech" }
        check(withTimeout(60_000) { done.await() }) { "Text-to-speech" }
        return wavToPcm(file.readBytes(), MIX_RATE)
    }

    fun close() = tts.shutdown()

    companion object {
        suspend fun open(context: Context, language: String, dir: File): PhoneVoice {
            val ready = CompletableDeferred<Int>()
            val tts = TextToSpeech(context) { ready.complete(it) }
            val ok = withTimeout(15_000) { ready.await() } == TextToSpeech.SUCCESS &&
                tts.setLanguage(Locale.forLanguageTag(language)) >= TextToSpeech.LANG_AVAILABLE
            if (!ok) {
                tts.shutdown()
                error("Text-to-speech: $language")
            }
            return PhoneVoice(tts, dir)
        }
    }
}
