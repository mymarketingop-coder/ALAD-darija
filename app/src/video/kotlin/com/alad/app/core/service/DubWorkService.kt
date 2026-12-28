package com.alad.app.core.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import com.alad.app.MainActivity
import com.alad.app.core.dub.FileDubState
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.alad.app.R
import com.alad.app.core.LocaleHelper
import com.alad.app.core.dub.FileDubber
import com.alad.app.core.offline.OfflinePacks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Keeps downloads and file dubbing running when the app is left or the screen is off. */
class DubWorkService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var wakeLock: PowerManager.WakeLock? = null
    private var watching = false
    private var dubbing = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(text: String, progress: Float = 0f): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOnlyAlertOnce(true)
            .setProgress(100, (progress * 100).toInt(), progress <= 0f)
            .setContentIntent(openApp())
            .setOngoing(true)
            .build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.work_channel), NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(ID, notification(getString(R.string.work_channel)), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "alad:work")
                .apply { acquire(6 * 60 * 60 * 1000L) }
        }
        if (!watching) {
            watching = true
            dubbing = FileDubber.state.value.running
            scope.launch {
                combine(OfflinePacks.state, FileDubber.state) { packs, file -> packs to file }
                    .collect { (packs, file) ->
                        if (file.running) dubbing = true
                        else if (dubbing) {
                            dubbing = false
                            if (file.message != getString(R.string.file_cancelled)) finished(file)
                        }
                        if (!packs.running && !file.running) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        } else {
                            manager.notify(
                                ID,
                                if (file.running) notification(file.message, file.progress)
                                else notification(packs.message, packs.progress)
                            )
                        }
                    }
            }
        }
        return START_NOT_STICKY
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** A notice with sound; a tap opens the dubbed video, or the app after a failure. */
    private fun finished(file: FileDubState) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(DONE_CHANNEL, getString(R.string.done_channel), NotificationManager.IMPORTANCE_HIGH)
        )
        val tap = file.result?.let { uri ->
            PendingIntent.getActivity(
                this, 1,
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        } ?: openApp()
        manager.notify(
            DONE_ID,
            NotificationCompat.Builder(this, DONE_CHANNEL)
                .setContentTitle(getString(if (file.result != null) R.string.done_title else R.string.done_failed))
                .setContentText(file.message)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
        )
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "alad_work"
        private const val ID = 102
        private const val DONE_CHANNEL = "alad_done"
        private const val DONE_ID = 103

        /** Call right after starting a download or a file dubbing. */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, DubWorkService::class.java))
        }
    }
}
