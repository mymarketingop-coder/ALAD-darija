package com.alad.app.core.offline

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.alad.app.R
import com.alad.app.core.dub.Line
import com.alad.app.core.dub.MIX_RATE
import com.alad.app.core.dub.Resampler
import com.alad.app.core.dub.SEND_RATE
import com.alad.app.core.dub.sampleAt
import com.alad.app.core.dub.toBytes
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

/** A sentence heard in the video, with the language it was spoken in. */
class Heard(val line: Line, val language: String)

/** Speech recognition, translation and voices, all on the phone. */
object OfflineEngine {

    /** The extra choice of dubbing language; it is spoken with the Arabic voices. */
    const val EGYPTIAN = "arz"
    fun spoken(target: String) = if (target == EGYPTIAN) "ar" else target

    private fun threads() = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

    /** Cuts 16 kHz sound into sentences and writes down what is said. Feed it 512 samples at a time. */
    class Listener(context: Context, private val language: String, longest: Float, silence: Float) {
        private val vad = Vad(
            config = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = OfflinePacks.vad(context).path,
                    threshold = 0.4f,
                    minSilenceDuration = silence,
                    maxSpeechDuration = longest
                ),
                sampleRate = SEND_RATE
            )
        )
        private val recognizer: OfflineRecognizer

        init {
            val asr = OfflinePacks.asrDir(context)
            recognizer = OfflineRecognizer(
                config = OfflineRecognizerConfig(
                    modelConfig = OfflineModelConfig(
                        whisper = OfflineWhisperModelConfig(
                            encoder = File(asr, "base-encoder.int8.onnx").path,
                            decoder = File(asr, "base-decoder.int8.onnx").path,
                            language = language,
                            task = "transcribe"
                        ),
                        tokens = File(asr, "base-tokens.txt").path,
                        modelType = "whisper",
                        numThreads = threads()
                    )
                )
            )
        }

        fun add(samples: FloatArray) = vad.acceptWaveform(samples)

        fun end() = vad.flush()

        fun hasSentence() = !vad.empty()

        /** The next finished sentence, or null if it held no words. */
        fun next(): Heard? {
            val segment = vad.front()
            vad.pop()
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(segment.samples, SEND_RATE)
                recognizer.decode(stream)
                val result = recognizer.getResult(stream)
                val text = result.text.trim()
                if (text.none { it.isLetter() }) return null
                val start = segment.start.toDouble() / SEND_RATE
                val end = start + segment.samples.size.toDouble() / SEND_RATE
                val spoken = language.ifEmpty { result.lang.filter { it.isLetter() } }
                return Heard(Line(start, end, text), spoken)
            } finally {
                stream.release()
            }
        }

        fun release() {
            recognizer.release()
            vad.release()
        }
    }

    /** The main language of the first sentences, or "" when nothing is heard. */
    private fun detect(context: Context, sound: File, job: CoroutineContext): String {
        val listener = Listener(context, "", 12f, 0.35f)
        val weight = mutableMapOf<String, Int>()
        var sentences = 0
        try {
            val bytes = ByteArray(1024)
            sound.inputStream().buffered().use { input ->
                while (sentences < 6) {
                    job.ensureActive()
                    var n = 0
                    while (n < bytes.size) {
                        val r = input.read(bytes, n, bytes.size - n)
                        if (r < 0) break
                        n += r
                    }
                    val more = n == bytes.size
                    if (more) listener.add(FloatArray(512) { sampleAt(bytes, it) / 32768f })
                    else listener.end()
                    while (sentences < 6 && listener.hasSentence()) {
                        job.ensureActive()
                        val heard = listener.next() ?: continue
                        sentences++
                        weight[heard.language] = (weight[heard.language] ?: 0) + heard.line.text.length
                    }
                    if (!more) break
                }
            }
        } finally {
            listener.release()
        }
        return weight.maxByOrNull { it.value }?.key.orEmpty()
    }

    /** Listens to the 16 kHz soundtrack. [language] may be empty to detect it. */
    fun transcribe(
        context: Context,
        sound: File,
        language: String,
        job: CoroutineContext,
        onProgress: (Float) -> Unit
    ): List<Heard> {
        // Short sentences are often mistaken for another language: the first ones decide for all
        val used = language.ifEmpty { detect(context, sound, job) }
        val listener = Listener(context, used, 12f, 0.35f)
        val heard = mutableListOf<Heard>()

        fun drain() {
            while (listener.hasSentence()) {
                job.ensureActive()
                listener.next()?.let { heard += it }
            }
        }

        try {
            val total = maxOf(sound.length(), 1L)
            var done = 0L
            val bytes = ByteArray(1024)
            sound.inputStream().buffered().use { input ->
                while (true) {
                    job.ensureActive()
                    var n = 0
                    while (n < bytes.size) {
                        val r = input.read(bytes, n, bytes.size - n)
                        if (r < 0) break
                        n += r
                    }
                    if (n < bytes.size) break
                    listener.add(FloatArray(512) { sampleAt(bytes, it) / 32768f })
                    done += n
                    drain()
                    if (done % (bytes.size * 64) == 0L) onProgress(done.toFloat() / total)
                }
            }
            listener.end()
            drain()
        } finally {
            listener.release()
        }
        return heard
    }

    /** Translates each sentence into [target] ("ar", "fr" or "en"). */
    fun translate(
        context: Context,
        heard: List<Heard>,
        target: String,
        job: CoroutineContext,
        onProgress: (Float) -> Unit = {}
    ): List<Line> {
        if (target == EGYPTIAN) {
            // Languages the Egyptian translator was not given go through English first
            val (direct, other) = heard.partition { it.language in Nllb.LANGUAGES }
            val english = if (other.isEmpty()) emptyList()
            else translate(context, other, "en", job).map { Heard(it, "en") }
            val all = (direct + english).sortedBy { it.line.start }
            val written = Nllb(OfflinePacks.egyptianDir(context), threads())
                .translate(all.map { it.language to it.line.text }, EGYPTIAN) {
                    job.ensureActive()
                    onProgress(it.toFloat() / all.size)
                }
            // Sentences in an unknown language (often noise or music) come back empty
            return all.zip(written).filter { it.second.isNotBlank() }
                .map { (sentence, text) -> Line(sentence.line.start, sentence.line.end, text) }
        }
        val manager = RemoteModelManager.getInstance()
        val present = Tasks.await(manager.getDownloadedModels(TranslateRemoteModel::class.java))
            .map { it.language }.toSet() + TranslateLanguage.ENGLISH
        val out = arrayOfNulls<Line>(heard.size)
        for ((code, group) in heard.indices.groupBy { heard[it].language }) {
            job.ensureActive()
            if (code == target) {
                group.forEach { out[it] = heard[it].line }
                continue
            }
            val source = TranslateLanguage.fromLanguageTag(code)
            // An unknown language in a few sentences is usually noise or music
            if (source == null) continue
            val translator = Translation.getClient(
                TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build()
            )
            try {
                if (source !in present || target !in present) {
                    try {
                        Tasks.await(
                            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()),
                            3, TimeUnit.MINUTES
                        )
                    } catch (e: Exception) {
                        error(context.getString(R.string.offline_no_translation, code))
                    }
                }
                for (i in group) {
                    job.ensureActive()
                    val line = heard[i].line
                    out[i] = Line(line.start, line.end, Tasks.await(translator.translate(line.text)))
                }
            } finally {
                translator.close()
            }
        }
        return out.filterNotNull()
    }

    /** Voices 10 and up are online ones, for Arabic only; the others are in the pack. */
    fun voice(context: Context, language: String, voice: Int): Voice =
        if (voice >= AzureVoice.FIRST && language == "ar") AzureVoice(context, voice)
        else Speaker(context, language, if (voice >= AzureVoice.FIRST) 0 else voice)

    /** The voice engine. Voices 0 to 4 are women, 5 to 9 are men. */
    class Speaker(
        context: Context,
        private val language: String,
        private val voice: Int,
        private val steps: Int = 5
    ) : Voice {
        private val tts: OfflineTts

        init {
            val dir = OfflinePacks.ttsDir(context)
            fun path(name: String) = File(dir, name).path
            tts = OfflineTts(
                config = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        supertonic = OfflineTtsSupertonicModelConfig(
                            durationPredictor = path("duration_predictor.int8.onnx"),
                            textEncoder = path("text_encoder.int8.onnx"),
                            vectorEstimator = path("vector_estimator.int8.onnx"),
                            vocoder = path("vocoder.int8.onnx"),
                            ttsJson = path("tts.json"),
                            unicodeIndexer = path("unicode_indexer.bin"),
                            voiceStyle = path("voice.bin")
                        ),
                        numThreads = threads()
                    )
                )
            )
        }

        private fun generate(text: String, speed: Float): Pair<FloatArray, Int> {
            val audio = tts.generateWithConfig(
                text,
                GenerationConfig(sid = voice, speed = speed, numSteps = steps, extra = mapOf("lang" to language))
            )
            return audio.samples to audio.sampleRate
        }

        /** 24 kHz mono. Speaks a little faster when the sentence does not fit in [seconds]. */
        override fun speak(text: String, seconds: Double): ByteArray {
            var (samples, rate) = generate(text, 1.05f)
            val length = samples.size.toDouble() / rate
            if (seconds > 0 && length > seconds * 1.15) {
                val faster = (1.05 * length / seconds).toFloat().coerceAtMost(1.4f)
                samples = generate(text, faster).first
            }
            // The mixer amplifies the dub four times, so the peak is kept at a quarter
            var peak = 0f
            for (s in samples) peak = maxOf(peak, abs(s))
            val gain = if (peak > 0.01f) 0.25f / peak else 0f
            val pcm = ShortArray(samples.size) { (samples[it] * gain * 32767f).toInt().toShort() }
            return Resampler(rate, MIX_RATE).process(pcm).toBytes()
        }

        override fun release() = tts.release()
    }

    /** Plays a short sentence with the chosen voice. */
    fun preview(context: Context, language: String, voice: Int) {
        val text = when (language) {
            EGYPTIAN -> "إزيك؟ ده صوتي. أتمنى تستمتع بالفيديو."
            "ar" -> "مرحبا، هذا هو صوتي. أتمنى لك مشاهدة ممتعة."
            "fr" -> "Bonjour, voici ma voix. Je vous souhaite un bon visionnage."
            else -> "Hello, this is my voice. Enjoy your video."
        }
        val speaker = voice(context, spoken(language), voice)
        val pcm = try {
            speaker.speak(text, 0.0)
        } finally {
            speaker.release()
        }
        // Back to full level for listening
        for (i in 0 until pcm.size / 2) {
            val v = (sampleAt(pcm, i) * 3).coerceIn(-32768, 32767)
            pcm[i * 2] = (v and 0xFF).toByte()
            pcm[i * 2 + 1] = (v shr 8).toByte()
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(MIX_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(pcm.size)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep(pcm.size / 2 * 1000L / MIX_RATE + 300)
        } finally {
            track.release()
        }
    }
}
