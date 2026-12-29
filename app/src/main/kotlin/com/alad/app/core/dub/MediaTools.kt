package com.alad.app.core.dub

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import com.alad.app.R
import kotlinx.coroutines.ensureActive
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.CoroutineContext

private const val TIMEOUT_US = 10_000L
const val MIX_RATE = 24000
const val SEND_RATE = 16000

private fun MediaExtractor.selectFirst(prefix: String): MediaFormat? {
    for (i in 0 until trackCount) {
        val f = getTrackFormat(i)
        if (f.getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) {
            selectTrack(i)
            return f
        }
    }
    return null
}

/** Fails early if the picture cannot be copied into an MP4 file. */
fun checkVideo(context: Context, uri: Uri, maxMinutes: Int) {
    val ex = MediaExtractor()
    try {
        ex.setDataSource(context, uri, null)
        val video = ex.selectFirst("video/") ?: error(context.getString(R.string.file_no_video))
        val mime = video.getString(MediaFormat.KEY_MIME)
        if (mime !in listOf("video/avc", "video/hevc", "video/mp4v-es", "video/3gpp")) {
            error(context.getString(R.string.file_bad_format))
        }
        if (video.containsKey(MediaFormat.KEY_DURATION) &&
            video.getLong(MediaFormat.KEY_DURATION) > maxMinutes * 60_000_000L
        ) {
            error(context.getString(R.string.file_too_long, maxMinutes))
        }
    } finally {
        ex.release()
    }
}

/** The time of the first picture, which the finished video counts from. */
private fun pictureStart(context: Context, uri: Uri): Long {
    val ex = MediaExtractor()
    return try {
        ex.setDataSource(context, uri, null)
        if (ex.selectFirst("video/") == null) 0L else maxOf(ex.sampleTime, 0L)
    } finally {
        ex.release()
    }
}

