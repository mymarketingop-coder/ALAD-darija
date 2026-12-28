package com.alad.app.core.offline

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import kotlin.math.min

/*
 * Meta's NLLB-200 (distilled, 600 M, 8-bit), which translates into Egyptian Arabic without
 * Internet. Licence of the model: CC-BY-NC 4.0, not for commercial use.
 * Nothing here depends on Android, so it can be checked on a computer.
 */

/** The SentencePiece cutting of text used by NLLB. */
class NllbTokenizer(model: File) {
    private val pieces = ArrayList<String>(260_000)
    private val ids = HashMap<String, Int>(400_000)
    private val scores = ArrayList<Float>(260_000)

    init {
        val data = ByteBuffer.wrap(model.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        fun number(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                val byte = data.get().toInt()
                value = value or ((byte and 0x7F).toLong() shl shift)
                if (byte >= 0) return value
                shift += 7
            }
        }
        fun skip(wire: Int) {
            when (wire) {
                0 -> number()
                1 -> data.position(data.position() + 8)
                2 -> number().let { data.position(data.position() + it.toInt()) }
                5 -> data.position(data.position() + 4)
                else -> error("tokenizer file")
            }
        }
        while (data.hasRemaining()) {
            val tag = number().toInt()
            if (tag != 0x0A) {
                skip(tag and 7)
                continue
            }
            val end = number().toInt() + data.position()
            var piece = ""
            var score = 0f
            var type = 1
            while (data.position() < end) {
                val field = number().toInt()
                when (field) {
                    0x0A -> {
                        val bytes = ByteArray(number().toInt())
                        data.get(bytes)
                        piece = String(bytes, Charsets.UTF_8)
                    }
                    0x15 -> score = data.float
                    0x18 -> type = number().toInt()
                    else -> skip(field and 7)
                }
            }
            // Only ordinary pieces are searched for in a text
            if (type == 1) {
                ids[piece] = pieces.size
            }
            pieces += piece
            scores += score
        }
    }

    /** The model numbers its pieces one higher than the file does; 3 is "unknown". */
    fun encode(text: String): List<Int> {
        val clean = Normalizer.normalize(text, Normalizer.Form.NFKC).trim().split(Regex("\\s+"))
        if (clean.all { it.isEmpty() }) return emptyList()
        val joined = "▁" + clean.joinToString("▁")
        val parts = ArrayList<String>()
        var i = 0
        while (i < joined.length) {
            val n = Character.charCount(joined.codePointAt(i))
            parts += joined.substring(i, i + n)
            i += n
        }
        // The file is of the "BPE" kind: the best ranked neighbours are joined first
        while (parts.size > 1) {
            var best = -1
            var score = Float.NEGATIVE_INFINITY
            for (at in 0 until parts.size - 1) {
                val id = ids[parts[at] + parts[at + 1]] ?: continue
                if (scores[id] > score) {
                    score = scores[id]
                    best = at
                }
            }
            if (best < 0) break
            parts[best] = parts[best] + parts[best + 1]
            parts.removeAt(best + 1)
        }
        val out = ArrayList<Int>()
        for (part in parts) {
            val id = ids[part]?.let { it + 1 } ?: UNKNOWN
            // Several unknown characters in a row count once
            if (id != UNKNOWN || out.lastOrNull() != UNKNOWN) out += id
        }
        return out
    }

    fun decode(tokens: List<Int>): String = tokens
        .filter { it > UNKNOWN && it - 1 < pieces.size }
        .joinToString("") { pieces[it - 1] }
        .replace('▁', ' ')
        .trim()

    private companion object {
        const val UNKNOWN = 3
    }
}

/** Translates a list of sentences. The reading half is freed before the writing half is loaded. */
class Nllb(private val dir: File, private val threads: Int) {
    private val environment = OrtEnvironment.getEnvironment()

    /** What the reading half understood of one sentence. */
    private class Read(val hidden: FloatArray, val length: Int, val to: Long)

