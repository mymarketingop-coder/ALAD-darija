package com.alad.app.core.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlin.math.ceil
import kotlin.math.pow
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Looper
import android.os.Handler
import android.media.audiofx.LoudnessEnhancer
import android.media.AudioDeviceInfo
import android.media.AudioDeviceCallback
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import android.media.PlaybackParams
import java.util.concurrent.atomic.AtomicInteger
import com.alad.app.core.dub.Limiter
import com.alad.app.core.dub.sampleAt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

class AudioPlayerManager(private val context: Context) {
    private var audioTrack: AudioTrack? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null

    private val playerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val audioChannel = Channel<ByteArray>(Channel.UNLIMITED)
    private var playbackJob: Job? = null

    private var initialMusicVolume: Int = -1
    private var maxMusicVolume: Int = 15
    private var dubStream = -1
    private var savedDubStreamVolume = -1
    private var originalTarget = -1
    private var sliderChangedAt = 0L
    /** Called with +1 or -1 when a phone volume button is pressed. */
    var onVolumeButton: ((Int) -> Unit)? = null
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
            val value = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
            if (stream == dubStream && dubStream >= 0) {
                // The dub channel stays full; the press changes the dub level of the app
                val max = audioManager?.getStreamMaxVolume(stream) ?: return
                val park = dubPark(max)
                if (value >= 0 && value != park) {
                    if (SystemClock.elapsedRealtime() - parkChangedAt > 300) {
                        onVolumeButton?.invoke(if (value > park) 1 else -1)
                    }
                    try {
                        audioManager?.setStreamVolume(stream, park, 0)
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not restore the dub volume", e)
                    }
                }
                return
            }
            if (stream != AudioManager.STREAM_MUSIC) return
            if (originalTarget < 0 || value < 0 || value == originalTarget) return
            // Ignore late notices caused by the slider itself
            if (SystemClock.elapsedRealtime() - sliderChangedAt > 500) {
                onVolumeButton?.invoke(if (value > originalTarget) 1 else -1)
            }
            try {
                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, originalTarget, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Could not restore the original volume", e)
            }
        }
    }
    private var enhancer: LoudnessEnhancer? = null
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = devicesChanged()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = devicesChanged()
    }
    private val trackLock = Any()
    /** Bytes of dub received and not yet played: how far the voice is behind. */
    private val waiting = AtomicInteger(0)
    private var speed = 1f

    companion object {
        private const val TAG = "AudioPlayerManager"
        private const val SAMPLE_RATE = 24000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    }

    @Volatile private var currentVolume: Float = 1.0f
    @Volatile private var isDubbingMuted: Boolean = false
    @Volatile private var currentVoicePersona: String = "Puck"

    fun setVoicePersona(persona: String) {
        currentVoicePersona = persona
        Log.d(TAG, "Active voice persona set to: $persona")
    }

    fun start() {
        audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        
        try {
            initialMusicVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1
            maxMusicVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
            if (initialMusicVolume <= 0) {
                initialMusicVolume = (maxMusicVolume * 0.7f).toInt().coerceAtLeast(1)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not query STREAM_MUSIC volume", e)
        }

        ContextCompat.registerReceiver(
            context,
            volumeReceiver,
            IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
            ContextCompat.RECEIVER_EXPORTED
        )
        routeDub()
        audioManager?.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))

        playbackJob = playerScope.launch {
            for (chunk in audioChannel) {
                if (isDubbingMuted || currentVolume <= 0.01f) {
                    waiting.addAndGet(-chunk.size)
                    continue
                }

                if (!paused && !holdingFocus && SystemClock.elapsedRealtime() - focusAskedAt > 3000 &&
                    btLow && bluetoothConnected()
                ) holdFocus()

                try {
                    synchronized(trackLock) {
                        catchUp()
                        audioTrack?.write(amplify(chunk), 0, chunk.size)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error writing audio chunk", e)
                }
                waiting.addAndGet(-chunk.size)
            }
        }
    }

    /** When the dub piles up, it is spoken a little faster until it is level with the picture again. */
    private fun catchUp() {
        val track = audioTrack ?: return
        val seconds = waiting.get() / (SAMPLE_RATE * 2f)
        val wanted = when {
            seconds > 4f -> 1.35f
            seconds > 2f -> 1.25f
            seconds > 0.8f -> 1.15f
            seconds > 0.3f && speed > 1f -> speed
            else -> 1f
        }
        if (wanted == speed) return
        try {
            track.playbackParams = PlaybackParams().allowDefaults().setSpeed(wanted).setPitch(1f)
            speed = wanted
        } catch (e: Exception) {
            Log.w(TAG, "Could not change the dub speed", e)
        }
    }

    @Volatile private var holdingFocus = false
    private var focusAskedAt = 0L

    /** While this is held, Android itself lowers the sound of the video app. */
    @Synchronized
    private fun holdFocus() {
        if (holdingFocus) return
        focusAskedAt = SystemClock.elapsedRealtime()
        val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { change -> if (change < 0) holdingFocus = false }
            .build()
            .also { focusRequest = it }
        holdingFocus = audioManager?.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Synchronized
    private fun dropFocus() {
        focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        holdingFocus = false
    }

    private fun bluetoothConnected(): Boolean =
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == 26 } == true

    // Bluetooth earphones follow the media volume, dub included. So with them the media volume
    // stays full for the dub, and Android's lowering keeps the original near 20 %.
    private fun devicesChanged() {
        routeDub()
        if (originalKnown) applyOriginal()
    }

    private val originalSync = OriginalSync()
    @Volatile private var btLow = true

    fun setBtLow(low: Boolean) {
        btLow = low
        if (originalKnown) applyOriginal()
    }
    @Volatile private var sync = "auto"
    @Volatile private var paused = false
    @Volatile private var dubUsage = AudioAttributes.USAGE_ALARM

    /** Not with Bluetooth: there the media volume cannot be silenced without silencing the dub. */
    private fun syncing() = sync != "0" && !bluetoothConnected()

    @Volatile private var syncActive = false

    fun setSync(value: String) {
        sync = value
        if (originalKnown && !paused) applyOriginal()
    }

    /** Called with every captured piece of the original. */
    fun onOriginal(pcm: ByteArray) {
        originalSync.listen(pcm)
        if (!syncActive || paused) return
        val level = if (originalMuted) 0f else originalRatio.coerceIn(0f, 1f)
        originalSync.play(pcm, sync.toFloatOrNull(), level * level, dubUsage)
    }

    /** Paused: no dub, and the video app sounds as it did before. */
    fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        if (value) {
            while (true) {
                val dropped = audioChannel.tryReceive().getOrNull() ?: break
                waiting.addAndGet(-dropped.size)
            }
            synchronized(trackLock) { runCatching { audioTrack?.pause(); audioTrack?.flush() } }
            syncActive = false
            originalSync.release()
            originalTarget = -1
            dropFocus()
            if (initialMusicVolume >= 0) {
                runCatching { audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, initialMusicVolume, 0) }
            }
        } else {
            synchronized(trackLock) { runCatching { audioTrack?.play() } }
            if (originalKnown) applyOriginal()
        }
    }

    private fun buildTrack(usage: Int): AudioTrack {
        val minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNEL_CONFIG)
                    .setEncoding(AUDIO_FORMAT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBufferSize, SAMPLE_RATE / 5 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Starts after 50 ms of sound instead of waiting for a full buffer
            track.startThresholdInFrames = SAMPLE_RATE / 20
        }
        speed = 1f
        track.play()
        return track
    }

    private fun headphonesConnected(): Boolean {
        val types = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            26, // Bluetooth LE headset
            AudioDeviceInfo.TYPE_HEARING_AID
        )
        return audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any { it.type in types } == true
    }

    /**
     * The dub never shares the media volume, so the original can be lowered to zero.
     * With headphones it uses the call channel, which stays in the headphones.
     * Without them it uses the alarm channel, which plays on the speaker.
     */
    private fun routeDub() {
        val manager = audioManager ?: return
        val headphones = headphonesConnected()
        val stream = if (headphones) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_ALARM
        synchronized(trackLock) {
            if (stream == dubStream && audioTrack != null) return
            restoreDubStreamVolume()
            dubStream = stream
            try {
                savedDubStreamVolume = manager.getStreamVolume(stream)
                manager.setStreamVolume(stream, manager.getStreamMaxVolume(stream), 0)
            } catch (e: Exception) {
                Log.w(TAG, "Could not raise the dub volume", e)
            }
            enhancer?.release()
            audioTrack?.release()
            audioTrack = null
            dubUsage = if (headphones) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ALARM
            val track = buildTrack(dubUsage)
            // Extra loudness with a built-in limiter, so the voice does not crackle
            enhancer = try {
                LoudnessEnhancer(track.audioSessionId).apply {
                    setTargetGain(600)
                    enabled = true
                }
            } catch (e: Exception) {
                Log.w(TAG, "Loudness boost unavailable", e)
                null
            }
            track.setVolume(if (isDubbingMuted) 0f else 1f)
            audioTrack = track
            applyDubLevel()
        }
    }

    private fun restoreDubStreamVolume() {
        if (dubStream < 0 || savedDubStreamVolume < 0) return
        try {
            audioManager?.setStreamVolume(dubStream, savedDubStreamVolume, 0)
        } catch (e: Exception) {
            Log.w(TAG, "Error restoring the dub volume", e)
        }
        savedDubStreamVolume = -1
    }

    private val limiter = Limiter()
    @Volatile private var softwareLevel = 1f
    private var parkChangedAt = 0L
    private var originalRatio = 0f
    private var originalMuted = false
    private var originalKnown = false

    /**
     * Android says nothing when "+" is pressed on a full channel. Below 100 % the
     * channel is therefore kept one step under full, so both buttons are heard.
     */
    private fun dubPark(max: Int) = if (currentVolume >= 0.999f) max else maxOf(max - 1, 1)

    /** Makes each step of the slider or of the buttons sound like the same change, down to silence. */
    private fun applyDubLevel() {
        val manager = audioManager ?: return
        if (dubStream < 0) return
        try {
            val park = dubPark(manager.getStreamMaxVolume(dubStream))
            if (manager.getStreamVolume(dubStream) != park) {
                parkChangedAt = SystemClock.elapsedRealtime()
                manager.setStreamVolume(dubStream, park, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not set the dub channel", e)
        }
        // The same 2 dB for every 5 % step, on every phone; 0 % is silent
        // With Bluetooth the media volume sits one step under full, so 2 dB are given back
        val back = if (bluetoothConnected()) 2f else 0f
        softwareLevel = if (currentVolume <= 0.001f) 0f
            else 10f.pow(minOf(0f, (currentVolume - 1f) * 40f + back) / 20f)
        // The booster squeezes the top of the range, so it fades as the level goes down.
        // Kept moderate everywhere: more than this makes the voice crackle.
        val boost = (600f - (1f - currentVolume) * 2400f).coerceIn(0f, 600f)
        try {
            enhancer?.setTargetGain(boost.toInt())
        } catch (e: Exception) {
            Log.w(TAG, "Could not change the loudness boost", e)
        }
    }

    private fun amplify(chunk: ByteArray): ByteArray {
        val out = chunk.copyOf()
        // Full loudness first, then the chosen level, so the limiter does not flatten the steps
        val level = softwareLevel
        for (i in 0 until chunk.size / 2) {
            val v = (limiter.process(sampleAt(chunk, i), 8f) * level).toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = (v shr 8).toByte()
        }
        return out
    }

    fun playAudioData(data: ByteArray) {
        if (paused) return
        originalSync.dubArrived()
        waiting.addAndGet(data.size)
        audioChannel.trySend(data)
    }

    fun setDubbingAudio(volume: Float, isMuted: Boolean) {
        currentVolume = volume.coerceIn(0f, 1f)
        isDubbingMuted = isMuted
        // Loudness follows the slider through amplify()
        val targetHardwareVolume = if (isMuted) 0f else 1f
        try {
            audioTrack?.setVolume(targetHardwareVolume)
        } catch (e: Exception) {
            Log.e(TAG, "Error setting dubbing volume", e)
        }
        applyDubLevel()
        if (originalKnown) applyOriginal()
    }

    fun setOriginalMediaAudio(volumeRatio: Float, isMuted: Boolean) {
        originalRatio = volumeRatio
        originalMuted = isMuted
        originalKnown = true
        applyOriginal()
    }

    private fun applyOriginal() {
        if (paused) return
        // With the delay on, the original is replayed by the app and the video app is silent
        syncActive = syncing()
        if (!syncActive) originalSync.release()
        try {
            val full = bluetoothConnected()
            // Only this lowering needs the audio focus; other apps keep playing without it
            if (full && btLow) holdFocus() else dropFocus()
            var targetVolume = if (full) {
                maxMusicVolume
            } else if (originalMuted || syncActive) {
                0
            } else {
                // The slider covers the whole range, whatever the volume was at the start
                ceil(maxMusicVolume * originalRatio.coerceIn(0f, 1f)).toInt().coerceIn(0, maxMusicVolume)
            }
            // Keeps "+" detectable while the dub is not yet full
            if (targetVolume == maxMusicVolume && currentVolume < 0.999f) targetVolume--
            originalTarget = targetVolume
            if (audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) != targetVolume) {
                sliderChangedAt = SystemClock.elapsedRealtime()
                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error adjusting STREAM_MUSIC volume", e)
        }
    }

    fun stop() {
        try {
            context.unregisterReceiver(volumeReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "Volume receiver already removed", e)
        }
        originalTarget = -1
        syncActive = false
        originalSync.release()

        // Restore original system music volume
        if (initialMusicVolume >= 0) {
            try {
                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, initialMusicVolume, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Error restoring STREAM_MUSIC volume", e)
            }
        }

        audioManager?.unregisterAudioDeviceCallback(deviceCallback)
        playbackJob?.cancel()
        playbackJob = null
        playerScope.cancel()

        dropFocus()

        try {
            synchronized(trackLock) {
                enhancer?.release()
                enhancer = null
                audioTrack?.stop()
                audioTrack?.release()
                audioTrack = null
                restoreDubStreamVolume()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping audioTrack", e)
        }
        audioTrack = null
    }
}
