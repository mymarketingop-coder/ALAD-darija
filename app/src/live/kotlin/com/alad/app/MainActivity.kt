package com.alad.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.alad.app.core.LocaleHelper
import com.alad.app.core.service.AudioDubbingForegroundService
import com.alad.app.data.repository.DubbingSessionRepository
import com.alad.app.data.repository.UserPreferencesRepository
import com.alad.app.presentation.LiveScreen
import com.alad.app.ui.theme.ALADTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

class MainActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    private val screenCapture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val intent = Intent(this, AudioDubbingForegroundService::class.java).apply {
                action = AudioDubbingForegroundService.ACTION_START
                putExtra(AudioDubbingForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(AudioDubbingForegroundService.EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(this, getString(R.string.capture_denied), Toast.LENGTH_SHORT).show()
        }
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] != false) askCapture()
        else Toast.makeText(this, getString(R.string.audio_permission_required), Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repository = UserPreferencesRepository(applicationContext)
        if (!DubbingSessionRepository.isDubbingRunning.value) {
            runBlocking {
                DubbingSessionRepository.setDubbingVolume(repository.volumeRatioFlow.first())
                DubbingSessionRepository.setDubbingMuted(repository.isDubbingMutedFlow.first())
                DubbingSessionRepository.setOriginalVolumeRatio(repository.originalVolumeFlow.first())
                DubbingSessionRepository.setOriginalMuted(repository.isOriginalMutedFlow.first())
            }
        }
        setContent {
            ALADTheme {
                LiveScreen(repository, onStart = ::start, onStop = ::stop)
            }
        }
    }

    private fun start() {
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) askCapture() else permissions.launch(missing.toTypedArray())
    }

    private fun askCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCapture.launch(manager.createScreenCaptureIntent())
    }

    private fun stop() {
        startService(
            Intent(this, AudioDubbingForegroundService::class.java).apply {
                action = AudioDubbingForegroundService.ACTION_STOP
            }
        )
    }
}
