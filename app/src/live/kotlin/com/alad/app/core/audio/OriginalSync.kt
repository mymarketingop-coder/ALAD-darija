package com.alad.app.core.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Replays the captured original a few seconds late, so that it is heard together with the dub.
 * It also measures that delay: from the start of a sentence to the start of its dub.
 */
class OriginalSync {
    private var track: AudioTrack? = null
    private var trackUsage = -1
    private val queue = ArrayDeque<ByteArray>()
    private var queued = 0
    private var lag = 3f
    private var applied = 3f
    private var onsetAt = 0L
    private var lastLoudAt = 0L
    private var lastDubAt = 0L

    /** Hears the original, to know when a sentence starts. */
    @Synchronized
    fun listen(pcm: ByteArray) {
        var power = 0.0
        val samples = pcm.size / 2
        for (i in 0 until samples) {
            val value = ((pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)).toShort() / 32768.0
            power += value * value
        }
        if (samples > 0 && sqrt(power / samples) > 0.02) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastLoudAt > 1000) onsetAt = now
            lastLoudAt = now
        }
    }

    @Synchronized
    fun dubArrived() {
        val now = SystemClock.elapsedRealtime()
        if (onsetAt > 0 && now - lastDubAt > 700) {
            val measured = (now - onsetAt) / 1000f
            if (measured > 0.5f && measured < 8f) lag = 0.6f * lag + 0.4f * measured
            onsetAt = 0
        }
        lastDubAt = now
    }

    /** [seconds] is null for the measured delay. */
    @Synchronized
    fun play(pcm: ByteArray, seconds: Float?, volume: Float, usage: Int) {
        val wanted = seconds ?: lag
        if (abs(wanted - applied) > 0.4f) applied = wanted
        queue.addLast(pcm)
        queued += pcm.size
        val hold = (applied * BYTES_PER_SECOND).toInt()
        val out = track?.takeIf { trackUsage == usage } ?: build(usage)
        out.setVolume(volume)
        // A shorter delay drops what is too old instead of speaking faster
        while (queued > hold + BYTES_PER_SECOND / 2) queued -= queue.removeFirst().size
        while (queued > hold && queue.isNotEmpty()) {
            val chunk = queue.removeFirst()
            queued -= chunk.size
            out.write(chunk, 0, chunk.size, AudioTrack.WRITE_NON_BLOCKING)
        }
    }

    private fun build(usage: Int): AudioTrack {
        track?.release()
        val minimum = AudioTrack.getMinBufferSize(16000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val built = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(16000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minimum * 2, BYTES_PER_SECOND / 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) built.startThresholdInFrames = 800
        built.play()
        track = built
        trackUsage = usage
        return built
    }

    @Synchronized
    fun release() {
        track?.release()
        track = null
        queue.clear()
        queued = 0
    }

    private companion object {
        const val BYTES_PER_SECOND = 32000
    }
}
