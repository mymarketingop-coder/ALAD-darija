package com.alad.app.core.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlin.math.ceil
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
                if (value in 0 until max) {
                    onVolumeButton?.invoke(-1)
                    try {
                        audioManager?.setStreamVolume(stream, max, 0)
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
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = routeDub()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = routeDub()
    }
    private val trackLock = Any()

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

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
            
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(audioAttributes)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener { }
                .build()
                
            audioManager?.requestAudioFocus(focusRequest!!)
        } else {
            @Suppress("DEPRECATION")
            audioManager?.requestAudioFocus(
                { },
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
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
                    continue
                }

                try {
                    synchronized(trackLock) { audioTrack?.write(amplify(chunk), 0, chunk.size) }
                } catch (e: Exception) {
                    Log.e(TAG, "Error writing audio chunk", e)
                }
            }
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
            .setBufferSizeInBytes(maxOf(minBufferSize * 2, SAMPLE_RATE))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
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
            val track = buildTrack(
                if (headphones) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ALARM
            )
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

    private fun amplify(chunk: ByteArray): ByteArray {
        val out = chunk.copyOf()
        val gain = currentVolume * 8f
        for (i in 0 until chunk.size / 2) {
            val v = limiter.process(sampleAt(chunk, i), gain)
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = (v shr 8).toByte()
        }
        return out
    }

    fun playAudioData(data: ByteArray) {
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
    }

    fun setOriginalMediaAudio(volumeRatio: Float, isMuted: Boolean) {
        try {
            val targetVolume = if (isMuted) {
                0
            } else {
                // The slider covers the whole range, whatever the volume was at the start
                ceil(maxMusicVolume * volumeRatio.coerceIn(0f, 1f)).toInt().coerceIn(0, maxMusicVolume)
            }
            originalTarget = targetVolume
            sliderChangedAt = SystemClock.elapsedRealtime()
            audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager?.abandonAudioFocus { }
        }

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