    private fun load(name: String): OrtSession = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(threads)
        // A phone has little memory to spare: no spare copies of the weights
        options.setCPUArenaAllocator(false)
        options.setMemoryPatternOptimization(false)
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        options.addConfigEntry("session.disable_prepacking", "1")
        environment.createSession(File(dir, name).path, options)
    }

    private fun longs(values: LongArray) =
        OnnxTensor.createTensor(environment, LongBuffer.wrap(values), longArrayOf(1, values.size.toLong()))

    /**
     * [sentences] are pairs of language and text. The result has one translation each,
     * empty for a language that is not known. [step] is called before each sentence is written.
     */
    fun translate(sentences: List<Pair<String, String>>, to: String, step: (Int) -> Unit = {}): List<String> {
        val tokenizer = NllbTokenizer(File(dir, TOKENIZER))
        val target = LANGUAGES.getValue(to).toLong()
        val read = load(ENCODER).use { encoder ->
            sentences.map { (from, text) ->
                val source = LANGUAGES[from] ?: return@map null
                val words = tokenizer.encode(text).take(400)
                if (words.isEmpty()) return@map null
                val input = longArrayOf(source.toLong()) + words.map { it.toLong() }.toLongArray() + END
                longs(input).use { inputIds ->
                    longs(LongArray(input.size) { 1L }).use { mask ->
                        encoder.run(mapOf("input_ids" to inputIds, "attention_mask" to mask)).use { result ->
                            val buffer = (result.get(0) as OnnxTensor).floatBuffer
                            Read(FloatArray(buffer.remaining()).also { buffer.get(it) }, input.size, target)
                        }
                    }
                }
            }
        }
        return load(DECODER).use { decoder ->
            read.mapIndexed { i, sentence ->
                step(i)
                if (sentence == null) "" else tokenizer.decode(write(decoder, sentence))
            }
        }
    }

    private fun write(decoder: OrtSession, read: Read): List<Int> {
        val mask = longs(LongArray(read.length) { 1L })
        val hidden = OnnxTensor.createTensor(
            environment, FloatBuffer.wrap(read.hidden),
            longArrayOf(1, read.length.toLong(), (read.hidden.size / read.length).toLong())
        )
        // Nothing remembered before the first word
        val none = OnnxTensor.createTensor(environment, FloatBuffer.allocate(0), longArrayOf(1, 16, 0, 64))
        val cacheNames = decoder.inputNames.filter { it.startsWith("past_key_values") }
        val output = ArrayList<Int>()
        var first: OrtSession.Result? = null
        var last: OrtSession.Result? = null
        var next = END
        try {
            val limit = min(read.length * 3 + 10, 400)
            for (step in 0 until limit) {
                val token = longs(longArrayOf(next))
                val useCache = OnnxTensor.createTensor(environment, booleanArrayOf(step > 0))
                val feed = HashMap<String, OnnxTensor>()
                feed["input_ids"] = token
                feed["encoder_attention_mask"] = mask
                feed["encoder_hidden_states"] = hidden
                feed["use_cache_branch"] = useCache
                for (name in cacheNames) {
                    // What concerns the source sentence is computed once, at the first step
                    val kept = if (name.contains(".encoder.")) first else last
                    feed[name] = if (kept == null) none
                    else kept.get(name.replace("past_key_values", "present")).get() as OnnxTensor
                }
                val result = decoder.run(feed)
                token.close()
                useCache.close()
                if (first == null) first = result
                else if (last !== first) last?.close()
                last = result
                next = if (step == 0) read.to else choose(result.get("logits").get() as OnnxTensor, output)
                if (next == END) break
                if (step > 0) output += next.toInt()
            }
        } finally {
            if (last !== first) last?.close()
            first?.close()
            none.close()
            hidden.close()
            mask.close()
        }
        return output
    }

    /** The likeliest next piece, without saying the same three in a row twice. */
    private fun choose(logits: OnnxTensor, output: List<Int>): Long {
        val values = logits.floatBuffer
        val size = logits.info.shape.last().toInt()
        val start = values.limit() - size
        val banned = HashSet<Int>()
        if (output.size >= 2) {
            for (i in 0 until output.size - 2) {
                if (output[i] == output[output.size - 2] && output[i + 1] == output.last()) banned += output[i + 2]
            }
        }
        var best = END.toInt()
        var score = Float.NEGATIVE_INFINITY
        for (i in 0 until size) {
            val value = values.get(start + i)
            if (value > score && i !in banned) {
                score = value
                best = i
            }
        }
        return best.toLong()
    }

    companion object {
        const val ENCODER = "encoder_model_quantized.onnx"
        const val DECODER = "decoder_model_merged_quantized.onnx"
        const val TOKENIZER = "sentencepiece.bpe.model"
        private const val END = 2L

        /** The number the model gives to each language. */
        val LANGUAGES = mapOf(
            "en" to 256047, "fr" to 256057, "ar" to 256011, "arz" to 256014, "es" to 256161,
            "de" to 256042, "it" to 256077, "tr" to 256184, "pt" to 256141, "ru" to 256147,
            "hi" to 256068, "zh" to 256200
        )
    }
}
