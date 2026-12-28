package com.alad.app.core.service

import com.alad.app.R
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.alad.app.core.audio.AudioCaptureManager
import com.alad.app.core.audio.AudioPlayerManager
import com.alad.app.core.audio.AudioUtils
import com.alad.app.core.network.ALADWebSocketManager
import com.alad.app.core.record.LiveRecorder
import com.alad.app.core.TokenMeter
import com.alad.app.core.LiveControls
import android.widget.Toast
import com.alad.app.data.repository.DubbingSessionRepository
import com.alad.app.data.repository.UserPreferencesRepository
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class AudioDubbingForegroundService : Service() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.alad.app.core.LocaleHelper.wrap(newBase))
    }


    companion object {
        private const val CHANNEL_ID = "alad_dubbing_channel"
        private const val NOTIFICATION_ID = 101

        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
        private const val TAG = "DubbingService"

        // Delegated to DubbingSessionRepository for backward compatibility
        val isRunning: StateFlow<Boolean> get() = DubbingSessionRepository.isDubbingRunning
        val audioAmplitude: StateFlow<Float> get() = DubbingSessionRepository.audioAmplitude
    }

    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled exception in serviceScope", throwable)
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + coroutineExceptionHandler)

    private var mediaProjection: MediaProjection? = null
    private var audioCaptureManager: AudioCaptureManager? = null
    private var audioPlayerManager: AudioPlayerManager? = null
    private var floatingButton: FloatingButton? = null
    private var webSocketManager: ALADWebSocketManager? = null
    private var settingsObservationJob: Job? = null
    private var pendingTake: LiveRecorder.Take? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        when (action) {
            ACTION_START -> {
                val notification = createNotification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    }
                    startForeground(NOTIFICATION_ID, notification, serviceType)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)

                if (resultCode != 0 && data != null) {
                    startDubbing(resultCode, data)
                }
            }
            ACTION_STOP -> {
                stopDubbing()
                finishService()
            }
        }

        return START_NOT_STICKY
    }

    private fun startDubbing(resultCode: Int, data: Intent) {
        DubbingSessionRepository.setDubbingRunning(true)
        DubbingSessionRepository.setConnectionStatus("Initializing...")
        DubbingSessionRepository.clearSubtitle()

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, data)
        if (projection == null) {
            Log.e(TAG, "Failed to get MediaProjection! ResultCode: $resultCode")
            DubbingSessionRepository.setConnectionStatus("Capture Denied")
            DubbingSessionRepository.setDubbingRunning(false)
            return
        }

        // CRITICAL FOR ANDROID 14 (API 34): Register MediaProjection.Callback before starting capture
        val projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.d(TAG, "MediaProjection stopped by system")
                serviceScope.launch(Dispatchers.Main) {
                    try {
                        // Ignore the notice that follows our own stop
                        if (mediaProjection !== projection) return@launch
                        stopDubbing()
                        finishService()
                    } catch (e: Exception) {
                        Log.e(TAG, "Error stopping dubbing from projection callback", e)
                    }
                }
            }
        }
        projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        mediaProjection = projection

        serviceScope.launch {
            try {
                val repository = UserPreferencesRepository(applicationContext)

                val apiKey = repository.apiKeyFlow.first()
                val targetLang = repository.targetLangFlow.first()
                val targetDialect = repository.targetDialectFlow.first()
                val volumeRatio = repository.volumeRatioFlow.first()
                val isDubbingMuted = repository.isDubbingMutedFlow.first()
                val originalVolume = repository.originalVolumeFlow.first()
                val isOriginalMuted = repository.isOriginalMutedFlow.first()
                val voicePersona = repository.voicePersonaFlow.first()
                val dubbingMode = repository.dubbingModeFlow.first()
                val showDualSubtitles = repository.showDualSubtitlesFlow.first()

                // Sync repository values into the active session
                DubbingSessionRepository.setDubbingVolume(volumeRatio)
                DubbingSessionRepository.setDubbingMuted(isDubbingMuted)
                DubbingSessionRepository.setOriginalVolumeRatio(originalVolume)
                DubbingSessionRepository.setOriginalMuted(isOriginalMuted)
                DubbingSessionRepository.setShowDualSubtitles(showDualSubtitles)

                val okHttpClient = OkHttpClient.Builder()
                    .pingInterval(15, TimeUnit.SECONDS)
                    .retryOnConnectionFailure(true)
                    .build()

                webSocketManager = ALADWebSocketManager(okHttpClient)
                webSocketManager?.onTokensUsed = { TokenMeter.add(applicationContext, it) }

                // Initialize AudioPlayerManager if not in SUBTITLE_ONLY mode
                if (dubbingMode != UserPreferencesRepository.MODE_SUBTITLE_ONLY) {
                    audioPlayerManager = AudioPlayerManager(applicationContext)
                    audioPlayerManager?.onVolumeButton = { step ->
                        DubbingSessionRepository.setDubbingVolume(
                            DubbingSessionRepository.dubbingVolume.value + step * 0.05f
                        )
                    }
                    LiveControls.load(applicationContext)
                    audioPlayerManager?.setSync(LiveControls.sync.value)
                    audioPlayerManager?.setBtLow(LiveControls.btLow.value)
                    audioPlayerManager?.start()
                    audioPlayerManager?.setVoicePersona(voicePersona)
                    audioPlayerManager?.setDubbingAudio(volumeRatio, isDubbingMuted)
                    audioPlayerManager?.setOriginalMediaAudio(originalVolume, isOriginalMuted)
                }

                webSocketManager?.onStatusChanged = { status ->
                    DubbingSessionRepository.setConnectionStatus(status)
                    if (status.startsWith("Error") &&
                        (status.contains("quota", ignoreCase = true) || status.contains("exhaust", ignoreCase = true))
                    ) TokenMeter.exhausted(applicationContext)
                    val message = when {
                        status == "Reconnecting (1)" -> getString(R.string.status_reconnecting)
                        status == "Reconnected" -> getString(R.string.status_reconnected)
                        status.startsWith("Error") -> status.take(150)
                        else -> null
                    }
                    if (message != null) {
                        Handler(Looper.getMainLooper()).post {
                            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
                        }
                    }
                }

                webSocketManager?.onTextMessageReceived = { textDelta ->
                    DubbingSessionRepository.appendSubtitleText(textDelta)
                }

                webSocketManager?.onSourceTextReceived = { sourceChunk ->
                    DubbingSessionRepository.appendSourceSubtitleText(sourceChunk)
                }

                webSocketManager?.onTurnComplete = {
                    DubbingSessionRepository.onTurnComplete()
                }

                var activeDubbingMode = dubbingMode

                webSocketManager?.onBinaryMessageReceived = { audioChunk ->
                    if (activeDubbingMode != UserPreferencesRepository.MODE_SUBTITLE_ONLY) {
                        audioPlayerManager?.playAudioData(audioChunk)
                        LiveRecorder.addDub(audioChunk)
                    }
                }

                webSocketManager?.connect(
                    apiKey = apiKey,
                    sourceLang = "",
                    targetLang = targetLang,
                    voicePersona = voicePersona,
                    dubbingMode = dubbingMode,
                    targetDialect = targetDialect
                )

                LiveControls.load(applicationContext)
                LiveControls.setPaused(false)
                floatingButton?.remove()
                floatingButton = FloatingButton(this@AudioDubbingForegroundService, ::record) {
                    stopDubbing()
                    finishService()
                }

                // Dynamic observation for audio controls and settings
                settingsObservationJob?.cancel()
                settingsObservationJob = serviceScope.launch {
                    launch {
                        kotlinx.coroutines.flow.combine(
                            LiveControls.size, LiveControls.paused, LiveControls.shown, LiveRecorder.state
                        ) { size, paused, shown, take ->
                            Pair(Triple(size, paused, shown), take.recording)
                        }.collect { (look, recording) ->
                            val (size, paused, shown) = look
                            // Without the button there would be no way to resume
                            if (!shown && paused) LiveControls.setPaused(false)
                            audioPlayerManager?.setPaused(paused && shown)
                            floatingButton?.update(size, paused, shown, recording)
                        }
                    }
                    launch { LiveControls.sync.collect { audioPlayerManager?.setSync(it) } }
                    launch { LiveControls.btLow.collect { audioPlayerManager?.setBtLow(it) } }

                    // 1. Reactive dubbing volume updates
                    launch {
                        kotlinx.coroutines.flow.combine(
                            DubbingSessionRepository.dubbingVolume,
                            DubbingSessionRepository.isDubbingMuted
                        ) { vol, muted -> Pair(vol, muted) }.collect { (vol, muted) ->
                            audioPlayerManager?.setDubbingAudio(vol, muted)
                            // Remembers a level chosen with the phone buttons
                            repository.updateVolumeRatio(vol)
                        }
                    }

                    // 2. Reactive original media volume & ducking updates
                    launch {
                        kotlinx.coroutines.flow.combine(
                            DubbingSessionRepository.originalVolumeRatio,
                            DubbingSessionRepository.isOriginalMuted
                        ) { ratio, muted -> Pair(ratio, muted) }.collect { (ratio, muted) ->
                            audioPlayerManager?.setOriginalMediaAudio(ratio, muted)
                        }
                    }

                    // 3. Real-time voice persona timbre shaping without dropping WebSocket
                    launch {
                        repository.voicePersonaFlow.collect { newVoice ->
                            audioPlayerManager?.setVoicePersona(newVoice)
                        }
                    }

                    // 4. Real-time dubbing mode switching without dropping WebSocket
                    launch {
                        repository.dubbingModeFlow.collect { newMode ->
                            activeDubbingMode = newMode
                        }
                    }

                    // 5. Reconnect WebSocket ONLY when target language or dialect genuinely changes
                    launch {
                        var activeLang = targetLang
                        var activeDialect = targetDialect
                        kotlinx.coroutines.flow.combine(
                            repository.targetLangFlow,
                            repository.targetDialectFlow
                        ) { lang, dialect -> Pair(lang, dialect) }.collect { (newLang, newDialect) ->
                            if (newLang != activeLang || newDialect != activeDialect) {
                                activeLang = newLang
                                activeDialect = newDialect
                                val currentKey = repository.apiKeyFlow.first()
                                val currentVoice = repository.voicePersonaFlow.first()
                                val currentMode = repository.dubbingModeFlow.first()
                                webSocketManager?.disconnect()
                                webSocketManager?.connect(
                                    apiKey = currentKey,
                                    sourceLang = "",
                                    targetLang = newLang,
                                    voicePersona = currentVoice,
                                    dubbingMode = currentMode,
                                    targetDialect = newDialect
                                )
                            }
                        }
                    }
                }

                audioCaptureManager = AudioCaptureManager()
                val appUid = applicationInfo.uid

                mediaProjection?.let { projection ->
                    if (LiveRecorder.isEnabled(applicationContext)) {
                        LiveRecorder.start(applicationContext, projection)
                    }
                    audioCaptureManager?.startCapture(projection, appUid) { pcmData ->
                        if (LiveControls.paused.value) return@startCapture
                        webSocketManager?.sendAudioData(pcmData)
                        audioPlayerManager?.onOriginal(pcmData)
                        val gain = if (DubbingSessionRepository.isOriginalMuted.value) 0f
                            else DubbingSessionRepository.originalVolumeRatio.value * 0.6f
                        LiveRecorder.addSource(pcmData, gain)

                        // Process RMS and smoothed amplitude via decoupled AudioUtils
                        val currentAmp = DubbingSessionRepository.audioAmplitude.value
                        val newAmp = AudioUtils.processPcmAmplitude(pcmData, currentAmp)
                        DubbingSessionRepository.setAudioAmplitude(newAmp)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error during dubbing session startup", e)
                DubbingSessionRepository.setConnectionStatus("Error: ${e.message}")
            }
        }
    }

    private fun stopDubbing() {
        DubbingSessionRepository.resetSession()
        floatingButton?.remove()
        floatingButton = null

        audioCaptureManager?.stopCapture()
        audioCaptureManager = null

        LiveRecorder.stop()?.let { pendingTake = it }
        LiveRecorder.releaseMirror()

        audioPlayerManager?.stop()
        audioPlayerManager = null

        webSocketManager?.disconnect()
        webSocketManager = null

        settingsObservationJob?.cancel()
        settingsObservationJob = null

        val projection = mediaProjection
        mediaProjection = null
        projection?.stop()
    }

    /** From the floating button: true starts in landscape, false in portrait, null stops. */
    private fun record(landscape: Boolean?) {
        val projection = mediaProjection ?: return
        if (landscape != null) {
            LiveRecorder.setLandscape(applicationContext, landscape)
            LiveRecorder.start(applicationContext, projection)
        } else {
            LiveRecorder.stop()?.let { take -> LiveRecorder.save(applicationContext, take) { leaveIfDone() } }
        }
    }

    private fun leaveIfDone() {
        if (!DubbingSessionRepository.isDubbingRunning.value) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** Stays in the foreground until the recording, if any, is saved. */
    private fun finishService() {
        val take = pendingTake
        pendingTake = null
        if (take == null) {
            if (LiveRecorder.state.value.saving) return
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        LiveRecorder.save(applicationContext, take) {
            if (!DubbingSessionRepository.isDubbingRunning.value) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onDestroy() {
        super.onDestroy()
        if (DubbingSessionRepository.isDubbingRunning.value) {
            stopDubbing()
        }
        pendingTake?.let { LiveRecorder.save(applicationContext, it) {} }
        pendingTake = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = getString(R.string.notif_channel_name)
            val descriptionText = getString(R.string.notif_channel_desc)
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            val notificationManager: NotificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val intent = Intent(this, com.alad.app.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = android.app.PendingIntent.getActivity(
            this, 0, intent, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, AudioDubbingForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = android.app.PendingIntent.getService(
            this, 1, stopIntent, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.live_stop), stopPendingIntent)
            .setOngoing(true)
            .build()
        }
}