/** Decodes the soundtrack into two raw mono files: 16 kHz (to translate) and 24 kHz (to mix). */
fun decodeAudio(context: Context, uri: Uri, out16: File, out24: File, job: CoroutineContext) {
    val ex = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        ex.setDataSource(context, uri, null)
        val format = ex.selectFirst("audio/") ?: error(context.getString(R.string.file_no_audio))
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var isFloat = false
        var to16 = Resampler(rate, SEND_RATE)
        var to24 = Resampler(rate, MIX_RATE)
        val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec = decoder
        decoder.configure(format, null, null, 0)
        decoder.start()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var written16 = 0L
        var written24 = 0L
        var firstTime = -1L
        BufferedOutputStream(out16.outputStream()).use { o16 ->
            BufferedOutputStream(out24.outputStream()).use { o24 ->
                while (true) {
                    job.ensureActive()
                    if (!inputDone) {
                        val i = decoder.dequeueInputBuffer(TIMEOUT_US)
                        if (i >= 0) {
                            val size = ex.readSampleData(decoder.getInputBuffer(i)!!, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(i, 0, size, ex.sampleTime, 0)
                                ex.advance()
                            }
                        }
                    }
                    val o = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = decoder.outputFormat
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        to16 = Resampler(rate, SEND_RATE)
                        to24 = Resampler(rate, MIX_RATE)
                    } else if (o >= 0) {
                        val buf = decoder.getOutputBuffer(o)!!
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        buf.order(ByteOrder.nativeOrder())
                        val bytesPerSample = if (isFloat) 4 else 2
                        val frames = info.size / (bytesPerSample * channels)
                        val mono = ShortArray(frames)
                        for (i in 0 until frames) {
                            var sum = 0f
                            for (c in 0 until channels) {
                                sum += if (isFloat) buf.float * 32767f else buf.short.toFloat()
                            }
                            mono[i] = (sum / channels).coerceIn(-32768f, 32767f).toInt().toShort()
                        }
                        // Some files have holes in their sound: without silence there, all that follows comes early
                        if (firstTime < 0) firstTime = pictureStart(context, uri)
                        if (frames > 0) {
                            val missing = (info.presentationTimeUs - firstTime) / 1_000_000.0 - written24.toDouble() / MIX_RATE
                            if (missing > 0.15) {
                                val quiet16 = (missing * SEND_RATE).toInt()
                                val quiet24 = (missing * MIX_RATE).toInt()
                                o16.write(ByteArray(quiet16 * 2))
                                o24.write(ByteArray(quiet24 * 2))
                                written16 += quiet16
                                written24 += quiet24
                            }
                        }
                        val low = to16.process(mono)
                        val high = to24.process(mono)
                        o16.write(low.toBytes())
                        o24.write(high.toBytes())
                        written16 += low.size
                        written24 += high.size
                        decoder.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        }
    } finally {
        codec?.release()
        ex.release()
    }
}

private fun InputStream.readFully(b: ByteArray): Int {
    var n = 0
    while (n < b.size) {
        val r = read(b, n, b.size - n)
        if (r < 0) break
        n += r
    }
    return n
}

/** Adds the dubbed voice over the original at [originalGain] (0 removes the original). */
fun mix(original: File, dub: File, out: File, originalGain: Float, dubGain: Float = 1f) {
    val limiter = Limiter()
    original.inputStream().buffered().use { a ->
        dub.inputStream().buffered().use { b ->
            BufferedOutputStream(out.outputStream()).use { o ->
                val ba = ByteArray(8192)
                val bb = ByteArray(8192)
                while (true) {
                    val na = a.readFully(ba)
                    val nb = b.readFully(bb)
                    val n = maxOf(na, nb)
                    if (n == 0) break
                    val res = ShortArray(n / 2)
                    for (i in res.indices) {
                        val x = if (i * 2 + 1 < na) sampleAt(ba, i) * originalGain else 0f
                        val y = if (i * 2 + 1 < nb) limiter.process(sampleAt(bb, i), 4f) * dubGain else 0f
                        res[i] = (x + y).coerceIn(-32768f, 32767f).toInt().toShort()
                    }
                    o.write(res.toBytes())
                }
            }
        }
    }
}

fun encodeAac(pcm: File, out: File, job: CoroutineContext) {
    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, MIX_RATE, 1).apply {
        setInteger(MediaFormat.KEY_AAC_PROFILE, 2) // AAC LC
        setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
    }
    val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    var muxer: MediaMuxer? = null
    try {
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val m = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = m
        var track = -1
        val info = MediaCodec.BufferInfo()
        val chunk = ByteArray(4096)
        var samples = 0L
        var inputDone = false
        pcm.inputStream().buffered().use { input ->
            while (true) {
                job.ensureActive()
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (i >= 0) {
                        val n = input.readFully(chunk)
                        val time = samples * 1_000_000L / MIX_RATE
                        if (n == 0) {
                            codec.queueInputBuffer(i, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.getInputBuffer(i)!!.put(chunk, 0, n)
                            codec.queueInputBuffer(i, 0, n, time, 0)
                            samples += n / 2
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = m.addTrack(codec.outputFormat)
                    m.start()
                } else if (o >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        m.writeSampleData(track, codec.getOutputBuffer(o)!!, info)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
        m.stop()
    } finally {
        muxer?.release()
        codec.release()
    }
}

/** Copies the picture unchanged and puts the new soundtrack beside it. */
fun muxVideo(context: Context, video: Uri, audio: File, out: File, job: CoroutineContext) {
    val v = MediaExtractor()
    val a = MediaExtractor()
    var muxer: MediaMuxer? = null
    try {
        v.setDataSource(context, video, null)
        a.setDataSource(audio.path)
        val vf = v.selectFirst("video/") ?: error(context.getString(R.string.file_no_video))
        val af = a.selectFirst("audio/") ?: error(context.getString(R.string.file_no_audio))
        val m = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = m
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, video)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull()?.let { m.setOrientationHint(it) }
        } finally {
            retriever.release()
        }
        val vt = m.addTrack(vf)
        val at = m.addTrack(af)
        m.start()
        val size = if (vf.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
            vf.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        val buf = ByteBuffer.allocate(maxOf(size, 8 * 1024 * 1024))
        val info = MediaCodec.BufferInfo()
        val videoStart = maxOf(v.sampleTime, 0L)
        while (true) {
            job.ensureActive()
            val vTime = v.sampleTime
            val aTime = a.sampleTime
            if (v.sampleTrackIndex < 0 && a.sampleTrackIndex < 0) break
            val takeVideo = v.sampleTrackIndex >= 0 &&
                (a.sampleTrackIndex < 0 || vTime - videoStart <= aTime)
            val source = if (takeVideo) v else a
            val n = source.readSampleData(buf, 0)
            if (n < 0) break
            val time = if (takeVideo) maxOf(vTime - videoStart, 0L) else aTime
            val flags = if (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            info.set(0, n, time, flags)
            m.writeSampleData(if (takeVideo) vt else at, buf, info)
            source.advance()
        }
        m.stop()
    } finally {
        muxer?.release()
        v.release()
        a.release()
    }
}

/** The dubbed voice, placed on a timeline. Gaps stay silent. */
class DubTimeline(file: File) {
    private val out = RandomAccessFile(file, "rw")
    private var cursor = 0L // in samples
    private var closed = false

    /** [untilSeconds] is where the next sentence should start. */
    @Synchronized
    fun add(pcm: ByteArray, wantedSeconds: Double, untilSeconds: Double = Double.MAX_VALUE) {
        if (closed) return
        val start = maxOf(cursor, (wantedSeconds * MIX_RATE).toLong())
        var sound = trimSilence(pcm)
        val room = untilSeconds - start.toDouble() / MIX_RATE
        val length = sound.size / 2.0 / MIX_RATE
        if (room < length) {
            val faster = if (room <= 0.0) 1.5 else minOf(length / room, 1.5)
            if (faster > 1.03) sound = speedUp(sound, faster)
        }
        out.seek(start * 2)
        out.write(sound)
        cursor = start + sound.size / 2
    }

    @Synchronized
    fun close() {
        closed = true
        out.close()
    }
}
