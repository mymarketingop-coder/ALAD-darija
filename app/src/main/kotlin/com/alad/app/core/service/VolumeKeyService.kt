package com.alad.app.core.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.alad.app.data.repository.DubbingSessionRepository

/**
 * Optional. While live dubbing runs, the volume buttons change the dub only.
 * It reads nothing on the screen.
 */
class VolumeKeyService : AccessibilityService() {

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!DubbingSessionRepository.isDubbingRunning.value) return false
        val step = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> 0.1f
            KeyEvent.KEYCODE_VOLUME_DOWN -> -0.1f
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            DubbingSessionRepository.setDubbingVolume(DubbingSessionRepository.dubbingVolume.value + step)
        }
        return true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    companion object {
        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val me = ComponentName(context, VolumeKeyService::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
