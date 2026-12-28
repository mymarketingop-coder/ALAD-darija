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
import kotlin.math.max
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
    private var longest = 1
    private var lowest = 0f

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
                longest = max(longest, piece.length)
                lowest = min(lowest, score)
            }
            pieces += piece
            scores += score
        }
    }

    /** The model numbers its pieces one higher than the file does; 3 is "unknown". */
    fun encode(text: String): List<Int> {
        val clean = Normalizer.normalize(text, Normalizer.Form.NFKC).trim().split(Regex("\\s+"))
        if (clean.all { it.isEmpty() }) return emptyList()
        val s = "▁" + clean.joinToString("▁")
        val best = FloatArray(s.length + 1) { Float.NEGATIVE_INFINITY }
        val from = IntArray(s.length + 1)
        val piece = IntArray(s.length + 1)
        best[0] = 0f
        for (start in s.indices) {
            if (best[start] == Float.NEGATIVE_INFINITY) continue
            val one = if (Character.isHighSurrogate(s[start]) && start + 1 < s.length) 2 else 1
            var found = false
            for (end in start + 1..min(s.length, start + longest)) {
                val id = ids[s.substring(start, end)] ?: continue
                if (end == start + one) found = true
                val score = best[start] + scores[id]
                if (score > best[end]) {
                    best[end] = score
                    from[end] = start
                    piece[end] = id + 1
                }
            }
            if (!found) {
                val score = best[start] + lowest - 10f
                val end = start + one
                if (score > best[end]) {
                    best[end] = score
                    from[end] = start
                    piece[end] = UNKNOWN
                }
            }
        }
        val out = ArrayList<Int>()
        var end = s.length
        while (end > 0) {
            // Several unknown characters in a row count once
            if (piece[end] != UNKNOWN || out.lastOrNull() != UNKNOWN) out += piece[end]
            end = from[end]
        }
        out.reverse()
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

/** One translation model in memory. [close] it before loading the voices. */
class Nllb(dir: File, threads: Int) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val tokenizer = NllbTokenizer(File(dir, TOKENIZER))
    private val options = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        // A phone has little memory to spare
        setCPUArenaAllocator(false)
        setMemoryPatternOptimization(false)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
    }
    private val encoder = environment.createSession(File(dir, ENCODER).path, options)
    private val decoder = environment.createSession(File(dir, DECODER).path, options)

    private fun longs(values: LongArray) =
        OnnxTensor.createTensor(environment, LongBuffer.wrap(values), longArrayOf(1, values.size.toLong()))

    fun translate(text: String, from: String, to: String): String {
        val source = LANGUAGES.getValue(from)
        val target = LANGUAGES.getValue(to)
        val words = tokenizer.encode(text).take(400)
        if (words.isEmpty()) return ""
        val input = longArrayOf(source.toLong()) + words.map { it.toLong() }.toLongArray() + END
        val inputIds = longs(input)
        val mask = longs(LongArray(input.size) { 1L })
        val encoded = encoder.run(mapOf("input_ids" to inputIds, "attention_mask" to mask))
        val hidden = encoded.get(0) as OnnxTensor
        // Nothing remembered before the first word
        val none = OnnxTensor.createTensor(environment, FloatBuffer.allocate(0), longArrayOf(1, 16, 0, 64))
        val cacheNames = decoder.inputNames.filter { it.startsWith("past_key_values") }
        val output = ArrayList<Int>()
        var first: OrtSession.Result? = null
        var last: OrtSession.Result? = null
        var next = END
        try {
            val limit = min(input.size * 3 + 10, 400)
            for (step in 0 until limit) {
                val token = longs(longArrayOf(next))
                val useCache = OnnxTensor.createTensor(environment, booleanArrayOf(step > 0))
                val feed = HashMap<String, OnnxTensor>()
                feed["input_ids"] = token
                feed["encoder_attention_mask"] = mask
                feed["encoder_hidden_states"] = hidden
                feed["use_cache_branch"] = useCache
                for (name in cacheNames) {
                    // What was read in the source sentence is computed once, at the first step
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
                next = if (step == 0) target.toLong() else choose(result.get("logits").get() as OnnxTensor, output)
                if (next == END) break
                if (step > 0) output += next.toInt()
            }
        } finally {
            if (last !== first) last?.close()
            first?.close()
            none.close()
            encoded.close()
            inputIds.close()
            mask.close()
        }
        return tokenizer.decode(output)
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

    override fun close() {
        encoder.close()
        decoder.close()
        options.close()
    }

    companion object {
        const val ENCODER = "encoder_model_quantized.onnx"
        const val DECODER = "decoder_model_merged_quantized.onnx"
        const val TOKENIZER = "sentencepiece.bpe.model"
        private const val END = 2L

        /** The number the model gives to each language. */
        val LANGUAGES = mapOf(
            "en" to 256047, "fr" to 256057, "ar" to 256011, "arz" to 256009, "es" to 256161,
            "de" to 256042, "it" to 256082, "tr" to 256185, "pt" to 256147, "ru" to 256148,
            "hi" to 256068, "zh" to 256200
        )
    }
}
